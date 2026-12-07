"""U8 demo-data: the fake desk is rich and moves.

Covers the seeded scene (projects, providers, states), the contract `bg`
objects (agents with a model, shell tasks, monitors with ticking `expiresInS`),
the quota windows (three kinds, spread levels, windowSeconds/elapsedPercent),
and the motion loop's working -> background -> idle transitions across step()
calls. All data is invented.
"""

from __future__ import annotations

import unittest
from datetime import datetime, timedelta, timezone

from agent.providers.base import make_observation, opaque_session_id
from agent.providers.claude import ClaudeProvider
from agent.providers.codex import CodexProvider
from agent.providers.demo import PROJECTS, DemoScenario, build_demo_providers
from agent.server import AgentCore
from agent.store import Store, parse_rfc3339
from tests.helpers import make_config

T0 = datetime(2026, 12, 2, 12, 0, 0, tzinfo=timezone.utc)


def _wire(snap: dict, pid: str) -> dict:
    return next(p for p in snap["providers"] if p["id"] == pid)


class DemoDeskCase(unittest.TestCase):
    """One seeded default scene with a wire cap that never truncates."""

    def setUp(self) -> None:
        self.store = Store(":memory:")
        self.addCleanup(self.store.close)
        self.cfg = make_config(maxSessionsPerProvider=40)
        self.scenario = DemoScenario(self.cfg, "default")
        self.scenario.seed(self.store, T0)
        self.core = AgentCore(
            self.cfg, self.store,
            build_demo_providers(self.cfg, store=self.store,
                                 scenario=self.scenario),
            demo=True)

    def snap(self, now: datetime = T0) -> dict:
        return self.core.assemble(now)


class TestSeededDesk(DemoDeskCase):
    def test_projects_exactly_the_made_up_set(self) -> None:
        snap = self.snap()
        projects = {s["project"]
                    for pid in ("claude", "codex")
                    for s in _wire(snap, pid)["sessions"]}
        self.assertEqual(projects, set(PROJECTS))

    def test_claude_and_codex_sessions_both_present(self) -> None:
        snap = self.snap()
        for pid in ("claude", "codex"):
            self.assertTrue(_wire(snap, pid)["sessions"], pid)

    def test_waiting_seeded_for_each_provider(self) -> None:
        snap = self.snap()
        for pid in ("claude", "codex"):
            states = {s["state"] for s in _wire(snap, pid)["sessions"]}
            self.assertIn("waiting", states, pid)

    def test_states_mix_includes_working_background_idle_done(self) -> None:
        states = {s["state"]
                  for pid in ("claude", "codex")
                  for s in _wire(self.snap(), pid)["sessions"]}
        self.assertLessEqual({"working", "waiting", "background",
                              "idle", "done"}, states)

    def test_totals_non_zero_and_differ_per_provider(self) -> None:
        snap = self.snap()
        costs = {}
        for pid in ("claude", "codex"):
            totals = _wire(snap, pid)["totals"]
            self.assertGreater(totals["today"]["costUsd"], 0, pid)
            self.assertGreater(totals["sevenDay"]["costUsd"],
                               totals["today"]["costUsd"], pid)
            costs[pid] = totals["today"]["costUsd"]
        self.assertNotEqual(costs["claude"], costs["codex"])


