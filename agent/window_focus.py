"""Windows session-to-window resolver for "Open on PC" (+ process end for C9).

Two entry points, one resolver core:
  focus_session_window(session_record) - resolve + focus the hosting window.
  end_session_process(session_record)  - resolve + end ONLY that Claude Code
                                         process (graceful Ctrl+C first, then
                                         terminate that one process tree).
Accepts only a server-resolved session mapping (opaqueId, sourceId, cwd).
No caller-supplied PID, HWND, command, keystroke or title.

Resolution (bounded, no store/collector lock):
  1. exact session-id association in local Claude process/session metadata
  2. else unambiguous exact cwd association among Claude-like processes
     (/open only: focusing the wrong window is survivable)
  3. re-check process creation identity (PID reuse)
  4. walk ancestry to the hosting process
  5. enumerate visible top-level HWNDs for that host
  6. host family: conhost helper / WindowsTerminal / VS Code / Claude Desktop
Then restore (if minimized), take the foreground past the Win32 lock
(ASFW + AttachThreadInput + SetForegroundWindow + BringWindowToTop, one
synthetic Alt retry; see _try_foreground), verify foreground root HWND.

/end NEVER takes the plain cwd fallback (killing the wrong live session is
not survivable). Without a visible session id it accepts ONLY one process
whose creation time falls in a tight window before the session's startedAt
AND with no newer stored session on the same cwd. Anything else is
`no_process` ("Couldn't match <project>'s process safely; end it on the PC").
A session whose transcript went quiet past the work lease with no process
match is just marked ended in the store (mark_ended); nothing is killed.

Tab selection is omitted: no verified non-input mechanism
(ponytail: add when a host exposes a safe IPC/tab API).
"""

from __future__ import annotations

import ctypes
import subprocess
import sys
import time
from ctypes import wintypes
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Mapping, Protocol, Sequence

from agent.store import parse_rfc3339

# Error codes (bounded).
NO_PROCESS = "no_process"
AMBIGUOUS_WINDOW = "ambiguous_window"
WINDOW_GONE = "window_gone"
FOREGROUND_DENIED = "foreground_denied"
DESKTOP_APP_SESSION = "desktop_app_session"
HOST_PROCESS = "host_process"
TIMEOUT = "timeout"

# Lookup bounds — keep resolution cheap and predictable.
MAX_PROCESSES = 4096
MAX_WINDOWS = 4096
MAX_ANCESTRY = 32
MAX_CWD_CANDIDATES = 8
MAX_TREE = 256

# Graceful-end bounds (tests inject smaller values).
END_GRACE_SECONDS = 5.0
END_POLL_SECONDS = 0.05
# /end strict fallback (G1): the candidate process must have been created in
# the 10 s before the session's startedAt - the only accepted cwd-only match.
END_START_WINDOW_SECONDS = 10.0

_HOST_CONHOST = "conhost"
_HOST_WINDOWSTERMINAL = "windowsterminal"
_HOST_VSCODE = "vscode"
_HOST_CLAUDE_DESKTOP = "claude_desktop"


# ---------------------------------------------------------------------------
# records
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class ProcessInfo:
    pid: int
    name: str
    ppid: int = 0
    creation_time: float = 0.0  # Unix seconds (epoch); 0.0 = unknown
    command_line: str = ""
    cwd: str = ""
    # Values from process metadata that may embed a session id (env/cmdline).
    session_hints: tuple[str, ...] = ()


@dataclass(frozen=True)
class WindowInfo:
    hwnd: int
    pid: int
    title: str = ""
    visible: bool = True
    iconic: bool = False


@dataclass(frozen=True)
class FocusResult:
    focused: bool
    reason: str | None = None
    hwnd: int | None = None
    window_title: str = ""
    host: str = ""
    opaque_id: str = ""

    def to_wire(self) -> dict[str, Any]:
        """Contract-shaped body for POST /v1/sessions/{id}/open (HTTP layer maps)."""
        if self.focused:
            return {
                "focused": True,
                "windowTitle": self.window_title,
                "hwnd": self.hwnd,
                "host": self.host,
            }
        return {"focused": False, "reason": self.reason or NO_PROCESS}


@dataclass(frozen=True)
class EndResult:
    ended: bool
    reason: str | None = None
    host: str = ""
    opaque_id: str = ""
    pid: int | None = None
    # G1 stale cleanup: no process matched and the transcript went quiet past
    # the work lease. The caller marks the session ended in the store (the
    # tile goes away); nothing was killed.
    mark_ended: bool = False

    def to_wire(self) -> dict[str, Any]:
        """Contract-shaped body for POST /v1/sessions/{id}/end (HTTP layer maps)."""
        if self.ended:
            return {"ended": True}
        return {"ended": False, "reason": self.reason or NO_PROCESS}


class SystemProbe(Protocol):
    """OS surface used by the resolver; tests inject a fake."""

    def list_processes(self) -> Sequence[ProcessInfo]: ...

    def process_creation_time(self, pid: int) -> float | None: ...

    def process_alive(self, pid: int) -> bool: ...

    def list_windows(self) -> Sequence[WindowInfo]: ...

    def is_window_valid(self, hwnd: int) -> bool: ...

    def show_window(self, hwnd: int, *, restore: bool) -> None: ...

    # -- foreground-lock surface (V13) --------------------------------------
    def allow_set_foreground_window(self, pid: int) -> bool: ...

    def attach_thread_input(self) -> bool: ...

    def detach_thread_input(self) -> None: ...

    def set_foreground_window(self, hwnd: int) -> bool: ...

    def bring_window_to_top(self, hwnd: int) -> bool: ...

    def send_alt_key(self) -> None: ...

    def get_foreground_window(self) -> int: ...

    def get_root_window(self, hwnd: int) -> int: ...

    def conhost_console_window(self, pid: int) -> int | None: ...

    def has_strong_window_evidence(self, hwnd: int, source_id: str) -> bool: ...

    # -- end-only surface ----------------------------------------------------
    def send_console_ctrl(self, pid: int, *, break_: bool) -> bool: ...

    def terminate_process(self, pid: int) -> bool: ...


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------

