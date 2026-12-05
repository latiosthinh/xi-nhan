"""window_focus: host families, ambiguity, PID reuse, gone window, foreground deny.

All OS calls go through an injected FakeProbe — no real Win32 in tests.
"""

from __future__ import annotations

import unittest
from datetime import datetime, timedelta, timezone
from typing import Any

from agent.store import rfc3339
from agent.window_focus import (
    AMBIGUOUS_WINDOW,
    DESKTOP_APP_SESSION,
    FOREGROUND_DENIED,
    HOST_PROCESS,
    NO_PROCESS,
    TIMEOUT,
    WINDOW_GONE,
    EndResult,
    FocusResult,
    ProcessInfo,
    WindowInfo,
    end_session_process,
    focus_session_window,
)

SESSION = {
    "opaqueId": "s-abcd1234",
    "sourceId": "sid-session-0001",
    "cwd": r"C:\work\sample",
}


class FakeProbe:
    """In-memory SystemProbe: processes, windows, foreground behaviour."""

    def __init__(self) -> None:
        self.processes: list[ProcessInfo] = []
        self.windows: list[WindowInfo] = []
        self.creation_live: dict[int, float] = {}  # pid -> live creation (None = dead)
        self.console_window: dict[int, int] = {}   # conhost helper pid -> hwnd
        self.strong_evidence: set[int] = set()
        # set_foreground outcomes
        self.set_fg_ok: dict[int, bool] = {}
        self.set_fg_script: list[bool] = []  # per-call outcomes, then set_fg_ok
        # V13 foreground-lock surface: recorded probe call order
        self.calls: list[str] = []
        self.allow_ok = True
        self.attach_ok = True
        # after successful SetForegroundWindow, what GetForegroundWindow returns
        self.fg_after: dict[int, int] = {}
        self.foreground = 0
        self.show_calls: list[tuple[int, bool]] = []
        self.set_fg_calls: list[int] = []
        self._valid: set[int] | None = None  # None = all windows in self.windows valid
        # end surface
        self.ctrl_calls: list[tuple[int, bool]] = []
        self.terminate_calls: list[int] = []
        self.die_on_ctrl: set[int] = set()       # dies on first Ctrl+C
        self.die_on_break: set[int] = set()      # dies on Ctrl+Break
        self.die_on_terminate: set[int] | None = None  # None = all terminate kills
        self.terminate_refused: set[int] = set()

    def add_process(self, **kw: Any) -> ProcessInfo:
        p = ProcessInfo(**kw)
        self.processes.append(p)
        self.creation_live.setdefault(p.pid, p.creation_time)
        return p

    def add_window(self, **kw: Any) -> WindowInfo:
        w = WindowInfo(**kw)
        self.windows.append(w)
        return w

    def kill_process(self, pid: int) -> None:
        self.processes = [p for p in self.processes if p.pid != pid]
        self.creation_live.pop(pid, None)

    def invalidate_window(self, hwnd: int) -> None:
        self.windows = [w for w in self.windows if w.hwnd != hwnd]
        self.console_window = {
            k: v for k, v in self.console_window.items() if v != hwnd
        }

    # -- SystemProbe ------------------------------------------------------
    def list_processes(self) -> list[ProcessInfo]:
        return list(self.processes)

    def process_creation_time(self, pid: int) -> float | None:
        # Only live-map PIDs: kill_process drops the entry (stale enum rows lie).
        return self.creation_live.get(pid)

    def process_alive(self, pid: int) -> bool:
        return int(pid) in self.creation_live

    def list_windows(self) -> list[WindowInfo]:
        return list(self.windows)

    def is_window_valid(self, hwnd: int) -> bool:
        return any(w.hwnd == hwnd for w in self.windows)

    def show_window(self, hwnd: int, *, restore: bool) -> None:
        self.show_calls.append((hwnd, restore))
        if restore:
            self.windows = [
                WindowInfo(hwnd=w.hwnd, pid=w.pid, title=w.title,
                           visible=w.visible, iconic=False)
                if w.hwnd == hwnd else w
                for w in self.windows
            ]

    def allow_set_foreground_window(self, pid: int) -> bool:
        self.calls.append("allow_set_foreground_window")
        return self.allow_ok

    def attach_thread_input(self) -> bool:
        self.calls.append("attach_thread_input")
        return self.attach_ok

    def detach_thread_input(self) -> None:
        self.calls.append("detach_thread_input")

    def set_foreground_window(self, hwnd: int) -> bool:
        self.calls.append("set_foreground_window")
        self.set_fg_calls.append(hwnd)
        if self.set_fg_script:
            ok = self.set_fg_script.pop(0)
        else:
            ok = self.set_fg_ok.get(hwnd, True)
        if ok:
            self.foreground = self.fg_after.get(hwnd, hwnd)
        return ok

    def bring_window_to_top(self, hwnd: int) -> bool:
        self.calls.append("bring_window_to_top")
        return True

    def send_alt_key(self) -> None:
        self.calls.append("send_alt_key")

    def get_foreground_window(self) -> int:
        return self.foreground

    def get_root_window(self, hwnd: int) -> int:
        return int(hwnd)

    def conhost_console_window(self, pid: int) -> int | None:
        return self.console_window.get(pid)

    def has_strong_window_evidence(self, hwnd: int, source_id: str) -> bool:
        return int(hwnd) in self.strong_evidence

    def send_console_ctrl(self, pid: int, *, break_: bool) -> bool:
        self.ctrl_calls.append((int(pid), bool(break_)))
        if break_ and int(pid) in self.die_on_break:
            self.kill_process(int(pid))
        if not break_ and int(pid) in self.die_on_ctrl:
            self.kill_process(int(pid))
        return True

    def terminate_process(self, pid: int) -> bool:
        self.terminate_calls.append(int(pid))
        if int(pid) in self.terminate_refused:
            return False
        if self.die_on_terminate is not None and int(pid) not in self.die_on_terminate:
            return False
        self.kill_process(int(pid))
        return True