class TestBackgroundWork(DemoDeskCase):
    def test_bg_objects_match_wire_bg_shape(self) -> None:
        snap = self.snap()
        bgs = [(pid, s) for pid in ("claude", "codex")
               for s in _wire(snap, pid)["sessions"] if s.get("bg")]
        self.assertGreaterEqual(len(bgs), 4)  # several sessions carry work
        monitors: list[int] = []
        agents_seen = 0
        shells_seen = 0
        for pid, s in bgs:
            bg = s["bg"]
            self.assertEqual(set(bg), {"tasks", "agents"}, pid)
            for task in bg["tasks"]:
                self.assertIn(task["kind"], ("shell", "monitor"))
                self.assertEqual(set(task) - {"expiresInS"},
                                 {"title", "kind", "elapsedS"})
                self.assertIsInstance(task["elapsedS"], int)
                if task["kind"] == "monitor":
                    self.assertEqual(set(task),
                                     {"title", "kind", "elapsedS", "expiresInS"})
                    self.assertIsInstance(task["expiresInS"], int)
                    self.assertGreaterEqual(task["expiresInS"], 0)
                    monitors.append(task["expiresInS"])
                    continue
                shells_seen += 1
            for agent in bg["agents"]:
                self.assertEqual(set(agent), {"title", "model", "elapsedS"})
                self.assertIsInstance(agent["elapsedS"], int)
                self.assertTrue(agent["model"], pid)  # subagent shows a model
                agents_seen += 1
        self.assertGreaterEqual(agents_seen, 2)
        self.assertGreaterEqual(shells_seen, 1)
        # at least two monitors, with different remaining times
        self.assertGreaterEqual(len(monitors), 2)
        self.assertGreaterEqual(len(set(monitors)), 2)

    def test_bg_timers_move_with_now(self) -> None:
        def bg_at(t: datetime) -> dict:
            self.scenario.step(self.store, t)
            snap = self.snap(t)
            sess = next(s for s in _wire(snap, "claude")["sessions"]
                        if s["opaqueId"] == opaque_session_id("demo-claude-bg"))
            return sess["bg"]

        first = bg_at(T0 + timedelta(seconds=5))
        second = bg_at(T0 + timedelta(seconds=65))
        self.assertEqual(sorted(a["title"] for a in first["agents"]),
                         sorted(a["title"] for a in second["agents"]))
        self.assertTrue(all(b["elapsedS"] < c["elapsedS"]
                            for b, c in zip(first["agents"], second["agents"])))
        self.assertLess(second["tasks"][0]["expiresInS"],
                        first["tasks"][0]["expiresInS"])


class TestLimits(DemoDeskCase):
    def test_claude_three_windows_match_prototype(self) -> None:
        limits = _wire(self.snap(), "claude")["limits"]
        by_kind = {w["kind"]: w for w in limits}
        self.assertEqual(set(by_kind),
                         {"five_hour", "weekly", "model_weekly"})
        self.assertEqual(by_kind["five_hour"]["label"], "5-hour")
        self.assertEqual(by_kind["weekly"]["label"], "Weekly")
        self.assertEqual(by_kind["model_weekly"]["label"], "Fable")
        self.assertEqual(by_kind["five_hour"]["usedPercent"], 28.0)
        self.assertEqual(by_kind["weekly"]["usedPercent"], 62.0)
        self.assertEqual(by_kind["model_weekly"]["usedPercent"], 9.0)
        for w in limits:
            self.assertIsInstance(w["windowSeconds"], int)
            self.assertIsInstance(w["elapsedPercent"], float)

    def test_claude_elapsed_percent_match_prototype(self) -> None:
        by_kind = {w["kind"]: w for w in _wire(self.snap(), "claude")["limits"]}
        # resetsAt +2h15m -> 55% of the 5h window elapsed
        self.assertAlmostEqual(by_kind["five_hour"]["elapsedPercent"], 55.0,
                               places=6)
        # resetsAt +4d -> 3/7 (~43%) of the 7d windows elapsed
        self.assertAlmostEqual(by_kind["weekly"]["elapsedPercent"], 100 * 3 / 7,
                               places=6)
        self.assertAlmostEqual(by_kind["model_weekly"]["elapsedPercent"],
                               100 * 3 / 7, places=6)

    def test_codex_two_windows_match_prototype(self) -> None:
        limits = _wire(self.snap(), "codex")["limits"]
        by_kind = {w["kind"]: w for w in limits}
        self.assertEqual(set(by_kind), {"five_hour", "weekly"})
        self.assertEqual(by_kind["five_hour"]["usedPercent"], 55.0)
        self.assertEqual(by_kind["weekly"]["usedPercent"], 84.0)
        # resetsAt +2h -> 60% of 5h; +3d -> 4/7 (~58%) of 7d elapsed
        self.assertAlmostEqual(by_kind["five_hour"]["elapsedPercent"], 60.0,
                               places=6)
        self.assertAlmostEqual(by_kind["weekly"]["elapsedPercent"], 100 * 4 / 7,
                               places=6)
        for w in limits:
            self.assertIsInstance(w["windowSeconds"], int)
            self.assertIsInstance(w["elapsedPercent"], float)

    def test_resets_at_offsets_match_prototype(self) -> None:
        resets = {(pid, w["kind"]):
                  (parse_rfc3339(w["resetsAt"]) - T0).total_seconds()
                  for pid in ("claude", "codex")
                  for w in _wire(self.snap(), pid)["limits"] if w["resetsAt"]}
        self.assertEqual(resets[("claude", "five_hour")], 2.25 * 3600)
        self.assertEqual(resets[("claude", "weekly")], 4 * 86400)
        self.assertEqual(resets[("claude", "model_weekly")], 4 * 86400)
        self.assertEqual(resets[("codex", "five_hour")], 2 * 3600)
        self.assertEqual(resets[("codex", "weekly")], 3 * 86400)


