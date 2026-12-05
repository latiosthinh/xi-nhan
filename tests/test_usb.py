"""usb: adb reverse keep-alive — applied, re-applied when missing, absent tolerated."""

from __future__ import annotations

import subprocess
import threading
import unittest
from typing import Any

from agent import usb


class FakeProc:
    def __init__(self, returncode: int = 0, stdout: str = "", stderr: str = "") -> None:
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


def make_runner(list_outputs: list[str] | None = None, apply_code: int = 0,
                devices: list[str] | None = None):
    """Scripted adb: `devices` lists `devices`, --list pops from list_outputs
    (last repeats); apply uses apply_code."""
    calls: list[list[str]] = []

    def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
        calls.append(list(cmd))
        if cmd[1:] == ["devices"]:
            out = "List of devices attached\n" + "".join(
                f"{d} device\n" for d in (devices if devices is not None
                                         else ["TESTSERIAL01"]))
            return FakeProc(0, out)
        if "--list" in cmd:
            outs = list_outputs if list_outputs is not None else [""]
            out = outs.pop(0) if len(outs) > 1 else outs[0]
            return FakeProc(0, out)
        return FakeProc(apply_code, "")

    runner.calls = calls  # type: ignore[attr-defined]
    return runner


class TestIsReversed(unittest.TestCase):
    def test_parses_adb_list_output(self) -> None:
        listing = ("TESTSERIAL01 tcp:8765 tcp:8765\n"
                   "TESTSERIAL01 tcp:9000 tcp:9000\n")
        self.assertTrue(usb.is_reversed(listing, 8765))
        self.assertTrue(usb.is_reversed(listing, 9000))
        self.assertFalse(usb.is_reversed(listing, 8766))
        # Mismatched remote port is not the mapping we keep alive.
        self.assertFalse(usb.is_reversed("S tcp:9000 tcp:9001\n", 9000))

    def test_empty_and_none(self) -> None:
        self.assertFalse(usb.is_reversed("", 8765))
        self.assertFalse(usb.is_reversed(None, 8765))


class TestEnsureOnce(unittest.TestCase):
    def test_applies_when_missing(self) -> None:
        # list empty -> apply -> verify list shows the mapping
        runner = make_runner(list_outputs=["", "TESTSERIAL01 tcp:8765 tcp:8765"])
        state = usb.ensure_reverse_once(8765, adb_path="adb.exe",
                                        serial="SER123", runner=runner)
        self.assertEqual(state, "applied")
        cmds = runner.calls  # type: ignore[attr-defined]
        self.assertEqual(len(cmds), 3)
        self.assertEqual(cmds[0], ["adb.exe", "-s", "SER123", "reverse", "--list"])
        self.assertEqual(cmds[1], ["adb.exe", "-s", "SER123", "reverse",
                                   "tcp:8765", "tcp:8765"])
        self.assertEqual(cmds[2], ["adb.exe", "-s", "SER123", "reverse", "--list"])

    def test_present_no_apply(self) -> None:
        runner = make_runner(list_outputs=["X tcp:8765 tcp:8765"])
        state = usb.ensure_reverse_once(8765, adb_path="adb.exe",
                                        serial="S", runner=runner)
        self.assertEqual(state, "present")
        self.assertEqual(len(runner.calls), 1)  # type: ignore[attr-defined]
        self.assertIn("--list", runner.calls[0])  # type: ignore[attr-defined]

    def test_reapplied_when_missing_again(self) -> None:
        # 1st pass: missing -> applied. 2nd pass: mapping gone (replug) -> applied.
        runner = make_runner(list_outputs=[
            "", "S tcp:8765 tcp:8765",   # pass 1: apply + verify
            "", "S tcp:8765 tcp:8765",   # pass 2: gone -> apply + verify
        ])
        first = usb.ensure_reverse_once(8765, adb_path="a", serial="S", runner=runner)
        second = usb.ensure_reverse_once(8765, adb_path="a", serial="S", runner=runner)
        self.assertEqual(first, "applied")
        self.assertEqual(second, "applied")
        apply_calls = [c for c in runner.calls  # type: ignore[attr-defined]
                       if "tcp:8765" in c and "--list" not in c]
        self.assertEqual(len(apply_calls), 2)

    def test_adb_absent_tolerated(self) -> None:
        def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
            raise FileNotFoundError("adb.exe not found")

        state = usb.ensure_reverse_once(8765, adb_path=r"C:\missing\adb.exe",
                                        serial="S", runner=runner)
        self.assertEqual(state, "unavailable")

    def test_adb_error_code_failed(self) -> None:
        runner = make_runner(list_outputs=[""], apply_code=1)
        state = usb.ensure_reverse_once(8765, adb_path="a", serial="S",
                                        runner=runner)
        self.assertEqual(state, "failed")

    def test_defaults_from_env(self) -> None:
        import os
        old_serial = os.environ.get("XINHAN_ADB_SERIAL")
        old_adb = os.environ.get("XPX_ADB")
        os.environ["XINHAN_ADB_SERIAL"] = "ENV-SERIAL"
        os.environ["XPX_ADB"] = "env-adb.exe"

        def restore() -> None:
            for key, val in (("XINHAN_ADB_SERIAL", old_serial),
                             ("XPX_ADB", old_adb)):
                if val is None:
                    os.environ.pop(key, None)
                else:
                    os.environ[key] = val

        self.addCleanup(restore)
        self.assertEqual(usb.serial_default(), "ENV-SERIAL")
        self.assertEqual(usb.adb_path_default(), "env-adb.exe")
        runner = make_runner(list_outputs=["X tcp:1 tcp:1"])
        usb.ensure_reverse_once(8765, runner=runner)
        self.assertEqual(runner.calls[0][:3], ["env-adb.exe", "-s", "ENV-SERIAL"])  # type: ignore[attr-defined]

    def test_serial_default_empty_without_env(self) -> None:
        import os
        old = os.environ.pop("XINHAN_ADB_SERIAL", None)

        def restore() -> None:
            if old is not None:
                os.environ["XINHAN_ADB_SERIAL"] = old

        self.addCleanup(restore)
        self.assertEqual(usb.serial_default(), "")