def _cwd_key(path: Any) -> str:
    """Windows-exact cwd key: slashes unified, trailing sep dropped, casefold."""
    text = str(path or "").replace("/", "\\").rstrip("\\")
    return text.casefold()


def _exe_stem(name: str) -> str:
    n = str(name or "").strip().lower()
    if n.endswith(".exe"):
        n = n[:-4]
    return n


def _is_claude_like(proc: ProcessInfo) -> bool:
    stem = _exe_stem(proc.name)
    if "claude" in stem:
        return True
    # CLI often runs under node/bun/deno with claude on the command line.
    if stem.startswith(("node", "bun", "deno")) and "claude" in proc.command_line.lower():
        return True
    return False


def _session_hit(proc: ProcessInfo, source_id: str) -> bool:
    if not source_id:
        return False
    if source_id in (proc.command_line or ""):
        return True
    return any(source_id in hint for hint in proc.session_hints if hint)


def _classify_host(stem: str) -> str | None:
    s = _exe_stem(stem)
    if s == "conhost":
        return _HOST_CONHOST
    if s in ("windowsterminal", "openconsole", "wt"):
        return _HOST_WINDOWSTERMINAL
    if s in ("code", "code-insiders", "code-exploration"):
        return _HOST_VSCODE
    if s in ("claude", "claude-desktop"):
        return _HOST_CLAUDE_DESKTOP
    return None


def _ancestry(procs_by_pid: Mapping[int, ProcessInfo], leaf: ProcessInfo) -> list[ProcessInfo]:
    """Leaf -> root, cycle-safe, bounded by MAX_ANCESTRY."""
    chain: list[ProcessInfo] = [leaf]
    seen: set[int] = {leaf.pid}
    cur = leaf
    for _ in range(MAX_ANCESTRY - 1):
        parent = procs_by_pid.get(int(cur.ppid or 0))
        if parent is None or parent.pid in seen:
            break
        chain.append(parent)
        seen.add(parent.pid)
        cur = parent
    return chain


def _pick_visible_window(
    probe: SystemProbe,
    windows: Sequence[WindowInfo],
    source_id: str,
) -> int | str:
    """Single visible HWND, else strong evidence, else error code."""
    visible = [w for w in windows if w.visible]
    if not visible:
        return WINDOW_GONE
    if len(visible) == 1:
        return int(visible[0].hwnd)
    strong = [w for w in visible if probe.has_strong_window_evidence(int(w.hwnd), source_id)]
    # Project substring in a title is NOT enough (by design).
    if len(strong) == 1:
        return int(strong[0].hwnd)
    return AMBIGUOUS_WINDOW


def _windows_for_pid(all_windows: Sequence[WindowInfo], pid: int) -> list[WindowInfo]:
    return [w for w in all_windows if int(w.pid) == int(pid)]

def _foreground_root_matches(probe: SystemProbe, hwnd: int) -> bool:
    """True when the foreground root HWND is the target's root (post-focus check)."""
    actual = int(probe.get_foreground_window() or 0)
    if not actual or not probe.is_window_valid(actual):
        return False
    actual_root = int(probe.get_root_window(actual) or actual)
    target_root = int(probe.get_root_window(hwnd) or hwnd)
    return actual_root == target_root

def _activate_foreground(probe: SystemProbe, hwnd: int, pid: int) -> None:
    """V13 attempt 1: the standard foreground-lock workaround, one shot.

    AllowSetForegroundWindow (ASFW for the target), AttachThreadInput to the
    current foreground thread's input, SetForegroundWindow + BringWindowToTop,
    then detach - the detach ALWAYS runs, even when SetForegroundWindow fails
    mid-sequence.
    """
    probe.allow_set_foreground_window(pid)
    probe.attach_thread_input()
    try:
        probe.set_foreground_window(hwnd)
        probe.bring_window_to_top(hwnd)
    finally:
        probe.detach_thread_input()

def _try_foreground(probe: SystemProbe, hwnd: int, pid: int) -> bool:
    """V13: get past the Win32 foreground lock; at most two attempts.

    1. AllowSetForegroundWindow + AttachThreadInput + SetForegroundWindow +
       BringWindowToTop + detach.
    2. Still refused (foreground root unchanged): exactly ONE synthetic Alt
       key down/up (keybd_event VK_MENU), then retry SetForegroundWindow +
       BringWindowToTop once. No other input injection of any kind exists in
       this module (no mouse, no other keys, no clipboard).
    Returns True only when the verified foreground root is the target's root.
    """
    _activate_foreground(probe, hwnd, pid)
    if _foreground_root_matches(probe, hwnd):
        return True
    probe.send_alt_key()
    probe.set_foreground_window(hwnd)
    probe.bring_window_to_top(hwnd)
    return _foreground_root_matches(probe, hwnd)


# ---------------------------------------------------------------------------
# entry points
# ---------------------------------------------------------------------------