def _result(res: FocusResult) -> FocusResult:
    assert isinstance(res, FocusResult)
    return res


class TestConhostFamily(unittest.TestCase):
    def test_conhost_helper_console_window_focused(self) -> None:
        probe = FakeProbe()
        # Classic console: claude under conhost (pid 50); helper returns HWND 900.
        probe.add_process(pid=50, name="conhost.exe", ppid=0, creation_time=10.0)
        probe.add_process(pid=101, name="claude.exe", ppid=50, creation_time=12.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=900, pid=50, title="Claude Code", visible=True)
        probe.console_window[50] = 900
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 900)
        self.assertEqual(res.host, "conhost")
        self.assertIn(900, probe.set_fg_calls)

    def test_conhost_no_helper_falls_back_to_owned_window(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=100, name="claude.exe", ppid=50,
                          creation_time=11.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=50, name="conhost.exe", ppid=0, creation_time=10.0)
        probe.add_window(hwnd=901, pid=50, title="Administrator: claude",
                         visible=True)
        # no helper entry -> owned window of host conhost
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 901)


class TestWindowsTerminalFamily(unittest.TestCase):
    def test_terminal_single_window(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=10, name="WindowsTerminal.exe", ppid=1,
                          creation_time=5.0)
        probe.add_process(pid=20, name="OpenConsole.exe", ppid=10,
                          creation_time=6.0)
        probe.add_process(pid=30, name="claude.exe", ppid=20,
                          creation_time=7.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=500, pid=10, title="claude — Windows Terminal",
                         visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 500)
        self.assertEqual(res.host, "windowsterminal")

    def test_multiple_terminal_windows_ambiguous(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=10, name="WindowsTerminal.exe", ppid=1,
                          creation_time=5.0)
        probe.add_process(pid=30, name="claude.exe", ppid=10,
                          creation_time=7.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        # Same WT process owns two top-level windows (multi-window mode).
        probe.add_window(hwnd=500, pid=10, title="Terminal A", visible=True)
        probe.add_window(hwnd=501, pid=10, title="Terminal B", visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, AMBIGUOUS_WINDOW)

    def test_multiple_terminal_windows_strong_evidence_picks_one(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=10, name="WindowsTerminal.exe", ppid=1,
                          creation_time=5.0)
        probe.add_process(pid=30, name="claude.exe", ppid=10,
                          creation_time=7.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=500, pid=10, title="Terminal A", visible=True)
        probe.add_window(hwnd=501, pid=10, title="Terminal B", visible=True)
        probe.strong_evidence.add(501)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 501)

    def test_project_subtitle_alone_is_insufficient(self) -> None:
        # Titles contain the project basename — still ambiguous without strong evidence.
        probe = FakeProbe()
        probe.add_process(pid=10, name="WindowsTerminal.exe", ppid=1,
                          creation_time=5.0)
        probe.add_process(pid=30, name="claude.exe", ppid=10,
                          creation_time=7.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=500, pid=10, title="Xperia — claude", visible=True)
        probe.add_window(hwnd=501, pid=10, title="Xperia — claude (2)",
                         visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, AMBIGUOUS_WINDOW)