class TestSerialAutoSelect(unittest.TestCase):
    """No serial anywhere: the single adb device is used; 0 or several skip."""

    def setUp(self) -> None:
        import os
        self._old = os.environ.pop("XINHAN_ADB_SERIAL", None)
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        import os
        if self._old is None:
            os.environ.pop("XINHAN_ADB_SERIAL", None)
        else:
            os.environ["XINHAN_ADB_SERIAL"] = self._old

    def test_single_device_is_used_when_no_serial_given(self) -> None:
        runner = make_runner(
            list_outputs=["", "TESTSERIAL01 tcp:8765 tcp:8765"],
            devices=["TESTSERIAL01"])
        state = usb.ensure_reverse_once(8765, adb_path="adb.exe", runner=runner)
        self.assertEqual(state, "applied")
        self.assertEqual(runner.calls[0], ["adb.exe", "devices"])  # type: ignore[attr-defined]
        self.assertEqual(runner.calls[1][:3],  # type: ignore[attr-defined]
                         ["adb.exe", "-s", "TESTSERIAL01"])

    def test_zero_devices_skips_reverse_with_clear_error(self) -> None:
        runner = make_runner(devices=[])
        with self.assertLogs("agent.usb", level="ERROR") as cm:
            state = usb.ensure_reverse_once(8765, adb_path="adb.exe",
                                            runner=runner)
        self.assertEqual(state, "failed")
        self.assertTrue(all("reverse" not in c for c in runner.calls),  # type: ignore[attr-defined]
                        "reverse must be skipped with no device")
        self.assertIn("no adb device", "\n".join(cm.output))
        self.assertIn("XINHAN_ADB_SERIAL", "\n".join(cm.output))

    def test_several_devices_skip_reverse_naming_the_fix(self) -> None:
        runner = make_runner(devices=["TESTSERIAL01", "TESTSERIAL02"])
        with self.assertLogs("agent.usb", level="ERROR") as cm:
            state = usb.ensure_reverse_once(8765, adb_path="adb.exe",
                                            runner=runner)
        self.assertEqual(state, "failed")
        self.assertTrue(all("reverse" not in c for c in runner.calls),  # type: ignore[attr-defined]
                        "reverse must be skipped with ambiguous devices")
        joined = "\n".join(cm.output)
        self.assertIn("several adb devices", joined)
        self.assertIn("XINHAN_ADB_SERIAL", joined)
        self.assertIn("pass a serial", joined)

    def test_resolve_serial_never_raises_when_adb_missing(self) -> None:
        def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
            raise FileNotFoundError("adb.exe not found")

        with self.assertLogs("agent.usb", level="ERROR"):
            self.assertEqual(usb.resolve_serial(runner, adb_path="x"), "")