def _resolve_leaf(probe: SystemProbe, procs: Sequence[ProcessInfo],
                  source_id: str, cwd: str) -> ProcessInfo | str:
    """Shared resolver steps 1-3 (/open): the `claude`/`node` leaf.

    Exact session-id association first, then an unambiguous exact cwd
    association, then a process creation identity check (PID reuse). Returns
    the matched leaf process or a bounded error code. Used by
    focus_session_window; /end uses _resolve_end_leaf instead.
    """
    claude_like = [p for p in procs if _is_claude_like(p)]

    # Step 1: exact session-id association.
    matched, err = _match_by_session_id(claude_like, source_id, cwd)
    if err:
        return err
    if matched is None:
        # Step 2: unambiguous exact cwd association (open-only fallback).
        if not cwd:
            return NO_PROCESS
        key = _cwd_key(cwd)
        by_cwd = [
            p for p in claude_like
            if p.cwd and _cwd_key(p.cwd) == key
        ]
        if not by_cwd:
            return NO_PROCESS
        if len(by_cwd) > MAX_CWD_CANDIDATES:
            return AMBIGUOUS_WINDOW
        if len(by_cwd) > 1:
            return AMBIGUOUS_WINDOW
        matched = by_cwd[0]

    if matched is None:
        return NO_PROCESS

    # Step 3: process identity vs PID reuse / death.
    return _check_creation_identity(probe, matched)

def _match_by_session_id(claude_like: Sequence[ProcessInfo], source_id: str,
                         cwd: str) -> tuple[ProcessInfo | None, str | None]:
    """Step 1: exact session-id association -> (match, error).

    One hit wins; several hits are disambiguated by exact cwd, else
    AMBIGUOUS_WINDOW. (None, None) means the id is not visible on any process.
    """
    by_session = [p for p in claude_like if _session_hit(p, source_id)]
    if len(by_session) == 1:
        return by_session[0], None
    if len(by_session) > 1:
        cwd_hits = [
            p for p in by_session
            if cwd and _cwd_key(p.cwd) == _cwd_key(cwd)
        ]
        if len(cwd_hits) == 1:
            return cwd_hits[0], None
        return None, AMBIGUOUS_WINDOW
    return None, None

def session_process_alive(source_id: str, cwd: str,
                          *, probe: SystemProbe | None = None) -> bool:
    """V11: True only while the session's own Claude process is resolvable.

    The SAME resolver as Show on PC (`_resolve_leaf`: exact source-id match,
    then the unambiguous exact cwd, then the PID-reuse identity check). An
    error code - `no_process` included - means the session process is gone:
    its background items are not running. Injectable probe for tests.
    """
    if not source_id and not cwd:
        return False
    if probe is None:
        probe = _default_probe()
    procs = list(probe.list_processes())[:MAX_PROCESSES]
    return not isinstance(_resolve_leaf(probe, procs, source_id, cwd), str)

def _check_creation_identity(probe: SystemProbe,
                             matched: ProcessInfo) -> ProcessInfo | str:
    """Step 3: process identity vs PID reuse / death."""
    live_creation = probe.process_creation_time(int(matched.pid))
    if live_creation is None:
        return NO_PROCESS
    if matched.creation_time and live_creation != matched.creation_time:
        # PID was recycled: refuse to touch the impostor.
        return NO_PROCESS
    return matched

def _resolve_end_leaf(probe: SystemProbe, procs: Sequence[ProcessInfo],
                      source_id: str, cwd: str,
                      session: Mapping[str, Any]) -> ProcessInfo | str:
    """End-only resolver (G1): exact session id, else the strict window case.

    NEVER the plain cwd fallback. Without a visible session id the only
    accepted candidate is: exactly one exact-cwd Claude-like process, created
    within END_START_WINDOW_SECONDS before the session's startedAt, and no
    other stored session on the same cwd started newer than this one. Every
    other case is NO_PROCESS.
    """
    claude_like = [p for p in procs if _is_claude_like(p)]

    matched, err = _match_by_session_id(claude_like, source_id, cwd)
    if err:
        return err
    if matched is None:
        started = parse_rfc3339(session.get("startedAt"))
        if started is None or not cwd:
            return NO_PROCESS
        key = _cwd_key(cwd)
        by_cwd = [p for p in claude_like if p.cwd and _cwd_key(p.cwd) == key]
        if len(by_cwd) != 1:
            return NO_PROCESS
        cand = by_cwd[0]
        # Creation time within the 10 s BEFORE startedAt (no future slack:
        # the process writes the session's first transcript record).
        age = started.timestamp() - float(cand.creation_time or 0.0)
        if not (0.0 <= age <= END_START_WINDOW_SECONDS):
            return NO_PROCESS
        # No other stored session on this cwd may be newer (the single
        # process could be that session's).
        for other in session.get("otherSessions") or ():
            if not isinstance(other, Mapping):
                continue
            other_start = parse_rfc3339(
                other.get("startedAt") or other.get("lastActivityAt"))
            if other_start is not None and other_start > started:
                return NO_PROCESS
        matched = cand

    if matched is None:
        return NO_PROCESS
    return _check_creation_identity(probe, matched)

def _transcript_stale(session: Mapping[str, Any],
                      now: datetime | None = None) -> bool:
    """True when the transcript shows no activity for more than the work lease.

    Missing lease/activity evidence is NOT stale (no cleanup without proof).
    """
    try:
        lease = float(session.get("workLeaseSeconds") or 0.0)
    except (TypeError, ValueError):
        return False
    if lease <= 0:
        return False
    last = parse_rfc3339(session.get("lastActivityAt") or session.get("lastActivity"))
    if last is None:
        return False
    now = now or datetime.now(timezone.utc)
    return (now - last).total_seconds() > lease

