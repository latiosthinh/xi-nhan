"""Codex provider: cumulative diffs, no-ops, resets, forks, rate windows."""

from __future__ import annotations

import tempfile
import unittest
from datetime import datetime
from pathlib import Path

from agent.providers.codex import CodexProvider
from agent.store import Store

from tests.helpers import (
    FakeClock,
    append_jsonl,
    fixture_records,
    make_config,
    utc,
    write_jsonl,
)

PRICE = {
    "gpt-5": {"input": 1.25, "output": 10.0,
              "cacheRead": 0.125, "cacheWrite": 1.25},
}


class CodexCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.sessdir = self.root / "sessions"
        self.sessdir.mkdir()
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        self.now = utc(2026, 12, 2, 16, 0, 0)
        self.cfg = make_config(paths={"codexSessionsRoot": str(self.sessdir)})
        self.provider = CodexProvider(self.cfg)

    def ingest(self, now: datetime | None = None) -> None:
        self.provider.ingest(self.store, now or self.now)

    def fixture(self, name: str, *, dirname: str = "run") -> None:
        d = self.sessdir / dirname
        d.mkdir(parents=True, exist_ok=True)
        fname = name if name.startswith("rollout-") else f"rollout-{name}"
        write_jsonl(d / fname, fixture_records(name))

    def snapshot(self, now: datetime | None = None) -> dict:
        return self.provider.snapshot(self.store, now or self.now, PRICE, self.cfg)

    def obs(self) -> list[dict]:
        return self.store.query_observations("codex")


