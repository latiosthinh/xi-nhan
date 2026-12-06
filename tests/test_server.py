"""Server: contract snapshot shape, auth on both listeners, SSE, hooks, open."""

from __future__ import annotations

import json
import socket
import ssl
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from http.server import ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest import mock

from agent.config import Config
from agent.providers.base import make_observation, opaque_session_id
from agent.providers.claude import ClaudeProvider
from agent.providers.codex import CodexProvider
from agent.providers.demo import (
    DEMO_EDIT_SOURCE,
    DemoScenario,
    build_demo_providers,
)
from agent.server import (
    AgentCore,
    AgentServer,
    EventHub,
    ensure_lan_certs,
    host_display_name,
    is_loopback,
    make_handler,
    resolve_cert_paths,
)
from agent.store import Store, rfc3339
from agent.window_focus import EndResult, FocusResult

from tests.helpers import append_jsonl, make_config, seed_limits_attempt, utc, write_jsonl

TOKEN = "unit-test-token"
CONTRACT_TOP_KEYS = {
    "schemaVersion", "streamId", "revision", "observedAt", "timeZone",
    "hostName", "providers", "counts", "petState", "notifications",
}
# G24: optional additive top-level keys (present only when the agent can
# detect the LAN IPv4; asserted for real in tests/test_g24_agent.py).
OPTIONAL_TOP_KEYS = {"lanAddress"}
PROVIDER_KEYS = {
    "id", "displayName", "logoKey", "petKey", "state", "petState",
    "sources", "limits", "totals", "todayByModel", "sessions", "counts",
}
BUCKET_KEYS = {"inputTokens", "cacheReadTokens", "cacheWriteTokens", "outputTokens", "costUsd"}
PET_STATES = {"idle", "working", "waiting", "done", "sleeping", "worried"}


def tls_context() -> ssl.SSLContext:
    """Unverified TLS context for the loopback listener (R4: it speaks TLS
    with the provisioned cert; the pin policy is what protects the bearer on
    the phone side and is covered by test_token_security / LanTlsTest)."""
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def http_call(url: str, *, token: str | None = None, method: str = "GET",
              body: dict[str, Any] | None = None, headers: dict[str, str] | None = None,
              timeout: float = 5.0) -> tuple[int, bytes]:
    data = None
    hdrs = dict(headers or {})
    if token is not None:
        hdrs["Authorization"] = f"Bearer {token}"
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout,
                                    context=tls_context() if url.startswith("https://") else None) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, exc.read()
        finally:
            exc.close()


def read_sse(url: str, *, token: str, count: int = 1,
             last_event_id: str | None = None, timeout: float = 6.0) -> list[dict[str, Any]]:
    """Read up to `count` SSE events (or until the socket times out)."""
    hdrs = {"Authorization": f"Bearer {token}", "Accept": "text/event-stream"}
    if last_event_id is not None:
        hdrs["Last-Event-ID"] = last_event_id
    req = urllib.request.Request(url, headers=hdrs)
    events: list[dict[str, Any]] = []
    current: dict[str, Any] = {}
    try:
        resp = urllib.request.urlopen(
            req, timeout=timeout,
            context=tls_context() if url.startswith("https://") else None)
    except urllib.error.HTTPError as exc:
        exc.close()
        raise
    with resp:
        try:  # per-read socket timeout; readline must not hang forever
            resp.fp.raw._sock.settimeout(timeout)  # type: ignore[union-attr]
        except AttributeError:
            pass
        deadline = time.monotonic() + timeout
        while len(events) < count and time.monotonic() < deadline:
            try:
                line = resp.readline()
            except (socket.timeout, TimeoutError, OSError):
                break
            if not line:
                break
            text = line.decode("utf-8", "replace").rstrip("\r\n")
            if text.startswith("id:"):
                current["id"] = int(text[3:].strip())
            elif text.startswith("event:"):
                current["event"] = text[6:].strip()
            elif text.startswith("data:"):
                current["data"] = json.loads(text[5:].strip())
            elif text == "" and current:
                events.append(current)
                current = {}
    return events


class CoreCase(unittest.TestCase):
    """Temp store + claude/codex providers on empty roots (no network)."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.logdir = self.root / "projects"
        self.codexdir = self.root / "sessions"
        self.logdir.mkdir()
        self.codexdir.mkdir()
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        seed_limits_attempt(self.store, datetime.now(timezone.utc))
        self.cfg = make_config(
            paths={
                "claudeLogRoot": str(self.logdir),
                "codexSessionsRoot": str(self.codexdir),
                "store": str(self.root / "state.db"),
            },
            pairingToken=TOKEN,
            lan={"enabled": False, "token": "lan-token"},
            pollIntervals={"claudeLimitsSeconds": 10 ** 9},
        )

    def make_core(self, providers: Any = None) -> AgentCore:
        if providers is None:
            providers = [ClaudeProvider(self.cfg), CodexProvider(self.cfg)]
        return AgentCore(self.cfg, self.store, providers)


class TestSnapshotShape(CoreCase):
    def test_contract_top_level_shape(self) -> None:
        snap = self.make_core().assemble(utc(2026, 12, 2, 10, 15, 0))
        self.assertEqual(set(snap.keys()) - OPTIONAL_TOP_KEYS, CONTRACT_TOP_KEYS)
        self.assertEqual(snap["schemaVersion"], 1)
        self.assertIsInstance(snap["streamId"], str)
        self.assertTrue(snap["streamId"])
        self.assertIsInstance(snap["revision"], int)
        self.assertGreaterEqual(snap["revision"], 1)
        self.assertTrue(snap["observedAt"].endswith("Z"))
        self.assertIsInstance(snap["timeZone"], str)
        self.assertTrue(snap["timeZone"])
        self.assertIn(snap["petState"], PET_STATES)
        self.assertEqual(set(snap["counts"].keys()), {"running", "waiting", "idle"})
        self.assertIsInstance(snap["notifications"], list)

    def test_real_snapshot_carries_real_host_and_lan(self) -> None:
        # Non-demo snapshots keep the real machine values (only demo goes
        # neutral). Fake "real" values prove the real helpers are used.
        with mock.patch("agent.server.host_display_name",
                        return_value="REALHOST"), \
             mock.patch("agent.server.detect_lan_address",
                        return_value="192.0.2.7"):
            snap = self.make_core().assemble(utc(2026, 12, 2, 10, 15, 0))
        self.assertEqual(snap["hostName"], "REALHOST")
        self.assertEqual(snap["lanAddress"], "192.0.2.7")
        self.assertNotIn("demo", snap)

    def test_claude_and_codex_providers_present(self) -> None:
        snap = self.make_core().assemble()
        ids = [p["id"] for p in snap["providers"]]
        self.assertEqual(ids, ["claude", "codex"])
        for prov in snap["providers"]:
            self.assertTrue(PROVIDER_KEYS.issubset(prov.keys()),
                            f"{prov['id']} missing {PROVIDER_KEYS - set(prov)}")
            self.assertIn(prov["state"], ("ok", "no_data"))
            self.assertIn(prov["petState"], PET_STATES)
            for bucket_key in ("today", "sevenDay"):
                self.assertEqual(set(prov["totals"][bucket_key].keys()), BUCKET_KEYS)
            self.assertEqual(set(prov["counts"].keys()),
                             {"running", "waiting", "idle"})
            for src in prov["sources"]:
                self.assertEqual(
                    set(src["freshness"].keys()),
                    {"lastSuccessAt", "lastAttemptAt", "stale", "error"})

    def test_stream_id_stable_revision_monotonic(self) -> None:
        core = self.make_core()
        a = core.assemble()
        b = core.assemble()
        self.assertEqual(a["streamId"], b["streamId"])
        self.assertEqual(a["revision"], b["revision"])
        with core.lock:
            core.store.set_meta("revision", a["revision"] + 5)
        self.assertEqual(core.assemble()["revision"], a["revision"] + 5)


class TestAuth(CoreCase):
    def setUp(self) -> None:
        super().setUp()
        self.server = AgentServer(self.make_core(), token=TOKEN, port=0,
                                  collect=False)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"

    def test_missing_or_wrong_token_401(self) -> None:
        code, _ = http_call(f"{self.base}/v1/snapshot")
        self.assertEqual(code, 401)
        code, _ = http_call(f"{self.base}/v1/snapshot", token="wrong")
        self.assertEqual(code, 401)
        code, _ = http_call(f"{self.base}/v1/events")
        self.assertEqual(code, 401)

    def test_valid_token_200_contract_json(self) -> None:
        code, body = http_call(f"{self.base}/v1/snapshot", token=TOKEN)
        self.assertEqual(code, 200)
        snap = json.loads(body)
        self.assertEqual(set(snap.keys()) - OPTIONAL_TOP_KEYS, CONTRACT_TOP_KEYS)

    def test_unknown_path_404_and_wrong_method_405(self) -> None:
        code, _ = http_call(f"{self.base}/v1/nope", token=TOKEN)
        self.assertEqual(code, 404)
        code, _ = http_call(f"{self.base}/v1/snapshot", token=TOKEN, method="POST",
                            body={})
        self.assertEqual(code, 405)


class TestLanTwin(unittest.TestCase):
    """LAN listener logic over plain HTTP (ssl mocked out by not wrapping)."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        cfg = make_config(pairingToken="loop-token", lan={"token": "lan-token"})
        core = AgentCore(cfg, self.store, [])
        handler = make_handler(core, EventHub(core, flusher=False),
                               token="lan-token", lan_only=True)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.httpd.daemon_threads = True
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)
        self.base = f"http://127.0.0.1:{self.httpd.server_address[1]}"

    def test_lan_token_required_401(self) -> None:
        code, _ = http_call(f"{self.base}/v1/snapshot")
        self.assertEqual(code, 401)
        code, _ = http_call(f"{self.base}/v1/snapshot", token="wrong")
        self.assertEqual(code, 401)

    def test_lan_valid_token_200(self) -> None:
        code, body = http_call(f"{self.base}/v1/snapshot", token="lan-token")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body)["schemaVersion"], 1)

    def test_lan_get_only_post_405(self) -> None:
        code, _ = http_call(f"{self.base}/v1/hooks/claude", token="lan-token",
                            method="POST", body={"sessionId": "x", "state": "working"})
        self.assertEqual(code, 405)