class TestVSCodeFamily(unittest.TestCase):
    def test_vscode_main_window(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=40, name="Code.exe", ppid=1, creation_time=3.0)
        probe.add_process(pid=30, name="claude.exe", ppid=40,
                          creation_time=7.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=700, pid=40, title="Xperia — Visual Studio Code",
                         visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 700)
        self.assertEqual(res.host, "vscode")

    def test_vscode_two_windows_without_evidence_ambiguous(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=40, name="Code.exe", ppid=1, creation_time=3.0)
        probe.add_process(pid=30, name="claude.exe", ppid=40,
                          creation_time=7.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=700, pid=40, title="proj-a — VS Code",
                         visible=True)
        probe.add_window(hwnd=701, pid=40, title="proj-b — VS Code",
                         visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, AMBIGUOUS_WINDOW)


class TestClaudeDesktopFamily(unittest.TestCase):
    def test_claude_desktop_main_window(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=800, pid=90, title="Claude", visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 800)
        self.assertEqual(res.host, "claude_desktop")

    def test_claude_desktop_minimized_restored(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=800, pid=90, title="Claude", visible=True,
                         iconic=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertIn((800, True), probe.show_calls)
        # after restore, not iconic
        self.assertFalse(next(w for w in probe.windows if w.hwnd == 800).iconic)

    def test_helper_without_window_uses_chain_main_claude_window(self) -> None:
        # F6 core bug: matched helper Claude.exe owns no window; the visible
        # "Claude" window sits on the main Claude.exe above it in the chain.
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0)
        probe.add_process(pid=95, name="claude.exe", ppid=90,
                          creation_time=3.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=800, pid=90, title="Claude", visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 800)
        self.assertEqual(res.host, "claude_desktop")

    def test_helper_without_window_uses_other_claude_process_window(self) -> None:
        # Tier 2: no chain windows, but a second Claude.exe owns the window.
        probe = FakeProbe()
        probe.add_process(pid=95, name="claude.exe", ppid=1, creation_time=3.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=77, name="claude.exe", ppid=1, creation_time=4.0)
        probe.add_window(hwnd=801, pid=77, title="Claude", visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 801)
        self.assertEqual(res.host, "claude_desktop")

    def test_helper_without_any_claude_window_window_gone(self) -> None:
        # Both fallback tiers empty -> window_gone, not a crash.
        probe = FakeProbe()
        probe.add_process(pid=95, name="claude.exe", ppid=1, creation_time=3.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, WINDOW_GONE)
        self.assertEqual(res.host, "claude_desktop")

    def test_helper_fallback_minimized_window_restored(self) -> None:
        # Fallback pick honours the existing iconic restore path.
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0)
        probe.add_process(pid=95, name="claude.exe", ppid=90,
                          creation_time=3.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=800, pid=90, title="Claude", visible=True,
                         iconic=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 800)
        self.assertIn((800, True), probe.show_calls)