class TestUsbLoop(unittest.TestCase):
    def test_loop_survives_adb_errors_and_reapplies(self) -> None:
        stop = threading.Event()
        calls: list[list[str]] = []
        state = {"n": 0}

        def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
            calls.append(list(cmd))
            state["n"] += 1
            if state["n"] == 1:
                raise FileNotFoundError("no adb")
            if "--list" in cmd:
                # First list call per pass: missing. Verify call: present.
                prior_lists = sum(1 for c in calls if "--list" in c)
                out = "S tcp:8765 tcp:8765" if prior_lists % 2 == 0 else ""
                return FakeProc(0, out)
            return FakeProc(0, "")

        t = threading.Thread(target=usb.usb_loop, kwargs={
            "stop": stop, "port": 8765, "adb_path": "adb.exe", "serial": "S",
            "interval": 0.01, "retry_interval": 0.01, "runner": runner,
        }, daemon=True)
        t.start()
        for _ in range(100):
            if state["n"] >= 6:
                break
            stop.wait(0.01)
        stop.set()
        t.join(timeout=2.0)
        self.assertFalse(t.is_alive(), "usb_loop must exit when stop is set")
        self.assertGreaterEqual(state["n"], 6, "loop kept retrying after errors")
        apply_calls = [c for c in calls if "--list" not in c]
        self.assertGreaterEqual(len(apply_calls), 1)


class FakeStop:
    """Event stand-in: records requested waits, self-stops after N of them."""

    def __init__(self, after: int) -> None:
        self.waits: list[float] = []
        self._after = after
        self._set = False

    def is_set(self) -> bool:
        return self._set

    def wait(self, timeout: float | None = None) -> bool:
        self.waits.append(float(timeout or 0.0))
        if len(self.waits) >= self._after:
            self._set = True
        return self._set

    def set(self) -> None:
        self._set = True

class TestAdaptiveInterval(unittest.TestCase):
    def test_missing_mapping_fast_retry_recovery_within_iterations(self) -> None:
        # pass 1: missing, apply does not stick -> 'failed'  -> fast retry
        # pass 2: missing, apply sticks         -> 'applied' -> healthy
        # pass 3: already mapped                -> 'present' -> healthy
        calls: list[list[str]] = []
        lists = ["", "", "", "S tcp:8765 tcp:8765", "S tcp:8765 tcp:8765"]

        def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
            calls.append(list(cmd))
            if "--list" in cmd:
                out = lists.pop(0) if lists else "S tcp:8765 tcp:8765"
                return FakeProc(0, out)
            return FakeProc(0, "")

        stop = FakeStop(after=3)
        usb.usb_loop(stop, port=8765, adb_path="a", serial="S", runner=runner)
        # missing/failed state retries every RETRY_INTERVAL_SECONDS (2 s),
        # healthy states settle back to CHECK_INTERVAL_SECONDS (30 s)
        self.assertEqual(stop.waits, [usb.RETRY_INTERVAL_SECONDS,
                                      usb.CHECK_INTERVAL_SECONDS,
                                      usb.CHECK_INTERVAL_SECONDS])
        self.assertEqual(usb.RETRY_INTERVAL_SECONDS, 2.0)
        # recovery re-applies within a few iterations (2 applies in 3 passes)
        apply_calls = [c for c in calls if "--list" not in c]
        self.assertEqual(len(apply_calls), 2)
        self.assertLessEqual(len(calls), 10)


