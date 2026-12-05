"""State machine, pet precedence, expiry with fake clock, local-day windows."""

from __future__ import annotations

import unittest
from datetime import datetime, timedelta, timezone

from agent.providers.base import (
    SESSION_RANK,
    aggregate_observations,
    bucket_cost,
    seven_day_dates,
    seven_day_start_utc,
)
from agent.state import (
    SESSION_STATES,
    LimitView,
    SessionView,
    StateTimings,
    counts_from_states,
    resolve_pet_state,
    resolve_session_state,
    with_background,
)

from tests.helpers import FakeClock, local_midnight, utc

TIMINGS = StateTimings(
    inactivity_sleep_minutes=10,
    worry_percent=90,
    waiting_reaction_seconds=30,
    done_reaction_seconds=45,
    done_hold_seconds=30,
    work_lease_seconds=60,
    ambiguous_activity_timeout_seconds=300,
)


def view(state: str, last_activity: datetime, *,
         entered: datetime | None = None,
         pending: tuple[str, ...] = ()) -> SessionView:
    return SessionView(
        provider="claude", opaque_id="s-00000001", project="fakeproj",
        state=state, last_activity=last_activity,
        entered_state_at=entered or last_activity,
        model="claude-sonnet-4", pending_tools=pending,
    )


class TestSessionState(unittest.TestCase):
    def test_done_holds_then_ages_to_idle(self) -> None:
        clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        v = view("done", clock())
        clock.advance(29.9)
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "done")
        clock.advance(0.1)  # exactly 30.0 s: no longer done
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "idle")

    def test_waiting_ages_out_after_sleep_window(self) -> None:
        clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        v = view("waiting", clock())
        clock.advance(9 * 60)
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "waiting")
        clock.advance(2 * 60)  # past 10-minute sleep window
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "idle")

    def test_working_pending_tool_lease_boundary(self) -> None:
        clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        v = view("working", clock(), pending=("Bash",))
        clock.advance(59.9)
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "working")
        clock.advance(0.1)  # exactly 60.0 s: no longer working
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "idle")

    def test_working_thinking_empty_pending_lease_boundary(self) -> None:
        clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        v = view("working", clock(), pending=())
        clock.advance(59.9)
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "working")
        clock.advance(0.1)  # thinking must not stay working forever
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "idle")

    def test_unknown_fresh_working_then_idle_at_lease(self) -> None:
        clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        v = view("unknown", clock())
        clock.advance(59.9)
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "working")
        clock.advance(0.1)
        self.assertEqual(resolve_session_state(v, clock(), TIMINGS), "idle")

    def test_last_activity_at_preferred_over_legacy(self) -> None:
        from agent.store import rfc3339
        legacy = utc(2026, 12, 2, 11, 0, 0)
        fresh = utc(2026, 12, 2, 12, 0, 0)
        row = {
            "provider": "claude", "opaque_id": "s-1", "project": "p",
            "state": "working",
            "last_activity": rfc3339(legacy),
            "last_activity_at": rfc3339(fresh),
        }
        self.assertEqual(SessionView.from_row(row).last_activity, fresh)

    def test_legacy_last_activity_fallback(self) -> None:
        from agent.store import rfc3339
        legacy = utc(2026, 12, 2, 11, 0, 0)
        row = {
            "provider": "claude", "opaque_id": "s-1", "project": "p",
            "state": "working",
            "last_activity": rfc3339(legacy),
        }
        self.assertEqual(SessionView.from_row(row).last_activity, legacy)
        row["last_activity_at"] = "not-a-timestamp"
        self.assertEqual(SessionView.from_row(row).last_activity, legacy)

    def test_renewal_newer_record_renews_lease(self) -> None:
        from agent.store import rfc3339
        clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        row = {"state": "working", "pending_tools": "[]",
               "last_activity_at": rfc3339(clock())}
        stale = SessionView.from_row(row)
        clock.advance(45)
        self.assertEqual(resolve_session_state(stale, clock(), TIMINGS), "working")
        renewed = SessionView.from_row(dict(row, last_activity_at=rfc3339(clock())))
        clock.advance(20)  # stale age 65 -> idle; renewed age 20 -> working
        self.assertEqual(resolve_session_state(stale, clock(), TIMINGS), "idle")
        self.assertEqual(resolve_session_state(renewed, clock(), TIMINGS), "working")
        clock.advance(39.9)  # renewed age 59.9
        self.assertEqual(resolve_session_state(renewed, clock(), TIMINGS), "working")
        clock.advance(0.1)  # renewed age 60.0
        self.assertEqual(resolve_session_state(renewed, clock(), TIMINGS), "idle")


