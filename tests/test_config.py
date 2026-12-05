"""Config: defaults, typed accessors, validation errors, secret-safe repr."""

from __future__ import annotations

import json
import os
import tempfile
import unittest
from pathlib import Path

from agent.config import (
    DEFAULTS,
    REPO_ROOT,
    Config,
    ConfigError,
    load_config,
    resolve_config_path,
)
from agent.state import StateTimings

EXAMPLE = REPO_ROOT / "config.example.json"


class TestDefaults(unittest.TestCase):
    def test_empty_dict_gets_all_defaults(self) -> None:
        cfg = Config.from_dict({})
        self.assertEqual(cfg.port, 8765)
        self.assertEqual(cfg.inactivity_sleep_minutes, 10)
        self.assertEqual(cfg.worry_percent, 90)
        self.assertEqual(cfg.poll_interval("claudeLimitsSeconds"), 15)
        self.assertTrue(cfg.provider_enabled("claude"))
        self.assertTrue(cfg.provider_enabled("codex"))
        self.assertEqual(cfg.price_for("claude-sonnet-4")["input"], 3.0)
        self.assertEqual(cfg.price_for("no-such-model"), None)
        self.assertEqual(cfg.ingest_max_files, 200)
        self.assertEqual(cfg.ingest_max_bytes, 5 * 1024 * 1024)
        self.assertEqual(cfg.codex_max_plausible_tokens, 5_000_000)
        self.assertEqual(cfg.done_hold_seconds, 30)
        self.assertEqual(cfg.work_lease_seconds, 60)
        self.assertEqual(cfg.ambiguous_activity_timeout_seconds, 300)
        self.assertGreater(cfg.freshness_budget_seconds, 0)
        st = StateTimings.from_config(cfg)
        self.assertEqual(st.work_lease_seconds, 60.0)
        self.assertEqual(st.done_hold_seconds, 30.0)

    def test_example_config_loads(self) -> None:
        cfg = load_config(EXAMPLE)
        self.assertEqual(cfg.port, 8765)
        self.assertEqual(cfg.worry_percent, 90)
        self.assertIn("claude-sonnet-4", cfg.price_table)
        self.assertNotIn("_comment", cfg.price_table)
        self.assertEqual(cfg.work_lease_seconds, 60)
        self.assertEqual(cfg.done_hold_seconds, 30)

    def test_overrides_merge_not_replace(self) -> None:
        cfg = Config.from_dict({"pollIntervals": {"ingestSeconds": 9}})
        self.assertEqual(cfg.poll_interval("ingestSeconds"), 9)
        self.assertEqual(cfg.poll_interval("claudeLimitsSeconds"), 15)

    def test_paths_defaults(self) -> None:
        cfg = Config.from_dict({})
        self.assertTrue(str(cfg.claude_log_root).endswith(".claude/projects")
                        or ".claude" in str(cfg.claude_log_root))
        self.assertTrue(str(cfg.codex_sessions_root).endswith(".codex/sessions")
                        or ".codex" in str(cfg.codex_sessions_root))
        self.assertTrue(cfg.store_path.is_absolute())

    def test_paths_override(self) -> None:
        cfg = Config.from_dict({"paths": {"claudeLogRoot": "D:/tmp/logs",
                                          "store": "D:/tmp/x.db"}})
        self.assertEqual(str(cfg.claude_log_root).replace("\\", "/"), "D:/tmp/logs")
        self.assertEqual(str(cfg.store_path).replace("\\", "/"), "D:/tmp/x.db")


class TestPriceFamily(unittest.TestCase):
    """resolve_price: exact wins, family fallback, unknown stays null."""

    def test_exact_match_wins_over_family(self) -> None:
        cfg = Config.from_dict({"priceTable": {
            "acme-pro": {"input": 1.0, "output": 2.0, "cacheRead": 0.1, "cacheWrite": 1.0},
            "acme-pro-2": {"input": 9.0, "output": 8.0, "cacheRead": 0.9, "cacheWrite": 7.0},
        }})
        self.assertEqual(cfg.price_for("acme-pro-2")["input"], 9.0)  # exact, not acme-pro
        self.assertEqual(cfg.price_for("acme-pro")["input"], 1.0)

    def test_family_fallback_for_future_version(self) -> None:
        cfg = Config.from_dict({"priceTable": {
            "acme-pro": {"input": 1.0, "output": 2.0, "cacheRead": 0.1, "cacheWrite": 1.0},
        }})
        got = cfg.price_for("acme-pro-9")
        assert got is not None
        self.assertEqual(got["input"], 1.0)
        self.assertEqual(got["output"], 2.0)

    def test_unknown_model_is_null(self) -> None:
        cfg = Config.from_dict({})
        self.assertIsNone(cfg.price_for("gemini-3-pro"))
        self.assertIsNone(cfg.price_for(""))

    def test_default_real_models_are_priced(self) -> None:
        cfg = Config.from_dict({})
        self.assertEqual(cfg.price_for("claude-opus-5-5")["cacheWrite"], 18.75)
        self.assertEqual(cfg.price_for("gpt-6.2-astra")["input"], 1.25)
        # family: future versions still price
        self.assertIsNotNone(cfg.price_for("claude-sonnet-4-6"))
        self.assertIsNotNone(cfg.price_for("gpt-7"))

    def test_example_table_includes_real_models(self) -> None:
        cfg = load_config(EXAMPLE)
        self.assertIn("claude-opus-5-5", cfg.price_table)
        self.assertIn("gpt-6.2-astra", cfg.price_table)

    def test_bucket_cost_family_fallback(self) -> None:
        from agent.providers.base import bucket_cost
        price = {"gpt-5": {"input": 1.25, "output": 10.0,
                           "cacheRead": 0.125, "cacheWrite": 1.25}}
        by_model = {"gpt-6.2-astra": {"inputTokens": 1_000_000, "cacheReadTokens": 0,
                                      "cacheWriteTokens": 0, "outputTokens": 0}}
        cost = bucket_cost(by_model, price)
        self.assertIsNotNone(cost)
        self.assertAlmostEqual(cost, 1.25, places=6)

    def test_bucket_cost_unknown_stays_null(self) -> None:
        from agent.providers.base import bucket_cost
        price = {"gpt-5": {"input": 1.25, "output": 10.0,
                           "cacheRead": 0.125, "cacheWrite": 1.25}}
        by_model = {"mystery-model": {"inputTokens": 10, "cacheReadTokens": 0,
                                      "cacheWriteTokens": 0, "outputTokens": 0}}
        self.assertIsNone(bucket_cost(by_model, price))


