"""Claude provider: usage merge, state inference, opaque ids, windows, limits meta."""

from __future__ import annotations

import json
import tempfile
import unittest
from datetime import datetime, timedelta
from pathlib import Path

from agent.providers.claude import ClaudeProvider
from agent.store import Store, rfc3339

from tests.helpers import (
    FakeClock,
    append_jsonl,
    fixture_records,
    local_midnight,
    make_config,
    seed_limits_attempt,
    stub_limits_fetcher,
    utc,
    write_jsonl,
)

PRICE = {
    "claude-sonnet-4": {"input": 3.0, "output": 15.0,
                        "cacheRead": 0.3, "cacheWrite": 3.75},
}


class ClaudeCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.logdir = self.root / "projects"
        self.logdir.mkdir()
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        self.now = utc(2026, 12, 2, 15, 0, 0)
        self.clock = FakeClock(self.now)
        self.cfg = make_config(
            paths={"claudeLogRoot": str(self.logdir)},
            pollIntervals={"claudeLimitsSeconds": 10 ** 9},
        )
        # bg wire tests exercise the "process alive" case; the dead/unresolvable
        # gate is covered in tests/test_background_agent.py
        self.provider = ClaudeProvider(self.cfg, process_alive=lambda sid, cwd: True)

    def ingest(self, now: datetime | None = None) -> None:
        now = now or self.now
        seed_limits_attempt(self.store, now)
        self.provider.ingest(self.store, now)

    def session(self, source_id: str) -> dict:
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("claude", opaque_session_id(source_id))
        assert row is not None, f"session {source_id} missing"
        return row

    def snapshot(self, now: datetime | None = None) -> dict:
        now = now or self.now
        return self.provider.snapshot(self.store, now, PRICE, self.cfg)


