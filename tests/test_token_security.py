"""Token security (F1): placeholder/short detection, loopback fallback,
configured-only LAN token, LAN refusal keeping loopback serving.

R4: the loopback listener speaks TLS with the provisioned cert, so the USB
bearer is only ever sent after a pinned handshake — a plain-HTTP impostor on
that port never receives it (asserted here as the app-side contract: raw
ClientHello gets a TLS handshake, plain HTTP gets no HTTP response).

Assertions carry lengths/hashes only - no test may print token material.
"""

from __future__ import annotations

import http.client
import json
import socket
import ssl
import tempfile
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from agent.server import (
    EXAMPLE_LAN_TOKEN,
    EXAMPLE_PAIRING_TOKEN,
    MIN_TOKEN_LEN,
    AgentCore,
    AgentServer,
    resolve_lan_token,
    resolve_loopback_token,
    token_problem,
)
from agent.store import Store

from tests.helpers import make_config

REPO = Path(__file__).resolve().parents[1]
REAL_TOKEN = "r" * 40          # real, >= 32
SHORT_TOKEN = "short-but-real"  # real, < 32


def tls_context() -> ssl.SSLContext:
    """Unverified context: the pin policy lives in LanTlsTest; here we speak
    the loopback's TLS transport."""
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def http_call(url: str, *, token: str | None = None) -> tuple[int, bytes]:
    hdrs = {"Authorization": f"Bearer {token}"} if token is not None else {}
    req = urllib.request.Request(url, headers=hdrs)
    try:
        with urllib.request.urlopen(
                req, timeout=5.0,
                context=tls_context() if url.startswith("https://") else None) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, exc.read()
        finally:
            exc.close()


def client_hello() -> bytes:
    """Minimal valid TLS 1.2 ClientHello (raw bytes, no HTTP)."""
    def rec(body: bytes) -> bytes:
        return b"\x16\x03\x01" + len(body).to_bytes(2, "big") + body

    def hs(body: bytes) -> bytes:
        return b"\x01" + len(body).to_bytes(3, "big") + body

    ciphers = b"".join(c.to_bytes(2, "big") for c in (
        0xc02f, 0xc030, 0xcca8, 0xcca9, 0xc013, 0xc014,
        0x009c, 0x009d, 0x002f, 0x0035))
    exts = b""
    groups = b"\x00\x1d\x00\x17\x00\x18"  # x25519, secp256r1, secp384r1
    exts += b"\x00\x0a" + (len(groups) + 2).to_bytes(2, "big") \
        + len(groups).to_bytes(2, "big") + groups
    exts += b"\x00\x0b\x00\x02\x01\x00"  # ec_point_formats: uncompressed
    sigs = b"\x04\x01\x05\x01\x06\x01\x04\x03\x08\x04\x08\x05\x08\x06"
    exts += b"\x00\x0d" + (len(sigs) + 2).to_bytes(2, "big") \
        + len(sigs).to_bytes(2, "big") + sigs
    body = (b"\x03\x03" + b"\x11" * 32 + b"\x00"
            + len(ciphers).to_bytes(2, "big") + ciphers + b"\x01\x00"
            + len(exts).to_bytes(2, "big") + exts)
    return rec(hs(body))


class TestTokenProblem(unittest.TestCase):
    """Spec 1: one helper, placeholder when empty/REPLACE_*/example value."""

    def test_empty_or_whitespace_is_placeholder(self) -> None:
        for value in (None, "", "   ", "\t\n"):
            self.assertEqual(token_problem(value), "placeholder", value)

    def test_replace_prefix_is_placeholder(self) -> None:
        for value in ("REPLACE_WITH_PAIRING_TOKEN", "REPLACE_WITH_LAN_TOKEN",
                      "REPLACE_anything", "replace-lowercase-not"):
            want = "placeholder" if value.startswith("REPLACE_") else "short"
            self.assertEqual(token_problem(value), want, value)

    def test_example_config_values_are_placeholder(self) -> None:
        example = json.loads(
            (REPO / "config.example.json").read_text(encoding="utf-8"))
        self.assertEqual(token_problem(example["pairingToken"],
                                       EXAMPLE_PAIRING_TOKEN), "placeholder")
        self.assertEqual(token_problem(example["lan"]["token"],
                                       EXAMPLE_LAN_TOKEN), "placeholder")
        # constants must not drift from the shipped example
        self.assertEqual(EXAMPLE_PAIRING_TOKEN, example["pairingToken"])
        self.assertEqual(EXAMPLE_LAN_TOKEN, example["lan"]["token"])

    def test_key_specific_example_value_is_placeholder(self) -> None:
        self.assertEqual(token_problem(EXAMPLE_PAIRING_TOKEN,
                                       EXAMPLE_PAIRING_TOKEN), "placeholder")

    def test_real_token_is_ok(self) -> None:
        self.assertIsNone(token_problem(REAL_TOKEN))
        self.assertEqual(len(REAL_TOKEN) >= MIN_TOKEN_LEN, True)

    def test_short_real_token_is_short(self) -> None:
        self.assertEqual(token_problem(SHORT_TOKEN), "short")
        self.assertEqual(token_problem("x" * (MIN_TOKEN_LEN - 1)), "short")
        self.assertIsNone(token_problem("x" * MIN_TOKEN_LEN))