class TestPetPrecedence(unittest.TestCase):
    def setUp(self) -> None:
        self.clock = FakeClock(utc(2026, 12, 2, 12, 0, 0))
        self.now = self.clock()

    def _pet(self, sessions, limits=()):
        return resolve_pet_state(sessions, limits, self.now, TIMINGS)

    def test_new_waiting_beats_worried(self) -> None:
        sessions = [view("waiting", self.now, entered=self.now)]
        limits = [LimitView("five_hour", 95.0)]
        self.assertEqual(self._pet(sessions, limits), "waiting")

    def test_worried_when_limit_at_threshold(self) -> None:
        sessions = [view("working", self.now)]
        limits = [LimitView("weekly", 90.0)]
        self.assertEqual(self._pet(sessions, limits), "worried")
        limits = [LimitView("weekly", 89.9)]
        self.assertEqual(self._pet(sessions, limits), "working")

    def test_new_done_beats_worried(self) -> None:
        sessions = [view("done", self.now, entered=self.now)]
        limits = [LimitView("five_hour", 99.0)]
        self.assertEqual(self._pet(sessions, limits), "done")

    def test_waiting_then_working_order(self) -> None:
        sessions = [
            view("working", self.now),
            view("waiting", self.now - timedelta(seconds=60),
                 entered=self.now - timedelta(seconds=60)),
        ]
        # waiting older than reaction window still wins via step "waiting"
        self.assertEqual(self._pet(sessions), "waiting")

    def test_recent_done_shows_after_working_gone(self) -> None:
        sessions = [view("done", self.now - timedelta(seconds=20),
                         entered=self.now - timedelta(seconds=20))]
        self.assertEqual(self._pet(sessions), "done")
        # older than done hold -> idle (then sleep check)
        sessions = [view("done", self.now - timedelta(seconds=200),
                         entered=self.now - timedelta(seconds=200))]
        self.assertEqual(self._pet(sessions), "idle")

    def test_sleep_after_inactivity(self) -> None:
        sessions = [view("idle", self.now - timedelta(minutes=11))]
        self.assertEqual(self._pet(sessions), "sleeping")
        sessions = [view("idle", self.now - timedelta(minutes=9))]
        self.assertEqual(self._pet(sessions), "idle")

    def test_no_sessions_idle(self) -> None:
        self.assertEqual(self._pet([]), "idle")

    def test_no_sessions_but_agent_started_long_ago_sleeps(self) -> None:
        started = self.now - timedelta(minutes=30)
        self.assertEqual(
            resolve_pet_state([], [], self.now, TIMINGS, agent_started=started),
            "sleeping",
        )

    def test_working_beats_idle(self) -> None:
        sessions = [view("working", self.now), view("idle", self.now)]
        self.assertEqual(self._pet(sessions), "working")


class TestCounts(unittest.TestCase):
    def test_done_excluded_running_is_working(self) -> None:
        counts = counts_from_states(["working", "waiting", "idle", "done", "done"])
        self.assertEqual(counts, {"running": 1, "waiting": 1, "idle": 1})

    def test_background_folds_into_idle_count(self) -> None:
        counts = counts_from_states(["background", "background", "idle",
                                    "working", "waiting"])
        self.assertEqual(counts, {"running": 1, "waiting": 1, "idle": 3})

class TestBackgroundState(unittest.TestCase):
    """G27: idle + running background work resolves to "background"."""

    BG = {"tasks": [{"title": "build", "kind": "shell", "elapsedS": 1}],
          "agents": []}
    BG_AGENTS = {"tasks": [],
                 "agents": [{"title": "scan", "model": "sonnet-5-5", "elapsedS": 1}]}

    def test_idle_plus_bg_is_background(self) -> None:
        self.assertEqual(with_background("idle", self.BG), "background")
        self.assertEqual(with_background("idle", self.BG_AGENTS), "background")

    def test_working_waiting_done_stay(self) -> None:
        self.assertEqual(with_background("working", self.BG), "working")
        self.assertEqual(with_background("waiting", self.BG), "waiting")
        self.assertEqual(with_background("done", self.BG), "done")

    def test_idle_without_bg_stays_idle(self) -> None:
        self.assertEqual(with_background("idle", None), "idle")
        self.assertEqual(with_background("idle", {"tasks": [], "agents": []}),
                         "idle")

    def test_rank_order(self) -> None:
        self.assertLess(SESSION_RANK["waiting"], SESSION_RANK["working"])
        self.assertLess(SESSION_RANK["working"], SESSION_RANK["background"])
        self.assertLess(SESSION_RANK["background"], SESSION_RANK["done"])
        self.assertLess(SESSION_RANK["done"], SESSION_RANK["idle"])

    def test_background_is_a_session_state(self) -> None:
        self.assertIn("background", SESSION_STATES)