class TestUsageFreshness(DemoDeskCase):
    """Header contract: usage source tracks wall time, 1..3 min behind now."""

    def test_usage_source_freshness_tracks_wall_time(self) -> None:
        # two scenario steps at different timestamps: freshness advances
        for t in (T0 + timedelta(seconds=5), T0 + timedelta(seconds=65)):
            self.scenario.step(self.store, t)
            snap = self.snap(t)
            for pid in ("claude", "codex"):
                fresh = next(s for s in _wire(snap, pid)["sources"]
                             if s["id"] == "usage_api")["freshness"]
                stamp = fresh["lastSuccessAt"]
                self.assertIsInstance(stamp, str, pid)
                self.assertTrue(stamp.endswith("Z"), pid)  # RFC3339
                parsed = parse_rfc3339(stamp)
                self.assertIsNotNone(parsed, pid)
                age_min = (t - parsed).total_seconds() / 60.0
                # never 0, never >= 4: header reads "updated 1m/2m/3m ago"
                self.assertIn(age_min, (1.0, 2.0, 3.0), pid)
                self.assertFalse(fresh["stale"], pid)

    def test_first_snapshot_before_any_step_is_already_backdated(self) -> None:
        # seed() alone (setUp), no step() tick: header must not read "0m ago"
        snap = self.snap(T0)
        for pid in ("claude", "codex"):
            fresh = next(s for s in _wire(snap, pid)["sources"]
                         if s["id"] == "usage_api")["freshness"]
            parsed = parse_rfc3339(fresh["lastSuccessAt"])
            self.assertIsNotNone(parsed, pid)
            age_min = (T0 - parsed).total_seconds() / 60.0
            self.assertIn(age_min, (1.0, 2.0, 3.0), pid)
            self.assertFalse(fresh["stale"], pid)


