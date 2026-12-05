"""CLI: --once JSON contract + secret-free output, daemon fetch, locking."""

from __future__ import annotations

import contextlib
import http.server
import io
import json
import os
import re
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest
from contextlib import redirect_stdout
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from unittest import mock

import agent.__main__ as cli
from agent.config import REPO_ROOT, load_config
from agent.server import AgentCore, AgentServer
from agent.store import Store, parse_rfc3339

from tests.helpers import make_config, seed_limits_attempt

SECRET_VALUE_RE = re.compile(r"(token|credential|authorization)", re.IGNORECASE)


def write_config(root: Path, **extra: Any) -> Path:
    (root / "claude-projects").mkdir(exist_ok=True)
    (root / "codex-sessions").mkdir(exist_ok=True)
    data = {
        "pairingToken": "cli-secret-token",
        "lan": {"enabled": False, "token": "lan-secret-token"},
        "providers": {"claude": {"enabled": True}, "codex": {"enabled": True}},
        "pollIntervals": {"claudeLimitsSeconds": 10 ** 9},
        "paths": {
            "claudeLogRoot": str(root / "claude-projects"),
            "codexSessionsRoot": str(root / "codex-sessions"),
            "store": str(root / "state.db"),
        },
    }
    data.update(extra)
    path = root / "config.json"
    path.write_text(json.dumps(data, indent=2), encoding="utf-8")
    return path


def secret_values(obj: Any) -> list[str]:
    """String VALUES (not keys) that look like leaked secrets."""
    found: list[str] = []

    def walk(node: Any) -> None:
        if isinstance(node, dict):
            for v in node.values():
                walk(v)
        elif isinstance(node, list):
            for v in node:
                walk(v)
        elif isinstance(node, str):
            if SECRET_VALUE_RE.search(node):
                found.append(node)

    walk(obj)
    return found


class OnceCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.config_path = write_config(self.root)
        # Seed the limits gate so the local cut never touches the network.
        store = Store(self.root / "state.db")
        seed_limits_attempt(store, datetime.now(timezone.utc))
        store.close()
        # A live daemon lock in the repo would divert --once to a fetch.
        self._lock_path = REPO_ROOT / "runtime" / "agent.lock"
        self._lock_backup: bytes | None = None
        if self._lock_path.exists():
            self._lock_backup = self._lock_path.read_bytes()
            self._lock_path.unlink()
            self.addCleanup(self._restore_lock)

    def _restore_lock(self) -> None:
        if self._lock_backup is not None:
            self._lock_path.parent.mkdir(parents=True, exist_ok=True)
            self._lock_path.write_bytes(self._lock_backup)

    def run_once_subprocess(self) -> tuple[int, dict[str, Any], str]:
        env = os.environ.copy()
        env["XPX_CONFIG"] = str(self.config_path)
        proc = subprocess.run(
            [sys.executable, "-m", "agent", "--once"],
            cwd=str(REPO_ROOT), env=env, capture_output=True, text=True, timeout=120,
        )
        self.assertEqual(proc.returncode, 0, f"stderr: {proc.stderr[-2000:]}")
        snap = json.loads(proc.stdout)
        return proc.returncode, snap, proc.stderr


class TestOnce(OnceCase):
    def test_once_json_parses_and_matches_contract(self) -> None:
        _, snap, _ = self.run_once_subprocess()
        self.assertEqual(snap["schemaVersion"], 1)
        for key in ("streamId", "revision", "observedAt", "timeZone",
                    "providers", "counts", "petState", "notifications"):
            self.assertIn(key, snap)
        self.assertIsInstance(snap["revision"], int)
        self.assertTrue(snap["observedAt"].endswith("Z"))

    def test_once_has_claude_and_codex_providers(self) -> None:
        _, snap, _ = self.run_once_subprocess()
        ids = [p["id"] for p in snap["providers"]]
        self.assertEqual(ids, ["claude", "codex"])
        for prov in snap["providers"]:
            self.assertIn("totals", prov)
            self.assertIn("today", prov["totals"])
            self.assertEqual(
                set(prov["totals"]["today"].keys()),
                {"inputTokens", "cacheReadTokens", "cacheWriteTokens",
                 "outputTokens", "costUsd"},
            )

    def test_once_no_secret_values_in_output(self) -> None:
        _, snap, stderr = self.run_once_subprocess()
        offenders = secret_values(snap)
        self.assertEqual(offenders, [], f"secret-looking values leaked: {offenders!r}")
        # config tokens must never appear anywhere in the JSON
        text = json.dumps(snap)
        self.assertNotIn("cli-secret-token", text)
        self.assertNotIn("lan-secret-token", text)

    def test_once_stdout_is_pure_json(self) -> None:
        proc_out, _, _ = self.run_once_subprocess()
        self.assertEqual(proc_out, 0)


