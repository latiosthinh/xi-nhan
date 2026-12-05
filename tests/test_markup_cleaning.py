"""Markup cleaning: XML-like tags in titles/activity must never leak to the wire."""

from __future__ import annotations

import json
import unittest

from agent.ingest import clean_markup_text, extract_session_fields, sanitize_title_text
from agent.providers.base import (
    _session_title, _tool_label, _wire_session, scheduled_task_name, session_activity)

EXACT = '<scheduled-task name="youtube-shorts-post"'


class CleanMarkupTextTests(unittest.TestCase):
    def test_exact_unclosed_tag_becomes_readable(self) -> None:
        self.assertEqual(clean_markup_text(EXACT), 'scheduled-task "youtube-shorts-post"')

    def test_paired_tag_keeps_only_inner_text(self) -> None:
        self.assertEqual(clean_markup_text('<foo bar="x">hello</foo>'), "hello")

    def test_whitespace_collapsed_and_trimmed(self) -> None:
        self.assertEqual(clean_markup_text("  a   <b>  b\n\t c </b>  "), "a b c")

    def test_unclosed_tag_mid_string(self) -> None:
        # R1: `name` is display-allow-listed only on task tags -- on `tool`
        # the attribute drops whole (name AND value)
        self.assertEqual(clean_markup_text("run <tool name=\"x\" now"),
                         "run tool")
        self.assertEqual(clean_markup_text("see <a>unclosed inner"),
                         "see a unclosed inner")

    def test_weird_input_never_raises(self) -> None:
        for weird in ("", None, "<>", "<", "</>", "<a><b></a></b>",
                      "<a b='c'>", '<a b="x>y">', "a < b", "<<a>>",
                      "<foo bar=\"x\"/>", "only </tags> here"):
            clean_markup_text(weird)  # must not raise


class WireCleaningTests(unittest.TestCase):
    def test_wire_title_is_clean_end_to_end(self) -> None:
        fields = extract_session_fields({"type": "summary", "summary": EXACT})
        self.assertEqual(fields.get("title"), 'scheduled-task "youtube-shorts-post"')
        wire = _session_title({"title": fields.get("title")})
        self.assertEqual(wire, "youtube-shorts-post")  # R11: task name as title
        self.assertNotIn("<", wire)
        self.assertEqual(sanitize_title_text(EXACT),
                         'scheduled-task "youtube-shorts-post"')

    def test_dirty_stored_title_cleaned_at_wire_emission(self) -> None:
        wire = _session_title({"title": EXACT})
        self.assertEqual(wire, "youtube-shorts-post")  # R11: never "schedule…"
        self.assertNotIn("<", wire)
        self.assertNotIn("scheduled-task", wire)

    def test_wire_session_cleans_stored_title_and_tool(self) -> None:
        entry = _wire_session(
            {"opaque_id": "s-1", "title": EXACT,
             "tool_name": '<task-notification> <task-id>bhah820j5'},
            "working", {})
        self.assertEqual(entry["title"], "youtube-shorts-post")  # R11
        self.assertNotIn("<", entry["title"])
        self.assertEqual(entry["tool"], "task-notification task-id bhah820j5")
        self.assertNotIn("<", entry["tool"])

    def test_activity_tool_labels_are_clean(self) -> None:
        label = _tool_label('<scheduled-task name="youtube-shorts-post"', "</idle>")
        self.assertEqual(label, 'scheduled-task "youtube-shorts-post"')
        activity = session_activity(
            "working", tool_name='<scheduled-task name="youtube-shorts-post"',
            tool_target=None, last_turn_duration_seconds=None, last_seen=None)
        self.assertTrue(activity.startswith("Scheduled"))  # R11 badge
        self.assertNotIn("<", activity)