def _host_of(probe: SystemProbe, by_pid: Mapping[int, ProcessInfo],
             matched: ProcessInfo) -> tuple[ProcessInfo, str, list[ProcessInfo]]:
    """Step 4: ancestry -> (host process, host family, full chain)."""
    # Prefer a real host ancestor (Terminal / VS Code / conhost) over the
    # leaf name: Claude Code CLI is also claude.exe but lives under a host.
    # OpenConsole is not the frame owner — keep walking for WindowsTerminal.exe.
    chain = _ancestry(by_pid, matched)
    host_proc = matched
    host_family: str | None = None
    for proc in chain:
        fam = _classify_host(proc.name)
        if fam == _HOST_VSCODE:
            host_proc, host_family = proc, fam
            break
        if fam == _HOST_WINDOWSTERMINAL:
            if _exe_stem(proc.name) in ("windowsterminal", "wt"):
                host_proc, host_family = proc, fam
                break
            if host_family is None:  # provisional OpenConsole; WT may be above
                host_proc, host_family = proc, fam
            continue
        if fam == _HOST_CONHOST:
            host_proc, host_family = proc, fam
            break
    if host_family is None:
        # No host ancestor: either Claude Desktop (owns its window on the leaf
        # itself) or a CLI on a classic console. An attached console window
        # (short-lived helper) tells the two apart.
        if _classify_host(matched.name) == _HOST_CLAUDE_DESKTOP:
            if probe.conhost_console_window(int(matched.pid)):
                host_proc, host_family = matched, _HOST_CONHOST
            else:
                host_proc, host_family = matched, _HOST_CLAUDE_DESKTOP
        else:
            # Classic console fallback (attached console, short-lived helper).
            host_proc, host_family = matched, _HOST_CONHOST
    return host_proc, host_family, chain

def _descendants(by_pid: Mapping[int, ProcessInfo],
                 root: ProcessInfo) -> list[ProcessInfo]:
    """All descendants of `root` (deepest first), cycle-safe, bounded."""
    children: dict[int, list[ProcessInfo]] = {}
    for p in by_pid.values():
        children.setdefault(int(p.ppid or 0), []).append(p)
    out: list[ProcessInfo] = []
    stack = list(children.get(int(root.pid), []))
    seen = {int(root.pid)}
    while stack and len(out) < MAX_TREE:
        proc = stack.pop()
        pid = int(proc.pid)
        if pid in seen:
            continue
        seen.add(pid)
        out.append(proc)
        stack.extend(children.get(pid, []))
    out.sort(key=lambda p: -len(_ancestry(by_pid, p)))  # deepest first
    return out

