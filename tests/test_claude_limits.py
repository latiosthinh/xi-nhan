"""Claude limits from the dock-limits mod's file: no sign-in, no network.

Synthetic inputs only (temp dirs, fixed clocks).
"""

from __future__ import annotations

import builtins
import json
import os
import re
import tempfile
import unittest
from datetime import timedelta
from pathlib import Path
from unittest.mock import patch

from agent.claude_limits import (
    NO_TURN_ERROR,
    NOT_INSTALLED_ERROR,
    ClaudeLimitsFetcher,
    parse_limits_file,
)
from agent.config import REPO_ROOT
from agent.providers.claude import ClaudeProvider
from agent.store import Store, rfc3339

from tests.helpers import make_config, utc

PRICE: dict = {}
NOW = utc(2026, 12, 2, 15, 0, 0)
OBSERVED = "2026-12-02T14:59:00Z"
FUTURE_5H = "2026-12-02T18:00:00Z"
FUTURE_7D = "2026-12-08T00:00:00Z"


def limits_doc(*windows, observed=OBSERVED, plan=None) -> str:
    doc = {"schema": 1, "observedAt": observed, "windows": list(windows)}
    if plan is not None:
        doc["plan"] = plan
    return json.dumps(doc)


def five(pct=34, resets=FUTURE_5H) -> dict:
    return {"kind": "five_hour", "percentUsed": pct, "resetsAt": resets}


def seven(pct=12, resets=FUTURE_7D) -> dict:
    return {"kind": "seven_day", "percentUsed": pct, "resetsAt": resets}


