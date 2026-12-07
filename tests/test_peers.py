"""Hub <-> peer over real pinned TLS on 127.0.0.1 (throwaway certs made in the test).

Covers: scope=local, merged snapshot with peer sessions, open/end forwarding,
unknown/offline/malformed peer answers, pin refusal, bad-token peer, peer
config validation + token redaction, and peer-info never printing a token.
No key or cert file is committed: everything lives in a temp dir.
"""

from __future__ import annotations

import contextlib
import io
import json
import ssl
import subprocess
import tempfile
import time
import unittest
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from unittest import mock

import agent.__main__ as cli
from agent.config import ConfigError
from agent.peers import PeerClient, PeerHub
from agent.providers.demo import DEMO_EDIT_SOURCE, DemoScenario, build_demo_providers
from agent.providers.base import opaque_session_id
from agent.server import AgentCore, AgentServer
from agent.store import Store

from tests.helpers import make_config

HUB_TOKEN = "hub-test-token-0123456789abcdefghij"
PEER_TOKEN = "peer-test-token-0123456789abcdefghij"
WRONG_TOKEN = "wrong-test-token-0123456789abcdefghijk"


def make_cert(root: Path, name: str) -> Path:
    """Throwaway self-signed cert + key (EC, 1 day) in `root`; never the repo's certs."""
    cert, key = root / f"{name}.pem", root / f"{name}.key"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
         "-nodes", "-keyout", str(key), "-out", str(cert), "-days", "1",
         "-subj", "/CN=127.0.0.1"],
        check=True, capture_output=True, timeout=120,
    )
    return cert


def unverified_ctx() -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def call(url: str, *, token: str | None = None, method: str = "GET",
         timeout: float = 8.0) -> tuple[int, dict[str, Any]]:
    headers = {"Content-Length": "0"} if method == "POST" else {}
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=b"" if method == "POST" else None,
                                 headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=unverified_ctx()) as resp:
            return resp.status, json.loads(resp.read() or b"{}")
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, json.loads(exc.read() or b"{}")
        finally:
            exc.close()


def start_agent(root: Path, name: str, token: str, *, demo_host: str | None,
                peer_hub: PeerHub | None = None, demo: bool = True) -> tuple[AgentServer, Path]:
    cert = make_cert(root, name)
    cfg = make_config(pairingToken=token, lan={"enabled": False, "certPath": str(cert)})
    store = Store(":memory:")
    scenario = None
    if demo:
        scenario = DemoScenario(cfg, "default", host_name=demo_host)
        scenario.seed(store, datetime.now(timezone.utc))
        providers = build_demo_providers(cfg, store=store, scenario=scenario)
    else:
        providers = []
    core = AgentCore(cfg, store, providers, demo=demo, demo_host=demo_host)
    server = AgentServer(core, token=token, port=0, collect=False, demo=demo,
                         peer_hub=peer_hub)
    server.start()
    return server, cert


def peer_spec(name: str, port: int, token: str, cert: Path) -> dict[str, Any]:
    return {"name": name, "url": f"https://127.0.0.1:{port}", "token": token,
            "certPath": str(cert)}


