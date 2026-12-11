"""agent.window_focus.wake_display: Windows only, never raises.

The real function is imported at collection time, before the autouse fixture
in tests/conftest.py swaps the module attribute for a no-op.
"""

from __future__ import annotations

import sys
from unittest import mock

from agent.window_focus import wake_display as real_wake_display
from agent import window_focus

ES_CONTINUOUS = 0x80000000
ES_DISPLAY_REQUIRED = 0x00000002


def test_no_op_off_windows() -> None:
    with mock.patch.object(sys, "platform", "linux"), \
            mock.patch.object(window_focus, "_send_mouse_move") as move:
        real_wake_display()
    move.assert_not_called()


def test_never_raises_when_win32_calls_fail() -> None:
    with mock.patch.object(sys, "platform", "win32"), \
            mock.patch.object(window_focus, "_send_mouse_move",
                              side_effect=OSError("no desktop")):
        real_wake_display()  # must not raise


def test_never_raises_when_ctypes_is_unavailable() -> None:
    with mock.patch.object(sys, "platform", "win32"), \
            mock.patch("agent.window_focus.ctypes.windll", create=True, new=None):
        real_wake_display()  # None.kernel32 raises; swallowed


def test_win32_sets_display_required_and_nudges_pointer() -> None:
    fake = mock.MagicMock()
    with mock.patch.object(sys, "platform", "win32"), \
            mock.patch("agent.window_focus.ctypes.windll", create=True, new=fake):
        real_wake_display()
    fake.kernel32.SetThreadExecutionState.assert_called_once_with(
        ES_CONTINUOUS | ES_DISPLAY_REQUIRED)
    # three zero-or-unit relative moves: 0, +1, -1
    assert fake.user32.SendInput.call_count == 3
