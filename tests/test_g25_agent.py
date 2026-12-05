"""G25: demo snapshots are marked so the app never caches them.

`AgentCore.assemble()` carries `"demo": True` in demo mode and omits the flag
otherwise (same for the HTTP `/v1/snapshot` body).
"""

from __future__ import annotations

import json
import ssl
import tempfile
import unittest
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

from agent.providers.claude import ClaudeProvider
from agent.providers.codex import CodexProvider
from agent.providers.demo import DemoScenario, build_demo_providers
from agent.server import AgentCore, AgentServer
from agent.store import Store

from tests.helpers import make_config, seed_limits_attempt

TOKEN = "g25-test-token"

class DemoFlagTests(unittest.TestCase):
    def _demo_core(self) -> AgentCore:
        store = Store(":memory:")
        self.addCleanup(store.close)
        cfg = make_config(pairingToken=TOKEN, lan={"enabled": False})
        t0 = datetime.now(timezone.utc).replace(microsecond=0)
        scenario = DemoScenario(cfg, "default")
        scenario.seed(store, t0)
        return AgentCore(
            cfg, store,
            build_demo_providers(cfg, store=store, scenario=scenario),
            demo=True)

    def _normal_core(self) -> AgentCore:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        (root / "projects").mkdir()
        (root / "sessions").mkdir()
        store = Store(root / "state.db")
        self.addCleanup(store.close)
        seed_limits_attempt(store, datetime.now(timezone.utc))
        cfg = make_config(
            paths={"claudeLogRoot": str(root / "projects"),
                   "codexSessionsRoot": str(root / "sessions"),
                   "store": str(root / "state.db")},
            pairingToken=TOKEN,
            lan={"enabled": False, "token": "lan-token"},
            pollIntervals={"claudeLimitsSeconds": 10 ** 9})
        return AgentCore(cfg, store, [ClaudeProvider(cfg), CodexProvider(cfg)])

    def _snapshot_body(self, core: AgentCore) -> dict:
        server = AgentServer(core, token=TOKEN, port=0, collect=False)
        server.start()
        self.addCleanup(server.stop)
        req = urllib.request.Request(
            f"https://127.0.0.1:{server.port}/v1/snapshot",
            headers={"Authorization": f"Bearer {TOKEN}"})
        ctx = ssl.create_default_context()  # loopback is TLS (R4)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        with urllib.request.urlopen(req, timeout=5, context=ctx) as resp:
            return json.loads(resp.read())

    def test_demo_snapshot_body_has_demo_true(self) -> None:
        snap = self._demo_core().assemble()
        self.assertIs(snap["demo"], True)

    def test_normal_snapshot_body_has_no_demo_flag(self) -> None:
        snap = self._normal_core().assemble()
        self.assertNotIn("demo", snap)

    def test_demo_server_snapshot_body_has_demo_true(self) -> None:
        body = self._snapshot_body(self._demo_core())
        self.assertIs(body["demo"], True)

    def test_normal_server_snapshot_body_has_no_demo_flag(self) -> None:
        body = self._snapshot_body(self._normal_core())
        self.assertNotIn("demo", body)

if __name__ == "__main__":
    unittest.main()
