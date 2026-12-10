"""`py -m agent` CLI: --once snapshot, --demo [--demo-scene] server, real server."""

from __future__ import annotations

import argparse
import getpass
import hashlib
import json
import logging
import os
import re
import signal
import socket
import ssl
import sys
import threading
from datetime import datetime, timezone
from http.client import HTTPException, HTTPSConnection
from pathlib import Path
from typing import Any

from agent.config import REPO_ROOT, Config, ConfigError, load_config, load_peers_file
from agent.pairing import (
    FIREWALL_RULE_NAME,
    PROBE_TIMEOUT_SECONDS,
    PairCodeError,
    add_peer_entry,
    cert_fingerprint,
    cert_setting_path,
    clean_peer_name,
    decode_pair_code,
    encode_pair_code,
    firewall_rule_present,
    hub_config_target,
    peer_cert_file_name,
    probe_peer_cert,
    split_peer_url,
    valid_peer_name,
)
from agent.server import (
    EXAMPLE_LAN_TOKEN,
    EXAMPLE_PAIRING_TOKEN,
    AgentCore,
    AgentServer,
    LanSetupError,
    build_providers,
    ensure_lan_certs,
    resolve_cert_paths,
    resolve_lan_token,
    resolve_loopback_token,
    token_problem,
)
from agent.config import _validate_peer_url
from agent.peers import PeerClient, PeerHub, PeerSetupError
from agent.server import detect_lan_address
from agent.store import Store, rfc3339

log = logging.getLogger("agent.cli")
DEMO_HOST_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9-]{0,31}$")

LOCK_PATH = REPO_ROOT / "runtime" / "agent.lock"


# ---------------------------------------------------------------------------
# single-instance lock
# ---------------------------------------------------------------------------

def pid_alive(pid: Any) -> bool:
    try:
        pid = int(pid)
    except (TypeError, ValueError):
        return False
    if pid <= 0:
        return False
    if os.name == "nt":
        import ctypes
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        k32 = ctypes.windll.kernel32
        handle = k32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return False
        try:
            # Exited-but-not-yet-reaped processes still open: check exit code.
            code = ctypes.c_ulong()
            ok = k32.GetExitCodeProcess(handle, ctypes.byref(code))
            return bool(ok) and code.value == STILL_ACTIVE
        finally:
            k32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    return True


def _lock_path(path: Path | None) -> Path:
    return path if path is not None else LOCK_PATH


def read_lock(path: Path | None = None) -> dict[str, Any] | None:
    p = _lock_path(path)
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return data if isinstance(data, dict) else None


def daemon_running(path: Path | None = None) -> dict[str, Any] | None:
    info = read_lock(path)
    if info and pid_alive(info.get("pid")):
        return info
    return None


def acquire_lock(port: int, path: Path | None = None) -> None:
    """Take the lock, stealing it when the recorded pid is dead (stale)."""
    p = _lock_path(path)
    info = read_lock(p)
    if info and pid_alive(info.get("pid")):
        raise RuntimeError(f"agent already running (pid {info.get('pid')})")
    try:
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps({
            "pid": os.getpid(),
            "port": int(port),
            "startedAt": rfc3339(datetime.now(timezone.utc)),
        }), encoding="utf-8")
    except OSError as exc:
        raise RuntimeError(f"cannot write lock file: {exc.__class__.__name__}") from None


def release_lock(path: Path | None = None) -> None:
    p = _lock_path(path)
    info = read_lock(p)
    if info and info.get("pid") == os.getpid():
        try:
            p.unlink()
        except OSError:
            pass


# ---------------------------------------------------------------------------
# snapshot assembly (shared by --once, --demo, server)
# ---------------------------------------------------------------------------

def _seed_limits_gate(store: Store, now: datetime) -> None:
    """First local run: keep --once offline-safe by honoring the existing
    `claude:limits_last_attempt` gate before any ClaudeLimitsFetcher call."""
    if store.get_meta("claude:limits_last_attempt") is None:
        store.set_meta("claude:limits_last_attempt", rfc3339(now))