class TestWindows(unittest.TestCase):
    """today / sevenDay attribution by local calendar date."""

    def setUp(self) -> None:
        # any machine TZ: build instants relative to local midnight
        self.now = local_midnight(utc(2026, 12, 2, 12, 0, 0)) + timedelta(hours=12)
        self.midnight = local_midnight(self.now)

    @staticmethod
    def _row(ts: datetime, model: str = "claude-sonnet-4", **tok: int) -> dict:
        from agent.store import rfc3339
        return {
            "ts_utc": rfc3339(ts),
            "model": model,
            "input_tokens": tok.get("input_tokens", 0),
            "cache_read_tokens": tok.get("cache_read_tokens", 0),
            "cache_write_tokens": tok.get("cache_write_tokens", 0),
            "output_tokens": tok.get("output_tokens", 0),
        }

    def test_midnight_boundary_split(self) -> None:
        before = self.midnight - timedelta(seconds=1)   # yesterday, local
        after = self.midnight + timedelta(seconds=1)    # today, local
        rows = [
            self._row(before, input_tokens=100),
            self._row(after, input_tokens=7),
        ]
        price = {"claude-sonnet-4": {"input": 3.0, "output": 15.0,
                                     "cacheRead": 0.3, "cacheWrite": 3.75}}
        agg = aggregate_observations(rows, price, self.now)
        self.assertEqual(agg["today"]["inputTokens"], 7)
        self.assertEqual(agg["sevenDay"]["inputTokens"], 107)
        self.assertIsNotNone(agg["today"]["costUsd"])
        self.assertAlmostEqual(agg["today"]["costUsd"], 7 * 3.0 / 1e6, places=9)

    def test_seven_day_excludes_older_than_six_days(self) -> None:
        old = self.midnight - timedelta(days=7)
        recent = self.midnight - timedelta(days=6)
        rows = [
            self._row(old, input_tokens=500),
            self._row(recent, input_tokens=5),
        ]
        agg = aggregate_observations(rows, {}, self.now)
        self.assertEqual(agg["sevenDay"]["inputTokens"], 5)
        self.assertEqual(agg["today"]["inputTokens"], 0)

    def test_seven_day_dates_length(self) -> None:
        dates = seven_day_dates(self.now)
        self.assertEqual(len(dates), 7)
        self.assertEqual(dates[-1], local_midnight(self.now).date())
        self.assertEqual(dates[0], dates[-1] - timedelta(days=6))

    def test_seven_day_start_is_local_midnight_of_day_minus_six(self) -> None:
        from agent.store import parse_rfc3339
        start = parse_rfc3339(seven_day_start_utc(self.now))
        assert start is not None
        expected = self.midnight - timedelta(days=6)
        self.assertEqual(start.astimezone(), expected)

    def test_unpriced_model_gives_null_cost_never_zero(self) -> None:
        rows = [self._row(self.now, model="mystery-model", input_tokens=10)]
        agg = aggregate_observations(rows, {}, self.now)
        self.assertIsNone(agg["today"]["costUsd"])
        self.assertEqual(agg["today"]["inputTokens"], 10)

    def test_zero_tokens_null_cost(self) -> None:
        cost = bucket_cost({}, {"m": {"input": 1, "output": 1,
                                      "cacheRead": 1, "cacheWrite": 1}})
        self.assertIsNone(cost)

    def test_mixed_priced_unpriced_is_null(self) -> None:
        by_model = {
            "known": {"inputTokens": 10, "cacheReadTokens": 0,
                      "cacheWriteTokens": 0, "outputTokens": 0},
            "unknown": {"inputTokens": 5, "cacheReadTokens": 0,
                        "cacheWriteTokens": 0, "outputTokens": 0},
        }
        price = {"known": {"input": 3.0, "output": 15.0,
                           "cacheRead": 0.3, "cacheWrite": 3.75}}
        self.assertIsNone(bucket_cost(by_model, price))

    def test_day_costs_split_per_local_day_oldest_first(self) -> None:
        price = {"claude-sonnet-4": {"input": 3.0, "output": 15.0,
                                     "cacheRead": 0.3, "cacheWrite": 3.75}}
        rows = [
            self._row(self.midnight - timedelta(days=6) + timedelta(hours=1),
                      input_tokens=1_000_000),              # day-6: $3.00
            self._row(self.midnight - timedelta(days=3) + timedelta(hours=1),
                      input_tokens=2_000_000),              # day-3: $6.00
            self._row(self.now, input_tokens=500_000),      # today: $1.50
        ]
        day = aggregate_observations(rows, price, self.now)["dayCosts"]
        self.assertEqual(len(day), 7)
        self.assertAlmostEqual(day[0], 3.0, places=6)   # oldest first
        self.assertIsNone(day[1])
        self.assertIsNone(day[2])
        self.assertAlmostEqual(day[3], 6.0, places=6)
        self.assertIsNone(day[4])
        self.assertIsNone(day[5])
        self.assertAlmostEqual(day[6], 1.5, places=6)   # today last

    def test_day_costs_null_for_empty_or_unpriced_day(self) -> None:
        agg = aggregate_observations([], {}, self.now)
        self.assertEqual(agg["dayCosts"], [None] * 7)
        rows = [self._row(self.now, model="mystery-model", input_tokens=10)]
        agg = aggregate_observations(rows, {}, self.now)
        self.assertEqual(len(agg["dayCosts"]), 7)
        self.assertIsNone(agg["dayCosts"][6])  # unpriced usage -> null, not 0


class TestFakeClock(unittest.TestCase):
    def test_advance(self) -> None:
        clock = FakeClock(utc(2026, 12, 2, 0, 0, 0))
        clock.advance(90)
        self.assertEqual(clock(), utc(2026, 12, 2, 0, 1, 30))


if __name__ == "__main__":
    unittest.main()