class TestContextTable(unittest.TestCase):
    """resolve_context_size: exact known variant -> size, unknown -> None (never 0)."""

    def test_known_models_resolve(self) -> None:
        cfg = Config.from_dict({})
        self.assertEqual(cfg.context_size_for("claude-opus-5-5"), 1_000_000)
        self.assertEqual(cfg.context_size_for("claude-sonnet-4"), 200_000)

    def test_unknown_model_is_none_never_zero(self) -> None:
        cfg = Config.from_dict({})
        self.assertIsNone(cfg.context_size_for("gemini-3-pro"))
        self.assertIsNone(cfg.context_size_for("claude-mystery"))
        self.assertIsNone(cfg.context_size_for(""))
        self.assertIsNotNone(cfg.context_size_for("claude-sonnet-4"))

    def test_unknown_variant_does_not_inherit_family_size(self) -> None:
        # capacities differ inside a family (opus-4 = 200k, opus-5-5 = 1M):
        # an unknown variant is honestly unknown, not guessed
        cfg = Config.from_dict({})
        self.assertIsNone(cfg.context_size_for("claude-opus-5-6"))
        self.assertIsNone(cfg.context_size_for("claude-sonnet-4-6"))
        self.assertIsNone(cfg.context_size_for("claude-opus-6"))

    def test_override_merges_and_wins(self) -> None:
        cfg = Config.from_dict({"contextTable": {"claude-sonnet-4": 1}})
        self.assertEqual(cfg.context_size_for("claude-sonnet-4"), 1)
        self.assertEqual(cfg.context_size_for("claude-opus-5-5"), 1_000_000)

    def test_example_config_context_table(self) -> None:
        cfg = load_config(EXAMPLE)
        self.assertEqual(cfg.context_size_for("claude-opus-5-5"), 1_000_000)
        self.assertEqual(cfg.context_size_for("claude-sonnet-4"), 200_000)
        self.assertNotIn("_comment", cfg.context_table)

    def test_bad_context_entry(self) -> None:
        self._expect_error({"contextTable": {"m": 0}}, "contextTable.m")
        self._expect_error({"contextTable": {"m": -5}}, "contextTable.m")
        self._expect_error({"contextTable": {"m": "big"}}, "contextTable.m")
        self._expect_error({"contextTable": ["claude-sonnet-4"]}, "contextTable")

    def _expect_error(self, data: dict, fragment: str) -> None:
        with self.assertRaises(ConfigError) as ctx:
            Config.from_dict(data)
        self.assertIn(fragment, str(ctx.exception))


