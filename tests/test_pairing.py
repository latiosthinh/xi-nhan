"""Two-command pairing: pair code round trip and rejection, name cleaning,
add-peer config writes, and pin / snapshot refusals over real local TLS.

Throwaway certs and configs live in temp dirs only. Nothing touches the repo's
config.json or certs/. No network beyond 127.0.0.1.
"""

from __future__ import annotations

import contextlib
import http.server
import io
import json
import socket
import ssl
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

import agent.__main__ as cli
from agent.config import REPO_ROOT, ConfigError, load_config
from agent.pairing import (
    PAIR_PREFIX,
    PairCodeError,
    add_peer_entry,
    cert_fingerprint,
    clean_peer_name,
    decode_pair_code,
    encode_pair_code,
    hub_config_target,
    valid_peer_name,
)

PEER_TOKEN = "peer-test-token-0123456789abcdefghij"
LAN_TOKEN = "lan-test-token-0123456789abcdefghijk"
PEER_URL_FMT = "https://192.0.2.7:8765"


def make_cert(root: Path, name: str) -> tuple[Path, Path]:
    """Throwaway self-signed EC cert + key in `root`."""
    cert, key = root / f"{name}.pem", root / f"{name}.key"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
         "-nodes", "-keyout", str(key), "-out", str(cert), "-days", "1",
         "-subj", "/CN=127.0.0.1"],
        check=True, capture_output=True, timeout=120,
    )
    return cert, key


def raw_code(obj: Any) -> str:
    """A pair code built from arbitrary JSON (for bad-field tests)."""
    import base64
    body = json.dumps(obj, separators=(",", ":")).encode("utf-8")
    return PAIR_PREFIX + base64.urlsafe_b64encode(body).decode("ascii").rstrip("=")


def good_fields(**over: Any) -> dict[str, Any]:
    fields: dict[str, Any] = {"v": 1, "name": "LAPTOP", "url": PEER_URL_FMT,
                              "token": PEER_TOKEN, "fp": "a" * 64}
    fields.update(over)
    return fields


class _SnapHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self) -> None:  # noqa: N802 - http.server API
        ok = (self.headers.get("Authorization") == f"Bearer {PEER_TOKEN}"
              and self.path.startswith("/v1/snapshot"))
        status = self.server.status if ok else 401  # type: ignore[attr-defined]
        # Real snapshot shape: sessions live under providers[i]["sessions"].
        body = json.dumps({"providers": [
            {"id": "claude", "sessions": [{"id": "s-1"}, {"id": "s-2"}]},
            {"id": "codex", "sessions": [{"id": "s-3"}]},
        ], "counts": {}, "notifications": []}).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args: Any) -> None:  # silence test output
        pass


def start_tls_peer(cert: Path, key: Path, status: int = 200) -> tuple[http.server.ThreadingHTTPServer, int]:
    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _SnapHandler)
    httpd.status = status  # type: ignore[attr-defined]
    httpd.daemon_threads = True
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(cert), str(key))
    httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    return httpd, int(httpd.server_address[1])


def closed_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class PairingCase(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / "certs").mkdir()

    def write_hub_config(self, **extra: Any) -> Path:
        data: dict[str, Any] = {
            "lan": {"enabled": True, "token": LAN_TOKEN,
                    "certPath": str(self.root / "certs" / "lan.pem")},
            "providers": {"claude": {"enabled": False}, "codex": {"enabled": False}},
        }
        data.update(extra)
        path = self.root / "config.json"
        path.write_text(json.dumps(data, indent=2), encoding="utf-8")
        return path

    def run_cli(self, fn: Any, *args: Any) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            rc = fn(*args)
        return rc, out.getvalue(), err.getvalue()