class TestSessionAndCwdMatching(unittest.TestCase):
    def test_session_id_beats_multiple_cwd_processes(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume OTHER")
        probe.add_process(pid=2, name="claude.exe", creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=10, pid=2, title="hit", visible=True)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 10)

    def test_two_same_cwd_candidates_ambiguous(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=SESSION["cwd"], command_line="claude")
        probe.add_process(pid=2, name="claude.exe", creation_time=2.0,
                          cwd=SESSION["cwd"], command_line="claude")
        probe.add_window(hwnd=10, pid=1, title="a", visible=True)
        probe.add_window(hwnd=11, pid=2, title="b", visible=True)
        res = _result(focus_session_window(
            {**SESSION, "sourceId": ""}, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, AMBIGUOUS_WINDOW)

    def test_no_process_when_cwd_matches_nothing(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=r"E:\other", command_line="claude")
        res = _result(focus_session_window(
            {**SESSION, "sourceId": ""}, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, NO_PROCESS)

    def test_exact_cwd_unique_match(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=SESSION["cwd"], command_line="claude")
        probe.add_process(pid=2, name="claude.exe", creation_time=2.0,
                          cwd=r"E:\other", command_line="claude")
        probe.add_window(hwnd=42, pid=1, title="only", visible=True)
        res = _result(focus_session_window(
            {**SESSION, "sourceId": ""}, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 42)

    def test_cwd_normalization_trailing_sep_and_case(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=r"c:\work\sample\\", command_line="claude")
        probe.add_window(hwnd=42, pid=1, title="t", visible=True)
        res = _result(focus_session_window(
            {**SESSION, "sourceId": ""}, probe=probe))
        self.assertTrue(res.focused, res)

    def test_rejects_mapping_without_ids(self) -> None:
        probe = FakeProbe()
        res = _result(focus_session_window({}, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, NO_PROCESS)

    def test_ignores_caller_supplied_pid_hwnd_title_keys(self) -> None:
        # Extra keys must not steer resolution: pid/hwnd point at a decoy.
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=99, name="notepad.exe", creation_time=9.0)
        probe.add_window(hwnd=10, pid=1, title="real", visible=True)
        probe.add_window(hwnd=99, pid=99, title="decoy", visible=True)
        res = _result(focus_session_window({
            **SESSION,
            "pid": 99, "hwnd": 99, "title": "decoy", "command": "evil",
            "keystrokes": "x",
        }, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 10)


class TestPidReuse(unittest.TestCase):
    def test_creation_time_mismatch_no_process(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=100.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=10, pid=1, title="old", visible=True)
        # PID recycled: live creation differs
        probe.creation_live[1] = 200.0
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, NO_PROCESS)
        self.assertEqual(probe.set_fg_calls, [])

    def test_process_died_between_enum_and_validate_no_process(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=100.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_window(hwnd=10, pid=1, title="x", visible=True)
        probe.kill_process(1)  # creation_live gone -> process_creation_time None
        # list still has stale entry? kill removes it — simulate stale list:
        probe.processes.append(ProcessInfo(
            pid=1, name="claude.exe", creation_time=100.0,
            cwd=SESSION["cwd"], command_line="claude --resume sid-session-0001",
        ))
        probe.creation_live.pop(1, None)
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, NO_PROCESS)


class TestVanishedTarget(unittest.TestCase):
    def test_window_gone_after_match(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        # host chain: claude under WT
        probe.processes[0] = ProcessInfo(
            pid=90, name="claude.exe", ppid=1, creation_time=2.0,
            cwd=SESSION["cwd"], command_line="claude --resume sid-session-0001",
        )
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        probe.invalidate_window(500)  # vanished before enum returns it
        # Enumerate empty: helper none, owned none
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, WINDOW_GONE)

    def test_invalid_hwnd_mid_flight_window_gone(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        # Window present in enum but IsWindow fails at validation time.
        original_valid = probe.is_window_valid

        def valid(hwnd: int) -> bool:
            if hwnd == 500 and 500 not in probe.set_fg_calls:
                # first check (pick) ok via list membership; after pick fails
                return False
            return original_valid(hwnd)

        # Simpler: window listed but is_window_valid always False for 500
        probe.is_window_valid = lambda hwnd: False  # type: ignore[method-assign]
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, WINDOW_GONE)


class TestForeground(unittest.TestCase):
    def _setup(self) -> tuple[FakeProbe, FocusResult]:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        return probe, probe  # placeholder

    def test_set_foreground_returns_false_denied(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        probe.set_fg_ok[500] = False
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, FOREGROUND_DENIED)

    def test_reported_success_wrong_foreground_denied(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        probe.add_window(hwnd=777, pid=999, title="other app", visible=True)
        # SetForegroundWindow returns True but OS leaves another window up.
        probe.set_fg_ok[500] = True
        probe.fg_after[500] = 777
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, FOREGROUND_DENIED)
        self.assertEqual(res.hwnd, 500)

    def test_success_verifies_matching_foreground(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        probe.set_fg_ok[500] = True
        probe.fg_after[500] = 500
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 500)
        self.assertEqual(res.window_title, "term")
        self.assertIsNone(res.reason)

    def test_wire_shape_success_and_failure(self) -> None:
        ok = FocusResult(True, hwnd=1, window_title="T", host="vscode")
        wire = ok.to_wire()
        self.assertTrue(wire["focused"])
        self.assertEqual(wire["windowTitle"], "T")
        bad = FocusResult(False, reason=NO_PROCESS)
        self.assertEqual(bad.to_wire(), {"focused": False, "reason": NO_PROCESS})


class TestForegroundLock(unittest.TestCase):
    """V13: the foreground-lock workaround, order pinned via the fake probe."""

    _ORDER_ALL_FAIL = [
        "allow_set_foreground_window",
        "attach_thread_input", "set_foreground_window",
        "bring_window_to_top", "detach_thread_input",
        "send_alt_key",
        "set_foreground_window", "bring_window_to_top",
    ]

    def _setup(self) -> tuple[FakeProbe, int]:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=1, name="WindowsTerminal.exe", creation_time=1.0)
        probe.add_window(hwnd=500, pid=1, title="term", visible=True)
        return probe, 500

    def test_attempt_order_attach_set_bring_detach_then_alt_then_denied(self) -> None:
        probe, hwnd = self._setup()
        probe.set_fg_ok[hwnd] = False
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, FOREGROUND_DENIED)
        self.assertEqual(probe.calls, self._ORDER_ALL_FAIL)

    def test_detach_runs_even_when_set_fails_mid_sequence(self) -> None:
        probe, hwnd = self._setup()
        probe.set_fg_ok[hwnd] = False
        focus_session_window(SESSION, probe=probe)
        # detach follows the failed set inside attempt 1
        self.assertEqual(probe.calls[:5], [
            "allow_set_foreground_window",
            "attach_thread_input", "set_foreground_window",
            "bring_window_to_top", "detach_thread_input"])
        self.assertEqual(probe.calls[5], "send_alt_key")

    def test_alt_down_up_once_then_second_attempt_only(self) -> None:
        probe, hwnd = self._setup()
        probe.set_fg_ok[hwnd] = False
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertEqual(res.reason, FOREGROUND_DENIED)
        self.assertEqual(probe.calls.count("send_alt_key"), 1)  # ONE Alt
        self.assertEqual(probe.calls.count("set_foreground_window"), 2)
        self.assertEqual(probe.calls.count("bring_window_to_top"), 2)
        self.assertEqual(probe.calls.count("attach_thread_input"), 1)
        self.assertEqual(probe.calls.count("detach_thread_input"), 1)

    def test_second_attempt_after_alt_succeeds(self) -> None:
        probe, hwnd = self._setup()
        probe.set_fg_script = [False, True]
        probe.fg_after[hwnd] = hwnd
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(res.hwnd, 500)
        self.assertIsNone(res.reason)
        self.assertEqual(probe.calls, self._ORDER_ALL_FAIL)

    def test_first_attempt_success_never_sends_alt(self) -> None:
        probe, hwnd = self._setup()
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertTrue(res.focused, res)
        self.assertEqual(probe.calls, [
            "allow_set_foreground_window",
            "attach_thread_input", "set_foreground_window",
            "bring_window_to_top", "detach_thread_input"])
        self.assertNotIn("send_alt_key", probe.calls)

    def test_everything_fails_denied_and_nothing_else_called(self) -> None:
        probe, hwnd = self._setup()
        probe.set_fg_ok[hwnd] = False
        probe.set_fg_script = [False, False]
        res = _result(focus_session_window(SESSION, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, FOREGROUND_DENIED)
        self.assertEqual(res.hwnd, 500)
        self.assertEqual(probe.calls, self._ORDER_ALL_FAIL)
        # no other side effects of any kind (no ctrl, no terminate, no restore)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])
        self.assertEqual(probe.show_calls, [])

class TestBoundsAndSecurity(unittest.TestCase):
    def test_signature_has_no_pid_hwnd_command_params(self) -> None:
        import inspect
        from agent.window_focus import focus_session_window as fn
        params = set(inspect.signature(fn).parameters)
        self.assertEqual(params & {"pid", "hwnd", "command", "keystroke",
                                   "title", "window_title"}, set())
        self.assertIn("session", params)
        self.assertIn("probe", params)

    def test_many_cwd_hits_beyond_cap_ambiguous(self) -> None:
        probe = FakeProbe()
        for i in range(10):  # > MAX_CWD_CANDIDATES
            probe.add_process(pid=100 + i, name="claude.exe",
                              creation_time=float(i), cwd=SESSION["cwd"],
                              command_line="claude")
        res = _result(focus_session_window(
            {**SESSION, "sourceId": ""}, probe=probe))
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, AMBIGUOUS_WINDOW)

    def test_non_mapping_session_rejected(self) -> None:
        probe = FakeProbe()
        res = _result(focus_session_window("not-a-map", probe=probe))  # type: ignore[arg-type]
        self.assertFalse(res.focused)
        self.assertEqual(res.reason, NO_PROCESS)


def _end(res: EndResult) -> EndResult:
    assert isinstance(res, EndResult)
    return res

def _end_run(probe: FakeProbe, session: dict[str, Any] | None = None,
             **kw: Any) -> EndResult:
    kw.setdefault("grace_seconds", 0.05)
    kw.setdefault("poll_seconds", 0.005)
    return _end(end_session_process(session or SESSION, probe=probe, **kw))

class TestEndProcessTree(unittest.TestCase):
    """end_session_process: kills the leaf tree only, never the terminal host."""

    def test_ends_leaf_tree_never_the_windows_terminal_host(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=10, name="WindowsTerminal.exe", ppid=1,
                          creation_time=1.0)
        probe.add_process(pid=20, name="OpenConsole.exe", ppid=10,
                          creation_time=2.0)
        probe.add_process(pid=25, name="pwsh.exe", ppid=20, creation_time=3.0)
        probe.add_process(pid=30, name="claude.exe", ppid=25,
                          creation_time=4.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=31, name="node.exe", ppid=30, creation_time=5.0,
                          command_line="claude subagent")
        res = _end_run(probe)
        self.assertTrue(res.ended)
        self.assertEqual(res.host, "windowsterminal")
        # leaf + its descendant, deepest first; the host tree survives
        self.assertEqual(sorted(probe.terminate_calls), [30, 31])
        self.assertEqual(probe.terminate_calls[0], 31)
        for host_pid in (10, 20, 25):
            self.assertNotIn(host_pid, probe.terminate_calls)
            self.assertIsNotNone(probe.process_creation_time(host_pid))

    def test_ends_leaf_under_conhost_never_the_host(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=50, name="conhost.exe", ppid=0, creation_time=10.0)
        probe.add_process(pid=101, name="claude.exe", ppid=50, creation_time=12.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        res = _end_run(probe)
        self.assertTrue(res.ended)
        self.assertEqual(res.host, "conhost")
        self.assertEqual(probe.terminate_calls, [101])
        self.assertNotIn(50, probe.terminate_calls)

    def test_classic_console_leaf_without_host_ancestor_is_killable(self) -> None:
        # claude.exe in a classic console: conhost is NOT a parent, the
        # attached console window (helper) distinguishes it from the desktop.
        probe = FakeProbe()
        probe.add_process(pid=101, name="claude.exe", ppid=0, creation_time=12.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.console_window[101] = 900
        probe.add_window(hwnd=900, pid=50, title="claude", visible=True)
        res = _end_run(probe)
        self.assertTrue(res.ended)
        self.assertEqual(res.host, "conhost")
        self.assertEqual(probe.terminate_calls, [101])

    def test_vscode_terminal_host_survives(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=40, name="Code.exe", ppid=1, creation_time=3.0)
        probe.add_process(pid=30, name="claude.exe", ppid=40,
                          creation_time=4.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        res = _end_run(probe)
        self.assertTrue(res.ended)
        self.assertEqual(res.host, "vscode")
        self.assertEqual(probe.terminate_calls, [30])
        self.assertIsNotNone(probe.process_creation_time(40))

    def test_desktop_app_session_refused_without_touching_anything(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=90, name="claude.exe", ppid=1, creation_time=2.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        res = _end_run(probe)
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, DESKTOP_APP_SESSION)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])
        self.assertIsNotNone(probe.process_creation_time(90))

    def test_host_inside_kill_set_is_never_terminated(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=30, name="claude.exe", ppid=1,
                          creation_time=4.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.console_window[30] = 900  # killable CLI (classic console)
        probe.add_process(pid=31, name="conhost.exe", ppid=30,
                          creation_time=5.0)  # this console's host: untouchable
        res = _end_run(probe)
        self.assertTrue(res.ended)
        self.assertEqual(probe.terminate_calls, [30])  # conhost skipped
        self.assertIsNotNone(probe.process_creation_time(31))

    def test_pid_reuse_no_process_nothing_killed(self) -> None:
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=100.0,
                          cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.creation_live[1] = 200.0  # recycled PID
        res = _end_run(probe)
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])

    def test_no_match_no_process(self) -> None:
        res = _end_run(FakeProbe())
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)

    def test_two_same_cwd_processes_no_id_never_kill(self) -> None:
        # G1: no session id anywhere and two same-cwd processes - /end must
        # never take the plain cwd fallback (nothing is touched).
        probe = FakeProbe()
        probe.add_process(pid=1, name="claude.exe", creation_time=1.0,
                          cwd=SESSION["cwd"], command_line="claude")
        probe.add_process(pid=2, name="claude.exe", creation_time=2.0,
                          cwd=SESSION["cwd"], command_line="claude")
        res = _end_run(probe)
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])

