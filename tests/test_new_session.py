"""POST /v1/sessions/{opaqueId}/new (contract v1) and the wake step on /open.

The launcher (`agent.server._launch_detached`) and the shutil.which lookups are
mocked: no test starts a real terminal or claude. The display wake is a no-op
via tests/conftest.py unless a test patches it again.
"""

from __future__ import annotations

import json
import os
from typing import Any
from unittest import mock

import agent.server as server_mod
from agent.providers.base import opaque_session_id
from agent.server import AgentServer
from agent.window_focus import FocusResult
from tests.test_server import TOKEN, CoreCase, http_call

WT = "C:/Program Files/WindowsApps/wt.exe"
CLAUDE = "C:/Users/x/.local/bin/claude.exe"


def _which(wt: bool, claude: bool = True):
    def lookup(name: str, *_a: Any, **_k: Any) -> str | None:
        if name == "wt.exe":
            return WT if wt else None
        if name == "claude":
            return CLAUDE if claude else None
        return None
    return lookup


class _NewCase(CoreCase):
    """Loopback server with one live Claude session whose cwd is a real folder."""

    def setUp(self) -> None:
        super().setUp()
        server_mod._new_last.clear()
        self.core = self.make_core()
        code, _ = self.core.process_hook(
            {"eventId": "e-new", "sessionId": "sid-new", "state": "working",
             "project": "proj"}, remote="127.0.0.1")
        self.assertEqual(code, 200)
        self.core.detect_changes()
        self.opaque = opaque_session_id("sid-new")
        self.cwd = str(self.root / "proj")
        os.makedirs(self.cwd, exist_ok=True)
        self._set_cwd(self.cwd)

        self.launch = self._patch(server_mod, "_launch_detached")
        self.which = self._patch(server_mod.shutil, "which",
                                 side_effect=_which(wt=False))
        self.server = AgentServer(
            self.core, token=TOKEN, port=0, collect=False,
            open_resolver=lambda _f: FocusResult(True, hwnd=1, window_title="t",
                                                 host="conhost"),
            open_timeout=2.0)
        self.server.start()
        self.addCleanup(self.server.stop)
        self.base = f"https://127.0.0.1:{self.server.port}"
        self.url = f"{self.base}/v1/sessions/{self.opaque}/new"

    def _patch(self, target: Any, name: str, **kw: Any) -> mock.MagicMock:
        patcher = mock.patch.object(target, name, **kw)
        self.addCleanup(patcher.stop)
        return patcher.start()

    def _set_cwd(self, cwd: str) -> None:
        self.store.conn.execute(
            "UPDATE sessions SET cwd = ? WHERE provider = 'claude' AND opaque_id = ?",
            (cwd, self.opaque))
        self.store.conn.commit()

    def _post(self, url: str | None = None,
              token: str | None = TOKEN) -> tuple[int, Any]:
        code, raw = http_call(url or self.url, token=token, method="POST")
        return code, json.loads(raw) if raw else {}