class TestResolveLoopbackToken(unittest.TestCase):
    """Spec 3: placeholder falls through to the store path; real wins."""

    def _store(self) -> Store:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = Store(Path(tmp.name) / "state.db")
        self.addCleanup(store.close)
        return store

    def test_placeholder_falls_back_to_store_meta(self) -> None:
        store = self._store()
        store.set_meta("auth:token", REAL_TOKEN)
        cfg = make_config(pairingToken=EXAMPLE_PAIRING_TOKEN)
        self.assertEqual(resolve_loopback_token(cfg, store), REAL_TOKEN)

    def test_placeholder_generates_and_saves_when_store_empty(self) -> None:
        store = self._store()
        cfg = make_config(pairingToken="REPLACE_")
        first = resolve_loopback_token(cfg, store)
        self.assertGreaterEqual(len(first), MIN_TOKEN_LEN)
        self.assertEqual(store.get_meta("auth:token"), first)
        self.assertEqual(resolve_loopback_token(cfg, store), first)

    def test_real_configured_token_wins_over_store(self) -> None:
        store = self._store()
        store.set_meta("auth:token", "z" * 40)
        cfg = make_config(pairingToken=REAL_TOKEN)
        self.assertEqual(resolve_loopback_token(cfg, store), REAL_TOKEN)

    def test_short_real_configured_token_still_wins(self) -> None:
        store = self._store()
        store.set_meta("auth:token", "z" * 40)
        cfg = make_config(pairingToken=SHORT_TOKEN)
        self.assertEqual(resolve_loopback_token(cfg, store), SHORT_TOKEN)