class PairCodeRoundTripTest(unittest.TestCase):
    def test_round_trip(self) -> None:
        code = encode_pair_code(name="LAPTOP", url=PEER_URL_FMT,
                                token=PEER_TOKEN, fp="b" * 64)
        self.assertTrue(code.startswith(PAIR_PREFIX))
        self.assertNotIn("=", code)
        self.assertEqual(decode_pair_code(code), {
            "name": "LAPTOP", "url": PEER_URL_FMT, "token": PEER_TOKEN, "fp": "b" * 64})

    def test_pasted_whitespace_is_ignored(self) -> None:
        code = encode_pair_code(name="LAPTOP", url=PEER_URL_FMT,
                                token=PEER_TOKEN, fp="c" * 64)
        spaced = code[:20] + "\n  " + code[20:40] + "\t" + code[40:]
        self.assertEqual(decode_pair_code(spaced)["name"], "LAPTOP")

    def test_bad_fields_are_rejected_without_echoing_token(self) -> None:
        bad_cases = {
            "no prefix": "nope." + raw_code(good_fields())[len(PAIR_PREFIX):],
            "damaged base64": PAIR_PREFIX + "!!!not-base64!!!",
            "not json": PAIR_PREFIX + "bm90IGpzb24",  # "not json"
            "version 2": raw_code(good_fields(v=2)),
            "version true": raw_code(good_fields(v=True)),
            "missing name": raw_code({k: v for k, v in good_fields().items() if k != "name"}),
            "name not text": raw_code(good_fields(name=5)),
            "name has tilde": raw_code(good_fields(name="bad~name")),
            "name empty": raw_code(good_fields(name="")),
            "name too long": raw_code(good_fields(name="a" * 33)),
            "url http": raw_code(good_fields(url="http://192.0.2.7:8765")),
            "url has path": raw_code(good_fields(url="https://192.0.2.7:8765/v1")),
            "url no port": raw_code(good_fields(url="https://192.0.2.7")),
            "token missing": raw_code({k: v for k, v in good_fields().items() if k != "token"}),
            "token short": raw_code(good_fields(token="short-token")),
            "token placeholder": raw_code(good_fields(token="REPLACE_WITH_LAN_TOKEN")),
            "fp short": raw_code(good_fields(fp="a" * 63)),
            "fp not hex": raw_code(good_fields(fp="g" * 64)),
        }
        for label, code in bad_cases.items():
            with self.subTest(label), self.assertRaises(PairCodeError) as ctx:
                decode_pair_code(code)
            self.assertNotIn(PEER_TOKEN, str(ctx.exception))
            self.assertNotIn("short-token", str(ctx.exception))

    def test_fp_is_lowercased_then_checked(self) -> None:
        got = decode_pair_code(raw_code(good_fields(fp="A" * 64)))
        self.assertEqual(got["fp"], "a" * 64)


class CleanPeerNameTest(unittest.TestCase):
    def test_cleaning_cases(self) -> None:
        cases = {
            "DESKTOP-ABC": "DESKTOP-ABC",
            "my pc~1": "my-pc-1",
            "--x": "x",
            "": "pc",
            "a" * 40: "a" * 32,
            "pc.local_9": "pc.local_9",
        }
        for raw, want in cases.items():
            with self.subTest(raw):
                self.assertEqual(clean_peer_name(raw), want)
                self.assertTrue(valid_peer_name(want))

    def test_any_input_yields_valid_name(self) -> None:
        for raw in ("ünï", "~~~", "  spaces  ", "x" * 100, "🙂"):
            with self.subTest(raw):
                self.assertTrue(valid_peer_name(clean_peer_name(raw)))