def focus_session_window(
    session: Mapping[str, Any],
    *,
    probe: SystemProbe | None = None,
) -> FocusResult:
    """Resolve and focus the top-level window hosting this Claude session.

    `session` must provide opaqueId / sourceId / cwd (server-resolved).
    Extra keys are ignored. Never takes PID/HWND/title/command from the caller.
    Bounded OS lookup; must run outside the collector/database lock.
    """
    if not isinstance(session, Mapping):
        return FocusResult(False, reason=NO_PROCESS)

    opaque_id = str(session.get("opaqueId") or "")
    source_id = str(session.get("sourceId") or "")
    cwd = str(session.get("cwd") or "")

    if probe is None:
        probe = _default_probe()

    if not source_id and not cwd:
        return FocusResult(False, reason=NO_PROCESS, opaque_id=opaque_id)

    # -- processes (bounded snapshot) ------------------------------------
    procs = list(probe.list_processes())[:MAX_PROCESSES]
    by_pid: dict[int, ProcessInfo] = {}
    for p in procs:
        try:
            by_pid[int(p.pid)] = p
        except (TypeError, ValueError):
            continue

    leaf = _resolve_leaf(probe, procs, source_id, cwd)
    if isinstance(leaf, str):
        return FocusResult(False, reason=leaf, opaque_id=opaque_id)
    matched = leaf

    host_proc, host_family, chain = _host_of(probe, by_pid, matched)

    # -- Step 5/6: windows for the host family ---------------------------
    all_windows = list(probe.list_windows())[:MAX_WINDOWS]
    target: int | str | None = None

    if host_family == _HOST_CONHOST:
        helper_hwnd = probe.conhost_console_window(int(host_proc.pid))
        if helper_hwnd:
            # Validate the helper HWND still exists among visible top-levels.
            matches = [
                w for w in all_windows
                if int(w.hwnd) == int(helper_hwnd) and w.visible
            ]
            if matches:
                target = int(helper_hwnd)
            else:
                # Helper HWND not in enum (console class may differ) — trust helper
                # only if still a valid window.
                target = int(helper_hwnd) if probe.is_window_valid(int(helper_hwnd)) else WINDOW_GONE
        if target is None:
            owned = _windows_for_pid(all_windows, int(host_proc.pid))
            # conhost may own the console window under its own pid.
            picked = _pick_visible_window(probe, owned, source_id)
            target = picked
    else:
        owned = _windows_for_pid(all_windows, int(host_proc.pid))
        if not owned and host_family == _HOST_WINDOWSTERMINAL:
            # Frame may sit on WT while host settled on OpenConsole (or vice versa).
            wt_pids = {
                int(p.pid) for p in chain
                if _classify_host(p.name) == _HOST_WINDOWSTERMINAL
            }
            wt_pids.add(int(matched.pid))
            owned = [w for w in all_windows if int(w.pid) in wt_pids]
        if not owned and host_family == _HOST_VSCODE:
            # Renderer/helper pids: any Code*.exe window from the chain.
            chain_pids = {int(p.pid) for p in chain}
            owned = [
                w for w in all_windows
                if int(w.pid) in chain_pids
                and _exe_stem(_pid_name(by_pid, int(w.pid))).startswith("code")
            ]
        if not owned and host_family == _HOST_CLAUDE_DESKTOP:
            # Helper/utility Claude.exe owns no window; the visible top-level
            # "Claude" window sits on the main app process. Tier 1: windows of
            # every claude/claude-desktop process in the ancestry chain (same
            # idea as the VS Code fallback above).
            chain_pids = {
                int(p.pid) for p in chain
                if _classify_host(p.name) == _HOST_CLAUDE_DESKTOP
            }
            owned = [w for w in all_windows if int(w.pid) in chain_pids]
            if not owned:
                # Tier 2: any Claude.exe / claude-desktop.exe process (same
                # image family as the host).
                # ponytail: name-stem only (differently-named helpers are the
                # ceiling); add ProcessInfo.exe_path (QueryFullProcessImageNameW)
                # + case-insensitive path match when that shows up.
                pool_pids = {
                    int(p.pid) for p in procs
                    if _exe_stem(p.name) in ("claude", "claude-desktop")
                }
                owned = [w for w in all_windows if int(w.pid) in pool_pids]
        target = _pick_visible_window(probe, owned, source_id)

    if isinstance(target, str):
        # Error code from _pick_visible_window / conhost path.
        return FocusResult(False, reason=target, opaque_id=opaque_id, host=host_family)
    if not target:
        return FocusResult(False, reason=WINDOW_GONE, opaque_id=opaque_id, host=host_family)

    hwnd = int(target)
    if not probe.is_window_valid(hwnd):
        return FocusResult(False, reason=WINDOW_GONE, opaque_id=opaque_id, host=host_family)

    title = ""
    for w in all_windows:
        if int(w.hwnd) == hwnd:
            title = str(w.title or "")
            break

    # Restore minimized window before activation.
    iconic = next((w.iconic for w in all_windows if int(w.hwnd) == hwnd), False)
    if iconic:
        probe.show_window(hwnd, restore=True)

    # Activate + verify actual foreground root HWND (V13: two attempts past
    # the Win32 foreground lock; see _try_foreground).
    target_pid = next(
        (int(w.pid) for w in all_windows if int(w.hwnd) == hwnd), 0)
    if not _try_foreground(probe, hwnd, target_pid):
        return FocusResult(
            False, reason=FOREGROUND_DENIED, hwnd=hwnd,
            window_title=title, host=host_family, opaque_id=opaque_id,
        )

    return FocusResult(
        True, reason=None, hwnd=hwnd, window_title=title,
        host=host_family, opaque_id=opaque_id,
    )