class TestValidation(unittest.TestCase):
    def _expect_error(self, data: dict, fragment: str) -> None:
        with self.assertRaises(ConfigError) as ctx:
            Config.from_dict(data)
        self.assertIn(fragment, str(ctx.exception))

    def test_bad_port(self) -> None:
        self._expect_error({"port": 99999}, "port")
        self._expect_error({"port": "8765"}, "port")

    def test_bad_worry_percent(self) -> None:
        self._expect_error({"worryPercent": 150}, "worryPercent")
        self._expect_error({"worryPercent": -1}, "worryPercent")

    def test_bad_sleep_minutes(self) -> None:
        self._expect_error({"inactivitySleepMinutes": 0}, "inactivitySleepMinutes")
        self._expect_error({"inactivitySleepMinutes": "ten"}, "inactivitySleepMinutes")

    def test_bad_timings_lease(self) -> None:
        self._expect_error({"timings": {"workLeaseSeconds": -1}}, "timings.workLeaseSeconds")
        self._expect_error({"timings": {"workLeaseSeconds": "sixty"}}, "timings.workLeaseSeconds")
        self._expect_error({"timings": {"doneHoldSeconds": "x"}}, "timings.doneHoldSeconds")

    def test_bad_poll_interval(self) -> None:
        self._expect_error({"pollIntervals": {"ingestSeconds": 0}}, "pollIntervals.ingestSeconds")
        self._expect_error({"pollIntervals": {"ingestSeconds": 1.5}}, "pollIntervals.ingestSeconds")

    def test_bad_live_tail_interval(self) -> None:
        self._expect_error({"pollIntervals": {"liveTailSeconds": 0}},
                           "pollIntervals.liveTailSeconds")
        self._expect_error({"pollIntervals": {"liveTailSeconds": 2.5}},
                           "pollIntervals.liveTailSeconds")

    def test_bad_max_sessions(self) -> None:
        self._expect_error({"maxSessionsPerProvider": 0}, "maxSessionsPerProvider")
        self._expect_error({"maxSessionsPerProvider": 1.5}, "maxSessionsPerProvider")
        self._expect_error({"maxSessionsPerProvider": "ten"}, "maxSessionsPerProvider")

    def test_bad_price_entry(self) -> None:
        self._expect_error({"priceTable": {"m": {"input": 1.0}}}, "missing price field")
        self._expect_error(
            {"priceTable": {"m": {"input": -1, "output": 1, "cacheRead": 1, "cacheWrite": 1}}},
            "priceTable.m.input",
        )

    def test_bad_night_dim_time(self) -> None:
        self._expect_error({"nightDim": {"start": "25:00"}}, "nightDim.start")
        self._expect_error({"nightDim": {"end": "nope"}}, "nightDim.end")

    def test_invalid_json_message(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "bad.json"
            p.write_text("{not json", encoding="utf-8")
            with self.assertRaises(ConfigError) as ctx:
                load_config(p)
            self.assertIn("invalid JSON", str(ctx.exception))

    def test_bom_config_loads(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "bom.json"
            p.write_bytes(b"\xef\xbb\xbf" + json.dumps({"port": 9001}).encode("utf-8"))
            cfg = load_config(p)
            self.assertEqual(cfg.port, 9001)

    def test_missing_file_message(self) -> None:
        with self.assertRaises(ConfigError) as ctx:
            load_config(Path("definitely/not/here.json"))
        self.assertIn("not found", str(ctx.exception))


class TestEnvAndPath(unittest.TestCase):
    def test_env_var_wins(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "custom.json"
            p.write_text(json.dumps({"port": 9001}), encoding="utf-8")
            old = os.environ.get("XPX_CONFIG")
            os.environ["XPX_CONFIG"] = str(p)
            try:
                self.assertEqual(resolve_config_path(None), p)
                cfg = load_config(None)
                self.assertEqual(cfg.port, 9001)
            finally:
                if old is None:
                    del os.environ["XPX_CONFIG"]
                else:
                    os.environ["XPX_CONFIG"] = old

    def test_example_fallback_when_no_env(self) -> None:
        old = os.environ.pop("XPX_CONFIG", None)
        try:
            # repo has no config.json (gitignored); fallback must be the example
            if (REPO_ROOT / "config.json").exists():
                self.skipTest("local config.json present; fallback path not observable")
            self.assertEqual(resolve_config_path(None), EXAMPLE)
        finally:
            if old is not None:
                os.environ["XPX_CONFIG"] = old


class TestSecrets(unittest.TestCase):
    def test_repr_redacts_secrets(self) -> None:
        cfg = Config.from_dict({
            "lan": {"token": "lan-secret-value"},
            "pairingToken": "pair-secret-value",
            "pin": "1234",
        })
        text = repr(cfg)
        self.assertNotIn("lan-secret-value", text)
        self.assertNotIn("pair-secret-value", text)
        self.assertIn("***", text)
        # non-secret values still visible for debugging
        self.assertIn("8765", text)

    def test_str_matches_repr(self) -> None:
        cfg = Config.from_dict({"pairingToken": "hidden-value"})
        self.assertNotIn("hidden-value", str(cfg))


class TestCadenceAndBound(unittest.TestCase):
    """2d knobs: live-tail cadence and the ranked payload bound."""

    def test_live_tail_seconds_default_and_override(self) -> None:
        cfg = Config.from_dict({})
        self.assertEqual(cfg.live_tail_seconds, 2)
        self.assertEqual(cfg.poll_interval("liveTailSeconds"), 2)
        cfg = Config.from_dict({"pollIntervals": {"liveTailSeconds": 1}})
        self.assertEqual(cfg.live_tail_seconds, 1)

    def test_max_sessions_per_provider_default_and_override(self) -> None:
        cfg = Config.from_dict({})
        self.assertEqual(cfg.max_sessions_per_provider, 20)
        cfg = Config.from_dict({"maxSessionsPerProvider": 10})
        self.assertEqual(cfg.max_sessions_per_provider, 10)


if __name__ == "__main__":
    unittest.main()