class TestEndGraceful(unittest.TestCase):
    """Ctrl+C first, Ctrl+Break, then terminate that one tree."""

    def _cli(self, probe: FakeProbe, pid: int = 30) -> None:
        probe.add_process(pid=pid, name="claude.exe", ppid=1,
                          creation_time=4.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.console_window[pid] = 900  # classic console: killable CLI

    def test_ctrl_c_ends_without_terminate(self) -> None:
        probe = FakeProbe()
        self._cli(probe)
        probe.die_on_ctrl.add(30)
        res = _end_run(probe, grace_seconds=0.5)
        self.assertTrue(res.ended)
        self.assertEqual(probe.ctrl_calls, [(30, False)])
        self.assertEqual(probe.terminate_calls, [])

    def test_ctrl_c_then_break_then_terminate(self) -> None:
        probe = FakeProbe()
        self._cli(probe)
        res = _end_run(probe, grace_seconds=0.05)
        self.assertTrue(res.ended)
        self.assertEqual(probe.ctrl_calls, [(30, False), (30, True)])
        self.assertEqual(probe.terminate_calls, [30])

    def test_break_ends_before_terminate(self) -> None:
        probe = FakeProbe()
        self._cli(probe)
        probe.die_on_break.add(30)
        res = _end_run(probe, grace_seconds=0.2)
        self.assertTrue(res.ended)
        self.assertEqual(probe.ctrl_calls, [(30, False), (30, True)])
        self.assertEqual(probe.terminate_calls, [])

    def test_terminate_refused_reports_timeout(self) -> None:
        probe = FakeProbe()
        self._cli(probe)
        probe.terminate_refused.add(30)
        res = _end_run(probe, grace_seconds=0.02)
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, TIMEOUT)
        self.assertEqual(probe.terminate_calls, [30])  # it tried, once per pid