class TestRecoveryBudget(unittest.TestCase):
    """R6: worst-case recovery from MAPPING LOSS must fit in 10 s.

    Clock starts at the loss. Worst case is a loss right after a healthy
    check: detection alone costs one full healthy wait.
    """

    DETECT_ALLOWANCE = 5.0    # one healthy wait (usb.CHECK_INTERVAL_SECONDS)
    APPLY_ALLOWANCE = 2.0     # ensure_reverse_once: apply + verify list
    RECONNECT_ALLOWANCE = 2.0 # phone/app re-auth once the map is back
    BUDGET = 10.0

    def test_healthy_interval_keeps_worst_case_within_budget(self) -> None:
        worst_case = (usb.CHECK_INTERVAL_SECONDS + self.APPLY_ALLOWANCE
                      + self.RECONNECT_ALLOWANCE)
        self.assertLessEqual(worst_case, self.BUDGET)
        # The healthy wait is the detection term of the derivation.
        self.assertLessEqual(usb.CHECK_INTERVAL_SECONDS, self.DETECT_ALLOWANCE)
        # Broken-state retry stays fast (2 s) and fits the same budget when the
        # device is back only after the loss.
        self.assertLessEqual(usb.RETRY_INTERVAL_SECONDS, self.APPLY_ALLOWANCE)

    def test_loop_waits_follow_the_budget_terms(self) -> None:
        # Loss right after a healthy check: pass 1 sees the map ('present',
        # healthy wait = bounded CHECK_INTERVAL_SECONDS); pass 2 detects the
        # loss and re-applies it ('applied'); pass 3 confirms ('present').
        lists = ["S tcp:8765 tcp:8765", "", "S tcp:8765 tcp:8765",
                 "S tcp:8765 tcp:8765"]
        calls: list[list[str]] = []

        def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
            calls.append(list(cmd))
            if "--list" in cmd:
                out = lists.pop(0) if lists else "S tcp:8765 tcp:8765"
                return FakeProc(0, out)
            return FakeProc(0, "")

        stop = FakeStop(after=3)
        usb.usb_loop(stop, port=8765, adb_path="a", serial="S", runner=runner)
        # wait 1: healthy -> bounded interval; loss lands right after this.
        # wait 2: detected + re-applied at the next tick -> back to healthy.
        self.assertEqual(stop.waits[0], usb.CHECK_INTERVAL_SECONDS)
        self.assertEqual(stop.waits[1], usb.CHECK_INTERVAL_SECONDS)
        self.assertLessEqual(stop.waits[0], self.DETECT_ALLOWANCE)
        apply_calls = [c for c in calls if "--list" not in c]
        self.assertEqual(len(apply_calls), 1, "loss must be re-applied once")

    def test_loop_uses_fast_retry_while_broken(self) -> None:
        # pass 1: map gone, apply does not stick -> 'failed' -> 2 s retry.
        # pass 2: map gone, apply sticks       -> 'applied' -> healthy wait.
        lists = ["", "", "S tcp:8765 tcp:8765"]
        codes = iter([1, 0])  # apply rc: fail, then succeed
        calls: list[list[str]] = []

        def runner(cmd: list[str], **kwargs: Any) -> FakeProc:
            calls.append(list(cmd))
            if "--list" in cmd:
                out = lists.pop(0) if lists else "S tcp:8765 tcp:8765"
                return FakeProc(0, out)
            return FakeProc(next(codes), "")

        stop = FakeStop(after=2)
        usb.usb_loop(stop, port=8765, adb_path="a", serial="S", runner=runner)
        # wait 1 while broken: the fast 2 s retry; wait 2 once healthy.
        self.assertEqual(stop.waits[0], usb.RETRY_INTERVAL_SECONDS)
        self.assertEqual(stop.waits[1], usb.CHECK_INTERVAL_SECONDS)

class FakeClock:
    """Manual monotonic stand-in: tests advance it per scripted adb step."""

    def __init__(self) -> None:
        self.t = 0.0

    def now(self) -> float:
        return self.t

    def advance(self, seconds: float) -> None:
        self.t += seconds