class TestOnceFetchesDaemon(OnceCase):
    def test_fetch_from_running_daemon(self) -> None:
        cfg = load_config(self.config_path)
        store = Store(cfg.store_path)
        self.addCleanup(store.close)
        from agent.server import build_providers
        core = AgentCore(cfg, store, build_providers(cfg))
        server = AgentServer(core, token=cfg.get("pairingToken"), port=0,
                             collect=False)
        server.start()
        self.addCleanup(server.stop)
        # R4: the loopback is TLS — the self-fetch must work over it.
        self.assertTrue(server.loopback_https)

        # Point the CLI's lock at this in-process daemon (own pid + port).
        lock_file = self.root / "agent.lock"
        original = cli.LOCK_PATH
        cli.LOCK_PATH = lock_file
        self.addCleanup(setattr, cli, "LOCK_PATH", original)
        cli.acquire_lock(server.port, lock_file)

        buf = io.StringIO()
        with redirect_stdout(buf):
            code = cli.cmd_once(cfg, server.port)
        self.assertEqual(code, 0)
        snap = json.loads(buf.getvalue())
        self.assertEqual(snap["streamId"], core.stream_id,
                         "--once must fetch the daemon's snapshot, not re-poll")

def serve_snapshot(certfile: str | None = None,
                   keyfile: str | None = None) -> tuple[http.server.HTTPServer, dict]:
    """Recording /v1/snapshot listener (fake transport/call recorder): every
    request it receives is captured - a fallback attempt carrying the bearer
    would land here."""
    captured: dict = {}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802
            captured["auth"] = self.headers.get("Authorization")
            captured["path"] = self.path
            body = json.dumps({"streamId": "fake-daemon"}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args: object) -> None:
            pass

    server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
    if certfile:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(certfile, keyfile)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
    def _serve() -> None:
        try:
            server.serve_forever()
        except Exception:
            pass  # server_close() wakes select() with an OSError on Windows

    threading.Thread(target=_serve, daemon=True).start()
    return server, captured


def make_self_signed(directory: Path, name: str = "cert") -> tuple[str, str]:
    cert = directory / f"{name}.pem"
    key = directory / f"{name}.key"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
         "-keyout", str(key), "-out", str(cert), "-days", "1",
         "-subj", "/CN=127.0.0.1"],
        check=True, capture_output=True)
    return str(cert), str(key)


class TestFetchDaemonFailsClosed(OnceCase):
    """V5: the self-fetch authenticates the listener with the provisioned
    cert pin and fails closed - the bearer never crosses plain HTTP or
    unverified TLS."""

    def _recording_transport(self, attempts: list, sent: list):
        """Fake transport: records every connection attempt and request."""
        real_https = cli.HTTPSConnection
        real_create = socket.create_connection

        class RecHTTPS(real_https):
            def request(self, *args, **kwargs):
                sent.append("https")
                return super().request(*args, **kwargs)

        def rec_create(address, *args, **kwargs):
            attempts.append(tuple(address))
            return real_create(address, *args, **kwargs)

        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(cli, "HTTPSConnection", RecHTTPS))
        stack.enter_context(mock.patch("socket.create_connection", rec_create))
        return stack

    def _cfg_store(self, **lan_extra: Any):
        lan = {"enabled": False, "token": "lan-secret-token"}
        lan.update(lan_extra)
        cfg = load_config(write_config(self.root, lan=lan))
        store = Store(cfg.store_path)
        self.addCleanup(store.close)
        return cfg, store

    def _pin_pair(self, name: str = "pin") -> tuple[str, str]:
        """Throwaway self-signed pair used as the provisioned cert pin.

        The repo's certs/ are generated locally and never shipped, so a
        fresh clone has none - these tests use their own pair instead.
        """
        td = tempfile.TemporaryDirectory(prefix="xpx-pin-")
        self.addCleanup(td.cleanup)
        return make_self_signed(Path(td.name), name)

    def test_no_plain_http_fallback_with_bearer(self) -> None:
        # The recording plain-HTTP listener would capture the old code's
        # HTTP fallback with the bearer; fail closed means it sees NOTHING.
        server, captured = serve_snapshot()
        self.addCleanup(server.server_close)
        pin_cert, _pin_key = self._pin_pair()
        cfg, store = self._cfg_store(certPath=pin_cert)  # pin = pair above
        attempts: list = []
        sent: list = []
        with self._recording_transport(attempts, sent):
            snap = cli.fetch_daemon_snapshot(
                cfg, {"port": server.server_address[1]}, store)
        self.assertIsNone(snap, "plain-HTTP daemon answered a bearer fetch")
        self.assertEqual(captured, {}, "plain-HTTP listener saw the bearer")
        self.assertEqual(sent, [], "the bearer reached a transport")
        self.assertEqual(attempts, [("127.0.0.1", server.server_address[1])],
                         "exactly one attempt, no plain-HTTP fallback")

    def test_untrusted_listener_cert_fails_closed(self) -> None:
        with tempfile.TemporaryDirectory(prefix="xpx-fetch-pin-") as td:
            served_cert, served_key = make_self_signed(Path(td), "served")
            server, captured = serve_snapshot(served_cert, served_key)
            self.addCleanup(server.server_close)
            # the pinned pair is a DIFFERENT cert than the impostor's served one
            pin_cert, _pin_key = self._pin_pair()
            cfg, store = self._cfg_store(certPath=pin_cert)
            attempts: list = []
            sent: list = []
            with self._recording_transport(attempts, sent):
                snap = cli.fetch_daemon_snapshot(
                    cfg, {"port": server.server_address[1]}, store)
            self.assertIsNone(snap)
            self.assertEqual(captured, {}, "impostor saw the request")
            self.assertEqual(sent, [], "the bearer reached a transport")
            self.assertEqual(attempts, [("127.0.0.1", server.server_address[1])],
                             "exactly one attempt, no plain-HTTP fallback")

    def test_matching_pin_fetches_over_tls_with_bearer(self) -> None:
        # The provisioned cert pair is both the server's and the pin (a
        # throwaway pair: the repo's certs/ are generated, never shipped).
        cert, key = self._pin_pair("served")
        server, captured = serve_snapshot(cert, key)
        self.addCleanup(server.server_close)
        cfg, store = self._cfg_store(certPath=cert)
        snap = cli.fetch_daemon_snapshot(
            cfg, {"port": server.server_address[1]}, store)
        self.assertIsNotNone(snap)
        self.assertEqual(snap, {"streamId": "fake-daemon"})
        self.assertEqual(captured.get("auth"), "Bearer cli-secret-token")
        self.assertEqual(captured.get("path"), "/v1/snapshot")