class TestDayCosts(DemoDeskCase):
    CLAUDE = [1.42, 1.88, 0.96, 2.31, 1.75, 1.29, 2.17]
    CODEX = [0.30, 0.62, 0.0, 1.10, 0.45, 0.71, 0.84]

    def test_day_costs_match_prototype(self) -> None:
        snap = self.snap()
        for pid, week in (("claude", self.CLAUDE), ("codex", self.CODEX)):
            totals = _wire(snap, pid)["totals"]
            self.assertEqual(totals["dayCosts"], week, pid)
            self.assertEqual(totals["today"]["costUsd"], week[6], pid)
            self.assertEqual(totals["sevenDay"]["costUsd"], sum(week), pid)

    def test_totals_bars_avg_consistent(self) -> None:
        # bars (dayCosts) / 7-day total / today must be one data set
        for pid in ("claude", "codex"):
            totals = _wire(self.snap(), pid)["totals"]
            week = totals["dayCosts"]
            self.assertEqual(totals["sevenDay"]["costUsd"], sum(week), pid)
            self.assertEqual(totals["today"]["costUsd"], week[6], pid)

    def test_plan_labels_match_prototype(self) -> None:
        snap = self.snap()
        self.assertEqual(_wire(snap, "claude")["planLabel"], "Max 5x")
        self.assertEqual(_wire(snap, "codex")["planLabel"], "Pro")

class TestRealProvidersNoDayCostsHook(unittest.TestCase):
    """B12: real providers compute dayCosts from observations only."""

    PRICE = {
        "claude-sonnet-4": {"input": 3.0, "output": 15.0,
                            "cacheRead": 0.3, "cacheWrite": 3.75},
        "gpt-5": {"input": 1.25, "output": 10.0,
                  "cacheRead": 0.125, "cacheWrite": 1.25},
    }

    def setUp(self) -> None:
        self.store = Store(":memory:")
        self.addCleanup(self.store.close)
        self.cfg = make_config()
        self.now = T0

    def _seed(self, provider: str, model: str, key: str) -> None:
        self.store.add_observation(make_observation(
            provider=provider, source_id="local_log", session_opaque=key,
            project="p", ts=self.now, model=model,
            input_tokens=1_000_000, dedup_key=key), merge="max")

    def test_day_costs_from_observations_and_meta_ignored(self) -> None:
        self._seed("claude", "claude-sonnet-4", "c1")
        self._seed("codex", "gpt-5", "x1")
        for pid, cls, today in (("claude", ClaudeProvider, 3.0),
                                ("codex", CodexProvider, 1.25)):
            provider = cls(self.cfg)
            totals = provider.snapshot(self.store, self.now,
                                       self.PRICE, self.cfg)["totals"]
            self.assertEqual(len(totals["dayCosts"]), 7, pid)
            self.assertEqual(totals["dayCosts"][6], today, pid)  # obs-derived
            self.assertEqual(totals["today"]["costUsd"], today, pid)
            self.store.set_meta(f"{pid}:day_costs", [9.0] * 7)
            after = provider.snapshot(self.store, self.now,
                                      self.PRICE, self.cfg)["totals"]
            self.assertEqual(after, totals, pid)  # meta hook is gone


class TestMotionLoop(DemoDeskCase):
    def test_loop_transitions_working_background_idle(self) -> None:
        opaque = opaque_session_id("demo-loop-0")
        seen = []
        for offset, expected in ((5, "working"), (25, "background"),
                                 (45, "idle")):
            now = T0 + timedelta(seconds=offset)
            self.scenario.step(self.store, now)
            sess = next(s for s in _wire(self.snap(now), "claude")["sessions"]
                        if s["opaqueId"] == opaque)
            seen.append(sess["state"])
            if expected == "background":
                self.assertTrue(sess["bg"])  # bg work is what shows it
        self.assertEqual(seen, ["working", "background", "idle"])

    def test_banner_cycle_still_feeds_waiting_then_finished(self) -> None:
        self.core.detect_changes(T0)
        self.scenario.step(self.store, T0 + timedelta(seconds=25))
        new, _ = self.core.detect_changes(T0 + timedelta(seconds=25))
        self.assertEqual([n["kind"] for n in new], ["waiting"])
        self.scenario.step(self.store, T0 + timedelta(seconds=45))
        new, _ = self.core.detect_changes(T0 + timedelta(seconds=45))
        self.assertEqual([n["kind"] for n in new], ["finished"])


if __name__ == "__main__":
    unittest.main()