class AddPeerEntryTest(PairingCase):
    ENTRY = {"name": "LAPTOP", "url": PEER_URL_FMT, "token": PEER_TOKEN,
             "certPath": "certs/peer-LAPTOP.pem"}

    def _config(self, data: dict[str, Any]) -> Path:
        path = self.root / "config.json"
        path.write_text(json.dumps(data, indent=2), encoding="utf-8")
        return path

    def test_append_keeps_other_keys_and_indent(self) -> None:
        other = {"name": "DESK", "url": "https://192.0.2.8:8765",
                 "token": "desk-token-0123456789abcdefghijklmnop", "certPath": "certs/d.pem"}
        path = self._config({"port": 9000, "pairingToken": "keep-me", "peers": [other]})
        count = add_peer_entry(target=path, seed=None, entry=self.ENTRY)
        self.assertEqual(count, 2)
        data = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(data["port"], 9000)
        self.assertEqual(data["pairingToken"], "keep-me")
        self.assertEqual([p["name"] for p in data["peers"]], ["DESK", "LAPTOP"])
        self.assertIn('\n  "port": 9000', path.read_text(encoding="utf-8"))

    def test_same_name_is_replaced_in_place(self) -> None:
        old = dict(self.ENTRY, url="https://192.0.2.9:8765")
        other = {"name": "DESK", "url": "https://192.0.2.8:8765",
                 "token": "desk-token-0123456789abcdefghijklmnop", "certPath": "certs/d.pem"}
        path = self._config({"peers": [old, other]})
        count = add_peer_entry(target=path, seed=None, entry=self.ENTRY)
        self.assertEqual(count, 2)
        peers = json.loads(path.read_text(encoding="utf-8"))["peers"]
        self.assertEqual([p["name"] for p in peers], ["LAPTOP", "DESK"])
        self.assertEqual(peers[0]["url"], PEER_URL_FMT)

    def test_example_file_is_never_written(self) -> None:
        example = self.root / "config.example.json"
        example_text = json.dumps({"port": 8765, "pairingToken": "REPLACE_WITH_PAIRING_TOKEN",
                                   "peers": []}, indent=2)
        example.write_text(example_text, encoding="utf-8")
        target = self.root / "config.json"
        add_peer_entry(target=target, seed=example, entry=self.ENTRY)
        self.assertEqual(example.read_text(encoding="utf-8"), example_text)
        self.assertEqual(json.loads(target.read_text(encoding="utf-8"))["peers"][0]["name"], "LAPTOP")

    def test_hub_config_target_maps_example_to_config(self) -> None:
        target, seed = hub_config_target(REPO_ROOT / "config.example.json", self.root)
        self.assertEqual(target, self.root / "config.json")
        self.assertEqual(seed, REPO_ROOT / "config.example.json")
        target, seed = hub_config_target(self.root / "mine.json", self.root)
        self.assertEqual((target, seed), (self.root / "mine.json", self.root / "mine.json"))

    def test_invalid_result_writes_nothing(self) -> None:
        path = self._config({"peers": []})
        before = path.read_bytes()
        bad = dict(self.ENTRY, token="too-short")
        with self.assertRaises(ConfigError) as ctx:
            add_peer_entry(target=path, seed=None, entry=bad)
        self.assertNotIn("too-short", str(ctx.exception))
        self.assertEqual(path.read_bytes(), before)
        self.assertEqual(list(self.root.glob("*.tmp")), [])

    def test_write_is_atomic(self) -> None:
        path = self._config({"peers": []})
        before = path.read_bytes()
        with mock.patch("agent.pairing.os.replace", side_effect=OSError("disk gone")):
            with self.assertRaises(OSError):
                add_peer_entry(target=path, seed=None, entry=self.ENTRY)
        self.assertEqual(path.read_bytes(), before)
        self.assertEqual(list(self.root.glob("*.tmp")), [])