class SecretMarkerTests(unittest.TestCase):
    """R1: markup cleanup must not defeat redaction -- no marker, no value."""

    MARKERS = ("password=", "token=", "api_key=")
    ATTRS = (
        ('<x password="hunter2pw">', "hunter2pw"),
        ('<x token="tok-Zx9mQ4rT">', "tok-Zx9mQ4rT"),
        ('<x api_key="key-Zx9mQ4rT">', "key-Zx9mQ4rT"),
    )

    def test_attribute_marker_and_value_absent_from_wire_json(self) -> None:
        # synthetic attribute markers in title AND activity/tool input: the
        # serialized wire session must carry neither the marker nor the value
        for raw, value in self.ATTRS:
            entry = _wire_session(
                {"opaque_id": "s-x", "title": raw,
                 "tool_name": raw, "tool_target": raw},
                "working", {})
            blob = json.dumps(entry)
            for marker in self.MARKERS:
                self.assertNotIn(marker, blob, f"{marker} leaked for {raw!r}")
            self.assertNotIn(value, blob, f"value leaked for {raw!r}")
            self.assertNotIn("<", blob)

    def test_sanitize_drops_attribute_names_and_values(self) -> None:
        self.assertEqual(sanitize_title_text('<x password="hunter2pw">'), "x")
        self.assertEqual(clean_markup_text('<x api_key="key-Zx9mQ4rT" ok="1">'), "x")
        # task tags keep ONLY the name attribute
        self.assertEqual(
            clean_markup_text('<scheduled-task name="t1" token="tok-Zx9mQ4rT"'),
            'scheduled-task "t1"')

    def test_plain_text_secret_runs_redacted_for_old_stored_rows(self) -> None:
        # rows stored before markup cleaning: plain-text secret runs are
        # redacted at emission (value -> "..."), never raw on the wire
        entry = _wire_session(
            {"opaque_id": "s-y", "title": "deploy password=hunter2pw token=tok-Zx9mQ4rT"},
            "idle", {})
        blob = json.dumps(entry)
        self.assertNotIn("hunter2pw", blob)
        self.assertNotIn("tok-Zx9mQ4rT", blob)
        self.assertIn("...", blob)
        entry2 = _wire_session(
            {"opaque_id": "s-z", "tool_name": "Bash",
             "tool_target": "run api_key=key-Zx9mQ4rT"},
            "working", {})
        self.assertNotIn("key-Zx9mQ4rT", json.dumps(entry2))