class TestUsageMerge(ClaudeCase):
    def test_repeated_usage_of_one_response_max_not_sum(self) -> None:
        write_jsonl(self.logdir / "dup.jsonl", fixture_records("claude_usage_repeat.jsonl"))
        self.ingest()

        # request-id group: max(100,120)=120 not 220; max(10,15)=15 not 25
        req = self.store.get_observation("claude|req:req-dup-9")
        assert req is not None
        self.assertEqual(req["input_tokens"], 120)
        self.assertEqual(req["output_tokens"], 15)
        self.assertEqual(req["cache_write_tokens"], 25)
        self.assertEqual(req["cache_read_tokens"], 550)

        # no-requestId group: same (sessionId, timestamp, message.id)
        no_req = self.store.get_observation(
            "claude|msg:sid-dup-0003|2026-12-02T11:00:01Z|msg-noreq-1"
        )
        assert no_req is not None
        self.assertEqual(no_req["input_tokens"], 60)
        self.assertEqual(no_req["output_tokens"], 8)

        # exactly two rows for four lines
        self.assertEqual(self.store.observation_count("claude"), 2)

    def test_reingest_is_idempotent(self) -> None:
        write_jsonl(self.logdir / "dup.jsonl", fixture_records("claude_usage_repeat.jsonl"))
        self.ingest()
        self.ingest()
        self.assertEqual(self.store.observation_count("claude"), 2)

    def test_basic_turn_totals(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl", fixture_records("claude_basic.jsonl"))
        self.ingest()
        self.assertEqual(self.store.observation_count("claude"), 2)
        snap = self.snapshot()
        today = snap["totals"]["today"]
        self.assertEqual(today["inputTokens"], 300)   # 100 + 200
        self.assertEqual(today["cacheReadTokens"], 3000)
        self.assertEqual(today["cacheWriteTokens"], 50)
        self.assertEqual(today["outputTokens"], 60)
        self.assertIsNotNone(today["costUsd"])


class TestStateInference(ClaudeCase):
    def test_tool_use_alone_is_working_not_waiting(self) -> None:
        write_jsonl(self.logdir / "tool.jsonl",
                    fixture_records("claude_tool_activity.jsonl"))
        self.ingest()
        row = self.session("sid-tool-0004")
        self.assertEqual(row["state"], "working")

    def test_ask_user_tool_becomes_waiting(self) -> None:
        write_jsonl(self.logdir / "ask.jsonl",
                    fixture_records("claude_ask_user.jsonl"))
        self.ingest()
        row = self.session("sid-ask-0002")
        self.assertEqual(row["state"], "waiting")

    def test_stop_reason_end_turn_is_done(self) -> None:
        write_jsonl(self.logdir / "stop.jsonl",
                    fixture_records("claude_stop_done.jsonl"))
        self.ingest()
        row = self.session("sid-stop-0005")
        self.assertEqual(row["state"], "done")

    def test_done_ages_to_idle_in_snapshot(self) -> None:
        write_jsonl(self.logdir / "stop.jsonl",
                    fixture_records("claude_stop_done.jsonl"))
        self.ingest()
        later = self.now + timedelta(seconds=200)
        snap = self.snapshot(later)
        states = {s["opaqueId"]: s["state"] for s in snap["sessions"]}
        from agent.providers.base import opaque_session_id
        self.assertEqual(states[opaque_session_id("sid-stop-0005")], "idle")

    def test_full_turn_ends_done_then_idle(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        row = self.session("sid-basic-0001")
        self.assertEqual(row["state"], "done")

        later = self.now + timedelta(seconds=200)
        snap = self.snapshot(later)
        from agent.providers.base import opaque_session_id
        entry = next(s for s in snap["sessions"]
                     if s["opaqueId"] == opaque_session_id("sid-basic-0001"))
        self.assertEqual(entry["state"], "idle")

    def test_user_prompt_after_ask_clears_waiting(self) -> None:
        write_jsonl(self.logdir / "ask.jsonl",
                    fixture_records("claude_ask_user.jsonl"))
        self.ingest()
        self.assertEqual(self.session("sid-ask-0002")["state"], "waiting")
        write_jsonl(self.logdir / "follow.jsonl", [{
            "type": "user", "sessionId": "sid-ask-0002",
            "cwd": "C:\\work\\fakeproj",
            "timestamp": "2026-12-02T12:01:00Z",
            "message": {"role": "user", "content": [{"type": "text", "text": "option A"}]},
        }])
        self.ingest()
        self.assertEqual(self.session("sid-ask-0002")["state"], "working")


class TestIdentityAndProject(ClaudeCase):
    def test_opaque_id_and_project_basename(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        from agent.providers.base import opaque_session_id, project_basename
        self.assertEqual(project_basename("C:\\work\\fakeproj"), "fakeproj")
        self.assertEqual(project_basename("/home/u/proj/"), "proj")
        row = self.session("sid-basic-0001")
        self.assertEqual(row["opaque_id"], opaque_session_id("sid-basic-0001"))
        self.assertTrue(row["opaque_id"].startswith("s-"))
        self.assertEqual(len(row["opaque_id"]), 10)
        self.assertEqual(row["project"], "fakeproj")
        # no absolute path leaked into the session row
        self.assertNotIn("C:\\work", row["project"])


class TestSnapshot(ClaudeCase):
    def test_no_data_on_empty_store(self) -> None:
        snap = self.snapshot()
        self.assertEqual(snap["state"], "no_data")
        self.assertEqual(snap["totals"]["today"]["costUsd"], None)
        self.assertEqual(snap["totals"]["today"]["inputTokens"], 0)
        self.assertEqual(snap["sessions"], [])
        self.assertEqual(snap["counts"], {"running": 0, "waiting": 0, "idle": 0})
        local = next(s for s in snap["sources"] if s["id"] == "local_log")
        self.assertIsNone(local["freshness"]["lastSuccessAt"])

    def test_provider_shape_matches_contract(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        snap = self.snapshot()
        for key in ("id", "displayName", "logoKey", "petKey", "state",
                    "sources", "limits", "totals", "todayByModel",
                    "sessions", "counts"):
            self.assertIn(key, snap)
        self.assertEqual(snap["id"], "claude")
        self.assertEqual(snap["state"], "ok")
        self.assertEqual(
            set(snap["totals"]["today"]),
            {"inputTokens", "cacheReadTokens", "cacheWriteTokens",
             "outputTokens", "costUsd"},
        )
        local = next(s for s in snap["sources"] if s["id"] == "local_log")
        self.assertIsNotNone(local["freshness"]["lastSuccessAt"])
        self.assertFalse(local["freshness"]["stale"])

    def test_limits_merged_from_stored_fetcher_windows(self) -> None:
        self.store.set_meta("claude:limits", {
            "windows": [
                {"kind": "five_hour", "usedPercent": 62.5,
                 "resetsAt": "2026-12-02T16:00:00Z", "label": "5-hour"},
                {"kind": "weekly", "usedPercent": 41.2,
                 "resetsAt": "2026-12-09T00:00:00Z", "label": "Weekly"},
            ],
            "observedAt": "2026-12-02T14:59:00Z",
            "error": None,
        })
        snap = self.snapshot()
        kinds = [w["kind"] for w in snap["limits"]]
        self.assertEqual(kinds, ["five_hour", "weekly"])
        self.assertEqual(snap["limits"][0]["usedPercent"], 62.5)

    def test_worried_pet_when_limit_high(self) -> None:
        self.store.set_meta("claude:limits", {
            "windows": [{"kind": "five_hour", "usedPercent": 95.0,
                         "resetsAt": None, "label": "5-hour"}],
            "observedAt": "2026-12-02T14:59:00Z",
        })
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        snap = self.snapshot()
        self.assertEqual(snap["petState"], "worried")

    def test_limits_fetcher_absent_or_fresh_is_tolerated(self) -> None:
        # agent.claude_limits may be absent (ImportError) or present; either way
        # a fresh limits_last_attempt means no network attempt from unit tests.
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        seed_limits_attempt(self.store, self.now)
        self.provider.ingest(self.store, self.now)
        snap = self.snapshot()
        self.assertEqual(snap["state"], "ok")
        self.assertIsNotNone(self.store.get_meta("claude:limits_last_attempt"))

    def test_limits_fetcher_windows_merge_into_snapshot(self) -> None:
        # stub the optional fetcher: no file, no network
        import sys
        import types
        from unittest.mock import patch

        stub = types.ModuleType("agent.claude_limits")

        class _FakeFetcher:
            def __init__(self, cred_path, *, clock=None, http=None, reader=None,
                         **kwargs: object) -> None:
                pass

            def fetch(self):
                return {
                    "windows": [
                        {"kind": "five_hour", "usedPercent": 55.0,
                         "resetsAt": "2026-12-02T17:00:00Z", "label": "5h"},
                    ],
                    "observedAt": "2026-12-02T14:59:00Z",
                    "error": None,
                }

        stub.ClaudeLimitsFetcher = _FakeFetcher
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        with patch.dict(sys.modules, {"agent.claude_limits": stub}):
            self.provider.ingest(self.store, self.now)  # no seed: refresh runs
        snap = self.snapshot()
        self.assertEqual(len(snap["limits"]), 1)
        self.assertEqual(snap["limits"][0]["kind"], "five_hour")
        self.assertEqual(snap["limits"][0]["usedPercent"], 55.0)


class TestSessionCost(ClaudeCase):
    """2c: session cost from deduplicated observations, grouped by model."""

    def test_priced_session_sums_disjoint_buckets_once(self) -> None:
        write_jsonl(self.logdir / "dup.jsonl", fixture_records("claude_usage_repeat.jsonl"))
        self.ingest()
        row = self.session("sid-dup-0003")
        # dedup keeps MAX per bucket per response; the two responses bill once:
        # input 120+60, cacheRead 550+120, cacheWrite 25, output 15+8
        expected = (180 * 3.0 + 670 * 0.3 + 25 * 3.75 + 23 * 15.0) / 1_000_000.0
        self.assertIsNotNone(row["cost_usd"])
        self.assertAlmostEqual(row["cost_usd"], expected, places=6)
        # duplicate observations must never double-count
        self.assertNotAlmostEqual(row["cost_usd"], expected * 2, places=6)

    def test_unpriced_model_cost_is_null_not_zero(self) -> None:
        write_jsonl(self.logdir / "mystery.jsonl", [{
            "type": "assistant", "sessionId": "sid-cost-0001",
            "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T11:00:00Z",
            "requestId": "req-cost-1",
            "message": {"id": "m1", "role": "assistant", "model": "mystery-model",
                        "stop_reason": "end_turn", "content": [],
                        "usage": {"input_tokens": 10, "cache_creation_input_tokens": 0,
                                  "cache_read_input_tokens": 0, "output_tokens": 5}},
        }])
        self.ingest()
        row = self.session("sid-cost-0001")
        self.assertIsNone(row["cost_usd"])  # unknown, never an invented 0

    def test_multi_model_session_groups_by_model(self) -> None:
        write_jsonl(self.logdir / "multi.jsonl", [
            {"type": "assistant", "sessionId": "sid-cost-0002",
             "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T11:00:00Z",
             "requestId": "req-cost-2",
             "message": {"id": "m1", "role": "assistant", "model": "claude-sonnet-4",
                         "stop_reason": "tool_use", "content": [],
                         "usage": {"input_tokens": 1000, "cache_creation_input_tokens": 100,
                                   "cache_read_input_tokens": 2000, "output_tokens": 50}}},
            {"type": "assistant", "sessionId": "sid-cost-0002",
             "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T11:00:05Z",
             "requestId": "req-cost-3",
             "message": {"id": "m2", "role": "assistant", "model": "claude-opus-5-5",
                         "stop_reason": "end_turn", "content": [],
                         "usage": {"input_tokens": 100, "cache_creation_input_tokens": 0,
                                   "cache_read_input_tokens": 0, "output_tokens": 10}}},
        ])
        self.ingest()
        row = self.session("sid-cost-0002")
        # each model priced at its own rate (sonnet 3/15/0.3/3.75, opus-5-5 15/75/1.5/18.75)
        sonnet = (1000 * 3.0 + 2000 * 0.3 + 100 * 3.75 + 50 * 15.0) / 1_000_000.0
        opus = (100 * 15.0 + 0 + 0 + 10 * 75.0) / 1_000_000.0
        self.assertAlmostEqual(row["cost_usd"], sonnet + opus, places=6)

    def test_provider_totals_stay_independent(self) -> None:
        write_jsonl(self.logdir / "dup.jsonl", fixture_records("claude_usage_repeat.jsonl"))
        self.ingest()
        snap = self.snapshot()
        row = self.session("sid-dup-0003")
        today = snap["totals"]["today"]
        self.assertEqual(today["inputTokens"], 180)
        self.assertAlmostEqual(row["cost_usd"], today["costUsd"], places=6)


class TestTurnDuration(ClaudeCase):
    """2c: turn opens on a prompt, closes on end-of-turn / Stop."""

    def test_turn_duration_recorded_on_close(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        row = self.session("sid-basic-0001")
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:00:00Z")
        self.assertEqual(row["turn_ended_at"], "2026-12-02T10:00:15Z")
        self.assertEqual(row["last_turn_duration_seconds"], 15.0)

    def test_prompt_reopen_resets_turn_started_at(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        write_jsonl(self.logdir / "again.jsonl", [{
            "type": "user", "sessionId": "sid-basic-0001",
            "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T10:30:00Z",
            "message": {"role": "user", "content": [{"type": "text", "text": "again"}]},
        }])
        self.ingest()
        row = self.session("sid-basic-0001")
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:30:00Z")  # re-opened
        self.assertEqual(row["last_turn_duration_seconds"], 15.0)  # last closed turn


class TestContextPersist(ClaudeCase):
    """2c: context occupancy + window size persisted on the session row."""

    def test_context_used_and_size_persisted(self) -> None:
        write_jsonl(self.logdir / "basic.jsonl",
                    fixture_records("claude_basic.jsonl"))
        self.ingest()
        row = self.session("sid-basic-0001")
        # latest usage: 200 input + 2000 cache_read + 0 cache_creation (output excluded)
        self.assertEqual(row["context_used_tokens"], 2200)
        self.assertEqual(row["context_size_tokens"], 200_000)

    def test_unknown_model_context_size_is_null_not_zero(self) -> None:
        write_jsonl(self.logdir / "mystery.jsonl", [{
            "type": "assistant", "sessionId": "sid-ctx-9001",
            "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T11:00:00Z",
            "requestId": "req-ctx-9",
            "message": {"id": "m1", "role": "assistant", "model": "mystery-model",
                        "stop_reason": "end_turn", "content": [],
                        "usage": {"input_tokens": 10, "cache_creation_input_tokens": 5,
                                  "cache_read_input_tokens": 20, "output_tokens": 3}},
        }])
        self.ingest()
        row = self.session("sid-ctx-9001")
        self.assertEqual(row["context_used_tokens"], 35)
        self.assertIsNone(row["context_size_tokens"])


class TestLimitsWire(ClaudeCase):
    """2c: sent limits carry windowSeconds + contract elapsedPercent."""

    def seed_window(self, kind: str, used: float, resets_at, label: str) -> None:
        self.store.set_meta("claude:limits", {
            "windows": [{"kind": kind, "usedPercent": used,
                         "resetsAt": resets_at, "label": label}],
            "observedAt": rfc3339(self.now),
        })

    def test_five_hour_elapsed_boundaries(self) -> None:
        self.seed_window("five_hour", 62.5, "2026-12-02T20:00:00Z", "5-hour")
        # active window = [15:00, 20:00), duration 5h
        w = self.snapshot(utc(2026, 12, 2, 15, 0, 0))["limits"][0]
        self.assertEqual(w["windowSeconds"], 18000)
        self.assertEqual(w["elapsedPercent"], 0.0)

        w = self.snapshot(utc(2026, 12, 2, 19, 59, 59))["limits"][0]
        self.assertGreater(w["elapsedPercent"], 99.0)
        self.assertLess(w["elapsedPercent"], 100.0)

        w = self.snapshot(utc(2026, 12, 2, 21, 0, 0))["limits"][0]
        # reset passed (R9): 0% but the ELAPSED resetsAt stays on the wire so
        # clients render "reset"; never a stale high value, never a new reset
        self.assertEqual(w["usedPercent"], 0.0)
        self.assertEqual(w["resetsAt"], "2026-12-02T20:00:00Z")
        self.assertEqual(w["elapsedPercent"], 100.0)  # clamped: fully elapsed

    def test_five_hour_matches_contract_example_math(self) -> None:
        # contract example: reset 11:00Z, snapshot 10:15Z -> 85.0%
        self.seed_window("five_hour", 62.5, "2026-12-02T11:00:00Z", "5-hour")
        w = self.snapshot(utc(2026, 12, 2, 10, 15, 0))["limits"][0]
        self.assertEqual(w["windowSeconds"], 18000)
        self.assertAlmostEqual(w["elapsedPercent"], 85.0, places=6)

    def test_weekly_window_elapsed(self) -> None:
        self.seed_window("weekly", 41.2, "2026-12-05T00:00:00Z", "Weekly")
        w = self.snapshot(utc(2026, 12, 1, 12, 0, 0))["limits"][0]
        self.assertEqual(w["windowSeconds"], 604800)
        self.assertAlmostEqual(w["elapsedPercent"], 50.0, places=6)

    def test_unknown_reset_stays_null(self) -> None:
        self.seed_window("model_weekly", 34.5, None, "Fable weekly")
        w = self.snapshot()["limits"][0]
        self.assertIsNone(w["windowSeconds"])
        self.assertIsNone(w["elapsedPercent"])

    def test_plan_label_sent_or_null(self) -> None:
        self.assertIsNone(self.snapshot()["planLabel"])
        self.store.set_meta("claude:limits", {
            "windows": [], "observedAt": rfc3339(self.now), "planLabel": "Max",
        })
        self.assertEqual(self.snapshot()["planLabel"], "Max")


class TestMidnightAttribution(ClaudeCase):
    def test_records_split_across_local_midnight(self) -> None:
        midnight = local_midnight(self.now)
        before = rfc3339(midnight - timedelta(seconds=1))
        after = rfc3339(midnight + timedelta(seconds=1))
        write_jsonl(self.logdir / "night.jsonl", [
            {"type": "assistant", "sessionId": "sid-night-1",
             "cwd": "C:\\work\\fakeproj", "timestamp": before,
             "requestId": "req-night-1",
             "message": {"id": "m1", "role": "assistant", "model": "claude-sonnet-4",
                         "stop_reason": "end_turn", "content": [],
                         "usage": {"input_tokens": 100, "cache_creation_input_tokens": 0,
                                   "cache_read_input_tokens": 0, "output_tokens": 10}}},
            {"type": "assistant", "sessionId": "sid-night-1",
             "cwd": "C:\\work\\fakeproj", "timestamp": after,
             "requestId": "req-night-2",
             "message": {"id": "m2", "role": "assistant", "model": "claude-sonnet-4",
                         "stop_reason": "end_turn", "content": [],
                         "usage": {"input_tokens": 7, "cache_creation_input_tokens": 0,
                                   "cache_read_input_tokens": 0, "output_tokens": 1}}},
        ])
        self.ingest()
        snap = self.snapshot()
        self.assertEqual(snap["totals"]["today"]["inputTokens"], 7)
        self.assertEqual(snap["totals"]["sevenDay"]["inputTokens"], 107)
        self.assertEqual(len(snap["todayByModel"]), 1)
        self.assertEqual(snap["todayByModel"][0]["bucket"]["inputTokens"], 7)


class TestTruncationReplay(ClaudeCase):
    def test_truncated_reread_does_not_double_count(self) -> None:
        path = self.logdir / "basic.jsonl"
        write_jsonl(path, fixture_records("claude_basic.jsonl"))
        self.ingest()
        self.assertEqual(self.store.observation_count("claude"), 2)

        # truncate (rewrite shorter): offset > size forces full re-read
        records = fixture_records("claude_basic.jsonl")
        write_jsonl(path, records[:2])
        self.ingest()
        # re-read produced the first two records again; dedup kept totals intact
        self.assertEqual(self.store.observation_count("claude"), 2)


class TestLimitsFreshness(ClaudeCase):
    """BUG A/B: lastSuccessAt only on real success; last-good limits persist."""

    GOOD_WINDOWS = [
        {"kind": "five_hour", "usedPercent": 42.0,
         "resetsAt": "2026-12-02T16:00:00Z", "label": "5h"},
    ]
    EXPIRED = "No Claude turn yet - limits appear after the next reply"

    def fresh_cfg(self):
        return make_config(
            paths={"claudeLogRoot": str(self.logdir)},
            pollIntervals={"claudeLimitsSeconds": 1},
        )

    @staticmethod
    def stub_fetch(result):
        import sys
        import types
        from unittest.mock import patch

        stub = types.ModuleType("agent.claude_limits")

        class _Fetcher:
            def __init__(self, cred_path, **kwargs: object) -> None:
                pass

            def fetch(self):
                return result

        stub.ClaudeLimitsFetcher = _Fetcher
        return patch.dict(sys.modules, {"agent.claude_limits": stub})

    def usage_source(self, snap: dict) -> dict:
        return next(s for s in snap["sources"] if s["id"] == "usage_api")

    def test_successful_fetch_persists_last_good_and_clears_error(self) -> None:
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        self.store.set_meta("claude:limits_error", "old failure")
        observed = "2026-12-02T14:58:20Z"  # 100s before self.now: inside budget
        with self.stub_fetch({"windows": list(self.GOOD_WINDOWS),
                              "observedAt": observed, "error": None}):
            provider.ingest(self.store, self.now)

        meta = self.store.get_meta("claude:limits")
        self.assertEqual(meta["windows"], self.GOOD_WINDOWS)
        self.assertEqual(meta["observedAt"], observed)
        self.assertIsNone(self.store.get_meta("claude:limits_error"))

        usage = self.usage_source(provider.snapshot(self.store, self.now, PRICE, cfg))
        self.assertEqual(usage["freshness"]["lastSuccessAt"], observed)
        self.assertIsNone(usage["freshness"]["error"])
        self.assertFalse(usage["freshness"]["stale"])

    def test_failed_attempt_keeps_last_success_and_windows(self) -> None:
        observed = "2026-12-02T14:58:20Z"
        self.store.set_meta("claude:limits",
                            {"windows": list(self.GOOD_WINDOWS),
                             "observedAt": observed})
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with self.stub_fetch({"windows": [], "observedAt": rfc3339(self.now),
                              "error": self.EXPIRED}):
            provider.ingest(self.store, self.now)

        # failure touched neither the last-good meters nor their observation time
        meta = self.store.get_meta("claude:limits")
        self.assertEqual(meta["windows"], self.GOOD_WINDOWS)
        self.assertEqual(meta["observedAt"], observed)
        self.assertEqual(self.store.get_meta("claude:limits_error"), self.EXPIRED)

        snap = provider.snapshot(self.store, self.now, PRICE, cfg)
        usage = self.usage_source(snap)
        self.assertEqual(usage["freshness"]["lastSuccessAt"], observed)
        self.assertEqual(usage["freshness"]["lastAttemptAt"], rfc3339(self.now))
        self.assertEqual(usage["freshness"]["error"], self.EXPIRED)
        self.assertFalse(usage["freshness"]["stale"])
        self.assertEqual([w["kind"] for w in snap["limits"]], ["five_hour"])

    def test_failure_without_prior_success_reports_missing(self) -> None:
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with self.stub_fetch({"windows": [], "observedAt": rfc3339(self.now),
                              "error": self.EXPIRED}):
            provider.ingest(self.store, self.now)

        snap = provider.snapshot(self.store, self.now, PRICE, cfg)
        usage = self.usage_source(snap)
        self.assertIsNone(usage["freshness"]["lastSuccessAt"])
        self.assertIsNotNone(usage["freshness"]["lastAttemptAt"])
        self.assertEqual(usage["freshness"]["error"], self.EXPIRED)
        self.assertTrue(usage["freshness"]["stale"])
        self.assertEqual(snap["limits"], [])

    def test_stale_flips_after_budget_despite_continuing_attempts(self) -> None:
        observed = rfc3339(self.now - timedelta(seconds=100))
        self.store.set_meta("claude:limits",
                            {"windows": list(self.GOOD_WINDOWS),
                             "observedAt": observed})
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        before = self.usage_source(provider.snapshot(self.store, self.now, PRICE, cfg))
        self.assertFalse(before["freshness"]["stale"])

        later = self.now + timedelta(seconds=1000)  # 1100s since real success > 900
        with self.stub_fetch({"windows": [], "observedAt": rfc3339(later),
                              "error": self.EXPIRED}):
            provider.ingest(self.store, later)
        after = self.usage_source(provider.snapshot(self.store, later, PRICE, cfg))
        self.assertEqual(after["freshness"]["lastSuccessAt"], observed)
        self.assertEqual(after["freshness"]["lastAttemptAt"], rfc3339(later))
        self.assertEqual(after["freshness"]["error"], self.EXPIRED)
        self.assertTrue(after["freshness"]["stale"])

    def test_new_process_serves_persisted_windows_on_fetch_failure(self) -> None:
        observed = "2026-12-02T14:58:20Z"
        cfg = self.fresh_cfg()
        with self.stub_fetch({"windows": list(self.GOOD_WINDOWS),
                              "observedAt": observed, "error": None}):
            ClaudeProvider(cfg).ingest(self.store, self.now)

        # new process: fresh Store connection + fresh provider, fetch now fails
        proc_b = Store(self.root / "state.db")
        self.addCleanup(proc_b.close)
        later = self.now + timedelta(seconds=600)
        provider_b = ClaudeProvider(cfg)
        with self.stub_fetch({"windows": [], "observedAt": rfc3339(later),
                              "error": self.EXPIRED}):
            provider_b.ingest(proc_b, later)

        snap = provider_b.snapshot(proc_b, later, PRICE, cfg)
        usage = self.usage_source(snap)
        self.assertEqual(usage["freshness"]["lastSuccessAt"], observed)
        self.assertEqual(usage["freshness"]["error"], self.EXPIRED)
        self.assertEqual([w["usedPercent"] for w in snap["limits"]], [42.0])
        meta = proc_b.get_meta("claude:limits")
        self.assertEqual(meta["observedAt"], observed)

    def test_legacy_failure_blob_is_not_a_success(self) -> None:
        # pre-fix stores kept the failed attempt's observedAt in claude:limits
        self.store.set_meta("claude:limits", {
            "windows": [], "observedAt": "2026-12-02T04:02:53.526073Z",
            "error": self.EXPIRED,
        })
        usage = self.usage_source(self.snapshot())
        self.assertIsNone(usage["freshness"]["lastSuccessAt"])
        self.assertEqual(usage["freshness"]["error"], self.EXPIRED)
        self.assertEqual(self.snapshot()["limits"], [])


# ---------------------------------------------------------------------------
# 2d: wire emission, ranking, sessionTotal, retention, lease expiry, live tail
# ---------------------------------------------------------------------------

def seed_session(store: Store, opaque: str, state: str, at: datetime, *,
                 raw_state: str | None = None, model: str = "") -> None:
    """One session row with a single real activity time (started + last)."""
    ts = rfc3339(at)
    store.upsert_session(provider="claude", opaque_id=opaque, source_id=opaque,
                         project="p", model=model, state=raw_state or state,
                         last_activity=ts)
    store.merge_session_fields(provider="claude", opaque_id=opaque, source_id=opaque,
                               fields={"started_at": ts, "last_activity_at": ts})


class TestWireEmission(ClaudeCase):
    def test_persisted_fields_appear_verbatim(self) -> None:
        opaque = "s-full0001"
        self.store.upsert_session(provider="claude", opaque_id=opaque, source_id="sid-full",
                                  project="fakeproj", model="claude-sonnet-4",
                                  state="working", last_activity="2026-12-02T10:05:00Z")
        self.store.merge_session_fields(
            provider="claude", opaque_id=opaque, source_id="sid-full",
            fields={
                "cwd": "/work/fakeproj",
                "started_at": "2026-12-02T09:00:00Z",
                "last_activity_at": "2026-12-02T10:05:00Z",
                "tool_action": "use", "tool_id": "tu-1",
                "tool_name": "Bash", "tool_target": "assembleDebug",
                "context_used_tokens": 186240,
                "context_size_tokens": 200000,
                "turn_started_at": "2026-12-02T10:04:40Z",
                "turn_ended_at": "2026-12-02T10:05:00Z",
                "cost_usd": 4.82,
            })
        # a later prompt re-opens the turn (turnStartedAt = live turn only)
        self.store.merge_session_fields(
            provider="claude", opaque_id=opaque, source_id="sid-full",
            fields={"last_activity_at": "2026-12-02T10:05:10Z",
                    "turn_started_at": "2026-12-02T10:05:10Z"})

        snap = self.snapshot(utc(2026, 12, 2, 10, 5, 30))
        expected_title = f"Session {utc(2026, 12, 2, 9, 0, 0).astimezone():%H:%M}"
        self.assertEqual(snap["sessions"][0], {
            "opaqueId": "s-full0001",
            "project": "fakeproj",
            "title": expected_title,
            "state": "working",
            "lastActivity": "2026-12-02T10:05:00Z",
            "model": "claude-sonnet-4",
            "tokens": None,
            "tool": "Bash",
            "activity": "Bash: assembleDebug",
            "lastActivityAt": "2026-12-02T10:05:10Z",
            "startedAt": "2026-12-02T09:00:00Z",
            "turnStartedAt": "2026-12-02T10:05:10Z",
            "lastTurnDurationSeconds": 20.0,
            "contextUsedTokens": 186240,
            "contextSizeTokens": 200000,
            "costUsd": 4.82,
            "bg": None,  # G27: no background work for this session
        })

    def test_missing_measurements_serialize_null_never_zero(self) -> None:
        self.store.upsert_session(provider="claude", opaque_id="s-null0001",
                                  source_id="sid-null", project="p",
                                  state="done", last_activity="2026-12-02T10:00:00Z")
        snap = self.snapshot(utc(2026, 12, 2, 10, 0, 10))
        entry = snap["sessions"][0]
        self.assertEqual(entry["state"], "done")
        self.assertIsNone(entry["tool"])
        self.assertEqual(entry["activity"], "Finished")
        self.assertIsNone(entry["model"])
        for key in ("tokens", "startedAt", "turnStartedAt", "lastTurnDurationSeconds",
                    "contextUsedTokens", "contextSizeTokens", "costUsd"):
            self.assertIsNone(entry[key], key)
            self.assertNotEqual(entry[key], 0, key)
        self.assertIn('"costUsd":null', json.dumps(entry, separators=(",", ":")))

    def _seed_activity(self, opaque: str, state: str, age_seconds: float, *,
                       tool_name: str | None = None, tool_target: str | None = None,
                       duration: float | None = None) -> None:
        at = utc(2026, 12, 2, 12, 0, 0) - timedelta(seconds=age_seconds)
        ts = rfc3339(at)
        self.store.upsert_session(provider="claude", opaque_id=opaque, source_id=opaque,
                                  project="p", state=state, last_activity=ts)
        fields: dict = {"started_at": ts, "last_activity_at": ts}
        if tool_name:
            fields.update({"tool_action": "use", "tool_id": f"tu-{opaque}",
                           "tool_name": tool_name, "tool_target": tool_target})
        if duration is not None:
            fields["turn_started_at"] = rfc3339(at - timedelta(seconds=duration))
            fields["turn_ended_at"] = ts
        self.store.merge_session_fields(provider="claude", opaque_id=opaque,
                                        source_id=opaque, fields=fields)

    def test_activity_strings_per_state(self) -> None:
        self._seed_activity("s-a1", "working", 10,
                            tool_name="Bash", tool_target="assembleDebug")
        self._seed_activity("s-a2", "working", 10)
        self._seed_activity("s-a3", "waiting", 10, tool_name="AskUserQuestion")
        self._seed_activity("s-a4", "waiting", 10,
                            tool_name="Edit", tool_target="PlayerActivity.kt")
        self._seed_activity("s-a5", "waiting", 10)
        self._seed_activity("s-a6", "done", 10, duration=42)
        self._seed_activity("s-a7", "done", 10, duration=252)
        self._seed_activity("s-a8", "done", 10)
        self._seed_activity("s-a9", "idle", 200)
        idle_at = utc(2026, 12, 2, 12, 0, 0) - timedelta(seconds=200)

        snap = self.snapshot(utc(2026, 12, 2, 12, 0, 0))
        entries = {s["opaqueId"]: s for s in snap["sessions"]}
        self.assertEqual(entries["s-a1"]["activity"], "Bash: assembleDebug")
        self.assertEqual(entries["s-a1"]["tool"], "Bash")
        self.assertEqual(entries["s-a2"]["activity"], "Thinking")
        self.assertIsNone(entries["s-a2"]["tool"])
        self.assertEqual(entries["s-a3"]["activity"], "Needs approval · AskUserQuestion")
        self.assertEqual(entries["s-a4"]["activity"], "Needs approval · Edit: PlayerActivity.kt")
        self.assertEqual(entries["s-a5"]["activity"], "Needs approval")
        self.assertEqual(entries["s-a6"]["activity"], "Finished · 42s turn")
        self.assertEqual(entries["s-a7"]["activity"], "Finished · 4m 12s turn")
        self.assertEqual(entries["s-a8"]["activity"], "Finished")
        self.assertEqual(entries["s-a9"]["activity"],
                         f"Idle since {idle_at.astimezone():%H:%M}")
        # idle/done never carry a current tool
        self.assertIsNone(entries["s-a6"]["tool"])
        self.assertIsNone(entries["s-a9"]["tool"])


class TestRanking(ClaudeCase):
    def test_state_rank_then_recency_then_stale_working_in_idle(self) -> None:
        now = self.now
        seed_session(self.store, "s-a-wait", "waiting", now - timedelta(seconds=10))
        seed_session(self.store, "s-e-wait", "waiting", now - timedelta(seconds=30))
        seed_session(self.store, "s-b-work", "working", now - timedelta(seconds=5))
        seed_session(self.store, "s-c-done", "done", now - timedelta(seconds=1))
        # stale working: the 60s lease already turned it into idle
        seed_session(self.store, "s-f-stale", "working", now - timedelta(seconds=120))
        seed_session(self.store, "s-d-idle", "idle", now - timedelta(seconds=200))

        snap = self.snapshot(now)
        self.assertEqual([s["opaqueId"] for s in snap["sessions"]],
                         ["s-a-wait", "s-e-wait", "s-b-work", "s-c-done",
                          "s-f-stale", "s-d-idle"])
        self.assertEqual([s["state"] for s in snap["sessions"]],
                         ["waiting", "waiting", "working", "done", "idle", "idle"])

    def test_same_time_tie_breaks_by_opaque_id_ascending(self) -> None:
        at = self.now - timedelta(seconds=10)
        seed_session(self.store, "s-bbbb", "waiting", at)
        seed_session(self.store, "s-aaaa", "waiting", at)
        snap = self.snapshot(self.now)
        self.assertEqual([s["opaqueId"] for s in snap["sessions"]],
                         ["s-aaaa", "s-bbbb"])


class TestSessionTotal(ClaudeCase):
    def _bound_cfg(self, bound: int):
        cfg = make_config(paths={"claudeLogRoot": str(self.logdir)},
                          pollIntervals={"claudeLimitsSeconds": 10 ** 9},
                          maxSessionsPerProvider=bound)
        return cfg, ClaudeProvider(cfg)

    def test_population_counted_before_truncation(self) -> None:
        cfg, provider = self._bound_cfg(10)
        now = utc(2026, 12, 2, 15, 0, 0)
        for i in range(3):
            seed_session(self.store, f"s-wait{i}", "waiting",
                         now - timedelta(seconds=10 + i))
        for i in range(5):
            seed_session(self.store, f"s-work{i}", "working",
                         now - timedelta(seconds=5 + i))
        for i in range(9):
            seed_session(self.store, f"s-idle{i}", "idle",
                         now - timedelta(seconds=200 + i))

        snap = provider.snapshot(self.store, now, PRICE, cfg)
        self.assertEqual(snap["sessionTotal"], 17)
        self.assertEqual(len(snap["sessions"]), 10)
        # counts cover all 17, never just the bound
        self.assertEqual(snap["counts"], {"running": 5, "waiting": 3, "idle": 9})
        self.assertEqual([s["state"] for s in snap["sessions"]],
                         ["waiting"] * 3 + ["working"] * 5 + ["idle"] * 2)


class TestNotificationRetention(ClaudeCase):
    def _bound_cfg(self, bound: int):
        cfg = make_config(paths={"claudeLogRoot": str(self.logdir)},
                          pollIntervals={"claudeLimitsSeconds": 10 ** 9},
                          maxSessionsPerProvider=bound)
        return cfg, ClaudeProvider(cfg)

    def test_recent_notification_target_survives_truncation(self) -> None:
        cfg, provider = self._bound_cfg(10)
        now = utc(2026, 12, 2, 15, 0, 0)
        for i in range(11):
            seed_session(self.store, f"s-wait{i:02d}", "waiting",
                         now - timedelta(seconds=500 + i * 5))
        pinned = "s-wait10"  # lowest rank of the eleven
        self.store.add_notification(id="n-pin", provider_id="claude",
                                    session_id=pinned, project="p",
                                    kind="waiting",
                                    occurred_at=rfc3339(now - timedelta(seconds=60)))

        snap = provider.snapshot(self.store, now, PRICE, cfg)
        ids = [s["opaqueId"] for s in snap["sessions"]]
        self.assertEqual(len(ids), 10)
        self.assertIn(pinned, ids)
        self.assertNotIn("s-wait09", ids)  # lowest non-pinned evicted for it
        self.assertEqual(snap["sessionTotal"], 11)

    def test_stale_notified_session_is_droppable(self) -> None:
        cfg, provider = self._bound_cfg(10)
        now = utc(2026, 12, 2, 15, 0, 0)
        for i in range(10):
            seed_session(self.store, f"s-idle{i:02d}", "idle",
                         now - timedelta(seconds=100 + i))
        seed_session(self.store, "s-stale", "idle", now - timedelta(seconds=3600))
        self.store.add_notification(id="n-old", provider_id="claude",
                                    session_id="s-stale", project="p",
                                    kind="finished",
                                    occurred_at=rfc3339(now - timedelta(seconds=3500)))

        snap = provider.snapshot(self.store, now, PRICE, cfg)
        ids = [s["opaqueId"] for s in snap["sessions"]]
        self.assertEqual(len(ids), 10)
        self.assertNotIn("s-stale", ids)


class TestLeaseExpiry(ClaudeCase):
    def test_working_ages_to_idle_without_new_records(self) -> None:
        write_jsonl(self.logdir / "lease.jsonl", [{
            "type": "assistant", "sessionId": "sid-lease-0001",
            "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T14:00:00Z",
            "message": {"id": "m1", "role": "assistant", "model": "claude-sonnet-4",
                        "stop_reason": "tool_use",
                        "content": [{"type": "tool_use", "id": "tu-1", "name": "Bash",
                                     "input": {"command": "./gradlew assembleDebug"}}],
                        "usage": {"input_tokens": 10, "cache_creation_input_tokens": 0,
                                  "cache_read_input_tokens": 0, "output_tokens": 1}},
        }])
        self.ingest()

        snap = self.snapshot(utc(2026, 12, 2, 14, 0, 30))
        self.assertEqual(snap["sessions"][0]["state"], "working")

        later = self.snapshot(utc(2026, 12, 2, 14, 1, 1))  # 61s, no new records
        entry = later["sessions"][0]
        self.assertEqual(entry["state"], "idle")
        self.assertIsNone(entry["tool"])
        self.assertTrue(entry["activity"].startswith("Idle since "))


class TestLiveTail(ClaudeCase):
    @staticmethod
    def _prompt(sid: str, ts: str) -> dict:
        return {"type": "user", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
                "timestamp": ts,
                "message": {"role": "user",
                            "content": [{"type": "text", "text": "go"}]}}

    def test_live_tail_reads_tracked_files_only(self) -> None:
        write_jsonl(self.logdir / "proj" / "a.jsonl",
                    [self._prompt("sid-tail-a", "2026-12-02T14:00:00Z")])
        self.ingest()
        from agent.providers.base import opaque_session_id
        self.assertIsNotNone(self.store.get_session("claude", opaque_session_id("sid-tail-a")))

        # growth in a known file, and a brand-new file only discovery may see
        append_jsonl(self.logdir / "proj" / "a.jsonl",
                     [self._prompt("sid-tail-a", "2026-12-02T14:00:30Z")])
        append_jsonl(self.logdir / "proj" / "b.jsonl",
                     [self._prompt("sid-tail-b", "2026-12-02T14:00:31Z")])

        self.provider.live_tail(self.store, self.now)
        row = self.store.get_session("claude", opaque_session_id("sid-tail-a"))
        assert row is not None
        self.assertEqual(row["last_activity_at"], "2026-12-02T14:00:30Z")
        self.assertIsNone(self.store.get_session("claude", opaque_session_id("sid-tail-b")))

    def test_live_tail_noop_without_tracked_files(self) -> None:
        write_jsonl(self.logdir / "proj" / "c.jsonl",
                    [self._prompt("sid-tail-c", "2026-12-02T14:00:00Z")])
        self.provider.live_tail(self.store, self.now)  # never ingested: no crash
        from agent.providers.base import opaque_session_id
        self.assertIsNone(self.store.get_session("claude", opaque_session_id("sid-tail-c")))


class TestTitle(ClaudeCase):
    """C10 title: summary > first prompt > "Session HH:MM", secrets stripped."""

    @staticmethod
    def _user(sid: str, ts: str, text: str) -> dict:
        return {"type": "user", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
                "timestamp": ts,
                "message": {"role": "user",
                            "content": [{"type": "text", "text": text}]}}

    @staticmethod
    def _summary(sid: str, text: str, ts: str | None = None) -> dict:
        rec: dict = {"type": "summary", "sessionId": sid,
                     "cwd": "C:\\work\\fakeproj", "summary": text}
        if ts:
            rec["timestamp"] = ts
        return rec

    @staticmethod
    def _tool_noise(sid: str, ts: str) -> dict:
        return {"type": "assistant", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
                "timestamp": ts,
                "message": {"id": "m-noise", "role": "assistant",
                            "model": "claude-sonnet-4", "stop_reason": "tool_use",
                            "content": [{"type": "tool_use", "id": "tu-n1",
                                         "name": "Bash",
                                         "input": {"command": "./gradlew test"}}],
                            "usage": {"input_tokens": 10,
                                      "cache_creation_input_tokens": 0,
                                      "cache_read_input_tokens": 0,
                                      "output_tokens": 1}}}

    def _title(self, source_id: str, now: datetime | None = None) -> str:
        snap = self.snapshot(now)
        from agent.providers.base import opaque_session_id
        opaque = opaque_session_id(source_id)
        entry = next(s for s in snap["sessions"] if s["opaqueId"] == opaque)
        return str(entry["title"])

    def _force_reread(self, path: Path) -> None:
        st = path.stat()
        self.store.save_file(str(path), size=st.st_size, mtime=st.st_mtime,
                             offset=0, identity="", last_read_at=None)

    def test_summary_entry_wins_over_first_prompt(self) -> None:
        write_jsonl(self.logdir / "t1.jsonl", [
            self._user("sid-title-1", "2026-12-02T14:00:00Z",
                       "run the whole build please"),
            self._summary("sid-title-1", "Build pipeline and rail clipping fix"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-title-1"),
                         "Build pipeline and rail clipping fix")

    def test_later_summary_entry_may_update_the_title(self) -> None:
        write_jsonl(self.logdir / "t2.jsonl", [
            self._user("sid-title-2", "2026-12-02T14:00:00Z", "hello there"),
            self._summary("sid-title-2", "First summary"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-title-2"), "First summary")
        append_jsonl(self.logdir / "t2.jsonl", [
            self._summary("sid-title-2", "Second summary"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-title-2"), "Second summary")

    def test_first_prompt_fallback_trimmed_to_one_line_about_60_chars(self) -> None:
        text = ("Fix the\nplayer activity crash in the manifest merger\n"
                "and then rerun the whole build with clean caches")
        write_jsonl(self.logdir / "t3.jsonl", [
            self._user("sid-title-3", "2026-12-02T14:00:00Z", text),
        ])
        self.ingest()
        title = self._title("sid-title-3")
        self.assertNotIn("\n", title)
        self.assertLessEqual(len(title), 60)
        self.assertGreaterEqual(len(title), 45)
        self.assertTrue(title.startswith("Fix the player activity crash"))
        self.assertFalse(title.endswith(" "))

    def test_second_prompt_never_replaces_the_first(self) -> None:
        write_jsonl(self.logdir / "t4.jsonl", [
            self._user("sid-title-4", "2026-12-02T14:00:00Z", "the first prompt"),
            self._user("sid-title-4", "2026-12-02T14:01:00Z", "a much later prompt"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-title-4"), "the first prompt")

    def test_fallback_session_hh_mm_uses_pc_local_start_time(self) -> None:
        write_jsonl(self.logdir / "t5.jsonl", [
            self._tool_noise("sid-title-5", "2026-12-02T14:07:00Z"),
        ])
        self.ingest()
        expected = f"Session {utc(2026, 12, 2, 14, 7, 0).astimezone():%H:%M}"
        self.assertEqual(self._title("sid-title-5"), expected)

    def test_never_null_on_the_wire(self) -> None:
        write_jsonl(self.logdir / "t6.jsonl", [
            self._tool_noise("sid-title-6", "2026-12-02T14:07:00Z"),
        ])
        self.ingest()
        snap = self.snapshot()
        for entry in snap["sessions"]:
            self.assertIsInstance(entry["title"], str)
            self.assertTrue(entry["title"])

    def test_secret_looking_substrings_stripped(self) -> None:
        from agent.ingest import sanitize_title_text, trim_title
        raw = (
            "deploy using sk-ant-api03-abcDEF123456 and "
            "ANTHROPIC_API_KEY=sk-xyz987654321 plus Bearer ghp_ABCDEFG123456 "
            "hex=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef "
            "blob=QWxhZGRpbjpvcGVuIHNlc2FtZQ==QWxhZGRpbjpvcGVuIHNlc2FtZQ==0123456789"
        )
        title = trim_title(sanitize_title_text(raw), limit=400)
        for leak in ("sk-ant-api03", "sk-xyz987654321", "ghp_ABCDEFG123456",
                     "0123456789abcdef0123456789abcdef",
                     "QWxhZGRpbjpvcGVuIHNlc2FtZQ"):
            self.assertNotIn(leak, title)
        self.assertIn("...", title)
        self.assertIn("deploy using", title)
        self.assertIn("ANTHROPIC_API_KEY=...", title)

    def test_wire_title_never_carries_a_secret(self) -> None:
        write_jsonl(self.logdir / "t7.jsonl", [
            self._user("sid-title-7", "2026-12-02T14:00:00Z",
                       "run with sk-ant-api03-abcDEF123456 now"),
        ])
        self.ingest()
        title = self._title("sid-title-7")
        self.assertNotIn("sk-ant-api03-abcDEF123456", title)
        self.assertIn("run with", title)

    def test_summary_title_is_sanitized_too(self) -> None:
        write_jsonl(self.logdir / "t8.jsonl", [
            self._summary("sid-title-8",
                          "Rotate the token sk-live-0123456789abcd in prod",
                          ts="2026-12-02T14:00:00Z"),
        ])
        self.ingest()
        title = self._title("sid-title-8")
        self.assertNotIn("sk-live-0123456789abcd", title)
        self.assertIn("Rotate the token", title)

    def test_title_stable_across_re_reads_and_tool_noise(self) -> None:
        path = self.logdir / "t9.jsonl"
        write_jsonl(path, [
            self._user("sid-title-9", "2026-12-02T14:00:00Z", "keep this title"),
            self._tool_noise("sid-title-9", "2026-12-02T14:00:05Z"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-title-9"), "keep this title")

        # full re-read of the same bytes (backfill/restart): nothing moves
        self._force_reread(path)
        self.ingest()
        self.assertEqual(self._title("sid-title-9"), "keep this title")

        # transient tool noise never carries a title
        append_jsonl(path, [self._tool_noise("sid-title-9", "2026-12-02T14:00:10Z")])
        self.ingest()
        self.assertEqual(self._title("sid-title-9"), "keep this title")

    @staticmethod
    def _rename(sid: str, text: str) -> dict:
        return {"type": "custom-title", "customTitle": text, "sessionId": sid}

    def test_custom_title_record_is_picked(self) -> None:
        write_jsonl(self.logdir / "c1.jsonl", [
            self._user("sid-custom-1", "2026-12-02T14:00:00Z", "first prompt"),
            self._rename("sid-custom-1", "Bedtime sleep plan"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-custom-1"), "Bedtime sleep plan")

    def test_later_custom_title_wins_and_renaming_back_works(self) -> None:
        path = self.logdir / "c2.jsonl"
        write_jsonl(path, [
            self._user("sid-custom-2", "2026-12-02T14:00:00Z", "first prompt"),
            self._rename("sid-custom-2", "Name one"),
        ])
        self.ingest()
        append_jsonl(path, [self._rename("sid-custom-2", "Name two")])
        self.ingest()
        self.assertEqual(self._title("sid-custom-2"), "Name two")
        append_jsonl(path, [self._rename("sid-custom-2", "Name one")])
        self.ingest()
        self.assertEqual(self._title("sid-custom-2"), "Name one")

    def test_custom_title_beats_later_summary_and_prompt(self) -> None:
        path = self.logdir / "c3.jsonl"
        write_jsonl(path, [
            self._user("sid-custom-3", "2026-12-02T14:00:00Z", "a prompt"),
            self._rename("sid-custom-3", "My own name"),
        ])
        self.ingest()
        append_jsonl(path, [
            self._summary("sid-custom-3", "Generated summary",
                          ts="2026-12-02T14:05:00Z"),
            self._user("sid-custom-3", "2026-12-02T14:06:00Z", "a later prompt"),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-custom-3"), "My own name")

    def test_blank_custom_title_is_ignored(self) -> None:
        path = self.logdir / "c4.jsonl"
        write_jsonl(path, [
            self._user("sid-custom-4", "2026-12-02T14:00:00Z", "first prompt"),
            self._rename("sid-custom-4", "Kept name"),
        ])
        self.ingest()
        append_jsonl(path, [self._rename("sid-custom-4", "   ")])
        self.ingest()
        self.assertEqual(self._title("sid-custom-4"), "Kept name")

        write_jsonl(self.logdir / "c5.jsonl", [
            self._user("sid-custom-5", "2026-12-02T14:00:00Z", "only a prompt"),
            self._rename("sid-custom-5", "  "),
        ])
        self.ingest()
        self.assertEqual(self._title("sid-custom-5"), "only a prompt")

    def test_custom_title_bumps_the_content_revision(self) -> None:
        path = self.logdir / "c6.jsonl"
        write_jsonl(path, [
            self._user("sid-custom-6", "2026-12-02T14:00:00Z", "first prompt"),
        ])
        self.ingest()
        before = self.store.content_rev
        append_jsonl(path, [self._rename("sid-custom-6", "Fresh name")])
        self.ingest()
        self.assertGreater(self.store.content_rev, before)
        self.assertEqual(self._title("sid-custom-6"), "Fresh name")

    def test_backfill_sets_current_custom_title_without_touching_costs(self) -> None:
        path = self.logdir / "c7.jsonl"
        write_jsonl(path, [
            self._user("sid-custom-7", "2026-12-02T14:00:00Z", "work on it"),
            {"type": "assistant", "sessionId": "sid-custom-7",
             "cwd": "C:\\work\\fakeproj", "timestamp": "2026-12-02T14:00:30Z",
             "message": {"id": "m-c7", "role": "assistant",
                         "model": "claude-sonnet-4", "stop_reason": "end_turn",
                         "content": [{"type": "text", "text": "done"}],
                         "usage": {"input_tokens": 1000,
                                   "cache_creation_input_tokens": 0,
                                   "cache_read_input_tokens": 500,
                                   "output_tokens": 100}}},
            self._rename("sid-custom-7", "Old rename"),
            self._rename("sid-custom-7", "Newest rename"),
        ])
        self.ingest()
        before_row = dict(self.session("sid-custom-7"))
        before_tokens = self.store.session_token_totals("claude")

        # simulate a database that ingested this file before backfill existed:
        # the stored title is stale and the offset already sits at the end
        self.store.conn.execute(
            "UPDATE sessions SET title = 'Stale', title_source = 'prompt' "
            "WHERE source_id = 'sid-custom-7'")
        self.store.set_meta("claude:custom_title_backfill_done", None)
        self.provider._custom_titles_backfilled = False  # as after an agent restart
        self.ingest()

        row = self.session("sid-custom-7")
        self.assertEqual(row["title"], "Newest rename")
        self.assertEqual(row["title_source"], "custom")
        self.assertEqual(row["cost_usd"], before_row["cost_usd"])
        self.assertEqual(row["context_used_tokens"], before_row["context_used_tokens"])
        self.assertEqual(self.store.session_token_totals("claude"), before_tokens)
        self.assertIsNotNone(self.store.get_meta("claude:custom_title_backfill_done"))
        self.assertEqual(self._title("sid-custom-7"), "Newest rename")

class TestErrorKindWire(ClaudeCase):
    """C4: freshness.errorKind / retryAfterSeconds ride the wire with errors."""

    def fresh_cfg(self):
        return make_config(
            paths={"claudeLogRoot": str(self.logdir)},
            pollIntervals={"claudeLimitsSeconds": 1},
        )

    def usage_source(self, snap: dict) -> dict:
        return next(s for s in snap["sources"] if s["id"] == "usage_api")

    def test_rate_limited_kind_and_retry_after_emitted(self):
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with stub_limits_fetcher({"windows": [], "observedAt": rfc3339(self.now),
                                  "error": "rate limited - retry in 4m",
                                  "errorKind": "rate_limited",
                                  "retryAfterSeconds": 240.0}):
            provider.ingest(self.store, self.now)
        usage = self.usage_source(provider.snapshot(self.store, self.now, PRICE, cfg))
        f = usage["freshness"]
        self.assertEqual(f["error"], "rate limited - retry in 4m")
        self.assertEqual(f["errorKind"], "rate_limited")
        self.assertEqual(f["retryAfterSeconds"], 240.0)

    def test_unknown_kind_with_null_retry(self):
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with stub_limits_fetcher({"windows": [], "observedAt": rfc3339(self.now),
                                  "error": "Install the dock-limits mod",
                                  "errorKind": "unknown",
                                  "retryAfterSeconds": None}):
            provider.ingest(self.store, self.now)
        f = self.usage_source(
            provider.snapshot(self.store, self.now, PRICE, cfg))["freshness"]
        self.assertEqual(f["errorKind"], "unknown")
        self.assertIsNone(f["retryAfterSeconds"])

    def test_kind_absent_without_error_and_cleared_on_success(self):
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with stub_limits_fetcher({"windows": [], "observedAt": rfc3339(self.now),
                                  "error": "network error",
                                  "errorKind": "network",
                                  "retryAfterSeconds": None}):
            provider.ingest(self.store, self.now)
        self.assertEqual(self.usage_source(
            provider.snapshot(self.store, self.now, PRICE, cfg)
        )["freshness"]["errorKind"], "network")

        # a real success clears error + kind: the fields drop off entirely
        later = self.now + timedelta(seconds=5)
        with stub_limits_fetcher({"windows": [{"kind": "five_hour",
                                               "usedPercent": 5.0,
                                               "resetsAt": None, "label": "5h"}],
                                  "observedAt": rfc3339(later), "error": None}):
            provider.ingest(self.store, later)
        f = self.usage_source(provider.snapshot(self.store, later, PRICE, cfg))["freshness"]
        self.assertIsNone(f["error"])
        self.assertNotIn("errorKind", f)
        self.assertNotIn("retryAfterSeconds", f)

    def test_fetcher_exception_maps_to_unknown_kind(self):
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with stub_limits_fetcher(RuntimeError("boom")):
            provider.ingest(self.store, self.now)
        f = self.usage_source(
            provider.snapshot(self.store, self.now, PRICE, cfg))["freshness"]
        self.assertEqual(f["error"], "boom")
        self.assertEqual(f["errorKind"], "unknown")

    def test_local_log_error_infers_kind_from_text(self):
        self.ingest()
        self.store.set_meta("claude:local_log_error", "log directory not found")
        snap = self.snapshot()
        local = next(s for s in snap["sources"] if s["id"] == "local_log")
        self.assertEqual(local["freshness"]["error"], "log directory not found")
        self.assertEqual(local["freshness"]["errorKind"], "unknown")
        self.assertIsNone(local["freshness"]["retryAfterSeconds"])

class TestLastGoodRetention(ClaudeCase):
    """C4 wire rule: last-good limits survive failed fetches <30 min, then drop."""

    GOOD = [{"kind": "five_hour", "usedPercent": 42.0,
             "resetsAt": "2026-12-02T16:00:00Z", "label": "5h"}]

    def run_failure(self, *, observed: datetime | None,
                    at: datetime | None = None) -> dict:
        at = at or self.now
        if observed is not None:
            self.store.set_meta("claude:limits",
                                {"windows": [dict(w) for w in self.GOOD],
                                 "observedAt": rfc3339(observed)})
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with stub_limits_fetcher({"windows": [], "observedAt": rfc3339(at),
                                  "error": "network error",
                                  "errorKind": "network",
                                  "retryAfterSeconds": None}):
            provider.ingest(self.store, at)
        return provider.snapshot(self.store, at, PRICE, cfg)

    def fresh_cfg(self):
        return make_config(
            paths={"claudeLogRoot": str(self.logdir)},
            pollIntervals={"claudeLimitsSeconds": 1},
        )

    def test_last_good_under_30min_kept_with_original_success_time(self):
        success = self.now - timedelta(minutes=20)
        snap = self.run_failure(observed=success)
        self.assertEqual([w["usedPercent"] for w in snap["limits"]], [42.0])
        # observed reset times preserved on the kept windows
        self.assertEqual(snap["limits"][0]["resetsAt"], "2026-12-02T16:00:00Z")
        usage = next(s for s in snap["sources"] if s["id"] == "usage_api")
        self.assertEqual(usage["freshness"]["lastSuccessAt"], rfc3339(success))
        self.assertEqual(usage["freshness"]["error"], "network error")

    def test_last_good_over_30min_dropped(self):
        success = self.now - timedelta(minutes=40)
        snap = self.run_failure(observed=success)
        self.assertEqual(snap["limits"], [])
        usage = next(s for s in snap["sources"] if s["id"] == "usage_api")
        # lastSuccessAt stays factual even when the meters drop
        self.assertEqual(usage["freshness"]["lastSuccessAt"], rfc3339(success))
        self.assertEqual(usage["freshness"]["errorKind"], "network")

    def test_exactly_30min_drops(self):
        snap = self.run_failure(observed=self.now - timedelta(seconds=1800))
        self.assertEqual(snap["limits"], [])

    def test_no_last_good_means_empty_limits(self):
        snap = self.run_failure(observed=None)
        self.assertEqual(snap["limits"], [])
        usage = next(s for s in snap["sources"] if s["id"] == "usage_api")
        self.assertIsNone(usage["freshness"]["lastSuccessAt"])

    def test_success_not_gated_by_age(self):
        cfg = self.fresh_cfg()
        provider = ClaudeProvider(cfg)
        with stub_limits_fetcher({"windows": [dict(w) for w in self.GOOD],
                                  "observedAt": rfc3339(self.now), "error": None}):
            provider.ingest(self.store, self.now)
        snap = provider.snapshot(self.store, self.now, PRICE, cfg)
        self.assertEqual([w["usedPercent"] for w in snap["limits"]], [42.0])

class TestLegacyBackfill(ClaudeCase):
    """C5.4: rows ingested before field extraction gain fields via replay."""

    def seed_pre_feature(self, sid: str, records: list, *,
                         started_at: str | None = None,
                         first_obs: datetime | None = None,
                         last_activity: str = "2026-12-02T02:31:34Z") -> Path:
        """File fully consumed + session row/observations but no field extraction."""
        from agent.ingest import file_identity
        from agent.providers.base import make_observation, opaque_session_id
        path = self.logdir / "proj" / f"{sid}.jsonl"
        write_jsonl(path, records)
        st = path.stat()
        self.store.save_file(str(path), size=st.st_size, mtime=st.st_mtime,
                             offset=st.st_size, identity=file_identity(st))
        opaque = opaque_session_id(sid)
        self.store.upsert_session(provider="claude", opaque_id=opaque,
                                  source_id=sid, project="fakeproj",
                                  model="claude-sonnet-4", state="done",
                                  last_activity=last_activity)
        if started_at is not None:
            self.store.merge_session_fields(
                provider="claude", opaque_id=opaque, source_id=sid,
                fields={"started_at": started_at,
                        "last_activity_at": last_activity})
        if first_obs is not None:
            self.store.add_observation(make_observation(
                provider="claude", source_id="local_log", session_opaque=opaque,
                project="fakeproj", ts=first_obs, model="claude-sonnet-4",
                input_tokens=100, cache_read_tokens=50, cache_write_tokens=20,
                output_tokens=10, dedup_key=f"claude|req:req-{sid}"))
        return path

    @staticmethod
    def usage_record(sid: str, ts: str) -> dict:
        return {"type": "assistant", "sessionId": sid,
                "cwd": "C:\\work\\fakeproj", "timestamp": ts,
                "requestId": f"req-{sid}",
                "message": {"id": f"m-{sid}", "role": "assistant",
                            "model": "claude-sonnet-4", "stop_reason": "end_turn",
                            "content": [],
                            "usage": {"input_tokens": 100,
                                      "cache_creation_input_tokens": 20,
                                      "cache_read_input_tokens": 50,
                                      "output_tokens": 10}}}

    def test_pre_feature_rows_gain_fields_on_replay(self):
        sid = "sid-legacy-0001"
        self.seed_pre_feature(sid, [
            {"type": "user", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
             "timestamp": "2026-12-02T10:00:00Z",
             "message": {"role": "user",
                         "content": [{"type": "text", "text": "fix the build"}]}},
            self.usage_record(sid, "2026-12-02T10:00:20Z"),
        ], first_obs=utc(2026, 12, 2, 10, 0, 20))

        self.ingest()
        row = self.session(sid)
        self.assertEqual(row["started_at"], "2026-12-02T10:00:00Z")
        self.assertEqual(row["context_used_tokens"], 170)  # 100+20+50, output excluded
        self.assertEqual(row["context_size_tokens"], 200_000)
        expected = (100 * 3.0 + 50 * 0.3 + 20 * 3.75 + 10 * 15.0) / 1_000_000.0
        self.assertAlmostEqual(row["cost_usd"], expected, places=6)
        self.assertEqual(row["title"], "fix the build")

        # the replay is idempotent: nothing double-counts on later ingests
        self.assertEqual(self.store.observation_count("claude"), 1)
        self.ingest()
        self.assertEqual(self.store.observation_count("claude"), 1)
        row = self.session(sid)
        self.assertEqual(row["started_at"], "2026-12-02T10:00:00Z")
        self.assertAlmostEqual(row["cost_usd"], expected, places=6)

    def test_started_at_later_than_first_observation_is_repaired(self):
        sid = "sid-legacy-0002"
        self.seed_pre_feature(sid, [
            {"type": "user", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
             "timestamp": "2026-11-29T14:42:16Z",
             "message": {"role": "user",
                         "content": [{"type": "text", "text": "go"}]}},
            self.usage_record(sid, "2026-11-29T14:42:35Z"),
        ], started_at="2026-12-03T02:04:56Z",  # read by newer code: too late
            first_obs=utc(2026, 11, 29, 14, 42, 35),
            last_activity="2026-12-03T03:28:50Z")

        self.ingest()
        self.assertEqual(self.session(sid)["started_at"], "2026-11-29T14:42:16Z")

    def test_healthy_session_file_is_not_replayed(self):
        from agent.ingest import file_identity
        from agent.providers.base import opaque_session_id
        sid = "sid-healthy-0003"
        path = self.seed_pre_feature(sid, [self.usage_record(sid, "2026-12-02T10:00:20Z")],
                                     started_at="2026-12-02T10:00:20Z",
                                     first_obs=utc(2026, 12, 2, 10, 0, 20))
        st = path.stat()
        self.store.save_file(str(path), size=st.st_size, mtime=st.st_mtime,
                             offset=st.st_size, identity=file_identity(st),
                             last_read_at="2026-12-01T00:00:00Z")
        self.ingest()
        self.assertEqual(self.store.get_file(str(path))["last_read_at"],
                         "2026-12-01T00:00:00Z")
        self.assertIsNotNone(self.store.get_session(
            "claude", opaque_session_id(sid))["started_at"])
        self.assertIsNotNone(self.store.get_meta("claude:fields_backfill_done"))

class TestSessionFieldPopulation(ClaudeCase):
    """C5.4: wire startedAt/context/cost filled from the transcript."""

    def test_wire_fields_from_fixture_transcript(self):
        write_jsonl(self.logdir / "fields.jsonl",
                    fixture_records("claude_session_fields.jsonl"))
        self.ingest()
        from agent.providers.base import opaque_session_id
        entries = {s["opaqueId"]: s for s in self.snapshot()["sessions"]}

        bash = entries[opaque_session_id("sid-fields-bash-0001")]
        self.assertEqual(bash["startedAt"], "2026-12-02T10:00:00Z")
        # latest assistant usage: 250 + 60 cache-creation + 2000 cache-read
        self.assertEqual(bash["contextUsedTokens"], 2310)  # output excluded
        self.assertEqual(bash["contextSizeTokens"], 200_000)
        expected = (510 * 3.0 + 3700 * 0.3 + 110 * 3.75 + 85 * 15.0) / 1_000_000.0
        self.assertAlmostEqual(bash["costUsd"], expected, places=6)

        edit = entries[opaque_session_id("sid-fields-edit-0002")]
        self.assertEqual(edit["startedAt"], "2026-12-02T11:00:00Z")
        self.assertEqual(edit["contextUsedTokens"], 1920)  # 320 + 0 + 1600
        self.assertEqual(edit["contextSizeTokens"], 200_000)  # claude-opus-4 = 200k
        # claude-opus-4 priced by the config price table: 620 in, 3100 cr, 55 out
        expected_opus = (620 * 15.0 + 3100 * 1.5 + 0 + 55 * 75.0) / 1_000_000.0
        self.assertAlmostEqual(edit["costUsd"], expected_opus, places=6)

        old = entries[opaque_session_id("sid-fields-old-0003")]
        self.assertEqual(old["startedAt"], "2026-11-20T08:00:00Z")
        self.assertEqual(old["contextUsedTokens"], 480)  # 80 + 0 + 400
        self.assertIsNone(old["contextSizeTokens"])  # claude-haiku-3-5 not in table


class TestBackgroundWire(ClaudeCase):
    """G27 integration: a running background shell shows on the wire."""

    SID = "sid-bg-0001"

    def _transcript(self) -> list[dict]:
        sid, cwd = self.SID, "C:\\work\\fakeproj"
        return [
            {"type": "user", "sessionId": sid, "cwd": cwd,
             "timestamp": "2026-12-02T14:58:00Z",
             "message": {"role": "user",
                         "content": [{"type": "text", "text": "build it"}]}},
            {"type": "assistant", "sessionId": sid, "cwd": cwd,
             "timestamp": "2026-12-02T14:58:50Z", "requestId": "req-bg-1",
             "message": {"id": "msg-bg-1", "role": "assistant",
                         "model": "claude-sonnet-5-5", "stop_reason": "tool_use",
                         "content": [{"type": "tool_use", "id": "tu-bg-1",
                                      "name": "Bash",
                                      "input": {"command": "gradlew assembleDebug",
                                                "description": "build apk",
                                                "run_in_background": True}}],
                         "usage": {"input_tokens": 10,
                                   "cache_creation_input_tokens": 0,
                                   "cache_read_input_tokens": 0,
                                   "output_tokens": 5}}},
            {"type": "user", "sessionId": sid, "cwd": cwd,
             "timestamp": "2026-12-02T14:58:51Z",
             "message": {"role": "user",
                         "content": [{"type": "tool_result",
                                      "tool_use_id": "tu-bg-1",
                                      "content": "Command running in background "
                                                 "with ID: bg-1."}]},
             "toolUseResult": {"backgroundTaskId": "bg-1"}},
            {"type": "assistant", "sessionId": sid, "cwd": cwd,
             "timestamp": "2026-12-02T14:58:55Z", "requestId": "req-bg-2",
             "message": {"id": "msg-bg-2", "role": "assistant",
                         "model": "claude-sonnet-5-5", "stop_reason": "end_turn",
                         "content": [{"type": "text",
                                      "text": "running in background"}],
                         "usage": {"input_tokens": 20,
                                   "cache_creation_input_tokens": 0,
                                   "cache_read_input_tokens": 0,
                                   "output_tokens": 5}}},
        ]

    def setUp(self) -> None:
        super().setUp()
        write_jsonl(self.logdir / "work-fakeproj" / f"{self.SID}.jsonl",
                    self._transcript())
        self.ingest()

    def _session(self, snap: dict) -> dict:
        return snap["sessions"][0]

    def test_running_shell_on_wire_and_background_state(self) -> None:
        snap = self.snapshot(utc(2026, 12, 2, 15, 0, 45))  # turn ended, idle base
        entry = self._session(snap)
        self.assertEqual(entry["state"], "background")
        self.assertEqual(entry["bg"], {
            "tasks": [{"title": "build apk", "kind": "shell", "elapsedS": 115}],
            "agents": [],
        })
        self.assertEqual(set(entry["bg"]["tasks"][0].keys()),
                         {"title", "kind", "elapsedS"})
        # background folds into the contract idle count
        self.assertEqual(snap["counts"], {"running": 0, "waiting": 0, "idle": 1})

    def test_done_hold_stays_done_with_bg(self) -> None:
        snap = self.snapshot(utc(2026, 12, 2, 14, 59, 10))  # within done hold
        entry = self._session(snap)
        self.assertEqual(entry["state"], "done")
        self.assertEqual(entry["bg"]["tasks"][0]["elapsedS"], 20)

    def test_finished_shell_drops_off_wire(self) -> None:
        append_jsonl(self.logdir / "work-fakeproj" / f"{self.SID}.jsonl", [{
            "type": "user", "sessionId": self.SID, "cwd": "C:\\work\\fakeproj",
            "timestamp": "2026-12-02T14:59:30Z",
            "message": {"role": "user", "content":
                        "<task-notification>\n<task-id>bg-1</task-id>\n"
                        "<tool-use-id>tu-bg-1</tool-use-id>\n"
                        "<status>completed</status>\n</task-notification>"},
        }])
        self.ingest(utc(2026, 12, 2, 15, 0, 45))
        snap = self.snapshot(utc(2026, 12, 2, 15, 0, 45))
        entry = self._session(snap)
        self.assertIsNone(entry["bg"])
        self.assertEqual(entry["state"], "idle")


if __name__ == "__main__":
    unittest.main()