class HubAddPeerTest(PairingCase):
    """cmd_add_peer end to end over a real pinned TLS listener on 127.0.0.1."""

    def setUp(self) -> None:
        super().setUp()
        self.peer_cert, self.peer_key = make_cert(self.root, "peer")
        self.peer_pem = self.peer_cert.read_text(encoding="ascii")
        self.httpd, self.port = start_tls_peer(self.peer_cert, self.peer_key)
        self.addCleanup(self.httpd.server_close)  # runs after shutdown (LIFO)
        self.addCleanup(self.httpd.shutdown)
        self.cfg_path = self.write_hub_config()
        self.before = self.cfg_path.read_bytes()
        self.own_ip = mock.patch.object(cli, "detect_lan_address", return_value="192.0.2.10")
        self.own_ip.start()
        self.addCleanup(self.own_ip.stop)

    def code(self, *, port: int | None = None, fp: str | None = None,
             token: str = PEER_TOKEN) -> str:
        return encode_pair_code(
            name="LAPTOP", url=f"https://127.0.0.1:{port or self.port}", token=token,
            fp=fp or cert_fingerprint(self.peer_pem))

    def test_success_pins_saves_and_adds_peer(self) -> None:
        cfg = load_config(self.cfg_path)
        rc, out, err = self.run_cli(cli.cmd_add_peer, cfg, self.code())
        self.assertEqual(rc, 0, err)
        self.assertIn("Added peer LAPTOP (https://127.0.0.1:", out)
        self.assertIn("3 sessions now", out)
        self.assertIn("Restart this agent", out)
        self.assertNotIn(PEER_TOKEN, out + err)
        saved = self.root / "certs" / "peer-LAPTOP.pem"
        self.assertEqual(saved.read_text(encoding="ascii"), self.peer_pem)
        self.assertEqual(list(self.root.glob("certs/*.staged")), [])
        peers = json.loads(self.cfg_path.read_text(encoding="utf-8"))["peers"]
        self.assertEqual(peers[0]["name"], "LAPTOP")
        self.assertEqual(peers[0]["token"], PEER_TOKEN)
        self.assertTrue(peers[0]["certPath"].endswith("peer-LAPTOP.pem"))
        self.assertEqual(load_config(self.cfg_path).peers[0]["name"], "LAPTOP")

    def test_fingerprint_mismatch_writes_nothing(self) -> None:
        other_cert, _ = make_cert(self.root, "other")
        wrong_fp = cert_fingerprint(other_cert.read_text(encoding="ascii"))
        rc, out, err = self.run_cli(cli.cmd_add_peer, load_config(self.cfg_path),
                                    self.code(fp=wrong_fp))
        self.assertEqual(rc, 1)
        self.assertIn("certificate does not match the pair code; not added", err)
        self.assertEqual(self.cfg_path.read_bytes(), self.before)
        self.assertFalse((self.root / "certs" / "peer-LAPTOP.pem").exists())
        self.assertEqual(list(self.root.glob("certs/*.staged")), [])

    def test_snapshot_non_200_writes_nothing(self) -> None:
        self.httpd.status = 403  # type: ignore[attr-defined]
        rc, out, err = self.run_cli(cli.cmd_add_peer, load_config(self.cfg_path), self.code())
        self.assertEqual(rc, 1)
        self.assertIn("HTTP 403", err)
        self.assertEqual(self.cfg_path.read_bytes(), self.before)
        self.assertFalse((self.root / "certs" / "peer-LAPTOP.pem").exists())
        self.assertNotIn(PEER_TOKEN, out + err)

    def test_wrong_token_writes_nothing(self) -> None:
        rc, out, err = self.run_cli(cli.cmd_add_peer, load_config(self.cfg_path),
                                    self.code(token="wrong-token-0123456789abcdefghijklmn"))
        self.assertEqual(rc, 1)
        self.assertEqual(self.cfg_path.read_bytes(), self.before)
        self.assertNotIn("wrong-token", out + err)

    def test_unreachable_peer_writes_nothing(self) -> None:
        rc, out, err = self.run_cli(cli.cmd_add_peer, load_config(self.cfg_path),
                                    self.code(port=closed_port()))
        self.assertEqual(rc, 1)
        self.assertIn("cannot reach https://127.0.0.1:", err)
        self.assertEqual(self.cfg_path.read_bytes(), self.before)

    def test_own_url_is_refused_without_network(self) -> None:
        code = encode_pair_code(name="SELF", url="https://192.0.2.10:8765",
                                token=PEER_TOKEN, fp="d" * 64)
        rc, out, err = self.run_cli(cli.cmd_add_peer, load_config(self.cfg_path), code)
        self.assertEqual(rc, 1)
        self.assertIn("own LAN URL", err)
        self.assertEqual(self.cfg_path.read_bytes(), self.before)

    def test_bad_code_exit_2_and_prompt_path(self) -> None:
        cfg = load_config(self.cfg_path)
        rc, out, err = self.run_cli(cli.cmd_add_peer, cfg, "garbage")
        self.assertEqual(rc, 2)
        with mock.patch("getpass.getpass", return_value="garbage") as prompt:
            rc, out, err = self.run_cli(cli.cmd_add_peer, cfg, None)
        prompt.assert_called_once_with("Paste the pair code: ")
        self.assertEqual(rc, 2)
        self.assertEqual(self.cfg_path.read_bytes(), self.before)