class HubCase(unittest.TestCase):
    """Peer agent (demo host LAPTOP) behind a hub with one configured peer."""

    @classmethod
    def setUpClass(cls) -> None:
        cls._tmp = tempfile.TemporaryDirectory()
        root = Path(cls._tmp.name)
        cls.peer_server, peer_cert = start_agent(root, "peer", PEER_TOKEN, demo_host="LAPTOP")
        cls.peer_port = cls.peer_server.port
        cls.peer_cert = peer_cert
        cls.hub_peers = PeerHub([peer_spec("laptop", cls.peer_port, PEER_TOKEN, peer_cert)],
                                poll_seconds=0.2, backoff_seconds=0.3)
        cls.hub_server, _ = start_agent(root, "hub", HUB_TOKEN, demo_host="STUDIO",
                                        peer_hub=cls.hub_peers, demo=True)
        cls.hub_url = f"https://127.0.0.1:{cls.hub_server.port}"
        cls.peer_url = f"https://127.0.0.1:{cls.peer_port}"
        cls.wait_for_host("LAPTOP", online=True)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.hub_server.stop()
        cls.peer_server.stop()
        cls._tmp.cleanup()

    @classmethod
    def wait_for_host(cls, name: str, *, online: bool, timeout: float = 15.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        last: dict[str, Any] = {}
        while time.monotonic() < deadline:
            status, snap = call(f"{cls.hub_url}/v1/snapshot", token=HUB_TOKEN)
            if status == 200:
                last = snap
                for h in snap.get("hosts") or []:
                    if h.get("name") == name and bool(h.get("online")) is online:
                        return snap
            time.sleep(0.1)
        raise AssertionError(f"host {name} never reached online={online}: {last.get('hosts')}")

    def peer_session_ids(self, snap: dict[str, Any]) -> list[str]:
        return [s["opaqueId"] for p in snap["providers"] for s in p["sessions"]
                if s.get("host") == "LAPTOP"]


class MergedViewTest(HubCase):

    def test_merged_snapshot_has_both_hosts_and_peer_ids(self) -> None:
        snap = self.wait_for_host("LAPTOP", online=True)
        self.assertEqual(snap["hostName"], "STUDIO")
        self.assertEqual([h["name"] for h in snap["hosts"]], ["STUDIO", "LAPTOP"])
        self.assertEqual(snap["hosts"][0]["online"], True)
        peer_ids = self.peer_session_ids(snap)
        self.assertTrue(peer_ids)
        self.assertTrue(all(i.startswith("p~laptop~s-") for i in peer_ids))
        local = [s for p in snap["providers"] for s in p["sessions"] if s.get("host") == "STUDIO"]
        self.assertTrue(all(not s["opaqueId"].startswith("p~") for s in local))
        self.assertGreater(snap["counts"]["running"] + snap["counts"]["idle"] + snap["counts"]["waiting"], 0)

    def test_scope_local_answers_only_this_pc(self) -> None:
        status, peer_local = call(f"{self.peer_url}/v1/snapshot?scope=local", token=PEER_TOKEN)
        self.assertEqual(status, 200)
        self.assertNotIn("hosts", peer_local)
        self.assertEqual(peer_local["hostName"], "LAPTOP")
        status, hub_local = call(f"{self.hub_url}/v1/snapshot?scope=local", token=HUB_TOKEN)
        self.assertEqual(status, 200)
        self.assertNotIn("hosts", hub_local)
        self.assertEqual(hub_local["hostName"], "STUDIO")

    def test_scope_local_still_requires_token(self) -> None:
        status, _ = call(f"{self.peer_url}/v1/snapshot?scope=local", token=WRONG_TOKEN)
        self.assertEqual(status, 401)

    def test_peer_session_ids_are_rewritten_not_raw(self) -> None:
        snap = self.wait_for_host("LAPTOP", online=True)
        raw = opaque_session_id(DEMO_EDIT_SOURCE)
        self.assertNotIn(raw, self.peer_session_ids(snap))

    def test_open_forwarded_to_owning_peer(self) -> None:
        snap = self.wait_for_host("LAPTOP", online=True)
        sid = self.peer_session_ids(snap)[0]
        status, body = call(f"{self.hub_url}/v1/sessions/{sid}/open", token=HUB_TOKEN, method="POST")
        self.assertEqual(status, 200)
        self.assertEqual(body, {"demo": True, "focused": False})

    def test_end_forwarded_to_owning_peer(self) -> None:
        snap = self.wait_for_host("LAPTOP", online=True)
        # /end resolves Claude sessions only (contract v1).
        sid = next(s["opaqueId"] for p in snap["providers"] if p["id"] == "claude"
                   for s in p["sessions"] if s.get("host") == "LAPTOP")
        status, body = call(f"{self.hub_url}/v1/sessions/{sid}/end", token=HUB_TOKEN, method="POST")
        self.assertEqual(status, 200)
        self.assertIs(body.get("ended"), True)
        self.assertIn("project", body)

    def test_percent_encoded_peer_id_is_routed(self) -> None:
        # The app percent-encodes "~" as %7E in the path; it must still route.
        snap = self.wait_for_host("LAPTOP", online=True)
        sid = self.peer_session_ids(snap)[0]
        encoded = sid.replace("~", "%7E")
        status, body = call(f"{self.hub_url}/v1/sessions/{encoded}/open", token=HUB_TOKEN, method="POST")
        self.assertEqual((status, body), (200, {"demo": True, "focused": False}))

    def test_unknown_peer_gets_session_gone_shape(self) -> None:
        status, body = call(f"{self.hub_url}/v1/sessions/p~nobody~s-aaaaaaaa/open",
                            token=HUB_TOKEN, method="POST")
        self.assertEqual((status, body), (404, {"focused": False, "reason": "session_gone"}))
        status, body = call(f"{self.hub_url}/v1/sessions/p~nobody~s-aaaaaaaa/end",
                            token=HUB_TOKEN, method="POST")
        self.assertEqual(status, 404)
        self.assertEqual(body["reason"], "session_gone")
        self.assertIs(body["ended"], False)

    def test_malformed_peer_id_gets_session_gone(self) -> None:
        status, body = call(f"{self.hub_url}/v1/sessions/p~laptop~not-an-id/open",
                            token=HUB_TOKEN, method="POST")
        self.assertEqual((status, body), (404, {"focused": False, "reason": "session_gone"}))

    def test_peer_routes_need_the_hub_token(self) -> None:
        sid = self.peer_session_ids(self.wait_for_host("LAPTOP", online=True))[0]
        status, _ = call(f"{self.hub_url}/v1/sessions/{sid}/open", token=WRONG_TOKEN, method="POST")
        self.assertEqual(status, 401)

    def test_sse_baseline_is_the_merged_snapshot(self) -> None:
        self.wait_for_host("LAPTOP", online=True)
        req = urllib.request.Request(f"{self.hub_url}/v1/events", headers={
            "Authorization": f"Bearer {HUB_TOKEN}", "Accept": "text/event-stream"})
        with urllib.request.urlopen(req, timeout=8, context=unverified_ctx()) as resp:
            event = None
            for _ in range(40):
                line = resp.readline().decode("utf-8").rstrip()
                if line.startswith("event:"):
                    event = line[len("event:"):].strip()
                elif line.startswith("data:") and event == "snapshot":
                    data = json.loads(line[len("data:"):].strip())
                    break
            else:
                self.fail("no snapshot event on /v1/events")
        self.assertEqual([h["name"] for h in data["hosts"]], ["STUDIO", "LAPTOP"])
        self.assertTrue(any(s.get("host") == "LAPTOP"
                            for p in data["providers"] for s in p["sessions"]))

    def test_revision_bumps_only_when_merged_content_changes(self) -> None:
        peers = PeerHub([peer_spec("laptop", self.peer_port, PEER_TOKEN, self.peer_cert)])
        fixed_peer = {"hostName": "LAPTOP", "observedAt": "2026-12-07T10:00:00Z",
                      "providers": [], "counts": {"running": 0, "waiting": 0, "idle": 0},
                      "petState": "idle", "notifications": []}
        peers._by_name["laptop"].snapshot = fixed_peer
        peers._by_name["laptop"].received_at = time.monotonic()
        local = {"schemaVersion": 1, "streamId": "s", "revision": 3, "observedAt": "2026-12-07T10:00:00Z",
                 "hostName": "STUDIO", "providers": [], "counts": {"running": 0, "waiting": 0, "idle": 0},
                 "petState": "idle", "notifications": []}
        r1 = peers.view(local)["revision"]
        self.assertEqual(peers.view(dict(local, observedAt="2026-12-07T10:00:09Z"))["revision"], r1)
        r2 = peers.view(dict(local, petState="working"))["revision"]
        self.assertGreater(r2, r1)

    def test_peer_snapshot_is_not_sent_with_wrong_token(self) -> None:
        # A peer that refuses the hub's token is never merged in.
        peer = PeerClient(peer_spec("laptop", self.peer_port, WRONG_TOKEN, self.peer_cert))
        with self.assertRaises(OSError):
            peer.fetch()

    def test_offline_peer_shown_dimmed_and_routes_refuse(self) -> None:
        # Tighten the offline window for this test only, then stop the peer.
        self._tmp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp_dir.cleanup)
        with mock.patch("agent.hub_merge.PEER_STALE_SECONDS", 0.5), \
                mock.patch("agent.peers.PEER_STALE_SECONDS", 0.5):
            root = Path(self._tmp_dir.name)
            server, cert = start_agent(root, "peer2", PEER_TOKEN, demo_host="DOCK-2")
            hub_peers = PeerHub([peer_spec("dock2", server.port, PEER_TOKEN, cert)],
                                poll_seconds=0.2, backoff_seconds=0.3)
            hub, _ = start_agent(root, "hub2", HUB_TOKEN, demo_host="STUDIO",
                                 peer_hub=hub_peers, demo=True)
            try:
                hub_url = f"https://127.0.0.1:{hub.port}"
                deadline = time.monotonic() + 15
                snap: dict[str, Any] = {}
                while time.monotonic() < deadline:
                    _, snap = call(f"{hub_url}/v1/snapshot", token=HUB_TOKEN)
                    if any(h["name"] == "DOCK-2" and h["online"] for h in snap.get("hosts", [])):
                        break
                    time.sleep(0.1)
                sid = next(s["opaqueId"] for p in snap["providers"] for s in p["sessions"]
                           if s.get("host") == "DOCK-2")
                server.stop()
                deadline = time.monotonic() + 15
                while time.monotonic() < deadline:
                    _, snap = call(f"{hub_url}/v1/snapshot", token=HUB_TOKEN)
                    if any(h["name"] == "DOCK-2" and not h["online"] for h in snap["hosts"]):
                        break
                    time.sleep(0.1)
                self.assertFalse(any(s.get("host") == "DOCK-2"
                                     for p in snap["providers"] for s in p["sessions"]))
                self.assertIn({"name": "DOCK-2", "online": False,
                               "lastSeen": snap["hosts"][1]["lastSeen"]}, snap["hosts"])
                status, body = call(f"{hub_url}/v1/sessions/{sid}/open", token=HUB_TOKEN, method="POST")
                self.assertEqual((status, body), (404, {"focused": False, "reason": "session_gone"}))
            finally:
                hub.stop()
                server.stop()