def end_session_process(
    session: Mapping[str, Any],
    *,
    probe: SystemProbe | None = None,
    grace_seconds: float = END_GRACE_SECONDS,
    poll_seconds: float = END_POLL_SECONDS,
) -> EndResult:
    """End ONLY the Claude Code process for this session (C9).

    /end resolver (G1): exact session-id association, else the strict
    started-at window case - NEVER the plain cwd fallback. Graceful first
    (Ctrl+C, then Ctrl+Break to its console), then terminate that one process
    tree (leaf + descendants). NEVER touches the terminal host (Windows
    Terminal / conhost / VS Code / Claude Desktop) or any process outside the
    tree. A desktop-app session with no killable CLI process is refused with
    `desktop_app_session`. No safe match + a transcript quiet past the work
    lease -> `no_process` with mark_ended=True (the caller drops the session
    from the store; nothing is killed).
    """
    if not isinstance(session, Mapping):
        return EndResult(False, reason=NO_PROCESS)

    opaque_id = str(session.get("opaqueId") or "")
    source_id = str(session.get("sourceId") or "")
    cwd = str(session.get("cwd") or "")

    if probe is None:
        probe = _default_probe()

    if not source_id and not cwd:
        return EndResult(False, reason=NO_PROCESS, opaque_id=opaque_id)

    procs = list(probe.list_processes())[:MAX_PROCESSES]
    by_pid: dict[int, ProcessInfo] = {}
    for p in procs:
        try:
            by_pid[int(p.pid)] = p
        except (TypeError, ValueError):
            continue

    leaf = _resolve_end_leaf(probe, procs, source_id, cwd, session)
    if isinstance(leaf, str):
        if leaf == NO_PROCESS and _transcript_stale(session):
            # Dead session: no safely matched process and no transcript
            # activity inside the work lease. Mark it ended in the store so
            # the tile goes away; kill nothing.
            return EndResult(False, reason=NO_PROCESS, mark_ended=True,
                             opaque_id=opaque_id)
        return EndResult(False, reason=leaf, opaque_id=opaque_id)
    _host_proc, host_family, _chain = _host_of(probe, by_pid, leaf)

    if host_family == _HOST_CLAUDE_DESKTOP:
        # Desktop-app (Code tab) session: the app IS the session process and
        # there is no killable CLI process under it.
        return EndResult(False, reason=DESKTOP_APP_SESSION,
                         host=host_family, opaque_id=opaque_id)

    tree = _descendants(by_pid, leaf)
    kill_set: list[ProcessInfo] = []
    for proc in [leaf, *tree]:
        stem = _exe_stem(proc.name)
        family = _classify_host(stem)
        if proc.pid == leaf.pid:
            # The leaf must be a claude/node CLI, never a terminal host.
            if family in (_HOST_CONHOST, _HOST_WINDOWSTERMINAL, _HOST_VSCODE):
                return EndResult(False, reason=HOST_PROCESS,
                                 host=host_family, opaque_id=opaque_id,
                                 pid=int(leaf.pid))
            kill_set.append(proc)
            continue
        if "claude" in stem or stem.startswith(("node", "bun", "deno")):
            kill_set.append(proc)  # nested CLI of this session's own tree
            continue
        # Terminal hosts (conhost of this very console included) are NEVER
        # terminated; a conhost dies on its own with the last console client.
        if family is not None:
            continue
        kill_set.append(proc)

    def alive() -> bool:
        # GetExitCodeProcess, not OpenProcess: a terminated process object
        # stays openable while referenced and would read as "alive".
        return probe.process_alive(int(leaf.pid))

    # Graceful first: Ctrl+C, then Ctrl+Break to the session's console.
    # (Tab/window close is omitted: no verified non-input tab mechanism —
    # closing a host window would take the host down with it.)
    started = time.monotonic()
    half = started + max(0.0, grace_seconds) / 2.0
    deadline = started + max(0.0, grace_seconds)
    probe.send_console_ctrl(int(leaf.pid), break_=False)
    while time.monotonic() < half:
        if not alive():
            return EndResult(True, host=host_family, opaque_id=opaque_id,
                             pid=int(leaf.pid))
        time.sleep(max(0.0, poll_seconds))
    if alive():
        probe.send_console_ctrl(int(leaf.pid), break_=True)
        while time.monotonic() < deadline:
            if not alive():
                return EndResult(True, host=host_family, opaque_id=opaque_id,
                                 pid=int(leaf.pid))
            time.sleep(max(0.0, poll_seconds))

    if not alive():
        return EndResult(True, host=host_family, opaque_id=opaque_id,
                         pid=int(leaf.pid))

    # Terminate that one process tree only (children before the leaf, each
    # kill identity-checked against PID reuse).
    for proc in reversed(kill_set):
        live = probe.process_creation_time(int(proc.pid))
        if live is None:
            continue  # already gone
        if proc.creation_time and live != proc.creation_time:
            continue  # PID recycled mid-flight: never touch the impostor
        probe.terminate_process(int(proc.pid))
    # TerminateProcess returns before the process object is gone: poll briefly.
    settle = time.monotonic() + max(0.2, min(2.0, poll_seconds * 40))
    while time.monotonic() < settle:
        if not alive():
            return EndResult(True, host=host_family, opaque_id=opaque_id,
                             pid=int(leaf.pid))
        time.sleep(max(0.0, poll_seconds))
    return EndResult(False, reason=TIMEOUT, host=host_family,
                     opaque_id=opaque_id, pid=int(leaf.pid))

def _pid_name(by_pid: Mapping[int, ProcessInfo], pid: int) -> str:
    proc = by_pid.get(int(pid))
    return proc.name if proc else ""


def _default_probe() -> SystemProbe:
    return _Win32Probe()


# ---------------------------------------------------------------------------
# real Win32 probe (lazy: tests always inject FakeProbe)
# ---------------------------------------------------------------------------

class _PROCESSENTRY32W(ctypes.Structure):
    _fields_ = [
        ("dwSize", wintypes.DWORD),
        ("cntUsage", wintypes.DWORD),
        ("th32ProcessID", wintypes.DWORD),
        ("th32DefaultHeapID", ctypes.POINTER(ctypes.c_ulong)),
        ("th32ModuleID", wintypes.DWORD),
        ("cntThreads", wintypes.DWORD),
        ("th32ParentProcessID", wintypes.DWORD),
        ("pcPriClassBase", ctypes.c_long),
        ("dwFlags", wintypes.DWORD),
        ("szExeFile", ctypes.c_wchar * 260),
    ]


_ENUM_WINDOWS_PROTOTYPE = ctypes.WINFUNCTYPE(
    wintypes.BOOL, wintypes.HWND, wintypes.LPARAM
)