class PairCodeCommandTest(PairingCase):
    def setUp(self) -> None:
        super().setUp()
        make_cert(self.root / "certs", "lan")
        self.lan_pem = (self.root / "certs" / "lan.pem").read_text(encoding="ascii")
        self.cfg_path = self.write_hub_config()
        self.own_ip = mock.patch.object(cli, "detect_lan_address", return_value="192.0.2.7")
        self.own_ip.start()
        self.addCleanup(self.own_ip.stop)

    def test_prints_code_that_decodes_to_this_pc(self) -> None:
        with mock.patch.object(cli, "firewall_rule_present", return_value=True), \
                mock.patch.object(cli, "_on_windows", return_value=True):
            rc, out, err = self.run_cli(cli.cmd_pair_code, load_config(self.cfg_path), "LAPTOP")
        self.assertEqual(rc, 0, err)
        code = next(ln for ln in out.splitlines() if ln.startswith(PAIR_PREFIX))
        got = decode_pair_code(code)
        self.assertEqual(got, {"name": "LAPTOP", "url": "https://192.0.2.7:8765",
                               "token": LAN_TOKEN, "fp": cert_fingerprint(self.lan_pem)})
        self.assertIn("Treat it like a password", out)
        self.assertNotIn(LAN_TOKEN, out.replace(code, ""))

    def test_lan_off_refuses(self) -> None:
        data = json.loads(self.cfg_path.read_text(encoding="utf-8"))
        data["lan"]["enabled"] = False
        self.cfg_path.write_text(json.dumps(data), encoding="utf-8")
        rc, out, err = self.run_cli(cli.cmd_pair_code, load_config(self.cfg_path), None)
        self.assertEqual(rc, 1)
        self.assertIn("Enable-Wifi.ps1", err)
        self.assertNotIn(PAIR_PREFIX, out)

    def test_missing_firewall_rule_warns(self) -> None:
        with mock.patch.object(cli, "firewall_rule_present", return_value=False), \
                mock.patch.object(cli, "_on_windows", return_value=True):
            rc, out, err = self.run_cli(cli.cmd_pair_code, load_config(self.cfg_path), "LAPTOP")
        self.assertEqual(rc, 0)
        self.assertIn("Firewall rule not found", out)
        self.assertIn("Enable-Wifi.ps1", out)

    def test_bad_name_exit_2(self) -> None:
        rc, out, err = self.run_cli(cli.cmd_pair_code, load_config(self.cfg_path), "bad~name")
        self.assertEqual(rc, 2)
        self.assertNotIn(PAIR_PREFIX, out)


class CountSessionsTest(unittest.TestCase):
    def test_counts_across_providers(self) -> None:
        snap = {"providers": [{"sessions": [{}, {}]}, {"sessions": [{}]}, {"sessions": []}]}
        self.assertEqual(cli._count_sessions(snap), 3)

    def test_bad_shapes_count_as_zero_or_skip(self) -> None:
        self.assertEqual(cli._count_sessions({}), 0)
        self.assertEqual(cli._count_sessions({"providers": "nope"}), 0)
        self.assertEqual(cli._count_sessions(
            {"providers": [None, {"sessions": "x"}, {"sessions": [{}]}]}), 1)


class CliArgumentTest(unittest.TestCase):
    def test_code_only_with_add_peer(self) -> None:
        with self.assertRaises(SystemExit) as ctx, contextlib.redirect_stderr(io.StringIO()):
            cli.main(["pair-code", "xinhan-peer1.abc"])
        self.assertEqual(ctx.exception.code, 2)

    def test_name_only_with_pair_code(self) -> None:
        with self.assertRaises(SystemExit) as ctx, contextlib.redirect_stderr(io.StringIO()):
            cli.main(["add-peer", "--name", "X"])
        self.assertEqual(ctx.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