class PinTest(unittest.TestCase):

    def test_peer_cert_not_in_pin_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            server, real_cert = start_agent(root, "real", PEER_TOKEN, demo_host="LAPTOP")
            try:
                other = make_cert(root, "other")
                client = PeerClient(peer_spec("laptop", server.port, PEER_TOKEN, other))
                with self.assertRaises(OSError):
                    client.fetch()
                with self.assertRaises(OSError):
                    client.forward("open", opaque_session_id(DEMO_EDIT_SOURCE))
                ok = PeerClient(peer_spec("laptop", server.port, PEER_TOKEN, real_cert))
                self.assertEqual(ok.fetch()["hostName"], "LAPTOP")
            finally:
                server.stop()

    def test_missing_cert_file_is_a_setup_error(self) -> None:
        from agent.peers import PeerSetupError
        with self.assertRaises(PeerSetupError):
            PeerClient(peer_spec("laptop", 1, PEER_TOKEN, Path(tempfile.gettempdir()) / "no-such-peer.pem"))


class NoPeersTest(unittest.TestCase):

    def test_hub_without_peers_is_single_pc(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            server, _ = start_agent(Path(tmp), "solo", HUB_TOKEN, demo_host="SOLO")
            try:
                url = f"https://127.0.0.1:{server.port}"
                _, snap = call(f"{url}/v1/snapshot", token=HUB_TOKEN)
                self.assertNotIn("hosts", snap)
                status, body = call(f"{url}/v1/sessions/p~laptop~s-aaaaaaaa/open",
                                    token=HUB_TOKEN, method="POST")
                self.assertEqual(status, 404)
                self.assertEqual(body, {"focused": False, "reason": "session_gone"})
            finally:
                server.stop()


class PeerConfigTest(unittest.TestCase):

    GOOD = {"name": "LAPTOP", "url": "https://127.0.0.1:8766", "token": PEER_TOKEN,
            "certPath": "certs/peer-laptop.pem"}

    def test_valid_entry_loads_and_token_is_redacted(self) -> None:
        cfg = make_config(peers=[dict(self.GOOD)])
        self.assertEqual(cfg.peers[0]["name"], "LAPTOP")
        self.assertNotIn(PEER_TOKEN, repr(cfg))

    def test_empty_or_missing_peers_is_single_pc(self) -> None:
        self.assertEqual(make_config().peers, [])
        self.assertEqual(make_config(peers=[]).peers, [])

    def test_bad_entries_are_rejected_without_echoing_secrets(self) -> None:
        bad_cases = [
            {"name": "A~B"},
            {"url": "http://127.0.0.1:8766"},
            {"url": "https://127.0.0.1"},
            {"url": "https://127.0.0.1:8766/v1"},
            {"token": "REPLACE_WITH_LAN_TOKEN"},
            {"token": "short"},
            {"certPath": ""},
            {"extra": 1},
        ]
        for patch in bad_cases:
            entry = {**self.GOOD, **patch}
            if "token" in patch and not isinstance(patch["token"], str):
                continue
            with self.subTest(patch=sorted(patch)):
                with self.assertRaises(ConfigError) as ctx:
                    make_config(peers=[entry])
                self.assertNotIn(PEER_TOKEN, str(ctx.exception))

    def test_duplicate_names_rejected(self) -> None:
        with self.assertRaises(ConfigError):
            make_config(peers=[dict(self.GOOD), dict(self.GOOD)])


class PeerInfoTest(unittest.TestCase):

    def test_peer_info_prints_url_and_cert_never_token(self) -> None:
        secret_pair = "pairing-secret-0123456789abcdefghijklmnop"
        secret_lan = "lan-secret-0123456789abcdefghijklmnopqrs"
        with tempfile.TemporaryDirectory() as tmp:
            cfg_path = Path(tmp) / "peer.json"
            cfg_path.write_text(json.dumps({
                "pairingToken": secret_pair,
                "lan": {"enabled": True, "token": secret_lan,
                        "certPath": str(Path(tmp) / "peer.pem")},
            }), encoding="utf-8")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = cli.main(["--config", str(cfg_path), "peer-info"])
            text = out.getvalue()
            self.assertEqual(code, 0)
            self.assertIn("LAN URL:", text)
            self.assertIn("https://", text)
            self.assertIn("Cert file:", text)
            self.assertIn("peer.pem", text)
            self.assertNotIn(secret_pair, text)
            self.assertNotIn(secret_lan, text)



class PeersFileTest(unittest.TestCase):
    """`--peers <file>`: same shape and checks as config peers, replaces them."""

    ENTRY = {"name": "LAPTOP", "url": "https://127.0.0.1:8766", "token": PEER_TOKEN,
             "certPath": "certs/peer-laptop.pem"}

    def _write(self, tmp: str, data: Any, name: str = "peers.json") -> Path:
        path = Path(tmp) / name
        path.write_text(json.dumps(data), encoding="utf-8")
        return path

    def test_file_loads_validated_list_and_config_is_replaced(self) -> None:
        from agent.config import load_peers_file
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(tmp, [dict(self.ENTRY)])
            peers = load_peers_file(path)
            self.assertEqual(peers[0]["name"], "LAPTOP")
            cfg = make_config(peers=[{**self.ENTRY, "name": "OLD"}]).with_peers(peers)
            self.assertEqual([p["name"] for p in cfg.peers], ["LAPTOP"])
            self.assertNotIn(PEER_TOKEN, repr(cfg))

    def test_bad_file_rejected_without_echoing_token(self) -> None:
        from agent.config import load_peers_file
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(tmp, [{**self.ENTRY, "url": "http://127.0.0.1:8766"}])
            with self.assertRaises(ConfigError) as ctx:
                load_peers_file(path)
            self.assertNotIn(PEER_TOKEN, str(ctx.exception))
            with self.assertRaises(ConfigError):
                load_peers_file(Path(tmp) / "missing.json")
            broken = Path(tmp) / "broken.json"
            broken.write_text("[{", encoding="utf-8")
            with self.assertRaises(ConfigError):
                load_peers_file(broken)

    def test_cli_peers_file_replaces_config_and_never_prints_token(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            cfg_path = Path(tmp) / "config.json"
            cfg_path.write_text(json.dumps({"pairingToken": "pairing-x-0123456789abcdefghijklmnop"}),
                                encoding="utf-8")
            good = self._write(tmp, [dict(self.ENTRY)])
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = cli.main(["--config", str(cfg_path), "--peers", str(good), "peer-info"])
            self.assertEqual(code, 0)
            self.assertNotIn(PEER_TOKEN, out.getvalue())
            bad = self._write(tmp, [{**self.ENTRY, "name": "A~B"}], name="bad.json")
            err = io.StringIO()
            with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
                code = cli.main(["--config", str(cfg_path), "--peers", str(bad), "peer-info"])
            self.assertEqual(code, 1)
            self.assertIn("peers error", err.getvalue())
            self.assertNotIn(PEER_TOKEN, err.getvalue())

if __name__ == "__main__":
    unittest.main()