class TestDaemonFetchSourceGuard(unittest.TestCase):
    """V5 source regression for the daemon self-fetch."""

    def test_self_fetch_pins_and_fails_closed(self) -> None:
        src = (REPO_ROOT / "agent" / "__main__.py").read_text(encoding="utf-8")
        self.assertNotIn("_create_unverified_context", src)
        self.assertNotIn("CERT_NONE", src)
        self.assertNotIn("_self_talk_ssl_context", src)
        self.assertNotIn('("https", "http")', src)  # no fallback loop
        self.assertNotIn('f"http://', src)  # no plain-HTTP URL is ever built
        self.assertNotIn("urlopen", src)
        self.assertIn("load_verify_locations", src)
        self.assertIn("PEM_cert_to_DER_cert", src)
        self.assertIn("getpeercert", src)
        self.assertIn("Authorization", src)
        # loopback-only contract marker (audit in test_claude_limits)
        self.assertIn("http://127.0.0.1:", src)


class TestLocking(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.lock = Path(self._tmp.name) / "agent.lock"

    def test_fresh_acquire_and_release(self) -> None:
        cli.acquire_lock(1234, self.lock)
        info = cli.read_lock(self.lock)
        assert info is not None
        self.assertEqual(info["pid"], os.getpid())
        self.assertEqual(info["port"], 1234)
        cli.release_lock(self.lock)
        self.assertFalse(self.lock.exists())

    def test_second_acquire_rejected_while_pid_alive(self) -> None:
        cli.acquire_lock(1234, self.lock)
        with self.assertRaises(RuntimeError):
            cli.acquire_lock(1234, self.lock)
        cli.release_lock(self.lock)

    def test_stale_lock_stolen(self) -> None:
        # Dead pid: spawn a short-lived process and use its exited pid.
        proc = subprocess.Popen([sys.executable, "-c", "pass"])
        proc.wait(timeout=60)
        dead_pid = proc.pid
        self.assertFalse(cli.pid_alive(dead_pid))
        self.lock.write_text(json.dumps({"pid": dead_pid, "port": 1}),
                             encoding="utf-8")
        self.assertIsNone(cli.daemon_running(self.lock))
        cli.acquire_lock(4321, self.lock)  # steals the stale lock
        info = cli.read_lock(self.lock)
        assert info is not None
        self.assertEqual(info["pid"], os.getpid())
        self.assertEqual(info["port"], 4321)
        cli.release_lock(self.lock)

    def test_pid_alive_basics(self) -> None:
        self.assertTrue(cli.pid_alive(os.getpid()))
        self.assertFalse(cli.pid_alive(-5))
        self.assertFalse(cli.pid_alive("junk"))


class DemoSceneCase(unittest.TestCase):
    """--demo-scene drives assemble_local through the CLI (isolated store)."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.config_path = write_config(self.root)

    def run_demo_once(self, scene: str | None = None) -> dict[str, Any]:
        argv = ["--once", "--config", str(self.config_path)]
        if scene is not None:
            argv += ["--demo-scene", scene]
        else:
            argv += ["--demo"]
        buf = io.StringIO()
        with redirect_stdout(buf):
            code = cli.main(argv)
        self.assertEqual(code, 0)
        return json.loads(buf.getvalue())


def _provider(snap: dict[str, Any], pid: str) -> dict[str, Any]:
    return next(p for p in snap["providers"] if p["id"] == pid)


class TestDemoScenes(DemoSceneCase):
    def test_scene_ten_exactly_ten_tiles_no_overflow_cell(self) -> None:
        snap = self.run_demo_once("ten")
        claude, codex = _provider(snap, "claude"), _provider(snap, "codex")
        self.assertEqual(claude["sessionTotal"], 10)
        self.assertEqual(len(claude["sessions"]), 10)
        self.assertEqual(codex["sessionTotal"], 0)

    def test_scene_overflow_more_than_fit_with_session_total(self) -> None:
        snap = self.run_demo_once("overflow")
        claude = _provider(snap, "claude")
        self.assertGreater(claude["sessionTotal"], 10)  # more than fit
        self.assertGreater(claude["sessionTotal"], len(claude["sessions"]))

    def test_scene_empty_zero_sessions(self) -> None:
        snap = self.run_demo_once("empty")
        for pid in ("claude", "codex"):
            prov = _provider(snap, pid)
            self.assertEqual(prov["sessionTotal"], 0)
            self.assertEqual(prov["sessions"], [])
            self.assertEqual(prov["state"], "no_data")
        # empty-scene contract (Test-Dock empty phase relies on it):
        # the key is always present, empty scene as `[]`
        self.assertEqual(snap["notifications"], [])

    def test_demo_scene_implies_demo(self) -> None:
        # no --demo flag: --demo-scene alone runs the demo path
        snap = self.run_demo_once("ten")
        self.assertEqual(snap["schemaVersion"], 1)

    def test_unknown_scene_rejected(self) -> None:
        with self.assertRaises(SystemExit):
            cli.main(["--once", "--demo-scene", "bogus",
                      "--config", str(self.config_path)])

    def test_default_demo_coverage(self) -> None:
        snap = self.run_demo_once()  # --demo default scene
        claude, codex = _provider(snap, "claude"), _provider(snap, "codex")

        # both providers carry limits and priced costs; one limit >= 80%
        self.assertTrue(claude["limits"])
        self.assertTrue(codex["limits"])
        self.assertTrue(any(l["usedPercent"] >= 80.0
                            for p in (claude, codex) for l in p["limits"]))
        self.assertIsNotNone(claude["totals"]["today"]["costUsd"])
        self.assertGreater(claude["totals"]["today"]["costUsd"], 0)
        self.assertIsNotNone(codex["totals"]["today"]["costUsd"])
        self.assertGreater(codex["totals"]["today"]["costUsd"], 0)

        states = {s["state"] for s in claude["sessions"]}
        self.assertLessEqual({"working", "waiting", "done", "idle"}, states)

        # idle on both sides of 60 minutes
        observed = parse_rfc3339(snap["observedAt"])
        assert observed is not None
        idle_ages = [
            (observed - parse_rfc3339(s["lastActivityAt"])).total_seconds()
            for s in claude["sessions"]
            if s["state"] == "idle" and s["lastActivityAt"]
        ]
        self.assertTrue(any(a < 60 * 60 for a in idle_ages), idle_ages)
        self.assertTrue(any(a > 60 * 60 for a in idle_ages), idle_ages)

        # every named tool + both fallbacks in the animation table
        tools = {s["tool"] for s in claude["sessions"] if s["tool"]}
        for name in ("Edit", "Write", "NotebookEdit", "Bash", "Agent", "Task",
                     "Read", "Grep", "Glob", "WebFetch", "WebSearch", "LSP"):
            self.assertIn(name, tools)
        self.assertTrue(any(t.startswith("mcp__") for t in tools))
        self.assertTrue(any(s["state"] == "working" and s["tool"] is None
                            for s in claude["sessions"]))  # no-tool thinking
        named = {"Edit", "Write", "NotebookEdit", "Bash", "Agent", "Task",
                 "Read", "Grep", "Glob", "WebFetch", "WebSearch", "LSP"}
        self.assertTrue(any(t not in named for t in tools))  # other-tool fallback

        # overcapacity: more sessions than the phone's ten tiles
        self.assertGreater(claude["sessionTotal"], 10)


class TestArgParse(unittest.TestCase):
    def test_main_rejects_missing_config(self) -> None:
        code = cli.main(["--once", "--config", str(
            Path(tempfile.gettempdir()) / "xperia-no-such-config.json")])
        self.assertEqual(code, 1)


if __name__ == "__main__":
    unittest.main()