class TimedRunner:
    """Fake adb honoring per-call timeout like subprocess.run.

    steps = [(duration, returncode, stdout), ...] consumed in call order.
    A step longer than the call timeout advances the clock only up to the
    timeout and raises TimeoutExpired, like the real runner.
    """

    def __init__(self, clock: FakeClock, steps: list[tuple[float, int, str]]) -> None:
        self.clock = clock
        self.steps = list(steps)
        self.calls: list[tuple[list[str], float | None]] = []

    def __call__(self, cmd: list[str], **kwargs: Any) -> FakeProc:
        timeout = kwargs.get("timeout")
        self.calls.append((list(cmd), timeout))
        if not self.steps:
            raise AssertionError(f"unexpected adb call: {cmd!r}")
        duration, code, stdout = self.steps.pop(0)
        if timeout is not None and duration > timeout:
            self.clock.advance(timeout)
            raise subprocess.TimeoutExpired(cmd=cmd, timeout=timeout)
        self.clock.advance(duration)
        return FakeProc(code, stdout)


class TestRecoveryDeadline(unittest.TestCase):
    """V7: ONE deadline bounds a whole recovery attempt (list -> re-apply ->
    verify). Every adb command is capped by the REMAINING budget, never a
    fresh 10 s, so a slow-but-successful list cannot push later steps past
    RECOVERY_BUDGET_SECONDS.
    """

    BUDGET = 10.0

    def _attempt(self, steps: list[tuple[float, int, str]]):
        clock = FakeClock()
        runner = TimedRunner(clock, steps)
        state = usb.ensure_reverse_once(8765, adb_path="a", serial="S",
                                        runner=runner, budget=self.BUDGET,
                                        now=clock.now)
        return clock, runner, state

    def test_slow_list_consumes_budget_attempt_stops(self) -> None:
        # Detection list alone eats the budget: no room for re-apply/verify.
        # Attempt stops; total elapsed (fake clock) stays within the budget.
        clock, runner, state = self._attempt([(self.BUDGET, 0, "")])
        self.assertEqual(state, "failed")
        self.assertEqual(len(runner.calls), 1, "no steps past the deadline")
        self.assertLessEqual(clock.t, self.BUDGET)

    def test_near_full_list_reapply_capped_then_stops(self) -> None:
        # Slow successful list (almost the whole budget) leaves no room for
        # further steps: re-apply is capped by the REMAINING 0.5 s, times out
        # there, and verify never runs. Elapsed == budget, never more.
        clock, runner, state = self._attempt([(9.5, 0, ""), (3.0, 0, "")])
        self.assertEqual(state, "unavailable")
        self.assertEqual(len(runner.calls), 2, "verify must not run past deadline")
        self.assertAlmostEqual(runner.calls[0][1], self.BUDGET)
        self.assertAlmostEqual(runner.calls[1][1], 0.5)
        self.assertLessEqual(clock.t, self.BUDGET)

    def test_slow_list_reapply_within_remaining_budget(self) -> None:
        # Slow successful list (6 s): re-apply is attempted only within the
        # remaining budget (4 s), verify within the 3 s left; mapping comes
        # back and the whole attempt stays within budget.
        clock, runner, state = self._attempt([
            (6.0, 0, ""), (1.0, 0, ""), (1.0, 0, "S tcp:8765 tcp:8765"),
        ])
        self.assertEqual(state, "applied")
        self.assertAlmostEqual(runner.calls[1][1], 4.0)
        self.assertAlmostEqual(runner.calls[2][1], 3.0)
        self.assertLessEqual(clock.t, self.BUDGET)

    def test_normal_recovery_completes_within_budget(self) -> None:
        self.assertEqual(usb.RECOVERY_BUDGET_SECONDS, 10.0)
        clock, runner, state = self._attempt([
            (0.2, 0, ""), (0.2, 0, ""), (0.2, 0, "S tcp:8765 tcp:8765"),
        ])
        self.assertEqual(state, "applied")
        self.assertLessEqual(clock.t, self.BUDGET)
        for _, timeout in runner.calls:
            self.assertLessEqual(timeout, self.BUDGET)

    def test_healthy_interval_stays_within_five_seconds(self) -> None:
        self.assertLessEqual(usb.CHECK_INTERVAL_SECONDS, 5.0)
        stop = FakeStop(after=1)
        runner = make_runner(list_outputs=["S tcp:8765 tcp:8765"])
        usb.usb_loop(stop, port=8765, adb_path="a", serial="S", runner=runner)
        self.assertEqual(stop.waits[0], usb.CHECK_INTERVAL_SECONDS)
        self.assertLessEqual(stop.waits[0], 5.0)


if __name__ == "__main__":
    unittest.main()