class ScheduledTaskTitleTests(unittest.TestCase):
    """R11: scheduled-task sessions show the task NAME + Scheduled activity."""

    # exact live inputs (real strings from the live store)
    TITLE_INPUT = '<scheduled-task name="youtube-shorts-post"'
    TOOL_INPUT = '<task-notification> <task-id>bhah820j5'
    TASK_NOTIF_TITLE = '<task-notification> <task-id>bhah820j5</task-id>'

    def test_scheduled_task_title_is_the_task_name(self) -> None:
        entry = _wire_session(
            {"opaque_id": "s-1", "title": self.TITLE_INPUT,
             "tool_name": self.TOOL_INPUT}, "working", {})
        self.assertEqual(entry["title"], "youtube-shorts-post")
        self.assertNotIn("scheduled-task", entry["title"])
        self.assertNotIn("schedule", entry["title"])
        self.assertNotIn("<", entry["title"])
        self.assertTrue(entry["activity"].startswith("Scheduled"))

    def test_task_notification_title_is_the_task_id(self) -> None:
        # real stored row: a title that IS a task-notification shows its task-id
        entry = _wire_session(
            {"opaque_id": "s-2", "title": self.TASK_NOTIF_TITLE}, "idle", {})
        self.assertEqual(entry["title"], "bhah820j5")

    def test_activity_prefixed_scheduled(self) -> None:
        entry = _wire_session(
            {"opaque_id": "s-3", "title": self.TITLE_INPUT,
             "last_activity_at": "2026-12-04T09:54:27Z"}, "idle", {})
        self.assertTrue(entry["activity"].startswith("Scheduled"))
        self.assertIn("Idle since", entry["activity"])
        # no other activity -> "Scheduled" alone
        bare = _wire_session(
            {"opaque_id": "s-4", "title": self.TITLE_INPUT}, "idle", {})
        self.assertEqual(bare["activity"], "Scheduled")
        # tool input alone badges the activity too
        act = session_activity(
            "working", tool_name=self.TOOL_INPUT, tool_target=None,
            last_turn_duration_seconds=None, last_seen=None)
        self.assertTrue(act.startswith("Scheduled"))

    # V1: the title attribute must be named EXACTLY `name`; `display-name`
    # is disallowed and must never appear anywhere in the wire JSON
    NAME_THEN_DISPLAY = ('<scheduled-task name="youtube-shorts-post" '
                         'display-name="SECRET-DISALLOWED"')
    DISPLAY_THEN_NAME = ('<scheduled-task display-name="SECRET-DISALLOWED" '
                         'name="youtube-shorts-post"')
    DISPLAY_ONLY = '<scheduled-task display-name="SECRET-DISALLOWED"'

    def test_v1_exact_name_attribute_wins_in_both_orderings(self) -> None:
        for raw in (self.NAME_THEN_DISPLAY, self.DISPLAY_THEN_NAME):
            entry = _wire_session(
                {"opaque_id": "s-v1", "title": raw,
                 "tool_name": raw, "tool_target": raw}, "working", {})
            self.assertEqual(entry["title"], "youtube-shorts-post")
            blob = json.dumps(entry)
            self.assertNotIn("SECRET-DISALLOWED", blob)
            self.assertNotIn("display-name", blob)

    def test_v1_display_name_only_yields_no_task_name(self) -> None:
        self.assertIsNone(scheduled_task_name(self.DISPLAY_ONLY))
        self.assertIsNone(scheduled_task_name(
            '<scheduled-task task-name="SECRET-DISALLOWED">'))
        self.assertIsNone(scheduled_task_name(
            '<worker-task name="SECRET-DISALLOWED">'))
        entry = _wire_session(
            {"opaque_id": "s-v1b", "title": self.DISPLAY_ONLY}, "idle", {})
        blob = json.dumps(entry)
        self.assertNotIn("SECRET-DISALLOWED", blob)
        self.assertNotEqual(entry["title"], "SECRET-DISALLOWED")

    # V10: ordinary prose that merely *mentions* the words is not task markup
    PROSE_TITLE = "here is how to document the scheduled-task format"
    PROSE_TOOL = "documentation about scheduled-task names and task-notification payloads"

    def test_v10_prose_never_gets_scheduled_label_or_task_name(self) -> None:
        entry = _wire_session(
            {"opaque_id": "s-v10", "title": self.PROSE_TITLE,
             "tool_name": self.PROSE_TOOL}, "idle", {})
        self.assertFalse(entry["activity"].startswith("Scheduled"))
        self.assertEqual(entry["activity"], "Idle")
        self.assertEqual(entry["title"], self.PROSE_TITLE)  # no name from prose
        self.assertIsNone(scheduled_task_name(self.PROSE_TITLE))
        self.assertIsNone(scheduled_task_name(self.PROSE_TOOL))
        self.assertIsNone(scheduled_task_name(
            "documentation about task-notification payloads"))
        act = session_activity(
            "working", tool_name=self.PROSE_TOOL, tool_target=None,
            last_turn_duration_seconds=None, last_seen=None)
        self.assertNotIn("Scheduled", act)

    def test_non_scheduled_title_and_activity_unchanged(self) -> None:
        self.assertEqual(_session_title({"title": "audit current launcher in everything"}),
                         "audit current launcher in everything")
        entry = _wire_session(
            {"opaque_id": "s-5", "title": "audit current launcher in everything"},
            "idle", {})
        self.assertEqual(entry["activity"], "Idle")


if __name__ == "__main__":
    unittest.main()
