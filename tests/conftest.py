"""Shared pytest fixtures.

Every /open and /new request wakes the PC display. Tests must never move the
real mouse or change the power state, so the wake call is a no-op by default;
tests that exercise it patch it again.
"""

from __future__ import annotations

from unittest import mock

import pytest


@pytest.fixture(autouse=True)
def _no_real_display_wake():
    with mock.patch("agent.window_focus.wake_display", lambda: None):
        yield