class TestEndStrictResolution(unittest.TestCase):
    """G1: /end requires an exact session-id association, else the strict
    started-at window. It NEVER takes the plain cwd fallback."""

    @staticmethod
    def _session(started: datetime, *, last: datetime | None = None,
                 others: list[dict[str, Any]] | None = None) -> dict[str, Any]:
        return {
            **SESSION,
            "startedAt": rfc3339(started),
            "lastActivityAt": rfc3339(last or started),
            "workLeaseSeconds": 60.0,
            "otherSessions": others or [],
        }

    def test_old_dead_session_never_takes_the_live_same_cwd_process(self) -> None:
        # An old session's process is gone; a DIFFERENT live claude happens to
        # run in the same cwd. Ending the old session must not touch it.
        now = datetime.now(timezone.utc)
        started = now - timedelta(days=2)
        probe = FakeProbe()
        probe.add_process(pid=30, name="claude.exe", ppid=1,
                          creation_time=(now - timedelta(hours=1)).timestamp(),
                          cwd=SESSION["cwd"], command_line="claude")
        res = _end_run(probe, session=self._session(
            started, last=started + timedelta(seconds=30)))
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])
        # stale transcript + no safe match: the caller drops the tile only
        self.assertTrue(res.mark_ended)

    def test_pid_reuse_outside_the_window_no_process(self) -> None:
        # The id-carrying process is gone; a recycled PID sits in the same cwd
        # with a creation time outside the 10 s window -> never touched.
        now = datetime.now(timezone.utc)
        started = now - timedelta(seconds=10)
        probe = FakeProbe()
        probe.add_process(pid=7, name="claude.exe", ppid=1,
                          creation_time=(started - timedelta(hours=1)).timestamp(),
                          cwd=SESSION["cwd"], command_line="claude")
        res = _end_run(probe, session=self._session(started))
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])
        self.assertFalse(res.mark_ended)  # fresh session: no silent cleanup

    def test_two_sessions_same_cwd_never_kill_when_ambiguous(self) -> None:
        # One process in the shared cwd, created inside OUR start window, but
        # a newer session on the same cwd exists: it could be that session's.
        now = datetime.now(timezone.utc)
        started = now - timedelta(hours=1)
        probe = FakeProbe()
        probe.add_process(pid=30, name="claude.exe", ppid=1,
                          creation_time=(started - timedelta(seconds=3)).timestamp(),
                          cwd=SESSION["cwd"], command_line="claude")
        newer = [{
            "opaqueId": "s-ffffffff", "provider": "claude",
            "startedAt": rfc3339(started + timedelta(minutes=5)),
            "lastActivityAt": rfc3339(now),
        }]
        res = _end_run(probe, session=self._session(started, others=newer))
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)
        self.assertEqual(probe.ctrl_calls, [])
        self.assertEqual(probe.terminate_calls, [])

    def test_exact_session_id_match_ends_only_that_tree(self) -> None:
        # Happy path: the session id is on the command line -> exactly that
        # process tree ends, never the terminal host.
        probe = FakeProbe()
        probe.add_process(pid=10, name="WindowsTerminal.exe", ppid=1,
                          creation_time=1.0)
        probe.add_process(pid=20, name="OpenConsole.exe", ppid=10,
                          creation_time=2.0)
        probe.add_process(pid=30, name="claude.exe", ppid=20,
                          creation_time=3.0, cwd=SESSION["cwd"],
                          command_line="claude --resume sid-session-0001")
        probe.add_process(pid=31, name="node.exe", ppid=30, creation_time=4.0,
                          command_line="claude subagent")
        res = _end_run(probe)
        self.assertTrue(res.ended)
        self.assertEqual(sorted(probe.terminate_calls), [30, 31])
        for host_pid in (10, 20):
            self.assertNotIn(host_pid, probe.terminate_calls)
            self.assertIsNotNone(probe.process_creation_time(host_pid))

    def test_strict_window_match_is_accepted(self) -> None:
        # No id on the process, but: unique cwd match, created 3 s before
        # startedAt, no newer sibling -> that IS the session's process.
        now = datetime.now(timezone.utc)
        started = now - timedelta(seconds=10)
        probe = FakeProbe()
        probe.add_process(pid=30, name="claude.exe", ppid=1,
                          creation_time=(started - timedelta(seconds=3)).timestamp(),
                          cwd=SESSION["cwd"], command_line="claude")
        probe.console_window[30] = 900  # killable CLI
        res = _end_run(probe, session=self._session(started))
        self.assertTrue(res.ended)
        self.assertEqual(probe.terminate_calls, [30])

class TestEndBoundsAndSecurity(unittest.TestCase):
    def test_signature_has_no_pid_hwnd_command_params(self) -> None:
        import inspect
        params = set(inspect.signature(end_session_process).parameters)
        self.assertEqual(params & {"pid", "hwnd", "command", "keystroke",
                                   "title", "window_title"}, set())
        self.assertIn("session", params)
        self.assertIn("probe", params)

    def test_wire_shape_success_and_failure(self) -> None:
        ok = EndResult(True, host="windowsterminal", pid=30)
        self.assertEqual(ok.to_wire(), {"ended": True})
        bad = EndResult(False, reason=DESKTOP_APP_SESSION)
        self.assertEqual(bad.to_wire(),
                         {"ended": False, "reason": DESKTOP_APP_SESSION})

    def test_non_mapping_session_rejected(self) -> None:
        res = _end(end_session_process("not-a-map", probe=FakeProbe()))  # type: ignore[arg-type]
        self.assertFalse(res.ended)
        self.assertEqual(res.reason, NO_PROCESS)

if __name__ == "__main__":
    unittest.main()