class TestResolveLanToken(unittest.TestCase):
    """Configured-only: a store-generated token must never satisfy LAN."""

    def test_lan_token_wins(self) -> None:
        cfg = make_config(pairingToken="p" * 40,
                          lan={"token": "l" * 40})
        self.assertEqual(resolve_lan_token(cfg), "l" * 40)

    def test_falls_back_to_configured_pairing_token(self) -> None:
        cfg = make_config(pairingToken="p" * 40, lan={"token": ""})
        self.assertEqual(resolve_lan_token(cfg), "p" * 40)

    def test_store_meta_never_leaks_into_lan_token(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = Store(Path(tmp.name) / "state.db")
        self.addCleanup(store.close)
        store.set_meta("auth:token", REAL_TOKEN)
        cfg = make_config(pairingToken="", lan={"token": ""})
        self.assertEqual(resolve_lan_token(cfg, store), "")

    def test_placeholder_configured_value_passes_through_unresolved(self) -> None:
        cfg = make_config(pairingToken=EXAMPLE_PAIRING_TOKEN,
                          lan={"token": EXAMPLE_LAN_TOKEN})
        self.assertEqual(token_problem(resolve_lan_token(cfg)), "placeholder")


class TestLanRefusal(unittest.TestCase):
    """Spec 4: placeholder/short LAN token -> no LAN, loopback keeps serving."""

    def _refused(self, lan_token: str) -> tuple[AgentServer, list[str]]:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        store = Store(Path(tmp.name) / "state.db")
        self.addCleanup(store.close)
        cfg = make_config(pairingToken=REAL_TOKEN,
                          lan={"enabled": True, "token": lan_token})
        core = AgentCore(cfg, store, [])
        with self.assertLogs("agent.server", level="WARNING") as cm:
            server = AgentServer(core, token=REAL_TOKEN, port=0, collect=False,
                                 lan=dict(cfg.lan), lan_token=lan_token)
        self.addCleanup(server.stop)
        server.start()
        return server, cm.output

    def _assert_refusal(self, server: AgentServer, lines: list[str],
                        lan_token: str) -> None:
        self.assertIsNone(server.lan_httpd, "LAN listener must not start")
        self.assertIsNone(server.lan_port)
        self.assertEqual(len(lines), 1, f"exactly one line expected: {lines}")
        self.assertIn("LAN listener not started", lines[0])
        self.assertIn("Enable-Wifi.ps1", lines[0])
        if lan_token:
            self.assertNotIn(lan_token, lines[0])  # no token material
        # loopback keeps serving with the loopback token (TLS listener, R4)
        code, _ = http_call(f"https://127.0.0.1:{server.port}/v1/snapshot",
                            token=REAL_TOKEN)
        self.assertEqual(code, 200)
        code, _ = http_call(f"https://127.0.0.1:{server.port}/v1/snapshot",
                            token="wrong")
        self.assertEqual(code, 401)

    def test_placeholder_lan_token_refuses_lan_but_serves_loopback(self) -> None:
        server, lines = self._refused(EXAMPLE_LAN_TOKEN)
        self._assert_refusal(server, lines, EXAMPLE_LAN_TOKEN)

    def test_short_lan_token_refuses_lan_but_serves_loopback(self) -> None:
        server, lines = self._refused(SHORT_TOKEN)
        self._assert_refusal(server, lines, SHORT_TOKEN)

    def test_empty_lan_token_refuses_rather_than_store_fallback(self) -> None:
        # loopback token is real here - it must NOT silently authorize LAN
        server, lines = self._refused("")
        self._assert_refusal(server, lines, "")


class TestLoopbackTlsProtectsBearer(unittest.TestCase):
    """R4 app-side contract: the loopback speaks TLS with the provisioned
    cert, so the USB bearer is only ever sent after a pinned handshake —
    a plain-HTTP impostor on that port never receives it."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.store = Store(Path(self._tmp.name) / "state.db")
        self.addCleanup(self.store.close)
        cfg = make_config(pairingToken=REAL_TOKEN, lan={"enabled": False})
        core = AgentCore(cfg, self.store, [])
        self.server = AgentServer(core, token=REAL_TOKEN, port=0,
                                  collect=False)
        self.addCleanup(self.server.stop)
        self.server.start()
        self.port = self.server.port

    def test_loopback_listener_is_tls(self) -> None:
        self.assertTrue(self.server.loopback_https)

    def test_raw_client_hello_gets_a_tls_handshake(self) -> None:
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as s:
            s.sendall(client_hello())
            resp = s.recv(64)
        self.assertTrue(resp, "server closed without answering")
        # TLS handshake record (ServerHello), never an HTTP reply
        self.assertEqual(resp[0], 0x16, f"first byte {resp[0]:#x}")
        self.assertFalse(resp.startswith(b"HTTP"))

    def test_plain_http_request_to_tls_port_fails(self) -> None:
        # A plain-HTTP peer gets no HTTP response at all: the bearer-bearing
        # request below never completes at the HTTP layer, so a plain-HTTP
        # impostor can neither answer nor capture an app-side exchange.
        try:
            code, body = http_call(
                f"http://127.0.0.1:{self.port}/v1/snapshot", token=REAL_TOKEN)
            self.fail(f"plain HTTP got a response: {code} {body[:20]!r}")
        except urllib.error.HTTPError:
            self.fail("TLS loopback answered a plain-HTTP request")
        except (urllib.error.URLError, OSError, ValueError,
                http.client.HTTPException):
            pass  # expected: connection dies at the TLS layer

    def test_loopback_serves_the_provisioned_pin(self) -> None:
        # R4 choice: TLS with the SAME provisioned cert pair the phone pins.
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as raw:
            with tls_context().wrap_socket(raw) as tls:
                served = tls.getpeercert(binary_form=True)
        pem = (REPO / "certs" / "lan.pem").read_text(encoding="utf-8")
        self.assertEqual(served, ssl.PEM_cert_to_DER_cert(pem))

    def test_token_cases_over_tls(self) -> None:
        code, _ = http_call(f"https://127.0.0.1:{self.port}/v1/snapshot")
        self.assertEqual(code, 401)
        code, _ = http_call(f"https://127.0.0.1:{self.port}/v1/snapshot",
                            token="wrong")
        self.assertEqual(code, 401)
        code, body = http_call(f"https://127.0.0.1:{self.port}/v1/snapshot",
                               token=REAL_TOKEN)
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body)["schemaVersion"], 1)


if __name__ == "__main__":
    unittest.main()