def assemble_local(cfg: Config, *, demo: bool = False,
                   scene: str = "default",
                   demo_host: str | None = None) -> dict[str, Any]:
    """One consistent cut: single ingest pass + harvest + assemble.

    Demo uses an ISOLATED in-memory store pre-seeded with the scenario before
    AgentCore absorbs history (seeded notifications stay silent).
    """
    if demo:
        store = Store(":memory:")
    else:
        store = Store(cfg.store_path)
    try:
        scenario = None
        if demo:
            from agent.providers.demo import DemoScenario
            scenario = DemoScenario(cfg, scene, host_name=demo_host)
            scenario.seed(store, datetime.now(timezone.utc))
        providers = build_providers(cfg, demo=demo, store=store, scenario=scenario)
        now = datetime.now(timezone.utc)
        if not demo:
            _seed_limits_gate(store, now)
        core = AgentCore(cfg, store, providers, demo=demo, demo_host=demo_host)
        with core.lock:
            for p in providers:
                p.ingest(store, now)
            core.detect_changes()
        return core.assemble(now)
    finally:
        store.close()


def _pin_pem(cfg: Config) -> str | None:
    """PEM of the provisioned agent cert (the exact pair the loopback/LAN
    listeners serve and the phone pins via files/lan_cert.pem); None when
    unavailable - the bearer is then withheld (fail closed)."""
    try:
        cert, _key = resolve_cert_paths(
            str(cfg.lan.get("certPath") or "certs/lan.pem"))
        text = cert.read_text(encoding="ascii")
    except (OSError, ValueError):
        return None
    return text if "BEGIN CERTIFICATE" in text else None


def fetch_daemon_snapshot(cfg: Config, info: dict[str, Any],
                          store: Store | None) -> dict[str, Any] | None:
    port = int(info.get("port") or 0)
    if not port:
        return None
    token = resolve_loopback_token(cfg, store)
    pin_pem = _pin_pem(cfg)
    if not pin_pem:
        log.warning("daemon fetch refused port=%s (no provisioned cert pin; "
                    "bearer withheld)", port)
        return None
    # V5: pinned HTTPS only, fail closed - the bearer goes out only after the
    # daemon's leaf cert is byte-identical to the provisioned cert. The fetch
    # targets https://127.0.0.1:<port> and nothing else: a plain
    # http://127.0.0.1:<port> request must NEVER carry the bearer (no HTTP
    # fallback, no unverified TLS) - a squatter on the loopback port must
    # never receive the credential.
    pin_der = ssl.PEM_cert_to_DER_cert(pin_pem)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False  # loopback literal, no DNS laxity
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.load_verify_locations(cadata=pin_pem)  # trust = the pin, nothing else
    conn = HTTPSConnection("127.0.0.1", port, timeout=5, context=ctx)
    try:
        conn.connect()  # handshake fails closed on an untrusted cert
        if conn.sock.getpeercert(binary_form=True) != pin_der:
            raise ssl.SSLError(
                "daemon cert does not match the provisioned pin")
        conn.request("GET", "/v1/snapshot",
                     headers={"Authorization": f"Bearer {token}"})
        resp = conn.getresponse()
        if resp.status != 200:
            log.warning("daemon fetch failed port=%s (HTTP %s)", port,
                        resp.status)
            return None
        data = json.loads(resp.read().decode("utf-8"))
    except (OSError, ValueError, HTTPException) as exc:
        log.warning("daemon fetch failed port=%s (%s)", port,
                    exc.__class__.__name__)
        return None
    finally:
        conn.close()
    if not isinstance(data, dict):
        log.warning("daemon fetch failed port=%s (bad body)", port)
        return None
    return data


# ---------------------------------------------------------------------------
# commands
# ---------------------------------------------------------------------------

def cmd_peer_info(cfg: Config) -> int:
    """Setup helper for a PC that will be a peer: its LAN URL and public cert path.

    Prints no token. The user copies the LAN token from their own config.
    """
    cert, _key = resolve_cert_paths(str(cfg.lan.get("certPath") or "certs/lan.pem"))
    ip = detect_lan_address()
    host = ip or "<this PC's LAN IP>"
    print(f"LAN URL:   https://{host}:{cfg.port}")
    print(f"Cert file: {cert}")
    print("Copy the LAN token from this PC's config (lan.token, or pairingToken "
          "if lan.token is empty) into the hub's peers entry. This command never prints it.")
    if not cfg.lan.get("enabled"):
        print("Note: lan.enabled is false here; turn LAN on for this PC before a hub can reach it.")
    if not cert.is_file():
        print("Note: the cert file does not exist yet; start this PC's agent once with LAN on to create it.")
    return 0


def _on_windows() -> bool:
    return os.name == "nt"