class TestNewEndpoint(_NewCase):

    def test_happy_path_cmd_fallback_uses_server_cwd_and_hi(self) -> None:
        code, body = self._post()
        self.assertEqual(code, 200)
        self.assertEqual(body, {"started": True, "project": "proj"})
        self.launch.assert_called_once()
        argv, cwd = self.launch.call_args.args
        self.assertIsInstance(argv, list)
        self.assertEqual(argv, ["cmd.exe", "/c", "start", "", "/D", self.cwd,
                                "cmd.exe", "/k", "claude", "hi"])
        self.assertEqual(cwd, self.cwd)

    def test_happy_path_windows_terminal_when_wt_on_path(self) -> None:
        self.which.side_effect = _which(wt=True)
        code, body = self._post()
        self.assertEqual(code, 200)
        argv, cwd = self.launch.call_args.args
        self.assertEqual(argv, [WT, "-d", self.cwd, "claude", "hi"])
        self.assertEqual(cwd, self.cwd)

    def test_request_body_is_rejected_before_any_launch(self) -> None:
        # No path, command or prompt may come from the phone.
        code, _ = http_call(self.url, token=TOKEN, method="POST",
                            body={"cwd": "C:/Windows", "prompt": "rm -rf"})
        self.assertEqual(code, 400)
        self.launch.assert_not_called()

    def test_unknown_session_is_session_gone(self) -> None:
        url = f"{self.base}/v1/sessions/s-00000000/new"
        code, body = self._post(url)
        self.assertEqual(code, 404)
        self.assertEqual(body, {"started": False, "reason": "session_gone"})
        self.launch.assert_not_called()

    def test_malformed_id_is_session_gone(self) -> None:
        code, body = self._post(f"{self.base}/v1/sessions/junk/new")
        self.assertEqual(code, 404)
        self.assertEqual(body["reason"], "session_gone")
        self.launch.assert_not_called()

    def test_missing_folder_is_no_folder(self) -> None:
        self._set_cwd(str(self.root / "gone"))
        code, body = self._post()
        self.assertEqual(code, 409)
        self.assertEqual(body, {"started": False, "reason": "no_folder"})
        self.launch.assert_not_called()

    def test_empty_cwd_is_no_folder(self) -> None:
        self._set_cwd("")
        code, body = self._post()
        self.assertEqual((code, body["reason"]), (409, "no_folder"))
        self.launch.assert_not_called()

    def test_cmd_fallback_refuses_cmd_metacharacters(self) -> None:
        odd = str(self.root / "a&b")
        os.makedirs(odd, exist_ok=True)
        self._set_cwd(odd)
        code, body = self._post()
        self.assertEqual((code, body["reason"]), (409, "no_folder"))
        self.launch.assert_not_called()

    def test_no_claude_on_path(self) -> None:
        self.which.side_effect = _which(wt=False, claude=False)
        code, body = self._post()
        self.assertEqual(code, 409)
        self.assertEqual(body, {"started": False, "reason": "no_claude"})
        self.launch.assert_not_called()

    def test_second_new_within_ten_seconds_is_too_soon(self) -> None:
        self.assertEqual(self._post()[0], 200)
        code, body = self._post()
        self.assertEqual(code, 409)
        self.assertEqual(body, {"started": False, "reason": "too_soon"})
        self.assertEqual(self.launch.call_count, 1)

    def test_demo_answers_without_launching(self) -> None:
        self.core.demo = True
        code, body = self._post()
        self.assertEqual(code, 200)
        self.assertEqual(body, {"demo": True, "started": False})
        self.launch.assert_not_called()

    def test_auth_required(self) -> None:
        code, _ = self._post(token=None)
        self.assertEqual(code, 401)
        code, _ = self._post(token="wrong")
        self.assertEqual(code, 401)
        self.launch.assert_not_called()

    def test_launch_failure_is_500_internal(self) -> None:
        self.launch.side_effect = OSError("boom")
        code, body = self._post()
        self.assertEqual(code, 500)
        self.assertEqual(body, {"error": "internal"})

    def test_get_is_method_not_allowed(self) -> None:
        code, body = http_call(self.url, token=TOKEN)
        self.assertEqual(code, 405)


class TestWakeStep(_NewCase):

    def test_wake_runs_on_open_and_new_not_on_demo_or_unknown(self) -> None:
        with mock.patch("agent.window_focus.wake_display") as wake:
            open_url = f"{self.base}/v1/sessions/{self.opaque}/open"
            self.assertEqual(http_call(open_url, token=TOKEN, method="POST")[0], 200)
            self.assertEqual(wake.call_count, 1)
            self.assertEqual(self._post()[0], 200)
            self.assertEqual(wake.call_count, 2)
            http_call(f"{self.base}/v1/sessions/s-00000000/new",
                      token=TOKEN, method="POST")
            self.assertEqual(wake.call_count, 2)
            self.core.demo = True
            self._post()
            self.assertEqual(wake.call_count, 2)

    def test_wake_failure_never_fails_open(self) -> None:
        with mock.patch("agent.window_focus.wake_display",
                        side_effect=RuntimeError("no display")):
            open_url = f"{self.base}/v1/sessions/{self.opaque}/open"
            code, body = http_call(open_url, token=TOKEN, method="POST")
            self.assertEqual(code, 200)


class _FakePeers:
    """Stands in for PeerHub: records the forwarded call, answers 200."""

    def __init__(self) -> None:
        self.calls: list[tuple[str, str, str]] = []

    def start(self, on_change: Any = None) -> None:
        return None

    def stop(self) -> None:
        return None

    def revision(self) -> int:
        return 0

    def view(self, snap: dict[str, Any]) -> dict[str, Any]:
        return snap

    def forward(self, peer: str, action: str, sid: str) -> tuple[int, dict[str, Any]]:
        self.calls.append((peer, action, sid))
        return 200, {"started": True, "project": "remote"}


class TestPeerForwardNew(_NewCase):

    def test_new_on_peer_route_is_forwarded_unchanged(self) -> None:
        peers = _FakePeers()
        server = AgentServer(self.core, token=TOKEN, port=0, collect=False,
                             peer_hub=peers)  # type: ignore[arg-type]
        server.start()
        self.addCleanup(server.stop)
        url = (f"https://127.0.0.1:{server.port}"
               f"/v1/sessions/p~laptop~{self.opaque}/new")
        code, raw = http_call(url, token=TOKEN, method="POST")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(raw), {"started": True, "project": "remote"})
        self.assertEqual(peers.calls, [("laptop", "new", self.opaque)])
        self.launch.assert_not_called()