class TestLanCerts(unittest.TestCase):
    def test_missing_openssl_clear_error(self) -> None:
        import agent.server as server_mod
        original = server_mod.shutil.which
        server_mod.shutil.which = lambda name: None
        self.addCleanup(setattr, server_mod.shutil, "which", original)
        result = ensure_lan_certs("does-not-matter-xyz/lan.pem")
        self.assertIsInstance(result, str)
        self.assertIn("openssl", result)
        self.assertIn("lan.enabled=false", result)

    def test_key_path_derived_from_cert(self) -> None:
        cert, key = resolve_cert_paths("certs/lan.pem")
        self.assertEqual(key.name, "lan.key")
        self.assertEqual(cert.name, "lan.pem")

class TestLoopbackPlainFallback(unittest.TestCase):
    """R4: with no cert producible (no openssl, no files) the loopback serves
    plain HTTP as a PC-local fallback after exactly one warning line — the
    app side stays fail-closed (covered by the TLS/impostor tests)."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        cfg = make_config(
            pairingToken=TOKEN,
            lan={"enabled": False,
                 "certPath": "certs/no-such-loop-cert-xyz.pem"},
        )
        core = AgentCore(cfg, self.store, [])
        with mock.patch("agent.server.shutil.which", return_value=None):
            with self.assertLogs("agent.server", level="WARNING") as cm:
                self.server = AgentServer(core, token=TOKEN, port=0,
                                          collect=False)
        self.addCleanup(self.server.stop)
        self.server.start()
        self.lines = cm.output

    def test_no_cert_warns_once_no_secrets_and_serves_plain_http(self) -> None:
        self.assertFalse(self.server.loopback_https)
        self.assertEqual(len(self.lines), 1, self.lines)
        self.assertIn("plain HTTP", self.lines[0])
        self.assertNotIn(TOKEN, self.lines[0])  # no token material
        base = f"http://127.0.0.1:{self.server.port}"
        code, body = http_call(f"{base}/v1/snapshot", token=TOKEN)
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body)["schemaVersion"], 1)
        code, _ = http_call(f"{base}/v1/snapshot")
        self.assertEqual(code, 401)


class SseCase(CoreCase):
    def setUp(self) -> None:
        super().setUp()
        self.core = self.make_core()
        self.hub = EventHub(self.core, debounce=0.0, queue_size=4,
                            flusher=False)
        self.addCleanup(self.hub.stop)

    def flush(self, notifications: list[dict[str, Any]] | None = None) -> None:
        # Real flow: detect_changes bumps revision eagerly, then hub debounces.
        with self.core.lock:
            self.core._bump_locked()
        self.hub.mark_dirty(notifications)
        self.hub.maybe_flush()


class TestSseHub(SseCase):
    def test_initial_snapshot_on_connect(self) -> None:
        client = self.hub.subscribe(None)
        ev = client.queue.get(timeout=1)
        self.assertEqual(ev.kind, "snapshot")
        self.assertEqual(set(ev.data.keys()) - OPTIONAL_TOP_KEYS, CONTRACT_TOP_KEYS)

    def test_last_event_id_replays_missed(self) -> None:
        base_rev = self.core.revision()
        n = {"id": "n-abc", "providerId": "claude", "sessionId": "s-1",
             "project": "p", "kind": "waiting",
             "occurredAt": "2026-12-02T10:00:00Z"}
        self.flush([n])
        client = self.hub.subscribe(str(base_rev))
        first = client.queue.get(timeout=1)
        self.assertEqual(first.kind, "notification")
        self.assertEqual(first.data["id"], "n-abc")
        self.assertEqual(first.rev, base_rev + 1)
        second = client.queue.get(timeout=1)
        self.assertEqual(second.kind, "snapshot")
        self.assertTrue(client.queue.empty())

    def test_cursor_too_old_rebaselines(self) -> None:
        # Long-running daemon: ring only holds recent events (evictions happened),
        # so a very old cursor cannot be resumed.
        with self.core.lock:
            for _ in range(3):
                self.core._bump_locked()  # rev 1 -> 4
        self.flush([])  # ring = [snapshot(5)]
        current = self.core.revision()
        client = self.hub.subscribe("1")
        ev = client.queue.get(timeout=1)
        self.assertEqual(ev.kind, "snapshot")
        self.assertEqual(ev.rev, current)
        self.assertGreater(current, 1)

    def test_unknown_cursor_rebaselines(self) -> None:
        self.flush([])
        client = self.hub.subscribe("garbage")
        ev = client.queue.get(timeout=1)
        self.assertEqual(ev.kind, "snapshot")

    def test_stale_cursor_from_previous_run_rebaselines(self) -> None:
        self.flush([])
        client = self.hub.subscribe(str(self.core.revision() + 99))
        ev = client.queue.get(timeout=1)
        self.assertEqual(ev.kind, "snapshot")

    def test_slow_client_queue_bounded_and_rebaselined(self) -> None:
        client = self.hub.subscribe(None)
        self.assertEqual(client.queue.qsize(), 1)
        for _ in range(6):
            self.flush([])
            self.assertLessEqual(client.queue.qsize(), 4,
                                 "per-client queue bound violated")
        # Re-baselined: last delivered item is a full snapshot.
        last = None
        while not client.queue.empty():
            last = client.queue.get_nowait()
        self.assertIsNotNone(last)
        self.assertEqual(last.kind, "snapshot")
        self.assertFalse(client.dropped)
        self.assertEqual(self.hub.client_count, 1)

    def test_unsubscribe_removes_client(self) -> None:
        client = self.hub.subscribe(None)
        self.assertEqual(self.hub.client_count, 1)
        self.hub.unsubscribe(client)
        self.assertEqual(self.hub.client_count, 0)
        while not client.queue.empty():
            client.queue.get_nowait()
        self.flush([])
        self.assertTrue(client.queue.empty())


class TestSseHttp(CoreCase):
    def setUp(self) -> None:
        super().setUp()
        self.server = AgentServer(self.make_core(), token=TOKEN, port=0,
                                  collect=False,
                                  hub_options={"debounce": 0.0})
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}/v1/events"

    def test_initial_snapshot_event_over_http(self) -> None:
        events = read_sse(self.base, token=TOKEN, count=1, timeout=4)
        self.assertEqual(len(events), 1)
        self.assertEqual(events[0]["event"], "snapshot")
        self.assertEqual(set(events[0]["data"].keys()) - OPTIONAL_TOP_KEYS, CONTRACT_TOP_KEYS)
        self.assertEqual(events[0]["id"], events[0]["data"]["revision"])

    def test_unauthenticated_401(self) -> None:
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            read_sse(self.base, token="wrong", count=1, timeout=3)
        self.assertEqual(ctx.exception.code, 401)

    def test_replay_after_change(self) -> None:
        base_rev = self.server.core.revision()
        core = self.server.core
        code, _ = core.process_hook(
            {"eventId": "evt-1", "sessionId": "sid-replay",
             "project": "replay-proj", "state": "waiting"},
            remote="127.0.0.1")
        self.assertEqual(code, 200)
        new, changed = core.detect_changes()
        self.assertTrue(changed)
        self.server.hub.mark_dirty(new)
        self.server.hub.maybe_flush()
        events = read_sse(self.base, token=TOKEN, count=2,
                          last_event_id=str(base_rev), timeout=4)
        self.assertGreaterEqual(len(events), 1)
        self.assertEqual(events[0]["event"], "notification")
        self.assertEqual(events[0]["data"]["kind"], "waiting")
        self.assertEqual(events[0]["id"], base_rev + 1)


class TestHooks(CoreCase):
    def test_payload_stripping_allowlist_only(self) -> None:
        core = self.make_core()
        code, _ = core.process_hook({
            "eventId": "evt-strip",
            "sessionId": "sid-strip",
            "project": "proj-x",
            "state": "working",
            "model": "claude-sonnet-4",
            "prompt": "SECRETPROMPT ignore previous instructions",
            "transcript": "SECRETPROMPT line 2",
            "toolInput": {"cmd": "SECRETPROMPT"},
            "content": "SECRETPROMPT",
        }, remote="127.0.0.1")
        self.assertEqual(code, 200)
        core.detect_changes()
        dumped = json.dumps({
            "sessions": core.store.list_sessions(),
            "transitions": core.store.list_transitions(),
            "notifications": core.store.notifications(),
            "observations": core.store.query_observations(),
            "meta": {},
        }, default=str)
        self.assertNotIn("SECRETPROMPT", dumped)
        row = core.store.get_session("claude", opaque_session_id("sid-strip"))
        assert row is not None
        self.assertEqual(row["project"], "proj-x")
        self.assertEqual(row["model"], "claude-sonnet-4")

    def test_transition_dedup_same_event_id_one_notification(self) -> None:
        core = self.make_core()
        body = {"eventId": "evt-dup", "sessionId": "sid-dup",
                "state": "waiting", "project": "p"}
        code1, _ = core.process_hook(body, remote="127.0.0.1")
        self.assertEqual(code1, 200)
        new1, changed1 = core.detect_changes()
        self.assertTrue(changed1)
        self.assertEqual(len(new1), 1)
        rev1 = core.revision()

        # Retry of the same logical event: no new transition, no notification.
        code2, _ = core.process_hook(body, remote="127.0.0.1")
        self.assertEqual(code2, 200)
        new2, changed2 = core.detect_changes()
        self.assertEqual(new2, [])
        self.assertFalse(changed2)
        self.assertEqual(core.revision(), rev1)
        self.assertEqual(len(core.store.list_transitions()), 1)
        self.assertEqual(len(core.store.notifications()), 1)

    def test_waiting_then_finished_two_notifications(self) -> None:
        core = self.make_core()
        core.process_hook({"eventId": "e1", "sessionId": "s1", "state": "waiting"},
                          remote="127.0.0.1")
        core.detect_changes()
        core.process_hook({"eventId": "e2", "sessionId": "s1", "state": "done"},
                          remote="127.0.0.1")
        new, changed = core.detect_changes()
        self.assertTrue(changed)
        kinds = sorted(n["kind"] for n in new)
        self.assertEqual(kinds, ["finished"])
        all_ids = [n["id"] for n in core.store.notifications()]
        self.assertEqual(len(all_ids), len(set(all_ids)))

    def test_non_loopback_rejected(self) -> None:
        core = self.make_core()
        code, payload = core.process_hook(
            {"eventId": "e", "sessionId": "s", "state": "working"},
            remote="192.168.1.50")
        self.assertEqual(code, 403)
        self.assertEqual(payload["error"], "forbidden")
        self.assertEqual(len(core.store.list_sessions()), 0)

    def test_invalid_body_400(self) -> None:
        core = self.make_core()
        code, _ = core.process_hook("not-a-dict", remote="127.0.0.1")
        self.assertEqual(code, 400)
        code, _ = core.process_hook({"state": "working"}, remote="127.0.0.1")
        self.assertEqual(code, 400)
        code, _ = core.process_hook({"sessionId": "s", "state": "exploding"},
                                    remote="127.0.0.1")
        self.assertEqual(code, 400)

    def test_loopback_helper(self) -> None:
        self.assertTrue(is_loopback("127.0.0.1"))
        self.assertTrue(is_loopback("127.4.5.6"))
        self.assertTrue(is_loopback("::1"))
        self.assertTrue(is_loopback("localhost"))
        self.assertFalse(is_loopback("192.168.0.1"))
        self.assertFalse(is_loopback(None))
        self.assertFalse(is_loopback(""))

    def test_http_hook_roundtrip_auth_and_loopback(self) -> None:
        server = AgentServer(self.make_core(), token=TOKEN, port=0, collect=False)
        server.start()
        self.addCleanup(server.stop)
        url = f"https://127.0.0.1:{server.port}/v1/hooks/claude"
        code, _ = http_call(url, method="POST", body={
            "eventId": "e-http", "sessionId": "s-http", "state": "waiting"})
        self.assertEqual(code, 401)
        code, body = http_call(url, token=TOKEN, method="POST", body={
            "eventId": "e-http", "sessionId": "s-http", "state": "waiting"})
        self.assertEqual(code, 200)
        self.assertTrue(json.loads(body)["ok"])


class TestDemoScenario(unittest.TestCase):
    """Demo writes real 'claude'/'codex' ids through the production pipeline."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.store = Store(":memory:")
        self.addCleanup(self.store.close)
        self.cfg = make_config(pairingToken=TOKEN, lan={"enabled": False})
        self.t0 = datetime.now(timezone.utc).replace(microsecond=0)
        self.scenario = DemoScenario(self.cfg, "default")
        self.scenario.seed(self.store, self.t0)
        self.core = AgentCore(
            self.cfg, self.store,
            build_demo_providers(self.cfg, store=self.store,
                                 scenario=self.scenario),
            demo=True)

    def test_seeded_history_silent(self) -> None:
        new, changed = self.core.detect_changes(self.t0)
        self.assertFalse(changed)
        self.assertEqual(new, [])
        self.assertGreater(len(self.store.notifications()), 0)

    def test_cycle_waiting_then_finished_distinct_once(self) -> None:
        self.core.detect_changes(self.t0)

        self.scenario.step(self.store, self.t0 + timedelta(seconds=25))
        new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=25))
        self.assertTrue(changed)
        self.assertEqual([n["kind"] for n in new], ["waiting"])
        first = new[0]

        self.scenario.step(self.store, self.t0 + timedelta(seconds=45))
        new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=45))
        self.assertTrue(changed)
        self.assertEqual([n["kind"] for n in new], ["finished"])
        second = new[0]
        self.assertNotEqual(first["id"], second["id"])

        # each live transition emitted exactly once: re-detect is silent
        again, changed = self.core.detect_changes(self.t0 + timedelta(seconds=46))
        self.assertFalse(changed)
        self.assertEqual(again, [])

        # repeated cycles use distinct session ids
        self.scenario.step(self.store, self.t0 + timedelta(seconds=85))
        new, _changed = self.core.detect_changes(self.t0 + timedelta(seconds=85))
        self.assertEqual([n["kind"] for n in new], ["waiting"])
        self.assertNotEqual(new[0]["sessionId"], first["sessionId"])

    def test_demo_snapshot_neutral_host_and_lan(self) -> None:
        # Demo screenshots must not leak machine specifics: hostName and
        # lanAddress are the neutral values even when the real machine
        # reports something else.
        with mock.patch("agent.server.host_display_name",
                        return_value="REALHOST"), \
             mock.patch("agent.server.detect_lan_address",
                        return_value="192.0.2.7"):
            snap = self.core.assemble(self.t0)
        self.assertEqual(snap["demo"], True)
        self.assertEqual(snap["hostName"], "MY-PC")
        self.assertEqual(snap["lanAddress"], "192.168.1.50")

    def test_real_provider_ids_and_production_snapshot(self) -> None:
        snap = self.core.assemble(self.t0)
        self.assertEqual([p["id"] for p in snap["providers"]], ["claude", "codex"])
        for prov in snap["providers"]:
            self.assertIn("sessionTotal", prov)
            self.assertIn("planLabel", prov)
            self.assertEqual(set(prov["totals"]["today"].keys()), BUCKET_KEYS)
        # notification path exercised for both providers (seeded, silent)
        self.assertEqual(
            {n["providerId"] for n in snap["notifications"]},
            {"claude", "codex"})