def cmd_pair_code(cfg: Config, name_arg: str | None) -> int:
    """Peer side of two-command pairing: print one code the hub pastes in add-peer.

    The code holds this PC's LAN token, so this is the only place the token
    is printed (inside the code). Read-only apart from creating the cert if missing.
    """
    token = resolve_lan_token(cfg)
    if not cfg.lan.get("enabled") or token_problem(token, EXAMPLE_LAN_TOKEN):
        print("LAN is off or has no valid LAN token: run scripts\\Enable-Wifi.ps1 first.",
              file=sys.stderr)
        return 1
    cert_setting = str(cfg.lan.get("certPath") or "certs/lan.pem")
    pair = ensure_lan_certs(cert_setting)
    if isinstance(pair, str):
        print(pair, file=sys.stderr)
        return 1
    try:
        pem = pair[0].read_text(encoding="ascii")
    except (OSError, ValueError):
        pem = ""
    if "BEGIN CERTIFICATE" not in pem:
        print("cannot read this PC's certificate file", file=sys.stderr)
        return 1
    ip = str(cfg.lan.get("address") or "") or detect_lan_address()
    if not ip:
        print("cannot find this PC's LAN address (set lan.address in config.json)",
              file=sys.stderr)
        return 1
    url = f"https://{ip}:{cfg.port}"
    try:
        _validate_peer_url(url, "lan")
    except ConfigError:
        print("this PC's LAN address is not a valid host (set lan.address in config.json)",
              file=sys.stderr)
        return 1
    name = name_arg if name_arg is not None else clean_peer_name(socket.gethostname())
    if not valid_peer_name(name):
        print("--name must be 1-32 letters, digits, '-', '_' or '.', starting with a letter or digit",
              file=sys.stderr)
        return 2
    code = encode_pair_code(name=name, url=url, token=token.strip(),
                            fp=cert_fingerprint(pem))
    print("Pair code (paste it into `py -m agent add-peer` on the hub PC):")
    print(code)
    print("This code contains this PC's LAN token. Treat it like a password: "
          "paste it only into add-peer on your hub PC, then clear it.")
    if _on_windows() and not firewall_rule_present(FIREWALL_RULE_NAME):
        print("Firewall rule not found: the hub cannot reach this PC until you run "
              "scripts\\Enable-Wifi.ps1 here (it prints the rule command).")
    return 0


def _count_sessions(snap: dict[str, Any]) -> int:
    """Sessions across all providers in a peer snapshot (sessions sit under providers[])."""
    providers = snap.get("providers")
    if not isinstance(providers, list):
        return 0
    return sum(len(p.get("sessions") or []) for p in providers
               if isinstance(p, dict) and isinstance(p.get("sessions"), list))


def cmd_add_peer(cfg: Config, code_arg: str | None) -> int:
    """Hub side: check a pair code, pin the peer's cert, verify its snapshot, save it.

    Nothing is written to the config unless the pin and the snapshot both pass.
    Never prints the token.
    """
    raw = code_arg if code_arg is not None else getpass.getpass("Paste the pair code: ")
    try:
        fields = decode_pair_code(raw)
    except PairCodeError as exc:
        print(f"pair code error: {exc}", file=sys.stderr)
        return 2
    name, url, token, fp = fields["name"], fields["url"], fields["token"], fields["fp"]
    host, port = split_peer_url(url)

    own_ip = str(cfg.lan.get("address") or "") or detect_lan_address()
    if own_ip and host.lower() == own_ip.lower() and port == cfg.port:
        print("that is this PC's own LAN URL; a PC cannot be its own peer. Not added.",
              file=sys.stderr)
        return 1

    try:
        der = probe_peer_cert(host, port, PROBE_TIMEOUT_SECONDS)
    except (OSError, HTTPException, ValueError):
        print(f"cannot reach {url} within {int(PROBE_TIMEOUT_SECONDS)} s: check that the "
              "peer's agent is running and its firewall allows the port "
              "(scripts\\Enable-Wifi.ps1 on that PC). Not added.", file=sys.stderr)
        return 1
    if hashlib.sha256(der).hexdigest() != fp:
        print("certificate does not match the pair code; not added", file=sys.stderr)
        return 1

    cert_path, _key = resolve_cert_paths(str(cfg.lan.get("certPath") or "certs/lan.pem"))
    cert_file = cert_path.parent / peer_cert_file_name(name)
    # Staged next to the final name: the pin is read from it, and it only
    # replaces the real cert file once the snapshot check has passed.
    staged = cert_file.with_name(cert_file.name + ".staged")
    cert_file.parent.mkdir(parents=True, exist_ok=True)
    staged.write_text(ssl.DER_cert_to_PEM_cert(der), encoding="ascii")
    spec = {"name": name, "url": url, "token": token, "certPath": str(staged)}
    try:
        snap = PeerClient(spec).fetch()
    except PeerSetupError as exc:
        staged.unlink(missing_ok=True)
        print(f"{exc}; not added", file=sys.stderr)
        return 1
    except OSError as exc:
        staged.unlink(missing_ok=True)
        detail = str(exc)
        if detail.startswith("HTTP "):
            print(f"peer answered {detail} to its snapshot request; not added", file=sys.stderr)
        else:
            print(f"cannot read the peer's snapshot from {url}; not added", file=sys.stderr)
        return 1
    except (ValueError, HTTPException):
        staged.unlink(missing_ok=True)
        print("peer's snapshot reply was not valid; not added", file=sys.stderr)
        return 1
    os.replace(staged, cert_file)
    sessions = _count_sessions(snap)

    entry = {"name": name, "url": url, "token": token,
             "certPath": cert_setting_path(cert_file, REPO_ROOT)}
    target, seed = hub_config_target(cfg.path, REPO_ROOT)
    try:
        add_peer_entry(target=target, seed=seed, entry=entry)
    except ConfigError as exc:
        print(f"peer not added: {exc}", file=sys.stderr)
        return 1
    except OSError:
        print("could not write the config file; peer not added", file=sys.stderr)
        return 1
    print(f"Added peer {name} ({url}, {sessions} sessions now). "
          "Restart this agent to show it on the dock.")
    return 0


