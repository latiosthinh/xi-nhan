"""Keep `adb reverse tcp:<port> tcp:<port>` alive across unplug/replug.

Logs mapping state transitions only (missing -> applied -> present ...);
never raises on adb failures (missing binary, device gone, timeouts).
"""

from __future__ import annotations

import logging
import os
import subprocess
import threading
import time
from typing import Any, Callable

log = logging.getLogger("agent.usb")

ADB_DEFAULT = r"C:\platform-tools\adb.exe"
# R6: healthy-check bound for the <= 10 s recovery budget (worst case = loss
# right after a healthy check, clock starts at MAPPING LOSS):
#   detect   <= 5 s  (one full healthy wait, this constant)
#   re-apply  ~2 s  (ensure_reverse_once: apply + verify list)
#   app reconn ~2 s  (phone/app re-auth once the map is back)
#   total     ~9 s  <= 10 s. Lowering this constant tightens detection only.
CHECK_INTERVAL_SECONDS = 5.0
# G25: when the mapping is missing/failed/unavailable, re-check fast so a
# unplug/replug recovers the reverse map within seconds, not the healthy wait.
RETRY_INTERVAL_SECONDS = 2.0
# V7: ONE deadline bounds a whole recovery attempt (list -> re-apply ->
# verify). Each adb command is capped by the REMAINING budget, never a fresh
# 10 s, so one slow-but-successful list cannot push the attempt past this
# gate. Exhausted budget stops the attempt; the next cycle retries.
RECOVERY_BUDGET_SECONDS = 10.0

Runner = Callable[..., Any]  # subprocess.run-compatible


def adb_path_default() -> str:
    env = os.environ.get("XPX_ADB")
    if env:
        return env
    return ADB_DEFAULT


def serial_default() -> str:
    """XINHAN_ADB_SERIAL env, else "" (= auto: the single attached device)."""
    return os.environ.get("XINHAN_ADB_SERIAL") or ""


def _single_device(listing: str) -> str:
    """The one `adb devices` entry in state `device`, else "" (logged)."""
    found: list[str] = []
    for line in listing.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            found.append(parts[0])
    found = list(dict.fromkeys(found))
    if len(found) == 1:
        return found[0]
    if not found:
        log.error("no adb device in state 'device'; connect one device or "
                  "set XINHAN_ADB_SERIAL or pass a serial")
    else:
        log.error("several adb devices (%d); set XINHAN_ADB_SERIAL or pass "
                  "a serial to pick one", len(found))
    return ""


def resolve_serial(runner: Runner = subprocess.run,
                   adb_path: str | None = None,
                   timeout: float = 5.0) -> str:
    """Serial of the single attached adb device, else "" (logged, never raises)."""
    ran = _run(runner, [adb_path or adb_path_default(), "devices"], timeout)
    if ran is None:
        log.error("adb devices unavailable; set XINHAN_ADB_SERIAL or pass "
                  "a serial")
        return ""
    code, stdout = ran
    if code != 0:
        log.error("adb devices failed (exit %s); set XINHAN_ADB_SERIAL or "
                  "pass a serial", code)
        return ""
    return _single_device(stdout)


def is_reversed(listing: str | None, port: int) -> bool:
    """True when `adb reverse --list` already maps tcp:<port> -> tcp:<port>."""
    if not listing:
        return False
    needle = f"tcp:{port} tcp:{port}"
    return any(needle in line for line in listing.splitlines())


def _run(runner: Runner, cmd: list[str], timeout: float) -> tuple[int, str] | None:
    """Run adb bounded by `timeout`; None = launch failure or timeout."""
    try:
        proc = runner(cmd, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.SubprocessError):
        return None
    return int(getattr(proc, "returncode", 1)), (getattr(proc, "stdout", "") or "")


def ensure_reverse_once(port: int, *, adb_path: str | None = None,
                        serial: str | None = None,
                        runner: Runner = subprocess.run,
                        budget: float = RECOVERY_BUDGET_SECONDS,
                        now: Callable[[], float] = time.monotonic) -> str:
    """One check+apply pass, bounded by ONE deadline of `budget` seconds.

    Every adb command runs with timeout = deadline - now (the remaining
    budget), never a fresh per-command timeout. When the budget is
    exhausted the attempt stops ('failed'); the next cycle retries.

    Returns the mapping state: 'present' (already), 'applied' (re-just applied),
    'failed' (no device serial resolvable, adb ran but reverse did not stick,
    or budget exhausted), 'unavailable' (no adb / command timed out).
    """
    adb = adb_path or adb_path_default()
    sn = serial or serial_default()
    deadline = now() + budget

    def step(cmd: list[str]) -> tuple[int, str] | None | bool:
        """Bounded adb call; False = no budget left to even start it."""
        remaining = deadline - now()
        if remaining <= 0:
            return False
        return _run(runner, cmd, remaining)

    if not sn:
        # No explicit/env serial: use the single attached device, else skip
        # the reverse mapping entirely (logged, never raised).
        remaining = deadline - now()
        if remaining <= 0:
            return "failed"
        sn = resolve_serial(runner, adb_path=adb, timeout=remaining)
        if not sn:
            return "failed"

    listed = step([adb, "-s", sn, "reverse", "--list"])
    if listed is False:
        return "failed"
    if listed is None:
        return "unavailable"
    code, stdout = listed
    if code != 0:
        return "failed"
    if is_reversed(stdout, port):
        return "present"

    applied = step([adb, "-s", sn, "reverse", f"tcp:{port}", f"tcp:{port}"])
    if applied is False:
        return "failed"
    if applied is None:
        return "unavailable"
    if applied[0] != 0:
        return "failed"

    check = step([adb, "-s", sn, "reverse", "--list"])
    if check is False:
        return "failed"
    if check is None:
        return "unavailable"
    if check[0] == 0 and is_reversed(check[1], port):
        return "applied"
    return "failed"


def usb_loop(stop: threading.Event, *, port: int, adb_path: str | None = None,
             serial: str | None = None, interval: float = CHECK_INTERVAL_SECONDS,
             retry_interval: float = RETRY_INTERVAL_SECONDS,
             budget: float = RECOVERY_BUDGET_SECONDS,
             runner: Runner = subprocess.run) -> None:
    """Background loop: poll ~every interval, re-apply when the map is missing.

    Adaptive pacing per iteration (G25): healthy mapping ('applied'/'present')
    -> wait `interval` (bounded by CHECK_INTERVAL_SECONDS for the R6 10 s
    budget); missing/failed/unavailable -> wait `retry_interval` so recovery
    lands within a few seconds. Each recovery attempt itself is bounded by
    ONE deadline of `budget` seconds (V7); when it runs out, the next
    iteration retries.
    """
    state = ""
    while not stop.is_set():
        try:
            new_state = ensure_reverse_once(port, adb_path=adb_path,
                                            serial=serial, runner=runner,
                                            budget=budget)
        except Exception:
            new_state = "failed"
        if new_state != state:
            # Only state transitions are logged: never command lines or paths.
            log.info("adb reverse tcp:%s state=%s -> %s",
                     port, state or "unknown", new_state)
            state = new_state
        delay = interval if state in ("present", "applied") else retry_interval
        stop.wait(delay)
    log.info("adb reverse supervisor stopped")