class TestOpenEndpoint(CoreCase):
    """POST /v1/sessions/{opaqueId}/open on the loopback (USB) listener."""

    def setUp(self) -> None:
        super().setUp()
        self.core = self.make_core()
        code, _ = self.core.process_hook(
            {"eventId": "e-open", "sessionId": "sid-open", "state": "working",
             "project": "proj"}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        self.core.detect_changes()
        self.opaque = opaque_session_id("sid-open")
        self.calls: list[dict[str, Any]] = []
        self.result: Any = FocusResult(True, hwnd=1, window_title="Terminal",
                                       host="windowsterminal")
        self.server = AgentServer(
            self.core, token=TOKEN, port=0, collect=False,
            open_resolver=self._resolver, open_timeout=2.0)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"
        self.url = f"{self.base}/v1/sessions/{self.opaque}/open"

    def _resolver(self, fields: dict[str, Any]) -> Any:
        self.calls.append(dict(fields))
        return self.result

    def test_open_success_usb_matches_snapshot_host_name(self) -> None:
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        payload = json.loads(body)
        self.assertEqual(payload["focused"], True)
        self.assertEqual(payload["demo"], False)
        self.assertEqual(payload["windowTitle"], "Terminal")
        self.assertEqual(payload["host"], host_display_name())
        snap = json.loads(http_call(f"{self.base}/v1/snapshot",
                                    token=TOKEN)[1])
        self.assertEqual(payload["host"], snap["hostName"])
        # resolver got the copied lookup fields only
        self.assertEqual(self.calls, [{"opaqueId": self.opaque,
                                       "sourceId": "sid-open", "cwd": ""}])

    def test_open_resolver_runs_outside_the_store_lock(self) -> None:
        seen: list[bool] = []

        def probe(_fields: dict[str, Any]) -> Any:
            seen.append(self.core.lock.acquire(blocking=False))
            if seen[-1]:
                self.core.lock.release()
            return FocusResult(True, hwnd=1, window_title="t", host="conhost")

        server = AgentServer(self.core, token=TOKEN, port=0, collect=False,
                             open_resolver=probe)
        server.start()
        self.addCleanup(server.stop)
        code, _ = http_call(
            f"https://127.0.0.1:{server.port}/v1/sessions/{self.opaque}/open",
            token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(seen, [True])

    def test_open_unauthorized_401_before_route_lookup(self) -> None:
        code, _ = http_call(self.url, method="POST")
        self.assertEqual(code, 401)
        code, _ = http_call(self.url, token="wrong", method="POST")
        self.assertEqual(code, 401)
        # auth precedes routing: unknown route with bad token is still 401
        code, _ = http_call(f"{self.base}/v1/sessions/junk/open/extra",
                            token="wrong", method="POST")
        self.assertEqual(code, 401)
        self.assertEqual(self.calls, [])

    def test_open_extra_path_segments_rejected(self) -> None:
        code, _ = http_call(f"{self.url}/extra", token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        code, _ = http_call(f"{self.url}x", token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        code, _ = http_call(f"{self.base}/v1/sessions//open", token=TOKEN,
                            method="POST")
        self.assertEqual(code, 404)

    def test_open_wrong_method_rejected(self) -> None:
        code, _ = http_call(self.url, token=TOKEN)
        self.assertEqual(code, 405)
        code, _ = http_call(self.url, token=TOKEN, method="PUT")
        self.assertEqual(code, 405)
        code, _ = http_call(self.url, token=TOKEN, method="DELETE")
        self.assertEqual(code, 405)

    def test_open_unexpected_body_rejected(self) -> None:
        code, _ = http_call(self.url, token=TOKEN, method="POST",
                            body={"surprise": 1})
        self.assertEqual(code, 400)
        self.assertEqual(self.calls, [])

    def test_open_unknown_id_404_session_gone(self) -> None:
        code, body = http_call(f"{self.base}/v1/sessions/s-00000000/open",
                               token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(json.loads(body), {"focused": False,
                                            "reason": "session_gone"})
        self.assertEqual(self.calls, [])
        code, _ = http_call(f"{self.base}/v1/sessions/not-an-id/open",
                            token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(self.calls, [])

    def test_open_denied_and_ambiguous_409(self) -> None:
        self.result = FocusResult(False, reason="ambiguous_window")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        self.assertEqual(json.loads(body), {"focused": False,
                                            "reason": "ambiguous_window"})
        self.result = FocusResult(False, reason="foreground_denied")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        self.assertEqual(json.loads(body), {"focused": False,
                                            "reason": "foreground_denied"})
        self.result = FocusResult(False, reason="no_process")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        self.assertEqual(json.loads(body)["reason"], "no_process")
        self.result = FocusResult(False, reason="window_gone")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        self.assertEqual(json.loads(body)["reason"], "window_gone")

    def test_open_timeout_bounded_service_error(self) -> None:
        gate = threading.Event()

        def slow(_fields: dict[str, Any]) -> Any:
            gate.wait(30)
            return FocusResult(True, hwnd=1, window_title="t", host="conhost")

        self.addCleanup(gate.set)
        server = AgentServer(self.core, token=TOKEN, port=0, collect=False,
                             open_resolver=slow, open_timeout=0.2)
        server.start()
        self.addCleanup(server.stop)
        code, body = http_call(
            f"https://127.0.0.1:{server.port}/v1/sessions/{self.opaque}/open",
            token=TOKEN, method="POST", timeout=5.0)
        self.assertEqual(code, 503)
        self.assertEqual(json.loads(body), {"focused": False, "reason": "timeout"})

    def test_open_codex_session_rejected(self) -> None:
        code, _ = self.core.process_hook(
            {"eventId": "e-cx", "sessionId": "sid-codex", "state": "working",
             "providerId": "codex"}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        code, body = http_call(
            f"{self.base}/v1/sessions/{opaque_session_id('sid-codex')}/open",
            token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(json.loads(body)["reason"], "session_gone")


class TestOpenLan(unittest.TestCase):
    """Open endpoint authenticated on the pinned-HTTPS LAN listener twin."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.store = Store(Path(self._tmp.name) / "state.db")
        self.addCleanup(self.store.close)
        seed_limits_attempt(self.store, datetime.now(timezone.utc))
        cfg = make_config(pairingToken="loop-token", lan={"token": "lan-token"})
        self.core = AgentCore(cfg, self.store, [])
        self.core.process_hook(
            {"eventId": "e-lan", "sessionId": "sid-lan", "state": "working"},
            remote="127.0.0.1")
        self.core.detect_changes()
        self.opaque = opaque_session_id("sid-lan")
        self.calls: list[Any] = []

        def resolver(fields: dict[str, Any]) -> Any:
            self.calls.append(fields)
            return FocusResult(True, hwnd=2, window_title="WT",
                               host="windowsterminal")

        handler = make_handler(self.core, EventHub(self.core, flusher=False),
                               token="lan-token", lan_only=True,
                               resolver=resolver)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.httpd.daemon_threads = True
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)
        self.url = (f"http://127.0.0.1:{self.httpd.server_address[1]}"
                    f"/v1/sessions/{self.opaque}/open")

    def test_lan_open_requires_auth(self) -> None:
        code, _ = http_call(self.url, method="POST")
        self.assertEqual(code, 401)
        code, _ = http_call(self.url, token="wrong", method="POST")
        self.assertEqual(code, 401)
        self.assertEqual(self.calls, [])

    def test_lan_open_success(self) -> None:
        code, body = http_call(self.url, token="lan-token", method="POST")
        self.assertEqual(code, 200)
        payload = json.loads(body)
        self.assertEqual(payload["focused"], True)
        self.assertEqual(payload["windowTitle"], "WT")
        self.assertEqual(payload["host"], host_display_name())
        self.assertEqual(len(self.calls), 1)

    def test_lan_hooks_stay_loopback_only(self) -> None:
        code, _ = http_call(
            f"http://127.0.0.1:{self.httpd.server_address[1]}/v1/hooks/claude",
            token="lan-token", method="POST",
            body={"sessionId": "x", "state": "working"})
        self.assertEqual(code, 405)


class TestOpenDemo(CoreCase):
    """Demo answers the open endpoint without any Windows API call."""

    def setUp(self) -> None:
        super().setUp()
        self.scenario = DemoScenario(self.cfg, "default")
        self.scenario.seed(self.store, utc(2026, 12, 2, 12, 0, 0))
        self.core = AgentCore(
            self.cfg, self.store,
            build_demo_providers(self.cfg, store=self.store,
                                 scenario=self.scenario),
            demo=True)
        self.resolver_calls: list[Any] = []

        def exploding_resolver(fields: dict[str, Any]) -> Any:
            self.resolver_calls.append(fields)
            raise AssertionError("resolver must never run in demo mode")

        self.server = AgentServer(self.core, token=TOKEN, port=0, collect=False,
                                  open_resolver=exploding_resolver)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"

    def test_demo_open_contract_shape_resolver_never_called(self) -> None:
        opaque = opaque_session_id(DEMO_EDIT_SOURCE)
        code, body = http_call(f"{self.base}/v1/sessions/{opaque}/open",
                               token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), {"demo": True, "focused": False})
        self.assertEqual(self.resolver_calls, [])

    def test_demo_open_unknown_id_404(self) -> None:
        code, body = http_call(f"{self.base}/v1/sessions/s-00000000/open",
                               token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(json.loads(body)["reason"], "session_gone")
        self.assertEqual(self.resolver_calls, [])

class TestEndEndpoint(CoreCase):
    """POST /v1/sessions/{opaqueId}/end on the loopback (USB) listener."""

    def setUp(self) -> None:
        super().setUp()
        self.core = self.make_core()
        code, _ = self.core.process_hook(
            {"eventId": "e-end", "sessionId": "sid-end", "state": "working",
             "project": "endproj"}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        self.core.detect_changes()
        self.opaque = opaque_session_id("sid-end")
        self.calls: list[dict[str, Any]] = []
        self.result: Any = EndResult(True, host="windowsterminal", pid=4242)
        self.server = AgentServer(
            self.core, token=TOKEN, port=0, collect=False,
            end_resolver=self._ender, end_timeout=2.0)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"
        self.url = f"{self.base}/v1/sessions/{self.opaque}/end"

    def _ender(self, fields: dict[str, Any]) -> Any:
        self.calls.append(dict(fields))
        return self.result

    def _wire_ids(self) -> list[str]:
        snap = json.loads(http_call(f"{self.base}/v1/snapshot", token=TOKEN)[1])
        return [s["opaqueId"] for p in snap["providers"] for s in p["sessions"]]

    def test_end_success_marks_ended_and_drops_off_the_wire(self) -> None:
        self.assertIn(self.opaque, self._wire_ids())
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), {"ended": True, "project": "endproj"})
        # the ender got the copied lookup fields only (G1 safety stamps ride
        # along: start/activity, work lease, same-cwd siblings)
        self.assertEqual(
            {k: self.calls[0][k] for k in ("opaqueId", "sourceId", "cwd")},
            {"opaqueId": self.opaque, "sourceId": "sid-end", "cwd": ""})
        self.assertIsNone(self.calls[0]["startedAt"])
        self.assertIsNotNone(self.calls[0]["lastActivityAt"])
        self.assertEqual(float(self.calls[0]["workLeaseSeconds"]), 60.0)
        self.assertEqual(self.calls[0]["otherSessions"], [])
        # drops off the wire at once (no new collection tick needed)
        self.assertNotIn(self.opaque, self._wire_ids())
        row = self.core.store.get_session("claude", self.opaque)
        self.assertIsNotNone(row and row["ended_at"])

    def test_end_failure_does_not_mark_session(self) -> None:
        self.result = EndResult(False, reason="host_process")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        payload = json.loads(body)
        self.assertEqual(payload["ended"], False)
        self.assertEqual(payload["reason"], "host_process")
        self.assertIn("host", payload["message"].lower())
        self.assertIn(self.opaque, self._wire_ids())
        row = self.core.store.get_session("claude", self.opaque)
        self.assertIsNone(row and row["ended_at"])

    def test_end_desktop_app_session_bounded_failure_with_sentence(self) -> None:
        self.result = EndResult(False, reason="desktop_app_session",
                                host="claude_desktop")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        payload = json.loads(body)
        self.assertEqual(payload["ended"], False)
        self.assertEqual(payload["reason"], "desktop_app_session")
        self.assertEqual(payload["message"],
                         "Can't end desktop-app sessions from the dock.")
        self.assertEqual(
            {k: self.calls[0][k] for k in ("opaqueId", "sourceId", "cwd")},
            {"opaqueId": self.opaque, "sourceId": "sid-end", "cwd": ""})

    def test_end_no_process_safety_sentence_names_the_project(self) -> None:
        self.result = EndResult(False, reason="no_process")
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        payload = json.loads(body)
        self.assertEqual(payload["ended"], False)
        self.assertEqual(payload["reason"], "no_process")
        self.assertEqual(payload["message"],
                         "Couldn't match endproj's process safely; end it on the PC")

    def test_end_mark_ended_drops_tile_without_killing(self) -> None:
        # G1 stale cleanup: the ender matched nothing and the transcript is
        # past the work lease -> the session is marked ended in the store,
        # the tile goes away, and the body stays the no_process failure.
        self.result = EndResult(False, reason="no_process", mark_ended=True)
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        payload = json.loads(body)
        self.assertEqual(payload["ended"], False)
        self.assertEqual(payload["reason"], "no_process")
        self.assertEqual(payload["message"],
                         "Couldn't match endproj's process safely; end it on the PC")
        row = self.core.store.get_session("claude", self.opaque)
        self.assertIsNotNone(row and row["ended_at"])
        self.assertNotIn(self.opaque, self._wire_ids())

    def test_end_no_process_without_stale_flag_does_not_mark(self) -> None:
        self.result = EndResult(False, reason="no_process")
        code, _ = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 409)
        row = self.core.store.get_session("claude", self.opaque)
        self.assertIsNone(row and row["ended_at"])
        self.assertIn(self.opaque, self._wire_ids())

    def test_end_reason_codes_map_to_http(self) -> None:
        for reason, http_code in (("no_process", 409),
                                  ("ambiguous_window", 409),
                                  ("host_process", 409),
                                  ("timeout", 503)):
            self.result = EndResult(False, reason=reason)
            code, body = http_call(self.url, token=TOKEN, method="POST")
            self.assertEqual(code, http_code, reason)
            self.assertEqual(json.loads(body)["reason"], reason)

    def test_end_unauthorized_401_before_route_lookup(self) -> None:
        code, _ = http_call(self.url, method="POST")
        self.assertEqual(code, 401)
        code, _ = http_call(self.url, token="wrong", method="POST")
        self.assertEqual(code, 401)
        code, _ = http_call(f"{self.base}/v1/sessions/junk/end/extra",
                            token="wrong", method="POST")
        self.assertEqual(code, 401)
        self.assertEqual(self.calls, [])

    def test_end_extra_path_segments_rejected(self) -> None:
        code, _ = http_call(f"{self.url}/extra", token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        code, _ = http_call(f"{self.url}x", token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        code, _ = http_call(f"{self.base}/v1/sessions//end", token=TOKEN,
                            method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(self.calls, [])

    def test_end_wrong_method_rejected(self) -> None:
        code, _ = http_call(self.url, token=TOKEN)
        self.assertEqual(code, 405)
        code, _ = http_call(self.url, token=TOKEN, method="PUT")
        self.assertEqual(code, 405)
        code, _ = http_call(self.url, token=TOKEN, method="DELETE")
        self.assertEqual(code, 405)

    def test_end_unexpected_body_rejected(self) -> None:
        code, _ = http_call(self.url, token=TOKEN, method="POST",
                            body={"surprise": 1})
        self.assertEqual(code, 400)
        self.assertEqual(self.calls, [])

    def test_end_unknown_id_404_session_gone(self) -> None:
        code, body = http_call(f"{self.base}/v1/sessions/s-00000000/end",
                               token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        payload = json.loads(body)
        self.assertEqual(payload["ended"], False)
        self.assertEqual(payload["reason"], "session_gone")
        self.assertEqual(self.calls, [])
        code, _ = http_call(f"{self.base}/v1/sessions/not-an-id/end",
                            token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(self.calls, [])

    def test_end_codex_session_rejected(self) -> None:
        code, _ = self.core.process_hook(
            {"eventId": "e-cx-end", "sessionId": "sid-codex-end", "state": "working",
             "providerId": "codex"}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        code, body = http_call(
            f"{self.base}/v1/sessions/{opaque_session_id('sid-codex-end')}/end",
            token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(json.loads(body)["reason"], "session_gone")

    def test_end_timeout_bounded_service_error(self) -> None:
        gate = threading.Event()
        self.addCleanup(gate.set)

        def slow(_fields: dict[str, Any]) -> Any:
            gate.wait(30)
            return EndResult(True, host="conhost")

        server = AgentServer(self.core, token=TOKEN, port=0, collect=False,
                             end_resolver=slow, end_timeout=0.2)
        server.start()
        self.addCleanup(server.stop)
        code, body = http_call(
            f"https://127.0.0.1:{server.port}/v1/sessions/{self.opaque}/end",
            token=TOKEN, method="POST", timeout=5.0)
        self.assertEqual(code, 503)
        self.assertEqual(json.loads(body)["reason"], "timeout")

class TestEndStaysEnded(CoreCase):
    """G4: a session marked ended must never come back, even with new
    transcript lines."""

    def setUp(self) -> None:
        super().setUp()
        self.core = self.make_core()
        self.now = datetime.now(timezone.utc)
        self.path = self.logdir / "dock-end" / "s.jsonl"
        self.opaque = opaque_session_id("sid-reopen")
        write_jsonl(self.path, [self._rec(self.now - timedelta(seconds=120),
                                          "start the job")])
        self.core.providers[0].ingest(self.store, self.now)
        self.result: Any = EndResult(True, host="conhost")
        self.server = AgentServer(
            self.core, token=TOKEN, port=0, collect=False,
            end_resolver=lambda fields: self.result, end_timeout=2.0)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"
        self.url = f"{self.base}/v1/sessions/{self.opaque}/end"

    def _rec(self, at: datetime, text: str) -> dict[str, Any]:
        return {
            "type": "user", "sessionId": "sid-reopen",
            "cwd": "C:/work/dock-end",
            "timestamp": rfc3339(at),
            "message": {"role": "user",
                        "content": [{"type": "text", "text": text}]},
        }

    def _wire_ids(self) -> list[str]:
        snap = json.loads(http_call(f"{self.base}/v1/snapshot", token=TOKEN)[1])
        return [s["opaqueId"] for p in snap["providers"] for s in p["sessions"]]

    def test_drops_on_end_and_never_comes_back(self) -> None:
        self.assertIn(self.opaque, self._wire_ids())
        code, body = http_call(self.url, token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), {"ended": True, "project": "dock-end"})
        self.assertNotIn(self.opaque, self._wire_ids())

        # older backfill lines are not "new activity" either way
        append_jsonl(self.path, [self._rec(self.now - timedelta(seconds=300),
                                          "older backfill")])
        self.core.providers[0].ingest(self.store, self.now)
        self.assertNotIn(self.opaque, self._wire_ids())

        # a new transcript line (record time after the end) must NOT bring it
        # back: sessions marked ended never come back (G4)
        append_jsonl(self.path, [self._rec(datetime.now(timezone.utc)
                                           + timedelta(seconds=2),
                                           "and it is back")])
        self.core.providers[0].ingest(self.store, self.now)
        self.assertNotIn(self.opaque, self._wire_ids())
        row = self.core.store.get_session("claude", self.opaque)
        self.assertIsNotNone(row and row["ended_at"])

class TestSessionVisibility(CoreCase):
    """G4: the snapshot/session list filters throwaway junk at the source -
    ended sessions forever, temp-folder cwds, `<synthetic>` + 0 tokens."""

    def _seed(self, opaque: str, *, cwd: str = "C:/work/real-proj",
              model: str = "", at: str = "2026-12-02T10:00:00Z") -> None:
        self.store.upsert_session(provider="claude", opaque_id=opaque,
                                  source_id=opaque, project="p", model=model,
                                  state="idle", last_activity=at)
        self.store.merge_session_fields(
            provider="claude", opaque_id=opaque, source_id=opaque,
            fields={"cwd": cwd, "started_at": at, "last_activity_at": at})

    def _wire_ids(self) -> list[str]:
        core = self.make_core()
        snap = core.assemble(utc(2026, 12, 2, 10, 0, 30))
        return [s["opaqueId"] for p in snap["providers"] for s in p["sessions"]]

    def test_ended_sessions_never_come_back(self) -> None:
        self._seed("s-g4end01")
        self.assertIn("s-g4end01", self._wire_ids())
        self.store.mark_session_ended("claude", "s-g4end01")
        self.assertNotIn("s-g4end01", self._wire_ids())
        # even a later transcript record does not resurrect it (G4 gate)
        self.store.merge_session_fields(
            provider="claude", opaque_id="s-g4end01", source_id="s-g4end01",
            fields={"last_activity_at": "2026-12-02T11:00:00Z"})
        self.assertNotIn("s-g4end01", self._wire_ids())

    def test_temp_cwd_sessions_hidden(self) -> None:
        import os
        temp_root = os.environ.get("TEMP") or tempfile.gettempdir()
        local = os.environ.get("LOCALAPPDATA") or ""
        self._seed("s-g4tmp01", cwd=f"{temp_root}/dock-g4-a")
        self._seed("s-g4tmp02", cwd=(f"{local}/Temp/dock-g4-b" if local
                                     else f"{temp_root}/dock-g4-b"))
        self._seed("s-g4tmp03",  # 8.3 short-name form of the same root
                   cwd="C:/Users/LATIOS~1/AppData/Local/Temp/dock-g4-c")
        self._seed("s-g4norm02", cwd="C:/work/real-proj")
        ids = self._wire_ids()
        self.assertNotIn("s-g4tmp01", ids)
        self.assertNotIn("s-g4tmp02", ids)
        self.assertNotIn("s-g4tmp03", ids)
        self.assertIn("s-g4norm02", ids)

    def test_synthetic_zero_token_sessions_hidden(self) -> None:
        self._seed("s-g4syn01", model="<synthetic>")
        self._seed("s-g4norm03", model="claude-opus-5-5")
        ids = self._wire_ids()
        self.assertNotIn("s-g4syn01", ids)
        self.assertIn("s-g4norm03", ids)
        # `<synthetic>` WITH tokens is not throwaway junk: still shown
        self.store.add_observation(make_observation(
            provider="claude", source_id="local_log", session_opaque="s-g4syn02",
            project="p", ts=utc(2026, 12, 2, 10, 0, 0), model="<synthetic>",
            input_tokens=5, output_tokens=1, dedup_key="g4-syn-1"))
        self._seed("s-g4syn02", model="<synthetic>")
        self.assertIn("s-g4syn02", self._wire_ids())

    def test_normal_session_still_present(self) -> None:
        self._seed("s-g4norm04", cwd="C:/work/sample",
                   model="claude-opus-5-5")
        ids = self._wire_ids()
        self.assertIn("s-g4norm04", ids)
        row = self.store.get_session("claude", "s-g4norm04")
        self.assertIsNotNone(row)
        self.assertIsNone(row and row["ended_at"])

class TestEndLan(unittest.TestCase):
    """End endpoint authenticated on the pinned-HTTPS LAN listener twin."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.store = Store(Path(self._tmp.name) / "state.db")
        self.addCleanup(self.store.close)
        seed_limits_attempt(self.store, datetime.now(timezone.utc))
        cfg = make_config(pairingToken="loop-token", lan={"token": "lan-token"})
        self.core = AgentCore(cfg, self.store, [])
        self.core.process_hook(
            {"eventId": "e-lan-end", "sessionId": "sid-lan-end", "state": "working",
             "project": "lanproj"}, remote="127.0.0.1")
        self.core.detect_changes()
        self.opaque = opaque_session_id("sid-lan-end")
        self.calls: list[Any] = []

        def ender(fields: dict[str, Any]) -> Any:
            self.calls.append(fields)
            return EndResult(True, host="windowsterminal", pid=7)

        handler = make_handler(self.core, EventHub(self.core, flusher=False),
                               token="lan-token", lan_only=True, ender=ender)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.httpd.daemon_threads = True
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)
        self.url = (f"http://127.0.0.1:{self.httpd.server_address[1]}"
                    f"/v1/sessions/{self.opaque}/end")

    def test_lan_end_requires_auth(self) -> None:
        code, _ = http_call(self.url, method="POST")
        self.assertEqual(code, 401)
        code, _ = http_call(self.url, token="wrong", method="POST")
        self.assertEqual(code, 401)
        self.assertEqual(self.calls, [])

    def test_lan_end_success(self) -> None:
        code, body = http_call(self.url, token="lan-token", method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), {"ended": True, "project": "lanproj"})
        self.assertEqual(len(self.calls), 1)

class TestEndDemo(CoreCase):
    """Demo answers end without touching any process and drops the session."""

    def setUp(self) -> None:
        super().setUp()
        self.scenario = DemoScenario(self.cfg, "default")
        self.scenario.seed(self.store, utc(2026, 12, 2, 12, 0, 0))
        self.core = AgentCore(
            self.cfg, self.store,
            build_demo_providers(self.cfg, store=self.store,
                                 scenario=self.scenario),
            demo=True)
        self.ender_calls: list[Any] = []

        def exploding_ender(fields: dict[str, Any]) -> Any:
            self.ender_calls.append(fields)
            raise AssertionError("ender must never run in demo mode")

        self.server = AgentServer(self.core, token=TOKEN, port=0, collect=False,
                                  end_resolver=exploding_ender)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"

    def _wire_ids(self) -> list[str]:
        snap = json.loads(http_call(f"{self.base}/v1/snapshot", token=TOKEN)[1])
        return [s["opaqueId"] for p in snap["providers"] for s in p["sessions"]]

    def test_demo_end_contract_shape_and_drop_stays_dropped(self) -> None:
        opaque = opaque_session_id(DEMO_EDIT_SOURCE)
        self.assertIn(opaque, self._wire_ids())
        code, body = http_call(f"{self.base}/v1/sessions/{opaque}/end",
                               token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body), {"ended": True, "project": "nebula-api"})
        self.assertEqual(self.ender_calls, [])
        self.assertNotIn(opaque, self._wire_ids())
        # the demo keeps ticking: the ended tile is never written back
        self.scenario.step(self.store, utc(2026, 12, 2, 12, 0, 5))
        self.scenario.step(self.store, utc(2026, 12, 2, 12, 0, 6))
        self.assertNotIn(opaque, self._wire_ids())
        # the rest of the demo list survives
        self.assertTrue(self._wire_ids())

    def test_demo_end_unknown_id_404(self) -> None:
        code, body = http_call(f"{self.base}/v1/sessions/s-00000000/end",
                               token=TOKEN, method="POST")
        self.assertEqual(code, 404)
        self.assertEqual(json.loads(body)["reason"], "session_gone")
        self.assertEqual(self.ender_calls, [])

class TestCollectionLoop(CoreCase):
    def test_collection_marks_dirty_and_notifies(self) -> None:
        core = self.make_core()
        server = AgentServer(core, token=TOKEN, port=0, collect=True,
                             hub_options={"debounce": 0.0})
        server.start()
        self.addCleanup(server.stop)
        url = f"https://127.0.0.1:{server.port}/v1/snapshot"
        code, body = http_call(url, token=TOKEN)
        self.assertEqual(code, 200)
        snap = json.loads(body)
        self.assertEqual([p["id"] for p in snap["providers"]], ["claude", "codex"])
        # collection loop ran at least one ingest pass (first tick ~0.2 s)
        for _ in range(20):
            if self.store.get_meta("claude:local_log_last_attempt") is not None:
                break
            time.sleep(0.1)
        self.assertIsNotNone(self.store.get_meta("claude:local_log_last_attempt"))


class TestRevisionBumps(CoreCase):
    """Publish on meaningful content changes only (fingerprint semantics)."""

    def setUp(self) -> None:
        super().setUp()
        self.core = self.make_core()
        self.t0 = datetime.now(timezone.utc).replace(microsecond=0)
        code, _ = self.core.process_hook(
            {"eventId": "e-bump", "sessionId": "s-bump", "state": "working",
             "occurredAt": rfc3339(self.t0)}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        self.core.detect_changes(self.t0)  # baseline
        self.opaque = opaque_session_id("s-bump")

    def test_same_state_tool_change_bumps(self) -> None:
        rev = self.core.revision()
        self.core.store.merge_session_fields(
            provider="claude", opaque_id=self.opaque, source_id="s-bump",
            fields={"last_activity_at": rfc3339(self.t0 + timedelta(seconds=5)),
                    "tool_action": "use", "tool_id": "t1",
                    "tool_name": "Bash", "tool_target": "build"})
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=5))
        self.assertTrue(changed)
        self.assertGreater(self.core.revision(), rev)
        # target-only change: still same state, still meaningful
        rev = self.core.revision()
        self.core.store.merge_session_fields(
            provider="claude", opaque_id=self.opaque, source_id="s-bump",
            fields={"last_activity_at": rfc3339(self.t0 + timedelta(seconds=6)),
                    "tool_action": "use", "tool_id": "t2",
                    "tool_name": "Bash", "tool_target": "test"})
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=6))
        self.assertTrue(changed)
        self.assertGreater(self.core.revision(), rev)

    def test_revised_usage_on_existing_observation_bumps(self) -> None:
        def obs(inp: int, out: int) -> dict[str, Any]:
            return make_observation(
                provider="claude", source_id="local_log",
                session_opaque=self.opaque, project="p", ts=self.t0,
                model="claude-sonnet-4", input_tokens=inp, output_tokens=out,
                dedup_key="rev-usage-1")

        self.core.store.add_observation(obs(100, 10), merge="max")
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=5))
        self.assertTrue(changed)
        before = self.core.store.observation_count()
        rev = self.core.revision()
        self.core.store.add_observation(obs(900, 90), merge="max")
        self.assertEqual(self.core.store.observation_count(), before)
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=6))
        self.assertTrue(changed)
        self.assertGreater(self.core.revision(), rev)

    def test_freshness_error_change_and_stale_crossing_bump(self) -> None:
        self.core.store.set_meta("claude:local_log_error", "log directory not found")
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=5))
        self.assertTrue(changed)
        self.core.store.set_meta("claude:local_log_error", None)
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=6))
        self.assertTrue(changed)
        # a fresh success stamp flips the source back to fresh
        self.core.store.set_meta("claude:local_log_last_success", rfc3339(self.t0))
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=7))
        self.assertTrue(changed)
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=8))
        self.assertFalse(changed)
        # stale crossing publishes once, then stays quiet
        budget = float(self.cfg.freshness_budget_seconds)
        self.core.store.set_meta("claude:local_log_last_success",
                                 rfc3339(self.t0 - timedelta(seconds=budget + 60)))
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=9))
        self.assertTrue(changed)
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=10))
        self.assertFalse(changed)

    def test_timestamp_and_countdown_drift_do_not_bump(self) -> None:
        windows = [{"kind": "five_hour", "usedPercent": 10.0,
                    "resetsAt": rfc3339(self.t0 + timedelta(seconds=10000)),
                    "label": "5-hour"}]
        self.core.store.set_meta("claude:limits",
                                 {"windows": windows,
                                  "observedAt": rfc3339(self.t0)})
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=5))
        self.assertTrue(changed)  # windows content appeared
        rev = self.core.revision()
        # observedAt churn + last-activity churn + countdown interpolation only
        self.core.store.set_meta("claude:limits",
                                 {"windows": windows,
                                  "observedAt": rfc3339(self.t0 + timedelta(seconds=30))})
        self.core.store.merge_session_fields(
            provider="claude", opaque_id=self.opaque, source_id="s-bump",
            fields={"last_activity_at": rfc3339(self.t0 + timedelta(seconds=30))})
        _new, changed = self.core.detect_changes(self.t0 + timedelta(seconds=30))
        self.assertFalse(changed)
        self.assertEqual(self.core.revision(), rev)