def cmd_once(cfg: Config, port: int, *, demo: bool = False,
             scene: str = "default", demo_host: str | None = None) -> int:  # noqa: ARG001 - port for symmetry
    if demo:
        snap = assemble_local(cfg, demo=True, scene=scene, demo_host=demo_host)
        json.dump(snap, sys.stdout, indent=2, ensure_ascii=False)
        sys.stdout.write("\n")
        return 0
    info = daemon_running()
    if info is not None:
        store = None
        if token_problem(cfg.get("pairingToken"),
                         EXAMPLE_PAIRING_TOKEN) == "placeholder":
            store = Store(cfg.store_path)  # token fallback lives in store meta
        try:
            snap = fetch_daemon_snapshot(cfg, info, store)
        finally:
            if store is not None:
                store.close()
        if snap is not None:
            json.dump(snap, sys.stdout, indent=2, ensure_ascii=False)
            sys.stdout.write("\n")
            return 0
        log.warning("daemon present but unreachable; assembling locally")
    snap = assemble_local(cfg, demo=False)
    json.dump(snap, sys.stdout, indent=2, ensure_ascii=False)
    sys.stdout.write("\n")
    return 0


def _run_server(cfg: Config, port: int, *, demo: bool,
                scene: str = "default", demo_host: str | None = None) -> int:
    if demo:
        store = Store(":memory:")
    else:
        store = Store(cfg.store_path)
    scenario = None
    if demo:
        from agent.providers.demo import DemoScenario
        scenario = DemoScenario(cfg, scene, host_name=demo_host)
        scenario.seed(store, datetime.now(timezone.utc))
    token = resolve_loopback_token(cfg, store)
    lan = dict(cfg.lan)
    try:
        peer_hub = PeerHub.from_config(cfg)
    except PeerSetupError as exc:
        print(f"peer setup failed: {exc}", file=sys.stderr)
        store.close()
        return 1
    try:
        core = AgentCore(cfg, store,
                         build_providers(cfg, demo=demo, store=store,
                                         scenario=scenario),
                         demo=demo, demo_host=demo_host)
        server = AgentServer(
            core, token=token, port=port,
            lan=lan if lan.get("enabled") else None,
            lan_token=resolve_lan_token(cfg, store),
            usb=not demo,
            demo=demo,
            peer_hub=peer_hub,
        )
    except LanSetupError as exc:
        print(f"LAN start failed: {exc}", file=sys.stderr)
        store.close()
        return 1
    except OSError as exc:
        print(f"cannot listen on port {port}: {exc.__class__.__name__}",
              file=sys.stderr)
        store.close()
        return 1

    # Demo runs use an in-memory store and never touch the daemon's state, so
    # they skip the single-instance lock (a demo peer and demo hub can share a PC).
    if not demo:
        try:
            acquire_lock(server.port)
        except RuntimeError as exc:
            print(str(exc), file=sys.stderr)
            print("use `py -m agent --once` to read a running daemon", file=sys.stderr)
            server.stop()
            store.close()
            return 1

    server.start()
    mode = "demo" if demo else "real"
    scheme = "https" if server.loopback_https else "http"
    print(f"XiNhan agent {mode} up: {scheme}://127.0.0.1:{server.port}/v1/snapshot "
          f"(Ctrl+C to stop)", file=sys.stderr)
    stop_event = threading.Event()
    if os.name == "nt":
        # CTRL_BREAK from a supervisor lands here (SIGINT cannot be delivered
        # to a separate process group): run the normal finally/cleanup path.
        try:
            signal.signal(signal.SIGBREAK, lambda *_: stop_event.set())
        except (OSError, ValueError, RuntimeError):
            pass
    try:
        while not stop_event.wait(0.5):
            pass
    except KeyboardInterrupt:
        pass
    finally:
        server.stop()
        if not demo:
            release_lock()
        store.close()
    return 0