class _Win32Probe:
    """ctypes SystemProbe. Best-effort; failures degrade to empty/None."""

    def __init__(self) -> None:
        if sys.platform != "win32":
            raise RuntimeError("window focus requires Windows")
        self._k32 = ctypes.windll.kernel32
        self._u32 = ctypes.windll.user32
        # 64-bit-safe signatures: default int conversion truncates pointers.
        self._k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL,
                                          wintypes.DWORD]
        self._k32.OpenProcess.restype = wintypes.HANDLE
        self._k32.ReadProcessMemory.argtypes = [
            wintypes.HANDLE, ctypes.c_void_p, ctypes.c_void_p,
            ctypes.c_size_t, ctypes.POINTER(ctypes.c_size_t),
        ]
        self._k32.ReadProcessMemory.restype = wintypes.BOOL
        self._k32.TerminateProcess.argtypes = [wintypes.HANDLE, wintypes.UINT]
        self._k32.TerminateProcess.restype = wintypes.BOOL
        self._k32.GetExitCodeProcess.argtypes = [
            wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
        self._k32.GetExitCodeProcess.restype = wintypes.BOOL
        self._attached_tid = 0  # V13: thread input pair for AttachThreadInput

    def list_processes(self) -> Sequence[ProcessInfo]:
        snap = self._k32.CreateToolhelp32Snapshot(0x00000002, 0)  # SNAPPROCESS
        if not snap or snap == ctypes.c_void_p(-1).value:
            return []
        out: list[ProcessInfo] = []
        try:
            entry = _PROCESSENTRY32W()
            entry.dwSize = ctypes.sizeof(_PROCESSENTRY32W)
            ok = self._k32.Process32FirstW(snap, ctypes.byref(entry))
            while ok and len(out) < MAX_PROCESSES:
                pid = int(entry.th32ProcessID)
                out.append(ProcessInfo(
                    pid=pid,
                    name=str(entry.szExeFile or ""),
                    ppid=int(entry.th32ParentProcessID),
                    creation_time=self.process_creation_time(pid) or 0.0,
                    command_line="",  # ponytail: PEB cmdline needs VM_READ; cwd path covers association
                    cwd=self._cwd(pid) or "",
                ))
                ok = self._k32.Process32NextW(snap, ctypes.byref(entry))
        finally:
            self._k32.CloseHandle(snap)
        return out

    def process_creation_time(self, pid: int) -> float | None:
        """Creation time as Unix seconds (None = dead/inaccessible)."""
        handle = self._k32.OpenProcess(0x1000, False, int(pid))  # QUERY_LIMITED
        if not handle:
            return None
        try:
            creation = wintypes.FILETIME()
            zero = wintypes.FILETIME()
            if not self._k32.GetProcessTimes(
                handle, ctypes.byref(creation), ctypes.byref(zero),
                ctypes.byref(zero), ctypes.byref(zero),
            ):
                return None
            filetime = creation.dwHighDateTime << 32 | creation.dwLowDateTime
            return filetime / 1e7 - 11644473600.0  # FILETIME -> Unix seconds
        finally:
            self._k32.CloseHandle(handle)

    def process_alive(self, pid: int) -> bool:
        handle = self._k32.OpenProcess(0x1000, False, int(pid))  # QUERY_LIMITED
        if not handle:
            return False
        try:
            code = wintypes.DWORD()
            ok = self._k32.GetExitCodeProcess(handle, ctypes.byref(code))
            return bool(ok) and int(code.value) == 259  # STILL_ACTIVE
        finally:
            self._k32.CloseHandle(handle)

    def _cwd(self, pid: int) -> str | None:
        """CurrentDirectory from remote PEB (x64 best-effort)."""
        if ctypes.sizeof(ctypes.c_void_p) != 8:
            return None  # ponytail: WOW64 PEB walk not implemented
        handle = self._k32.OpenProcess(0x1000 | 0x0010, False, int(pid))
        if not handle:
            return None
        try:
            pbi = ctypes.create_string_buffer(48)
            if ctypes.windll.ntdll.NtQueryInformationProcess(handle, 0, pbi, 48, None) != 0:
                return None
            peb_addr = int.from_bytes(pbi[8:16], "little")
            if not peb_addr:
                return None
            ptr_buf = ctypes.create_string_buffer(8)
            read = ctypes.c_size_t(0)
            if not self._k32.ReadProcessMemory(
                handle, peb_addr + 0x20, ptr_buf, 8, ctypes.byref(read)
            ):
                return None
            params_addr = int.from_bytes(ptr_buf.raw, "little")
            if not params_addr:
                return None
            # RTL_USER_PROCESS_PARAMETERS.CurrentDirectory.DosPath UNICODE_STRING @ 0x38 (x64)
            head = ctypes.create_string_buffer(0x50)
            if not self._k32.ReadProcessMemory(
                handle, params_addr, head, 0x50, ctypes.byref(read)
            ):
                return None
            length = int.from_bytes(head.raw[0x38:0x3A], "little")
            buf_addr = int.from_bytes(head.raw[0x40:0x48], "little")
            if length <= 0 or not buf_addr or length > 1024:
                return None
            path_buf = ctypes.create_string_buffer(length + 2)
            if not self._k32.ReadProcessMemory(
                handle, buf_addr, path_buf, length, ctypes.byref(read)
            ):
                return None
            return path_buf.raw[:length].decode("utf-16-le", errors="replace")
        except Exception:
            return None
        finally:
            self._k32.CloseHandle(handle)

    def list_windows(self) -> Sequence[WindowInfo]:
        out: list[WindowInfo] = []

        def cb(hwnd: int, _lparam: Any) -> bool:
            if len(out) >= MAX_WINDOWS:
                return False
            if not self._u32.IsWindow(hwnd):
                return True
            pid = wintypes.DWORD()
            self._u32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            buf = ctypes.create_unicode_buffer(512)
            self._u32.GetWindowTextW(int(hwnd), buf, 512)
            out.append(WindowInfo(
                hwnd=int(hwnd), pid=int(pid.value), title=buf.value,
                visible=bool(self._u32.IsWindowVisible(hwnd)),
                iconic=bool(self._u32.IsIconic(hwnd)),
            ))
            return True

        self._u32.EnumWindows(_ENUM_WINDOWS_PROTOTYPE(cb), 0)
        return out

    def is_window_valid(self, hwnd: int) -> bool:
        return bool(self._u32.IsWindow(int(hwnd)))

    def show_window(self, hwnd: int, *, restore: bool) -> None:
        if restore:
            self._u32.ShowWindow(int(hwnd), 9)  # SW_RESTORE

    def allow_set_foreground_window(self, pid: int) -> bool:
        # ASFW for the target: grant the window's process the foreground right.
        return bool(self._u32.AllowSetForegroundWindow(int(pid)))

    def attach_thread_input(self) -> bool:
        """Attach this thread's input to the current foreground thread's input."""
        fg = int(self._u32.GetForegroundWindow() or 0)
        tid = int(self._u32.GetWindowThreadProcessId(fg, None) or 0) if fg else 0
        if not tid:
            return False
        self._attached_tid = tid
        return bool(self._u32.AttachThreadInput(
            int(self._k32.GetCurrentThreadId()), tid, True))

    def detach_thread_input(self) -> None:
        tid = self._attached_tid
        self._attached_tid = 0
        if tid:
            self._u32.AttachThreadInput(
                int(self._k32.GetCurrentThreadId()), tid, False)

    def set_foreground_window(self, hwnd: int) -> bool:
        return bool(self._u32.SetForegroundWindow(int(hwnd)))

    def bring_window_to_top(self, hwnd: int) -> bool:
        return bool(self._u32.BringWindowToTop(int(hwnd)))

    def send_alt_key(self) -> None:
        """ONE synthetic Alt key down/up - the only input injection here (V13)."""
        self._u32.keybd_event(0x12, 0, 0, 0)        # VK_MENU down
        self._u32.keybd_event(0x12, 0, 0x0002, 0)   # KEYEVENTF_KEYUP

    def get_foreground_window(self) -> int:
        return int(self._u32.GetForegroundWindow() or 0)

    def get_root_window(self, hwnd: int) -> int:
        root = self._u32.GetAncestor(int(hwnd), 2)  # GA_ROOT
        return int(root or hwnd)

    def conhost_console_window(self, pid: int) -> int | None:
        """Short-lived helper: FreeConsole + AttachConsole(pid) + GetConsoleWindow."""
        helper = (
            "import ctypes,sys;k=ctypes.windll.kernel32;k.FreeConsole();"
            f"ok=k.AttachConsole({int(pid)});"
            "h=k.GetConsoleWindow() if ok else 0;"
            "sys.stdout.write(str(int(h or 0)))"
        )
        try:
            proc = subprocess.run(
                [sys.executable, "-c", helper],
                capture_output=True, text=True, timeout=2.0,
            )
        except (OSError, subprocess.TimeoutExpired):
            return None
        text = (proc.stdout or "").strip()
        return int(text) if text.isdigit() and int(text) else None

    def has_strong_window_evidence(self, hwnd: int, source_id: str) -> bool:
        # No verified non-input per-window session token on classic hosts.
        return False

    def send_console_ctrl(self, pid: int, *, break_: bool) -> bool:
        """Short-lived helper: attach to the target's console, send Ctrl+C/Break.

        The helper detaches from our console first, so the signal can never
        reach this process. Group 0 delivers to the target's console only.
        """
        event = 1 if break_ else 0  # CTRL_BREAK_EVENT / CTRL_C_EVENT
        helper = (
            "import ctypes,sys,time;k=ctypes.windll.kernel32;k.FreeConsole();"
            f"ok=k.AttachConsole({int(pid)});"
            "k.SetConsoleCtrlHandler(None, 1) if ok else None;"
            f"r=k.GenerateConsoleCtrlEvent({event}, 0) if ok else 0;"
            "time.sleep(0.3);sys.stdout.write(str(int(bool(r)) if ok else 0))"
        )
        try:
            proc = subprocess.run(
                [sys.executable, "-c", helper],
                capture_output=True, text=True, timeout=3.0,
            )
        except (OSError, subprocess.TimeoutExpired):
            return False
        text = (proc.stdout or "").strip()
        return text.endswith("1")

    def terminate_process(self, pid: int) -> bool:
        handle = self._k32.OpenProcess(0x0001, False, int(pid))  # TERMINATE
        if not handle:
            return False
        try:
            return bool(self._k32.TerminateProcess(handle, 1))
        finally:
            self._k32.CloseHandle(handle)


# ---------------------------------------------------------------------------
# wake the display (open / new): a sleeping monitor turns on, nothing raises
# ---------------------------------------------------------------------------

_ES_CONTINUOUS = 0x80000000
_ES_DISPLAY_REQUIRED = 0x00000002
_INPUT_MOUSE = 0
_MOUSEEVENTF_MOVE = 0x0001


class _MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class _INPUT(ctypes.Structure):
    class _U(ctypes.Union):
        _fields_ = [("mi", _MOUSEINPUT)]

    _anonymous_ = ("u",)
    _fields_ = [("type", wintypes.DWORD), ("u", _U)]


def _send_mouse_move(dx: int) -> None:
    inp = _INPUT()
    inp.type = _INPUT_MOUSE
    inp.mi.dx = dx
    inp.mi.dy = 0
    inp.mi.dwFlags = _MOUSEEVENTF_MOVE
    ctypes.windll.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(_INPUT))


def wake_display() -> None:
    """Ask Windows for the display and nudge the pointer by 0, +1, -1 px.

    Windows only; a no-op elsewhere. Never raises: a locked PC simply shows
    the lock screen, and any API failure is swallowed.
    """
    if sys.platform != "win32":
        return
    try:
        ctypes.windll.kernel32.SetThreadExecutionState(
            _ES_CONTINUOUS | _ES_DISPLAY_REQUIRED)
        _send_mouse_move(0)
        _send_mouse_move(1)
        _send_mouse_move(-1)
    except Exception:  # noqa: BLE001 - waking must never fail the request
        return