class TestCumulativeDiffs(CodexCase):
    def test_deltas_not_cumulative_totals(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        rows = self.obs()
        self.assertEqual(len(rows), 2)

        # first event bills last_token_usage only (1000 in / 200 cached / 100 out)
        # cached is a subset: wire input = 1000-200 = 800
        self.assertEqual(rows[0]["input_tokens"], 800)
        self.assertEqual(rows[0]["cache_read_tokens"], 200)
        self.assertEqual(rows[0]["output_tokens"], 100)

        # second event bills the cumulative diff (1500 in / 200 cached / 200 out)
        self.assertEqual(rows[1]["input_tokens"], 1300)
        self.assertEqual(rows[1]["cache_read_tokens"], 200)
        self.assertEqual(rows[1]["output_tokens"], 200)

    def test_repeated_identical_totals_noop(self) -> None:
        self.fixture("codex_repeat.jsonl")
        self.ingest()
        rows = self.obs()
        self.assertEqual(len(rows), 1)  # second identical total billed nothing
        self.assertEqual(rows[0]["input_tokens"], 600)  # 700-100 cached

    def test_counter_reset_rebaselines_without_billing(self) -> None:
        self.fixture("codex_reset.jsonl")
        self.ingest()
        rows = self.obs()
        self.assertEqual(len(rows), 1)  # only the first event billed
        self.assertEqual(rows[0]["input_tokens"], 9000)  # 10000-1000 cached
        # baseline now tracks the reset totals
        from agent.providers.base import opaque_session_id
        key = f"codex:baseline:{opaque_session_id('codex-sess-0003')}"
        baseline = self.store.get_meta(key)
        self.assertEqual(baseline["total"]["input_tokens"], 500)

    def test_forked_inherited_history_bills_only_turn_usage(self) -> None:
        self.fixture("codex_fork.jsonl")
        self.ingest()
        rows = self.obs()
        self.assertEqual(len(rows), 2)
        # inherited 5M totals: first event bills only last (1000)
        self.assertEqual(rows[0]["input_tokens"], 200)   # 1000-800 cached
        self.assertEqual(rows[0]["cache_read_tokens"], 800)
        # normal small delta afterwards
        self.assertEqual(rows[1]["input_tokens"], 300)   # 1500-1200
        self.assertEqual(rows[1]["output_tokens"], 200)

    def test_implausible_jump_rebaselines_without_billing(self) -> None:
        self.fixture("codex_jump.jsonl")
        self.ingest()
        rows = self.obs()
        self.assertEqual(len(rows), 1)  # the 7M jump was not billed
        self.assertEqual(rows[0]["input_tokens"], 2000)
        from agent.providers.base import opaque_session_id
        key = f"codex:baseline:{opaque_session_id('codex-sess-0005')}"
        baseline = self.store.get_meta(key)
        self.assertEqual(baseline["total"]["input_tokens"], 9_000_000)

    def test_reingest_idempotent(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        self.ingest()
        self.assertEqual(len(self.obs()), 2)


class TestState(CodexCase):
    def test_task_started_working_complete_done(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-0001"))
        assert row is not None
        self.assertEqual(row["state"], "done")  # last event is task_complete
        self.assertEqual(row["project"], "fakeproj")
        self.assertEqual(row["model"], "gpt-5")

    def test_token_count_marks_working(self) -> None:
        self.fixture("codex_repeat.jsonl")
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-0002"))
        assert row is not None
        self.assertEqual(row["state"], "working")


class TestRateWindows(CodexCase):
    def test_window_minutes_mapping(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        snap = self.snapshot(utc(2026, 12, 2, 11, 0, 0))  # before both resets
        by_kind = {w["kind"]: w for w in snap["limits"]}
        self.assertIn("five_hour", by_kind)
        self.assertIn("weekly", by_kind)
        self.assertEqual(by_kind["five_hour"]["usedPercent"], 40.0)
        self.assertEqual(by_kind["five_hour"]["label"], "5-hour")
        self.assertEqual(by_kind["weekly"]["usedPercent"], 10.0)
        self.assertEqual(by_kind["weekly"]["label"], "Weekly")
        self.assertEqual(by_kind["five_hour"]["resetsAt"],
                         "2026-12-02T12:00:00Z")

    def test_window_seconds_honored_from_window_minutes(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        # primary 300 minutes -> 18000 s; secondary 10080 -> 604800 s
        snap = self.snapshot(utc(2026, 12, 2, 11, 0, 0))
        by_kind = {w["kind"]: w for w in snap["limits"]}
        self.assertEqual(by_kind["five_hour"]["windowSeconds"], 18000)
        self.assertEqual(by_kind["weekly"]["windowSeconds"], 604800)
        # five-hour window [07:00, 12:00), observed 11:00 -> 80%
        self.assertAlmostEqual(by_kind["five_hour"]["elapsedPercent"], 80.0, places=6)

    def test_custom_window_minutes_map_to_seconds(self) -> None:
        d = self.sessdir / "run-min"
        d.mkdir(parents=True, exist_ok=True)
        write_jsonl(d / "rollout-min.jsonl", [
            {"timestamp": "2026-12-02T14:00:00Z", "type": "session_meta",
             "payload": {"id": "codex-sess-min", "cwd": "C:\\work\\fakeproj"}},
            {"timestamp": "2026-12-02T14:00:05Z", "type": "token_count",
             "payload": {
                 "info": {
                     "total_token_usage": {"input_tokens": 20, "cached_input_tokens": 0,
                                           "output_tokens": 5, "total_tokens": 25},
                     "last_token_usage": {"input_tokens": 20, "cached_input_tokens": 0,
                                          "output_tokens": 5, "total_tokens": 25},
                 },
                 "rate_limits": {"windows": [
                     {"window_minutes": 60, "used_percent": 5.0,
                      "resets_at": "2026-12-02T15:00:00Z"},
                     {"window_minutes": 10080, "used_percent": 20.0,
                      "resets_at": "2026-12-09T00:00:00Z"},
                 ]},
             }},
        ])
        self.ingest()
        snap = self.snapshot(utc(2026, 12, 2, 14, 30, 0))
        w60 = next(w for w in snap["limits"] if w["label"] == "60m weekly")
        self.assertEqual(w60["kind"], "model_weekly")
        self.assertEqual(w60["windowSeconds"], 3600)  # 60 * 60, source not kind
        self.assertAlmostEqual(w60["elapsedPercent"], 50.0, places=6)
        w7d = next(w for w in snap["limits"] if w["kind"] == "weekly")
        self.assertEqual(w7d["windowSeconds"], 604800)

    def test_unknown_reset_window_stays_null(self) -> None:
        self.provider._maybe_store_rates(
            self.store,
            [{"kind": "five_hour", "usedPercent": 1.0,
              "resetsAt": None, "label": "5-hour", "windowSeconds": 18000}],
            "2026-12-02T15:00:00Z",
        )
        w = self.snapshot()["limits"][0]
        self.assertIsNone(w["windowSeconds"])
        self.assertIsNone(w["elapsedPercent"])

    def test_newest_rate_sample_retained_regardless_of_arrival(self) -> None:
        # process NEWER file first, then older: older must not overwrite
        self.fixture("rollout-rate-new.jsonl", dirname="run-new")
        self.fixture("rollout-rate-old.jsonl", dirname="run-old")
        # force discovery order: newer file gets the newer mtime
        import os
        new = self.sessdir / "run-new" / "rollout-rate-new.jsonl"
        old = self.sessdir / "run-old" / "rollout-rate-old.jsonl"
        os.utime(new, (2_000_000_000, 2_000_000_000))
        os.utime(old, (1_000_000_000, 1_000_000_000))
        self.ingest()

        meta = self.store.get_meta("codex:rate_windows")
        self.assertEqual(meta["observedAt"], "2026-12-02T15:00:05Z")
        used = {w["kind"]: w["usedPercent"] for w in meta["windows"]}
        self.assertEqual(used["five_hour"], 77.7)
        self.assertEqual(used["weekly"], 44.4)

    def test_older_sample_arriving_later_ignored(self) -> None:
        self.fixture("rollout-rate-new.jsonl", dirname="run-new")
        self.ingest()
        # simulate an older sample arriving afterwards
        self.provider._maybe_store_rates(
            self.store,
            [{"kind": "five_hour", "usedPercent": 1.0,
              "resetsAt": None, "label": "5-hour"}],
            "2026-12-02T09:00:00Z",
        )
        meta = self.store.get_meta("codex:rate_windows")
        self.assertEqual(meta["observedAt"], "2026-12-02T15:00:05Z")


class TestSnapshot(CodexCase):
    def test_no_data_when_empty(self) -> None:
        snap = self.snapshot()
        self.assertEqual(snap["state"], "no_data")
        self.assertEqual(snap["limits"], [])
        self.assertEqual(snap["sessions"], [])
        self.assertEqual(snap["totals"]["today"]["inputTokens"], 0)
        self.assertIsNone(snap["totals"]["today"]["costUsd"])
        for source in snap["sources"]:
            self.assertIsNone(source["freshness"]["lastSuccessAt"])

    def test_ok_with_data_and_priced_totals(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        snap = self.snapshot()
        self.assertEqual(snap["state"], "ok")
        today = snap["totals"]["today"]
        # today buckets: 800+1300 input, 400 cacheRead, 300 output
        self.assertEqual(today["inputTokens"], 2100)
        self.assertEqual(today["cacheReadTokens"], 400)
        self.assertEqual(today["outputTokens"], 300)
        self.assertIsNotNone(today["costUsd"])
        self.assertEqual(snap["todayByModel"][0]["model"], "gpt-5")

    def test_unpriced_model_null_cost(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        snap = self.provider.snapshot(self.store, self.now, {}, self.cfg)
        self.assertIsNone(snap["totals"]["today"]["costUsd"])
        self.assertEqual(snap["totals"]["today"]["inputTokens"], 2100)

    def test_session_tokens_sum(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        snap = self.snapshot()
        self.assertEqual(len(snap["sessions"]), 1)
        # 800+200+100 + 1300+200+200 = 2800
        self.assertEqual(snap["sessions"][0]["tokens"], 2800)


class TestEventMsgWrapper(CodexCase):
    """Real codex CLI >= 0.16x wraps events: {"type":"event_msg","payload":{"type":...}}."""

    def test_event_msg_token_count_bills_and_double_streams_do_not_stack(self) -> None:
        self.fixture("codex_event_msg.jsonl")
        self.ingest()
        rows = self.obs()
        # tur1 bills; tc1 identical totals no-op; tc2 bills diff; tur2 no-op
        self.assertEqual(len(rows), 2)
        # obs1: first sighting bills usage 5000/1000cached/400out -> wire 4000 in
        self.assertEqual(rows[0]["input_tokens"], 4000)
        self.assertEqual(rows[0]["cache_read_tokens"], 1000)
        self.assertEqual(rows[0]["output_tokens"], 400)
        # obs2: cumulative diff 4000/1000cached/300out -> wire 3000 in
        self.assertEqual(rows[1]["input_tokens"], 3000)
        self.assertEqual(rows[1]["cache_read_tokens"], 1000)
        self.assertEqual(rows[1]["output_tokens"], 300)

    def test_event_msg_state_model_and_session_tokens(self) -> None:
        self.fixture("codex_event_msg.jsonl")
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-1001"))
        assert row is not None
        self.assertEqual(row["state"], "done")  # event_msg/task_complete dispatched
        self.assertEqual(row["model"], "gpt-6.2-astra")
        self.assertEqual(row["project"], "synthproj")

        snap = self.snapshot()
        self.assertEqual(snap["state"], "ok")
        self.assertEqual(len(snap["sessions"]), 1)
        # 4000+1000+0+400 + 3000+1000+0+300 = 9700 (= final thread total)
        self.assertEqual(snap["sessions"][0]["tokens"], 9700)
        self.assertEqual(snap["sessions"][0]["project"], "synthproj")
    def test_event_msg_today_totals_priced_and_local_date(self) -> None:
        self.fixture("codex_event_msg.jsonl")
        self.ingest()
        # snapshot priced with DEFAULTS (contains gpt-6.2-astra)
        from agent.config import Config
        snap = self.provider.snapshot(self.store, self.now,
                                      Config.from_dict({}).price_table, self.cfg)
        today = snap["totals"]["today"]
        self.assertEqual(today["inputTokens"], 7000)
        self.assertEqual(today["cacheReadTokens"], 2000)
        self.assertEqual(today["outputTokens"], 700)
        self.assertIsNotNone(today["costUsd"])
        # 7000*1.25 + 2000*0.125 + 700*10 per MTok
        self.assertAlmostEqual(
            today["costUsd"],
            (7000 * 1.25 + 2000 * 0.125 + 700 * 10.0) / 1_000_000.0,
            places=6,
        )
        self.assertEqual(len(snap["todayByModel"]), 1)
        self.assertEqual(snap["todayByModel"][0]["model"], "gpt-6.2-astra")
        # sevenDay mirrors today for same-window data
        self.assertEqual(snap["totals"]["sevenDay"]["inputTokens"], 7000)

    def test_event_msg_rate_limits_extracted(self) -> None:
        self.fixture("codex_event_msg.jsonl")
        self.ingest()
        meta = self.store.get_meta("codex:rate_windows")
        assert isinstance(meta, dict)
        used = {w["kind"]: w["usedPercent"] for w in meta["windows"]}
        self.assertEqual(used["five_hour"], 55.5)
        self.assertEqual(used["weekly"], 22.2)

    def test_token_usage_record_only_file(self) -> None:
        self.fixture("codex_usage_record.jsonl")
        self.ingest()
        rows = self.obs()
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[0]["input_tokens"], 1500)   # 2000-500 cached
        self.assertEqual(rows[0]["cache_read_tokens"], 500)
        self.assertEqual(rows[1]["input_tokens"], 1000)   # diff 1500-500
        self.assertEqual(rows[1]["output_tokens"], 200)

        snap = self.snapshot()
        self.assertEqual(snap["sessions"][0]["tokens"], 3800)
        from agent.providers.base import opaque_session_id
        raw = self.store.get_session("codex", opaque_session_id("codex-sess-1002"))
        assert raw is not None
        self.assertEqual(raw["state"], "done")  # raw; wire may age done->idle
        today = snap["totals"]["today"]
        self.assertEqual(today["inputTokens"], 2500)
        self.assertEqual(today["cacheReadTokens"], 1000)
        self.assertEqual(today["outputTokens"], 300)

    def test_reingest_event_msg_idempotent(self) -> None:
        self.fixture("codex_event_msg.jsonl")
        self.ingest()
        self.ingest()
        self.assertEqual(len(self.obs()), 2)


class TestSessionFields(CodexCase):
    """2c: session cost, context occupancy and turn duration persisted."""

    def test_session_cost_persisted(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-0001"))
        assert row is not None
        # disjoint buckets: 2100 input (non-cached), 400 cache_read, 300 output
        expected = (2100 * 1.25 + 400 * 0.125 + 300 * 10.0) / 1_000_000.0
        self.assertAlmostEqual(row["cost_usd"], expected, places=6)

    def test_unpriced_model_cost_is_null_not_zero(self) -> None:
        d = self.sessdir / "run-mystery"
        d.mkdir(parents=True, exist_ok=True)
        write_jsonl(d / "rollout-m.jsonl", [
            {"timestamp": "2026-12-02T14:00:00Z", "type": "session_meta",
             "payload": {"id": "codex-sess-m", "cwd": "C:\\work\\fakeproj"}},
            {"timestamp": "2026-12-02T14:00:05Z", "type": "token_count",
             "payload": {"model": "mystery-model",
                         "info": {
                             "total_token_usage": {"input_tokens": 10, "cached_input_tokens": 0,
                                                   "output_tokens": 5, "total_tokens": 15},
                             "last_token_usage": {"input_tokens": 10, "cached_input_tokens": 0,
                                                  "output_tokens": 5, "total_tokens": 15},
                         }}},
        ])
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-m"))
        assert row is not None
        self.assertIsNone(row["cost_usd"])

    def test_context_used_and_size_persisted(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-0001"))
        assert row is not None
        # latest usage prompt side = input including cached
        self.assertEqual(row["context_used_tokens"], 1500)
        self.assertEqual(row["context_size_tokens"], 400_000)  # gpt-5

    def test_turn_duration_recorded_on_task_close(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        from agent.providers.base import opaque_session_id
        row = self.store.get_session("codex", opaque_session_id("codex-sess-0001"))
        assert row is not None
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:00:02Z")
        self.assertEqual(row["turn_ended_at"], "2026-12-02T10:06:00Z")
        self.assertEqual(row["last_turn_duration_seconds"], 358.0)

    def test_plan_label_null_for_codex(self) -> None:
        self.assertIsNone(self.snapshot()["planLabel"])


class TestWireEmission(CodexCase):
    """2d: contract session fields on the wire; nulls where codex has no data."""

    def test_fields_emitted_where_data_exists(self) -> None:
        d = self.sessdir / "run-9001"
        d.mkdir(parents=True, exist_ok=True)
        write_jsonl(d / "rollout-codex-9001.jsonl", [
            {"timestamp": "2026-12-02T10:00:00Z", "type": "session_meta",
             "payload": {"id": "codex-sess-9001", "cwd": "C:\\work\\fakeproj"}},
            {"timestamp": "2026-12-02T10:00:01Z", "type": "turn_context",
             "payload": {"cwd": "C:\\work\\fakeproj", "model": "gpt-5"}},
            {"timestamp": "2026-12-02T10:00:02Z", "type": "task_started", "payload": {}},
            {"timestamp": "2026-12-02T10:00:10Z", "type": "token_count",
             "payload": {"info": {
                 "total_token_usage": {"input_tokens": 1000, "cached_input_tokens": 200,
                                       "output_tokens": 100, "total_tokens": 1100},
                 "last_token_usage": {"input_tokens": 1000, "cached_input_tokens": 200,
                                      "output_tokens": 100, "total_tokens": 1100}}}},
            {"timestamp": "2026-12-02T10:06:00Z", "type": "task_complete", "payload": {}},
        ])
        self.ingest()
        snap = self.snapshot(utc(2026, 12, 2, 10, 6, 10))
        self.assertEqual(snap["sessionTotal"], 1)
        entry = snap["sessions"][0]
        self.assertEqual(entry["state"], "done")
        self.assertEqual(entry["model"], "gpt-5")
        self.assertEqual(entry["project"], "fakeproj")
        self.assertEqual(entry["startedAt"], "2026-12-02T10:00:00Z")
        self.assertEqual(entry["lastActivityAt"], "2026-12-02T10:06:00Z")
        self.assertIsNone(entry["turnStartedAt"])  # turn closed by task_complete
        self.assertEqual(entry["lastTurnDurationSeconds"], 358.0)
        self.assertEqual(entry["contextUsedTokens"], 1000)
        self.assertEqual(entry["contextSizeTokens"], 400_000)
        self.assertIsNone(entry["tool"])
        self.assertEqual(entry["activity"], "Finished · 5m 58s turn")
        expected_cost = (800 * 1.25 + 200 * 0.125 + 100 * 10.0) / 1_000_000.0
        self.assertAlmostEqual(entry["costUsd"], expected_cost, places=6)
        self.assertEqual(entry["tokens"], 1100)

    def test_nulls_where_codex_has_no_data(self) -> None:
        d = self.sessdir / "run-9002"
        d.mkdir(parents=True, exist_ok=True)
        write_jsonl(d / "rollout-codex-9002.jsonl", [
            {"timestamp": "2026-12-02T10:05:00Z", "type": "session_meta",
             "payload": {"id": "codex-sess-9002", "cwd": "C:\\work\\bare"}},
        ])
        self.ingest()
        snap = self.snapshot(utc(2026, 12, 2, 10, 5, 10))
        self.assertEqual(snap["sessionTotal"], 1)
        entry = snap["sessions"][0]
        self.assertEqual(entry["startedAt"], "2026-12-02T10:05:00Z")
        self.assertEqual(entry["lastActivityAt"], "2026-12-02T10:05:00Z")
        self.assertEqual(entry["activity"], "Thinking")  # fresh unknown -> working
        self.assertIsNone(entry["tool"])
        for key in ("tokens", "model", "turnStartedAt", "lastTurnDurationSeconds",
                    "contextUsedTokens", "contextSizeTokens", "costUsd"):
            self.assertIsNone(entry[key], key)
            self.assertNotEqual(entry[key], 0, key)

    def test_codex_live_tail_reads_tracked_rollouts_only(self) -> None:
        d = self.sessdir / "run-9003"
        d.mkdir(parents=True, exist_ok=True)
        write_jsonl(d / "rollout-codex-9003.jsonl", [
            {"timestamp": "2026-12-02T10:00:00Z", "type": "session_meta",
             "payload": {"id": "codex-sess-9003", "cwd": "C:\\work\\fakeproj"}},
        ])
        self.ingest()
        write_jsonl(d / "rollout-codex-9004.jsonl", [
            {"timestamp": "2026-12-02T10:00:20Z", "type": "session_meta",
             "payload": {"id": "codex-sess-9004", "cwd": "C:\\work\\other"}},
        ])
        self.provider.live_tail(self.store, self.now)
        from agent.providers.base import opaque_session_id
        self.assertIsNone(self.store.get_session("codex", opaque_session_id("codex-sess-9004")))

        # growth in the tracked rollout is picked up without full discovery
        append_jsonl(d / "rollout-codex-9003.jsonl", [
            {"timestamp": "2026-12-02T10:00:30Z", "type": "task_started", "payload": {}},
        ])
        self.provider.live_tail(self.store, self.now)
        row = self.store.get_session("codex", opaque_session_id("codex-sess-9003"))
        assert row is not None
        self.assertEqual(row["state"], "working")
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:00:30Z")


class TestLimitsWireReasons(CodexCase):
    """G7: contract resetsAt + a specific usage_api reason, never a bare state."""

    def _rollout_with_numeric_resets(self) -> None:
        d = self.sessdir / "run-epoch"
        d.mkdir(parents=True, exist_ok=True)
        write_jsonl(d / "rollout-epoch.jsonl", [
            {"timestamp": "2026-12-02T14:00:00Z", "type": "session_meta",
             "payload": {"id": "codex-sess-epoch", "cwd": "C:\\work\\fakeproj"}},
            {"timestamp": "2026-12-02T14:00:05Z", "type": "token_count",
             "payload": {
                 "info": {
                     "total_token_usage": {"input_tokens": 20, "cached_input_tokens": 0,
                                           "output_tokens": 5, "total_tokens": 25},
                     "last_token_usage": {"input_tokens": 20, "cached_input_tokens": 0,
                                          "output_tokens": 5, "total_tokens": 25},
                 },
                 # real codex shape: primary/secondary, resets_at = epoch s / ms
                 "rate_limits": {
                     "primary": {"used_percent": 14.0, "window_minutes": 300,
                                 "resets_at": 1796220000},
                     "secondary": {"used_percent": 2.0, "window_minutes": 10080,
                                   "resets_at": 1796479200_000},
                 },
             }},
        ])

    def test_numeric_epoch_resets_at_normalized_to_rfc3339(self) -> None:
        self._rollout_with_numeric_resets()
        self.ingest()
        meta = self.store.get_meta("codex:rate_windows")
        for w in meta["windows"]:
            self.assertRegex(w["resetsAt"], r"^\d{4}-\d{2}-\d{2}T.*Z$")
        by_kind = {w["kind"]: w for w in meta["windows"]}
        # 1796220000 epoch s == 1796220000000 epoch ms == 2026-12-02T14:00:00Z
        self.assertEqual(by_kind["five_hour"]["resetsAt"], "2026-12-02T14:00:00Z")
        self.assertEqual(by_kind["weekly"]["resetsAt"], "2026-12-05T14:00:00Z")

        snap = self.snapshot(utc(2026, 12, 2, 13, 10, 0))
        w5 = next(w for w in snap["limits"] if w["kind"] == "five_hour")
        self.assertEqual(w5["resetsAt"], "2026-12-02T14:00:00Z")
        self.assertIsNotNone(w5["elapsedPercent"])  # RFC3339 reset -> real math

    def test_expired_codex_window_keeps_elapsed_reset_on_wire(self) -> None:
        # R9: EXPIRED window, real codex shape (resets_at = numeric epoch in
        # the past): usage zeroes but the ELAPSED resetsAt survives the wire so
        # Android renders "reset"; never a dash, never an invented next reset.
        import json
        from agent.providers.base import wire_limits
        from agent.providers.codex import _rate_windows_from
        # 1796212800 epoch s == 2026-12-02T12:00:00Z, observed 4h later
        raw = {"window_minutes": 300, "used_percent": 91.0, "resets_at": 1796212800}
        w = wire_limits(_rate_windows_from({"windows": [raw]}),
                        "2026-12-02T16:00:00Z")[0]
        self.assertEqual(w["usedPercent"], 0.0)
        self.assertEqual(w["resetsAt"], "2026-12-02T12:00:00Z")  # elapsed, still past
        self.assertEqual(w["elapsedPercent"], 100.0)  # clamped: window fully elapsed
        # the same real shape straight through wire_limits (tolerated keys)
        w2 = wire_limits([raw], "2026-12-02T16:00:00Z")[0]
        self.assertEqual(w2["usedPercent"], 0.0)
        self.assertEqual(w2["resetsAt"], "2026-12-02T12:00:00Z")
        # the reset note survives serialization
        self.assertIn("2026-12-02T12:00:00Z", json.dumps(w))

    def test_wire_limits_heal_numeric_epoch_meta(self) -> None:
        # meta persisted by older agents: wire boundary normalizes anyway
        from agent.providers.base import wire_limits
        out = wire_limits(
            [{"kind": "five_hour", "usedPercent": 16.0,
              "resetsAt": 1796220000, "label": "5-hour", "windowSeconds": 18000}],
            "2026-12-02T11:00:00Z",
        )
        self.assertEqual(out[0]["resetsAt"], "2026-12-02T14:00:00Z")
        # window [09:00, 14:00), observed 11:00 -> 40%
        self.assertAlmostEqual(out[0]["elapsedPercent"], 40.0, places=6)

    def _usage_source(self, now) -> dict:
        return next(s for s in self.snapshot(now)["sources"]
                    if s["id"] == "usage_api")["freshness"]

    def test_usage_api_freshness_tracks_rate_samples(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        observed = self.store.get_meta("codex:rate_windows")["observedAt"]
        f = self._usage_source(utc(2026, 12, 2, 10, 6, 0))
        self.assertEqual(f["lastSuccessAt"], observed)
        self.assertEqual(f["lastAttemptAt"], observed)
        self.assertFalse(f["stale"])
        self.assertIsNone(f["error"])

    def test_usage_api_stale_sample_carries_exact_reason(self) -> None:
        self.fixture("codex_cumulative.jsonl")
        self.ingest()
        observed = self.store.get_meta("codex:rate_windows")["observedAt"]
        f = self._usage_source(utc(2026, 12, 2, 12, 30, 0))  # > 15 min later
        self.assertTrue(f["stale"])
        self.assertEqual(f["lastSuccessAt"], observed)  # still the real sample
        self.assertIn("stale", f["error"])
        self.assertIn(observed, f["error"])  # says exactly when Codex last reported
        self.assertEqual(f["errorKind"], "unknown")  # explicit: no keyword inference
        self.assertIsNone(f["retryAfterSeconds"])

    def test_usage_api_no_error_when_no_samples_but_root_present(self) -> None:
        # absence is not a failure (and keeps freshness at the 4-key shape)
        self.ingest()
        f = self._usage_source(self.now)
        self.assertIsNone(f["error"])
        self.assertNotIn("errorKind", f)
        self.assertIsNone(f["lastSuccessAt"])

    def test_usage_api_error_when_sessions_root_missing(self) -> None:
        cfg2 = make_config(paths={"codexSessionsRoot": str(self.root / "nope")})
        CodexProvider(cfg2).ingest(self.store, self.now)
        f = next(s for s in CodexProvider(cfg2)
                 .snapshot(self.store, self.now, PRICE, cfg2)["sources"]
                 if s["id"] == "usage_api")["freshness"]
        self.assertEqual(f["error"], "no rate-limit data: sessions directory not found")
        self.assertEqual(f["errorKind"], "unknown")

if __name__ == "__main__":
    unittest.main()