def _force_utf8_stdout() -> None:
    """JSON on stdout must be UTF-8 regardless of the Windows locale codec."""
    reconf = getattr(sys.stdout, "reconfigure", None)
    if reconf is None:
        return  # stdout swapped for a str-only stream (tests)
    try:
        reconf(encoding="utf-8", newline="\n")
    except (OSError, ValueError):
        pass


def main(argv: list[str] | None = None) -> int:
    _force_utf8_stdout()
    parser = argparse.ArgumentParser(
        prog="agent",
        description="XiNhan agent - serves Claude Code / Codex sessions "
                    "to the XiNhan dock")
    parser.add_argument("--once", action="store_true",
                        help="print one consistent snapshot to stdout and exit")
    parser.add_argument("--demo", action="store_true",
                        help="run the server with the DemoProvider cycle")
    parser.add_argument("--demo-scene",
                        choices=("default", "ten", "overflow", "empty", "bigspend"),
                        default=None,
                        help="repeatable demo scenario (implies --demo): "
                             "default coverage set, exactly ten tiles, "
                             "overcapacity, empty, or bigspend (7-day spend 12,345.67)")
    parser.add_argument("--demo-host", metavar="NAME", default=None,
                        help="demo only: report this host name (a second demo PC "
                             "for the hub check); implies --demo")
    parser.add_argument("--config", metavar="PATH", default=None,
                        help="config JSON path (default: config.json / example)")
    parser.add_argument("--port", type=int, default=None,
                        help="listen port (default: config port)")
    parser.add_argument("--peers", metavar="PATH", default=None,
                        help="hub peers from a JSON file (same shape as config "
                             "`peers`); replaces the config's peers when given")
    parser.add_argument("command", nargs="?",
                        choices=("peer-info", "pair-code", "add-peer"), default=None,
                        help="peer-info: this PC's LAN URL and cert path; pair-code: "
                             "print a pair code for a hub (peer PC); add-peer: paste a "
                             "pair code and add that peer (hub PC)")
    parser.add_argument("code", nargs="?", default=None,
                        help="add-peer only: the pair code (omit to be prompted, "
                             "so it stays out of shell history)")
    parser.add_argument("--name", metavar="NAME", default=None,
                        help="pair-code only: peer name shown on the hub "
                             "(default: this PC's hostname, cleaned)")
    args = parser.parse_args(argv)
    if args.code is not None and args.command != "add-peer":
        parser.error("a pair code argument is only valid with add-peer")
    if args.name is not None and args.command != "pair-code":
        parser.error("--name is only valid with pair-code")
    if args.demo_host is not None and not DEMO_HOST_RE.match(args.demo_host):
        print("--demo-host must be 1-32 letters, digits or '-'", file=sys.stderr)
        return 2

    logging.basicConfig(
        stream=sys.stderr, level=logging.INFO,
        format="%(asctime)s %(levelname)s XiNhan %(name)s %(message)s",
    )

    try:
        cfg = load_config(args.config)
    except Exception as exc:
        print(f"config error: {exc}", file=sys.stderr)
        return 1
    if args.peers is not None:
        try:
            cfg = cfg.with_peers(load_peers_file(args.peers))
        except ConfigError as exc:
            print(f"peers error: {exc}", file=sys.stderr)
            return 1
    if args.command == "peer-info":
        return cmd_peer_info(cfg)
    if args.command == "pair-code":
        return cmd_pair_code(cfg, args.name)
    if args.command == "add-peer":
        return cmd_add_peer(cfg, args.code)
    port = int(args.port) if args.port else cfg.port
    demo = bool(args.demo or args.demo_scene or args.demo_host)
    scene = args.demo_scene or "default"
    demo_host = args.demo_host

    if args.once:
        return cmd_once(cfg, port, demo=demo, scene=scene, demo_host=demo_host)
    return _run_server(cfg, port, demo=demo, scene=scene, demo_host=demo_host)


if __name__ == "__main__":
    raise SystemExit(main())