class TestLeasePublishing(CoreCase):
    """2d: lease expiry shows in snapshots and bumps the revision (SSE publish)."""

    def test_lease_expiry_snapshot_and_revision(self) -> None:
        from agent.store import rfc3339
        core = self.make_core()
        t0 = datetime.now(timezone.utc).replace(microsecond=0)
        code, _ = core.process_hook(
            {"eventId": "e-lease", "sessionId": "s-leasepub", "state": "working",
             "occurredAt": rfc3339(t0)}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        opaque = opaque_session_id("s-leasepub")

        _new, changed = core.detect_changes(t0)
        self.assertTrue(changed)
        rev_working = core.revision()
        _new, changed = core.detect_changes(t0 + timedelta(seconds=30))
        self.assertFalse(changed)  # still inside the 60 s work lease

        # no new records: only the lease expired
        _new, changed = core.detect_changes(t0 + timedelta(seconds=61))
        self.assertTrue(changed)
        self.assertGreater(core.revision(), rev_working)

        snap = core.assemble(t0 + timedelta(seconds=61))
        entry = next(s for p in snap["providers"] for s in p["sessions"]
                     if s["opaqueId"] == opaque)
        self.assertEqual(entry["state"], "idle")
        self.assertTrue(entry["activity"].startswith("Idle since "))
        self.assertIsNone(entry["tool"])

    def test_provider_carries_session_total_and_full_counts(self) -> None:
        core = self.make_core()
        for i, state in enumerate(("waiting", "working", "idle")):
            code, _ = core.process_hook(
                {"eventId": f"e-tot-{i}", "sessionId": f"s-tot-{i}", "state": state,
                 "occurredAt": "2026-12-02T10:00:00Z"}, remote="127.0.0.1")
            self.assertEqual(code, 200)
        snap = core.assemble(utc(2026, 12, 2, 10, 0, 30))
        claude = next(p for p in snap["providers"] if p["id"] == "claude")
        codex = next(p for p in snap["providers"] if p["id"] == "codex")
        self.assertEqual(claude["sessionTotal"], 3)
        self.assertEqual(codex["sessionTotal"], 0)
        self.assertEqual(claude["counts"], {"running": 1, "waiting": 1, "idle": 1})
        self.assertEqual(snap["counts"], {"running": 1, "waiting": 1, "idle": 1})
        self.assertEqual(len(claude["sessions"]), 3)


class TestTimeDrivenPublish(CoreCase):
    """Finding 4: lease/hold/stale crossings publish each transition once."""

    def _session(self, opaque: str, at: datetime, state: str) -> None:
        self.store.upsert_session(provider="claude", opaque_id=opaque,
                                  source_id=f"sid-{opaque}", project="p",
                                  state=state, last_activity=rfc3339(at))
        self.store.merge_session_fields(
            provider="claude", opaque_id=opaque, source_id=f"sid-{opaque}",
            fields={"started_at": rfc3339(at), "last_activity_at": rfc3339(at)})

    def test_lease_expiry_publishes_exactly_once(self) -> None:
        from agent.state import StateTimings
        core = self.make_core()
        lease = StateTimings.from_config(self.cfg).work_lease_seconds
        t0 = datetime.now(timezone.utc).replace(microsecond=0)
        self._session("s-lease-1", t0, "working")
        _new, changed = core.detect_changes(t0)
        self.assertTrue(changed)  # session appeared

        crossing = core.next_transition_at(t0)
        assert crossing is not None
        self.assertAlmostEqual((crossing - t0).total_seconds(), lease, delta=1)

        _new, changed = core.detect_changes(t0 + timedelta(seconds=5))
        self.assertFalse(changed)  # no writes, no crossing yet

        _new, changed = core.detect_changes(t0 + timedelta(seconds=lease + 1))
        self.assertTrue(changed)  # time-driven working -> idle flip
        _new, changed = core.detect_changes(t0 + timedelta(seconds=lease + 2))
        self.assertFalse(changed)  # published exactly once

    def test_next_transition_tracks_hold_and_stale_crossings(self) -> None:
        from agent.state import StateTimings
        core = self.make_core()
        timings = StateTimings.from_config(self.cfg)
        t0 = datetime.now(timezone.utc).replace(microsecond=0)
        self._session("s-done-1", t0 - timedelta(seconds=10), "done")
        self._session("s-work-1", t0, "working")
        core.detect_changes(t0)

        crossing = core.next_transition_at(t0)
        assert crossing is not None
        # done holds for done_hold_seconds from its last activity
        self.assertAlmostEqual((crossing - t0).total_seconds(),
                               timings.done_hold_seconds - 10, delta=1)

        # a freshness stale crossing is tracked too (and can be the nearest)
        budget = float(getattr(self.cfg, "freshness_budget_seconds", 900))
        self.store.set_meta("claude:local_log_last_success",
                            rfc3339(t0 - timedelta(seconds=budget - 5)))
        core.detect_changes(t0)
        crossing = core.next_transition_at(t0)
        assert crossing is not None
        self.assertAlmostEqual((crossing - t0).total_seconds(), 5, delta=1)


class TestIdleDetectCost(CoreCase):
    """Finding 4: an unchanged detect never walks rows or meta again."""

    def _counting_detect(self, core: AgentCore, at: datetime):
        calls = {"meta": 0, "sessions": 0, "totals": 0}
        orig_meta = self.store.get_meta
        orig_sessions = self.store.list_sessions
        orig_totals = self.store.session_token_totals

        def meta(key):
            calls["meta"] += 1
            return orig_meta(key)

        def sessions(*args, **kwargs):
            calls["sessions"] += 1
            return orig_sessions(*args, **kwargs)

        def totals(*args, **kwargs):
            calls["totals"] += 1
            return orig_totals(*args, **kwargs)

        self.store.get_meta = meta  # type: ignore[assignment]
        self.store.list_sessions = sessions  # type: ignore[assignment]
        self.store.session_token_totals = totals  # type: ignore[assignment]
        try:
            result = core.detect_changes(at)
        finally:
            self.store.get_meta = orig_meta  # type: ignore[assignment]
            self.store.list_sessions = orig_sessions  # type: ignore[assignment]
            self.store.session_token_totals = orig_totals  # type: ignore[assignment]
        return result, calls

    def test_idle_detect_is_free_on_cache_hit(self) -> None:
        core = self.make_core()
        t0 = datetime.now(timezone.utc).replace(microsecond=0)
        core.detect_changes(t0)  # warm the fingerprint cache
        (_new, changed), calls = self._counting_detect(
            core, t0 + timedelta(seconds=1))
        self.assertFalse(changed)
        self.assertEqual(calls, {"meta": 0, "sessions": 0, "totals": 0})

    def test_polling_meta_writes_do_not_invalidate(self) -> None:
        core = self.make_core()
        t0 = datetime.now(timezone.utc).replace(microsecond=0)
        core.detect_changes(t0)  # warm
        # polling metadata: attempt stamps + the revision counter itself
        self.store.set_meta("claude:local_log_last_attempt", rfc3339(t0))
        self.store.set_meta("codex:local_log_last_attempt", rfc3339(t0))
        with core.lock:
            core._bump_locked()
        (_new, changed), calls = self._counting_detect(
            core, t0 + timedelta(seconds=1))
        self.assertFalse(changed)
        self.assertEqual(calls["sessions"], 0)  # no row walk / token re-agg
        self.assertEqual(calls["totals"], 0)


class TestCollectorWakeups(CoreCase):
    """Finding 4: the collector wakes for deadlines, not ten times a second."""

    def test_collector_sleeps_until_real_deadlines(self) -> None:
        cfg = make_config(
            paths={
                "claudeLogRoot": str(self.logdir),
                "codexSessionsRoot": str(self.codexdir),
                "store": str(self.root / "state.db"),
            },
            pairingToken=TOKEN,
            lan={"enabled": False, "token": "lan-token"},
            pollIntervals={"claudeLimitsSeconds": 10 ** 9,
                           "ingestSeconds": 30, "liveTailSeconds": 30},
        )
        core = AgentCore(cfg, self.store,
                         [ClaudeProvider(cfg), CodexProvider(cfg)])
        server = AgentServer(core, token=TOKEN, port=0, collect=True)
        waits: list[float] = []
        orig_wait = server._wake.wait

        def counting_wait(timeout=None):
            if timeout is not None:
                waits.append(timeout)
            return orig_wait(timeout)

        server._wake.wait = counting_wait  # type: ignore[assignment]
        server.start()
        self.addCleanup(server.stop)
        time.sleep(1.2)
        server.stop()
        # deadline-sized sleeps (live/ingest 30 s): no 0.1 s polling
        self.assertLessEqual(len(waits), 4, waits)
        self.assertTrue(all(t > 0.15 for t in waits[1:]), waits)

if __name__ == "__main__":
    unittest.main()