class Case(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.logdir = self.root / "projects"
        self.logdir.mkdir()
        self.file = self.root / "xperia-dock" / "claude-limits.json"
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        self.cfg = make_config(
            paths={"claudeLogRoot": str(self.logdir),
                   "claudeLimits": str(self.file)},
            pollIntervals={"claudeLimitsSeconds": 1},
        )
        self.provider = ClaudeProvider(self.cfg)

    def write(self, text: str) -> None:
        self.file.parent.mkdir(parents=True, exist_ok=True)
        self.file.write_text(text, encoding="utf-8")

    def refresh(self, now=NOW) -> dict:
        self.provider.ingest(self.store, now)
        return self.provider.snapshot(self.store, now, PRICE, self.cfg)

    @staticmethod
    def usage(snap: dict) -> dict:
        return next(s for s in snap["sources"] if s["id"] == "usage_api")["freshness"]


class TestParse(unittest.TestCase):
    def test_maps_five_hour_and_seven_day(self) -> None:
        parsed = parse_limits_file(limits_doc(five(), seven(), plan="max"))
        kinds = [(w["kind"], w["label"], w["usedPercent"]) for w in parsed["windows"]]
        self.assertEqual(kinds, [("five_hour", "5h", 34.0), ("weekly", "7d", 12.0)])
        self.assertEqual(parsed["planLabel"], "Max")

    def test_opus_and_other_kinds_dropped(self) -> None:
        parsed = parse_limits_file(limits_doc(
            five(), {"kind": "seven_day_opus", "percentUsed": 90},
            {"kind": "seven_day_sonnet", "percentUsed": 40},
            {"kind": "spend_limit", "percentUsed": 50}))
        self.assertEqual([w["kind"] for w in parsed["windows"]], ["five_hour"])

    def test_fable_window_maps_to_model_weekly_fable(self) -> None:
        parsed = parse_limits_file(limits_doc(
            five(), seven(), {"kind": "seven_day_fable", "percentUsed": 31}))
        kinds = [(w["kind"], w["label"], w["usedPercent"]) for w in parsed["windows"]]
        self.assertEqual(kinds, [
            ("five_hour", "5h", 34.0),
            ("weekly", "7d", 12.0),
            ("model_weekly", "Fable", 31.0),
        ])

    def test_fable_kind_match_is_case_insensitive(self) -> None:
        parsed = parse_limits_file(limits_doc({"kind": "Seven_Day_FABLE", "percentUsed": 5}))
        self.assertEqual([w["kind"] for w in parsed["windows"]], ["model_weekly"])

    def test_model_field_containing_fable_maps_to_model_weekly(self) -> None:
        parsed = parse_limits_file(limits_doc(
            {"kind": "seven_day_model", "percentUsed": 22, "model": "claude-fable-1"},
            {"kind": "seven_day_model", "percentUsed": 23, "modelName": "Fable"}))
        self.assertEqual(
            [(w["kind"], w["label"]) for w in parsed["windows"]],
            [("model_weekly", "Fable")],
        )
        self.assertEqual(parsed["windows"][0]["usedPercent"], 22.0)

    def test_model_field_without_fable_is_dropped(self) -> None:
        parsed = parse_limits_file(limits_doc(
            {"kind": "seven_day_model", "percentUsed": 90, "model": "claude-opus-4"}))
        self.assertEqual(parsed["windows"], [])

    def test_percent_clamped(self) -> None:
        parsed = parse_limits_file(limits_doc(five(150)))
        self.assertEqual(parsed["windows"][0]["usedPercent"], 100.0)

    def test_partial_or_wrong_schema_is_none(self) -> None:
        self.assertIsNone(parse_limits_file('{"schema":1,"obs'))
        self.assertIsNone(parse_limits_file("[]"))
        self.assertIsNone(parse_limits_file(json.dumps({"schema": 2, "observedAt": OBSERVED, "windows": []})))
        self.assertIsNone(parse_limits_file(json.dumps({"schema": 1, "windows": []})))
        self.assertIsNone(parse_limits_file(json.dumps({"schema": 1, "observedAt": OBSERVED})))


class TestFetcher(Case):
    def fetch(self) -> dict:
        return ClaudeLimitsFetcher(str(self.file), clock=lambda: NOW.timestamp()).fetch()

    def test_missing_file(self) -> None:
        r = self.fetch()
        self.assertEqual(r["error"], NOT_INSTALLED_ERROR)
        self.assertEqual(r["windows"], [])

    def test_empty_windows(self) -> None:
        self.write(limits_doc())
        r = self.fetch()
        self.assertEqual(r["error"], NO_TURN_ERROR)
        self.assertEqual(r["windows"], [])

    def test_corrupt_marks_keep_last_good(self) -> None:
        self.write("{not json")
        r = self.fetch()
        self.assertTrue(r["corrupt"])
        self.assertIsNone(r["error"])

    def test_good_file(self) -> None:
        self.write(limits_doc(five(), seven()))
        r = self.fetch()
        self.assertIsNone(r["error"])
        self.assertEqual(r["observedAt"], OBSERVED)
        self.assertEqual(len(r["windows"]), 2)


class TestProviderRules(Case):
    def test_good_file_reaches_the_wire(self) -> None:
        self.write(limits_doc(five(34), seven(12)))
        snap = self.refresh()
        by = {w["kind"]: w for w in snap["limits"]}
        self.assertEqual(by["five_hour"]["usedPercent"], 34.0)
        self.assertEqual(by["weekly"]["usedPercent"], 12.0)
        self.assertEqual(by["five_hour"]["resetsAt"], FUTURE_5H)
        self.assertEqual(len(snap["limits"]), 2)  # no Opus
        self.assertIsNone(self.usage(snap)["error"])

    def test_reset_passed_shows_zero_and_no_next_reset(self) -> None:
        self.write(limits_doc(five(88, "2026-12-02T14:00:00Z"), seven()))
        by = {w["kind"]: w for w in self.refresh()["limits"]}
        self.assertEqual(by["five_hour"]["usedPercent"], 0.0)
        # R9: the ELAPSED resetsAt survives -- no invented next reset.
        self.assertEqual(by["five_hour"]["resetsAt"], "2026-12-02T14:00:00Z")
        self.assertLess(by["five_hour"]["resetsAt"], rfc3339(NOW))
        self.assertEqual(by["five_hour"]["elapsedPercent"], 100.0)  # clamped
        self.assertEqual(by["weekly"]["usedPercent"], 12.0)

    def test_window_flips_to_zero_as_time_passes(self) -> None:
        self.write(limits_doc(five(88, "2026-12-02T16:00:00Z")))
        self.refresh()
        later = NOW + timedelta(hours=2)
        snap = self.provider.snapshot(self.store, later, PRICE, self.cfg)
        self.assertEqual(snap["limits"][0]["usedPercent"], 0.0)

    def test_missing_file_reason(self) -> None:
        snap = self.refresh()
        f = self.usage(snap)
        self.assertEqual(f["error"], "Install the dock-limits mod")
        self.assertEqual(snap["limits"], [])
        self.assertTrue(f["stale"])

    def test_empty_windows_reason(self) -> None:
        self.write(limits_doc())
        f = self.usage(self.refresh())
        self.assertEqual(f["error"], "No Claude turn yet - limits appear after the next reply")

    def test_corrupt_file_keeps_last_good(self) -> None:
        self.write(limits_doc(five(34)))
        self.refresh()
        self.write('{"schema":1,"observedAt":"2026')  # torn write
        later = NOW + timedelta(seconds=30)
        snap = self.refresh(later)
        self.assertEqual(snap["limits"][0]["usedPercent"], 34.0)
        f = self.usage(snap)
        self.assertIsNone(f["error"])
        self.assertEqual(f["lastSuccessAt"], OBSERVED)

    def test_corrupt_without_history_gives_plain_reason(self) -> None:
        self.write("garbage")
        f = self.usage(self.refresh())
        self.assertEqual(f["error"], NO_TURN_ERROR)

    def test_file_removed_clears_meters(self) -> None:
        self.write(limits_doc(five(34)))
        self.refresh()
        self.file.unlink()
        snap = self.refresh(NOW + timedelta(seconds=30))
        self.assertEqual(snap["limits"], [])
        self.assertEqual(self.usage(snap)["error"], NOT_INSTALLED_ERROR)

    def test_older_observed_at_never_replaces_newer(self) -> None:
        self.write(limits_doc(five(50), observed="2026-12-02T14:59:00Z"))
        self.refresh()
        self.write(limits_doc(five(10), observed="2026-12-02T14:00:00Z"))
        snap = self.refresh(NOW + timedelta(seconds=30))
        self.assertEqual(snap["limits"][0]["usedPercent"], 50.0)
        self.assertEqual(self.usage(snap)["lastSuccessAt"], "2026-12-02T14:59:00Z")

    def test_newer_observed_at_wins(self) -> None:
        self.write(limits_doc(five(50), observed="2026-12-02T14:00:00Z"))
        self.refresh()
        self.write(limits_doc(five(60), observed="2026-12-02T14:59:30Z"))
        snap = self.refresh(NOW + timedelta(seconds=30))
        self.assertEqual(snap["limits"][0]["usedPercent"], 60.0)

    def test_age_is_exposed_and_stale_flips(self) -> None:
        self.write(limits_doc(five(34), observed="2026-12-02T14:00:00Z"))
        snap = self.refresh()  # 60 min old
        f = self.usage(snap)
        self.assertEqual(f["lastSuccessAt"], "2026-12-02T14:00:00Z")
        self.assertTrue(f["stale"])
        fresh = self.usage(self.refresh(NOW))  # same file, same age
        self.assertEqual(fresh["lastSuccessAt"], "2026-12-02T14:00:00Z")

    def test_fresh_file_not_stale(self) -> None:
        self.write(limits_doc(five(34)))
        self.assertFalse(self.usage(self.refresh())["stale"])

    def test_no_sign_in_wording_in_any_reason(self) -> None:
        reasons = []
        snap = self.refresh()
        reasons.append(self.usage(snap)["error"])
        self.write(limits_doc())
        reasons.append(self.usage(self.refresh(NOW + timedelta(seconds=30)))["error"])
        self.write("{bad")
        self.store.set_meta("claude:limits", None)
        reasons.append(self.usage(self.refresh(NOW + timedelta(seconds=60)))["error"])
        for text in reasons:
            self.assertIsNotNone(text)
            self.assertIsNone(re.search(r"sign[ -]?in|credential|expired", text, re.I), text)
        for kind in ("sign_in_expired",):
            snap = self.provider.snapshot(self.store, NOW, PRICE, self.cfg)
            self.assertNotEqual(self.usage(snap).get("errorKind"), kind)


class TestCodexResetRule(unittest.TestCase):
    def test_codex_window_past_reset_shows_zero(self) -> None:
        from agent.providers.base import wire_limits
        windows = [{"kind": "five_hour", "usedPercent": 91.0,
                    "resetsAt": "2026-12-02T12:00:00Z", "label": "5-hour"}]
        out = wire_limits(windows, rfc3339(NOW))
        self.assertEqual(out[0]["usedPercent"], 0.0)
        # R9: the ELAPSED resetsAt survives -- no invented next reset.
        self.assertEqual(out[0]["resetsAt"], "2026-12-02T12:00:00Z")
        self.assertLess(out[0]["resetsAt"], rfc3339(NOW))
        self.assertEqual(out[0]["elapsedPercent"], 100.0)  # clamped


class TestNoCredentialAccess(Case):
    """No code path may open a file named .credentials.json."""

    def test_full_cycle_never_opens_credentials_file(self) -> None:
        opened: list[str] = []
        real_open = builtins.open
        real_path_open = Path.open
        real_read_text = Path.read_text
        real_read_bytes = Path.read_bytes

        def watch(target) -> None:
            name = str(target).replace("\\", "/").rsplit("/", 1)[-1]
            if name == ".credentials.json":
                opened.append(str(target))
                raise AssertionError("opened .credentials.json")

        def fake_open(file, *a, **kw):
            watch(file)
            return real_open(file, *a, **kw)

        def fake_path_open(self, *a, **kw):
            watch(self)
            return real_path_open(self, *a, **kw)

        def fake_read_text(self, *a, **kw):
            watch(self)
            return real_read_text(self, *a, **kw)

        def fake_read_bytes(self, *a, **kw):
            watch(self)
            return real_read_bytes(self, *a, **kw)

        self.write(limits_doc(five(), seven()))
        with patch.object(builtins, "open", fake_open), \
                patch.object(Path, "open", fake_path_open), \
                patch.object(Path, "read_text", fake_read_text), \
                patch.object(Path, "read_bytes", fake_read_bytes):
            self.refresh()
            self.file.unlink()
            self.refresh(NOW + timedelta(seconds=30))
        self.assertEqual(opened, [])

    def test_config_has_no_credentials_path(self) -> None:
        self.assertFalse(hasattr(self.cfg, "claude_credentials_path"))
        self.assertNotIn("claudeCredentials", self.cfg._data.get("paths", {}))

    def test_default_limits_path_is_local_appdata(self) -> None:
        cfg = make_config()
        with patch.dict("os.environ", {"LOCALAPPDATA": str(self.root)}):
            self.assertEqual(cfg.claude_limits_path,
                             self.root / "xperia-dock" / "claude-limits.json")


class TestLimitsPathResolution(unittest.TestCase):
    """Plain %LOCALAPPDATA% path vs the MSIX package copy; newest mtime wins."""

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.local = Path(tmp.name)
        self.plain = self.local / "xperia-dock" / "claude-limits.json"
        self.pkg = (self.local / "Packages" / "Claude_0123456789abc" / "LocalCache"
                    / "Local" / "xperia-dock" / "claude-limits.json")
        env = patch.dict("os.environ", {"LOCALAPPDATA": str(self.local)})
        env.start()
        self.addCleanup(env.stop)

    def put(self, path: Path, mtime: float) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
        os.utime(path, (mtime, mtime))

    def test_only_plain_path_exists(self) -> None:
        self.put(self.plain, 1_000)
        self.assertEqual(make_config().claude_limits_path, self.plain)

    def test_only_package_path_exists(self) -> None:
        self.put(self.pkg, 1_000)
        self.assertEqual(make_config().claude_limits_path, self.pkg)

    def test_both_exist_newest_wins(self) -> None:
        self.put(self.plain, 2_000)
        self.put(self.pkg, 1_000)
        self.assertEqual(make_config().claude_limits_path, self.plain)
        self.put(self.pkg, 3_000)
        self.assertEqual(make_config().claude_limits_path, self.pkg)

    def test_neither_exists_gives_plain_path_not_installed(self) -> None:
        self.assertEqual(make_config().claude_limits_path, self.plain)
        r = ClaudeLimitsFetcher(str(make_config().claude_limits_path)).fetch()
        self.assertEqual(r["error"], NOT_INSTALLED_ERROR)

    def test_explicit_config_path_wins(self) -> None:
        explicit = self.local / "custom" / "limits.json"
        self.put(self.plain, 9_000)
        self.put(self.pkg, 9_000)
        cfg = make_config(paths={"claudeLimits": str(explicit)})
        self.assertEqual(cfg.claude_limits_path, explicit)

    def test_glob_refreshes_at_most_once_per_minute(self) -> None:
        cfg = make_config()
        self.put(self.plain, 1_000)
        clock = [100.0]
        with patch("agent.config.time.monotonic", lambda: clock[0]):
            self.assertEqual(cfg.claude_limits_path, self.plain)
            self.put(self.pkg, 5_000)  # newer, but inside the 60 s window
            clock[0] = 130.0
            self.assertEqual(cfg.claude_limits_path, self.plain)
            clock[0] = 161.0  # past the window: re-resolved
            self.assertEqual(cfg.claude_limits_path, self.pkg)


class TestAgentSourceHasNoOutwardAuth(unittest.TestCase):
    """grep-style audit of agent/ sources."""

    def sources(self):
        return sorted((REPO_ROOT / "agent").rglob("*.py"))

    def test_no_usage_endpoint_or_anthropic_host(self) -> None:
        for path in self.sources():
            text = path.read_text(encoding="utf-8")
            self.assertNotIn("oauth/usage", text, path.name)
            self.assertNotIn("api.anthropic.com", text, path.name)
            self.assertNotIn(".credentials", text, path.name)
            self.assertNotIn("claudeCredentials", text, path.name)

    def test_authorization_header_only_for_own_loopback_and_server(self) -> None:
        # server.py reads the INBOUND header; __main__.py calls its own
        # daemon on 127.0.0.1; peers.py is the hub's outbound bearer to the
        # configured peers only, and only behind the per-peer TLS pin. Nothing
        # else may mention Authorization.
        allowed = {"server.py", "__main__.py", "peers.py"}
        for path in self.sources():
            if "Authorization" in path.read_text(encoding="utf-8"):
                self.assertIn(path.name, allowed, path.name)
        peers = (REPO_ROOT / "agent" / "peers.py").read_text(encoding="utf-8")
        self.assertIn("getpeercert(binary_form=True) != self._pin_der", peers)
        self.assertIn("CERT_REQUIRED", peers)
        main = (REPO_ROOT / "agent" / "__main__.py").read_text(encoding="utf-8")
        for line in main.splitlines():
            if "Authorization" in line:
                self.assertIn("Bearer", line)
        self.assertIn("http://127.0.0.1:", main)

    def test_no_http_client_in_limits_module(self) -> None:
        text = (REPO_ROOT / "agent" / "claude_limits.py").read_text(encoding="utf-8")
        for needle in ("urllib", "http.client", "requests", "socket"):
            self.assertNotIn(needle, text)


if __name__ == "__main__":
    unittest.main()
