"""G27 agent side: background shells / monitors / subagents from transcripts.

Synthetic transcript lines (the real Claude Code jsonl shape), fixed `now`.
"""

from __future__ import annotations

import json
import tempfile
import unittest
import os
from datetime import datetime, timedelta
from pathlib import Path
from unittest import mock

from agent.background import (
    MAX_WIRE_ITEMS,
    TITLE_MAX_CHARS,
    TRANSCRIPT_STALE_SECONDS,
    BgScanner,
    scan_background,
    scan_transcript_file,
    short_model,
    wire_bg,
)
from agent.state import with_background
from tests.helpers import (
    append_jsonl,
    make_config,
    seed_limits_attempt,
    utc,
    write_jsonl,
)

NOW = utc(2026, 12, 4, 12, 0, 0)
T0 = "2026-12-04T11:59:00Z"


def tu(id_: str, name: str, inp: dict) -> dict:
    return {"type": "tool_use", "id": id_, "name": name, "input": inp}


def tr(id_: str, content, result: dict | None = None) -> dict:
    block: dict = {"type": "tool_result", "tool_use_id": id_, "content": content}
    return block


def assistant(sid: str, ts: str, blocks: list,
              model: str = "claude-sonnet-5-5") -> dict:
    return {"type": "assistant", "sessionId": sid, "timestamp": ts,
            "message": {"role": "assistant", "model": model, "content": blocks}}


def user(sid: str, ts: str, content, result: dict | None = None) -> dict:
    rec = {"type": "user", "sessionId": sid, "timestamp": ts,
           "message": {"role": "user", "content": content}}
    if result is not None:
        rec["toolUseResult"] = result
    return rec


def shell_start(sid: str = "s1", ts: str = T0, tuid: str = "tu-1",
                bg_id: str = "bg-1", description: str = "build apk",
                command: str = "./gradlew assembleDebug") -> list[dict]:
    return [
        assistant(sid, ts, [tu(tuid, "Bash", {
            "command": command, "description": description,
            "run_in_background": True})]),
        user(sid, ts, [tr(tuid, f"Command running in background with ID: {bg_id}.")],
             {"backgroundTaskId": bg_id}),
    ]


def notify(sid: str, ts: str, task_id: str, tool_use_id: str,
           status: str = "completed") -> dict:
    return user(sid, ts,
                f"<task-notification>\n<task-id>{task_id}</task-id>\n"
                f"<tool-use-id>{tool_use_id}</tool-use-id>\n"
                f"<status>{status}</status>\n</task-notification>")


def blob_echo(sid: str, blocks: list, role: str = "assistant") -> dict:
    """api-request-blob: API request echo of earlier blocks, NO timestamp."""
    return {"type": "api-request-blob", "hash": "h1", "sessionId": sid,
            "message": {"role": role, "content": blocks}}


class TestShell(unittest.TestCase):
    def test_shell_start_one_task_title_and_elapsed(self) -> None:
        items = scan_background(shell_start(), NOW)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["kind"], "shell")
        bg = wire_bg(items, NOW)
        assert bg is not None
        self.assertEqual(bg, {
            "tasks": [{"title": "build apk", "kind": "shell", "elapsedS": 60}],
            "agents": [],
        })

    def test_title_falls_back_to_command_prefix(self) -> None:
        lines = shell_start(description="",
                            command="./gradlew assembleDebug --console=plain")
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        self.assertEqual(bg["tasks"][0]["title"],
                         "./gradlew assembleDebug --console=plain"[:60])

    def test_shell_complete_via_task_notification_any_status(self) -> None:
        for status in ("completed", "failed", "stopped"):
            lines = shell_start() + [
                notify("s1", "2026-12-04T11:59:30Z", "bg-1", "tu-1", status)]
            self.assertEqual(scan_background(lines, NOW), [], status)

    def test_task_notification_matches_tool_use_id_only(self) -> None:
        lines = shell_start() + [
            notify("s1", "2026-12-04T11:59:30Z", "other-id", "tu-1")]
        self.assertEqual(scan_background(lines, NOW), [])


class TestMonitor(unittest.TestCase):
    def _lines(self) -> list[dict]:
        return [
            assistant("s1", "2026-12-04T11:00:00Z", [tu("tu-2", "Monitor", {
                "description": "watch logs", "command": "tail -f log.txt",
                "timeout_ms": 3600000})]),
            user("s1", "2026-12-04T11:00:01Z",
                 [tr("tu-2", "Monitor started (task m-1, expires in 60m ...")],
                 {"taskId": "m-1", "timeoutMs": 3600000, "persistent": False}),
        ]

    def test_monitor_kind_and_expires_in(self) -> None:
        now = utc(2026, 12, 4, 11, 30, 0)
        bg = wire_bg(scan_background(self._lines(), now), now)
        assert bg is not None
        self.assertEqual(bg["tasks"], [{
            "title": "watch logs", "kind": "monitor",
            "elapsedS": 1800, "expiresInS": 1800}])
        self.assertEqual(bg["agents"], [])

    def test_monitor_expiry_drops_item(self) -> None:
        past = utc(2026, 12, 4, 12, 0, 0)  # >= expiresAt (11:00 + 60m)
        self.assertEqual(scan_background(self._lines(), past), [])
        items = scan_background(self._lines(), utc(2026, 12, 4, 11, 0, 0))
        self.assertIsNone(wire_bg(items, past))

    def test_monitor_expiry_from_content_minutes_when_no_result_meta(self) -> None:
        lines = [
            assistant("s1", T0, [tu("tu-2", "Monitor", {
                "description": "watch", "command": "tail -f log.txt",
                "timeout_ms": 3600000})]),
            user("s1", T0, [tr("tu-2", "Monitor started (task m-1, expires in 60m")]),
        ]
        bg = wire_bg(scan_background(lines, NOW), NOW)  # NOW = 11:59 + 1m
        assert bg is not None
        self.assertEqual(bg["tasks"][0]["expiresInS"], 3540)


class TestSubagents(unittest.TestCase):
    def test_pending_agent_then_finished(self) -> None:
        lines = [assistant("s1", T0, [tu("tu-3", "Agent", {
            "description": "explore codebase", "subagent_type": "Explore",
            "prompt": "look around"})])]
        items = scan_background(lines, NOW)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["kind"], "agent")
        bg = wire_bg(items, NOW)
        assert bg is not None
        self.assertEqual(bg["agents"], [{
            "title": "explore codebase", "model": "sonnet-5-5", "elapsedS": 60}])
        # normal tool_result = the sync call finished
        lines.append(user("s1", "2026-12-04T11:59:20Z",
                          [tr("tu-3", "done exploring")]))
        self.assertEqual(scan_background(lines, NOW), [])

    def test_agent_model_input_overrides_parent(self) -> None:
        lines = [assistant("s1", T0, [tu("tu-3", "Task", {
            "description": "scan", "model": "claude-opus-4-1-20250805"})])]
        items = scan_background(lines, NOW, parent_model="claude-sonnet-5-5")
        self.assertEqual(items[0]["model"], "claude-opus-4-1-20250805")
        self.assertEqual(wire_bg(items, NOW)["agents"][0]["model"], "opus-4-1")

    def test_parent_model_fallback(self) -> None:
        lines = [assistant("s1", T0, [tu("tu-3", "Task", {"description": "scan"})],
                           model="claude-sonnet-4-20250514")]
        items = scan_background(lines, NOW, parent_model="claude-sonnet-4-20250514")
        self.assertEqual(wire_bg(items, NOW)["agents"][0]["model"], "sonnet-4")

    def test_background_agent_async_launch_and_stop(self) -> None:
        lines = [
            assistant("s1", T0, [tu("tu-4", "Task", {
                "description": "deep scan", "subagent_type": "general-purpose"})]),
            user("s1", "2026-12-04T11:59:02Z",
                 [tr("tu-4", "Async agent launched successfully")],
                 {"isAsync": True, "status": "async_launched",
                  "agentId": "a652abc", "description": "deep scan",
                  "resolvedModel": "claude-sonnet-5-5"}),
        ]
        items = scan_background(lines, NOW)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["id"], "a652abc")
        bg = wire_bg(items, NOW)
        assert bg is not None
        self.assertEqual(bg["agents"], [{
            "title": "deep scan", "model": "sonnet-5-5", "elapsedS": 60}])
        # drops at its task-notification (task-id match)
        by_task = lines + [notify("s1", "2026-12-04T11:59:40Z",
                                  "a652abc", "tu-4", "completed")]
        self.assertEqual(scan_background(by_task, NOW), [])
        # drops at its task-notification (tool-use-id match)
        by_use = lines + [notify("s1", "2026-12-04T11:59:40Z",
                                 "other", "tu-4", "stopped")]
        self.assertEqual(scan_background(by_use, NOW), [])

    def test_sidechain_model_then_parent_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sid = "sid-side-1"
            path = root / "proj" / f"{sid}.jsonl"
            lines = [
                assistant(sid, T0, [tu("tu-4", "Task", {"description": "deep scan"})],
                          model="claude-sonnet-4"),
                user(sid, T0, [tr("tu-4", "Async agent launched successfully")],
                     {"isAsync": True, "status": "async_launched",
                      "agentId": "a652side", "resolvedModel": ""}),
            ]
            write_jsonl(path, lines)
            # sidechain: first assistant model wins for the agent item
            write_jsonl(path.parent / sid / "subagents" / "agent-a652side.jsonl", [
                assistant("a652side", T0, [{"type": "text", "text": "hi"}],
                          model="claude-opus-4-1-20250805"),
            ])
            items = scan_transcript_file(path, NOW)
            self.assertEqual(items[0]["model"], "claude-opus-4-1-20250805")
            # no sidechain -> parent transcript model
            other = root / "proj" / "sid-side-2.jsonl"
            write_jsonl(other, [
                assistant("sid-side-2", T0,
                          [tu("tu-5", "Task", {"description": "solo"})],
                          model="claude-sonnet-4-20250514"),
                user("sid-side-2", T0, [tr("tu-5", "Async agent launched successfully")],
                     {"isAsync": True, "status": "async_launched",
                      "agentId": "a-none", "resolvedModel": ""}),
            ])
            items = scan_transcript_file(other, NOW)
            self.assertEqual(items[0]["model"], "claude-sonnet-4-20250514")


class TestStops(unittest.TestCase):
    def test_taskstop_drops_match_and_keeps_other(self) -> None:
        lines = shell_start(tuid="tu-1", bg_id="bg-1", description="build apk")
        lines += [
            assistant("s1", "2026-12-04T11:59:10Z", [tu("tu-2", "Monitor", {
                "description": "watch logs", "command": "tail -f log",
                "timeout_ms": 7200000})]),
            user("s1", "2026-12-04T11:59:11Z",
                 [tr("tu-2", "Monitor started (task m-1, expires in 120m")],
                 {"taskId": "m-1", "timeoutMs": 7200000, "persistent": False}),
            assistant("s1", "2026-12-04T11:59:20Z",
                      [tu("tu-9", "TaskStop", {"task_id": "bg-1"})]),
        ]
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        self.assertEqual(bg["tasks"], [{
            "title": "watch logs", "kind": "monitor",
            "elapsedS": 50, "expiresInS": 7150}])
        self.assertEqual(bg["agents"], [])

    def test_killshell_drops_match(self) -> None:
        lines = shell_start() + [
            assistant("s1", "2026-12-04T11:59:20Z",
                      [tu("tu-9", "KillShell", {"task_id": "bg-1"})])]
        self.assertEqual(scan_background(lines, NOW), [])

    def test_process_gone_reports_nothing(self) -> None:
        lines = shell_start()
        self.assertEqual(scan_background(lines, NOW, process_gone=True), [])
        self.assertIsNone(wire_bg([], NOW))


class TestBounds(unittest.TestCase):
    def test_at_most_twenty_items_most_recent_kept(self) -> None:
        lines: list[dict] = []
        for i in range(21):
            # i=0 -> NOW-60s (oldest) ... i=20 -> NOW-40s (newest)
            ts = (NOW - timedelta(seconds=60 - i)).isoformat().replace("+00:00", "Z")
            lines += shell_start(ts=ts, tuid=f"tu-{i}", bg_id=f"bg-{i}",
                                 description=f"task {i}")
        items = scan_background(lines, NOW)
        self.assertEqual(len(items), 21)  # scan keeps all; the WIRE bounds
        bg = wire_bg(items, NOW)
        assert bg is not None
        self.assertEqual(len(bg["tasks"]), MAX_WIRE_ITEMS)
        titles = [t["title"] for t in bg["tasks"]]
        self.assertNotIn("task 0", titles)  # oldest dropped
        self.assertIn("task 20", titles)
        self.assertEqual(len(bg["agents"]), 0)

    def test_title_truncated_to_80_and_single_line(self) -> None:
        long_desc = (" ".join(f"w{i}" for i in range(80)))[:200] + "\nsecond line"
        self.assertEqual(len(long_desc.split("\n")[0]), 200)
        lines = shell_start(description=long_desc)
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        title = bg["tasks"][0]["title"]
        self.assertEqual(len(title), TITLE_MAX_CHARS)
        self.assertNotIn("\n", title)

    def test_secret_description_redacted(self) -> None:
        lines = shell_start(description="deploy password=hunter2pw token=tok-Zx9mQ4rT")
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        blob = json.dumps(bg)
        self.assertIn("...", blob)
        self.assertNotIn("hunter2pw", blob)
        self.assertNotIn("tok-Zx9mQ4rT", blob)

    def test_wire_keys_exact(self) -> None:
        lines = shell_start()
        lines += [
            assistant("s1", T0, [tu("tu-2", "Monitor", {
                "description": "watch", "command": "tail -f log",
                "timeout_ms": 3600000})]),
            user("s1", T0, [tr("tu-2", "Monitor started (task m-1, expires in 60m")],
                 {"taskId": "m-1", "timeoutMs": 3600000, "persistent": False}),
            assistant("s1", T0, [tu("tu-3", "Task", {"description": "deep scan"})]),
            user("s1", T0, [tr("tu-3", "Async agent launched successfully")],
                 {"isAsync": True, "status": "async_launched",
                  "agentId": "a652abc", "resolvedModel": "claude-sonnet-5-5"}),
        ]
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        self.assertEqual(set(bg.keys()), {"tasks", "agents"})
        by_kind = {t["kind"]: t for t in bg["tasks"]}
        self.assertEqual(set(by_kind["shell"].keys()),
                         {"title", "kind", "elapsedS"})
        self.assertEqual(set(by_kind["monitor"].keys()),
                         {"title", "kind", "elapsedS", "expiresInS"})
        self.assertEqual(set(bg["agents"][0].keys()),
                         {"title", "model", "elapsedS"})

    def test_finished_item_title_never_on_wire(self) -> None:
        lines = shell_start(description="secret build", bg_id="bg-1")
        lines += shell_start(ts="2026-12-04T11:59:30Z", tuid="tu-2",
                             bg_id="bg-2", description="still running")
        lines += [notify("s1", "2026-12-04T11:59:40Z", "bg-1", "tu-1")]
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        self.assertNotIn("secret build", json.dumps(bg))
        self.assertIn("still running", json.dumps(bg))

    def test_no_command_text_outside_fallback_title(self) -> None:
        command = "export SECRET_TOKEN=abc && run --path D:/private/repo"
        lines = shell_start(description="deploy", command=command)
        bg = wire_bg(scan_background(lines, NOW), NOW)
        assert bg is not None
        self.assertEqual(bg["tasks"][0]["title"], "deploy")
        self.assertNotIn("D:/private", json.dumps(bg))
        self.assertNotIn("SECRET_TOKEN", json.dumps(bg))


class TestPublishTimes(unittest.TestCase):
    def test_elapsed_and_expires_computed_at_publish(self) -> None:
        lines = [
            assistant("s1", T0, [tu("tu-1", "Bash", {
                "command": "make", "description": "build",
                "run_in_background": True})]),
            user("s1", T0, [tr("tu-1", "Command running in background with ID: bg-1.")],
                 {"backgroundTaskId": "bg-1"}),
            assistant("s1", T0, [tu("tu-2", "Monitor", {
                "description": "watch", "command": "tail -f log",
                "timeout_ms": 3600000})]),
            user("s1", T0, [tr("tu-2", "Monitor started (task m-1, expires in 60m")],
                 {"taskId": "m-1", "timeoutMs": 3600000, "persistent": False}),
        ]
        items = scan_background(lines, NOW)
        bg1 = wire_bg(items, NOW)
        bg2 = wire_bg(items, NOW + timedelta(seconds=30))
        assert bg1 is not None and bg2 is not None
        self.assertEqual([t["title"] for t in bg1["tasks"]],
                         [t["title"] for t in bg2["tasks"]])  # item set unchanged
        t1 = {t["kind"]: t for t in bg1["tasks"]}
        t2 = {t["kind"]: t for t in bg2["tasks"]}
        self.assertEqual(t2["shell"]["elapsedS"], t1["shell"]["elapsedS"] + 30)
        self.assertEqual(t2["monitor"]["expiresInS"],
                         t1["monitor"]["expiresInS"] - 30)


class TestEchoAndRecreation(unittest.TestCase):
    def test_blob_replays_do_not_duplicate_or_retime(self) -> None:
        use, res = shell_start()  # real launch at T0 with title "build apk"
        lines = [use, res,
                 blob_echo("s1", use["message"]["content"]),
                 blob_echo("s1", res["message"]["content"], role="user")]
        items = scan_background(lines, NOW)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["title"], "build apk")
        self.assertEqual(items[0]["id"], "bg-1")  # tool_result id-upgrade kept
        self.assertEqual(items[0]["started_at"], utc(2026, 12, 4, 11, 59, 0))
        bg = wire_bg(items, NOW)
        assert bg is not None
        self.assertEqual(bg["tasks"][0]["elapsedS"], 60)  # not 0: real launch ts

    def test_blob_replay_does_not_resurrect_finished_item(self) -> None:
        use, res = shell_start()
        lines = [use, res,
                 notify("s1", "2026-12-04T11:59:30Z", "bg-1", "tu-1"),
                 blob_echo("s1", use["message"]["content"])]
        self.assertEqual(scan_background(lines, NOW), [])

    def test_timestampless_record_inherits_previous_timestamp(self) -> None:
        first = assistant("s1", T0, [tu("tu-1", "Bash", {
            "command": "one", "description": "first",
            "run_in_background": True})])
        # timestamp-less non-echo record between two real ones (defensive path)
        mid = {"type": "assistant", "sessionId": "s1",
               "message": {"role": "assistant", "content": [tu("tu-2", "Bash", {
                   "command": "two", "description": "second",
                   "run_in_background": True})]}}
        last = assistant("s1", "2026-12-04T11:59:30Z", [tu("tu-3", "Bash", {
            "command": "three", "description": "third",
            "run_in_background": True})])
        items = scan_background([first, mid, last], NOW)
        by = {it["title"]: it for it in items}
        self.assertEqual(by["second"]["started_at"], utc(2026, 12, 4, 11, 59, 0))
        self.assertEqual(by["third"]["started_at"],
                         utc(2026, 12, 4, 11, 59, 30))

    def test_recreation_keeps_earlier_start_and_real_title(self) -> None:
        use, res = shell_start()  # title "build apk", id upgraded to bg-1
        other = assistant("s1", "2026-12-04T11:59:30Z", [tu("tu-2", "Monitor", {
            "description": "watch", "command": "tail -f log",
            "timeout_ms": 3600000})])
        # timestamp-less non-echo replay of the launch, degraded input
        replay = {"type": "assistant", "sessionId": "s1",
                  "message": {"role": "assistant", "content": [
                      tu("tu-1", "Bash", {"run_in_background": True})]}}
        items = scan_background([use, res, other, replay], NOW)
        shell = [it for it in items if it["tool_use_id"] == "tu-1"]
        self.assertEqual(len(shell), 1)
        self.assertEqual(shell[0]["title"], "build apk")  # not the "Shell" fallback
        self.assertEqual(shell[0]["id"], "bg-1")  # upgrade survives re-creation
        self.assertEqual(shell[0]["started_at"], utc(2026, 12, 4, 11, 59, 0))


class TestScannerCache(unittest.TestCase):
    def test_rescan_only_when_file_changes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-cache.jsonl"
            write_jsonl(path, shell_start())
            scanner = BgScanner()
            first = scanner.scan(path, NOW)
            self.assertEqual(len(first), 1)
            again = scanner.scan(path, NOW + timedelta(seconds=30))
            self.assertIs(again, first)  # (size, mtime) unchanged -> cached
            write_jsonl(path, shell_start() + [
                notify("s1", "2026-12-04T11:59:30Z", "bg-1", "tu-1")])
            third = scanner.scan(path, NOW)
            self.assertEqual(third, [])  # file changed -> rescan

    def test_scan_caps_tail_of_big_file(self) -> None:
        # bound: only the tail of a huge transcript is scanned; the finished
        # shell's start is outside the window while its stop is inside -> gone
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-big.jsonl"
            filler = [{"type": "progress", "x": "y" * 500} for _ in range(3000)]
            write_jsonl(path, shell_start() + filler + [
                notify("s1", "2026-12-04T11:59:30Z", "bg-1", "tu-1")])
            self.assertGreater(path.stat().st_size, 1024 * 1024)
            self.assertEqual(scan_transcript_file(path, NOW), [])


class TestProcessAliveGate(unittest.TestCase):
    """V11: items count only while the session's own Claude process lives."""

    def test_dead_process_no_items_state_stays_idle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-dead.jsonl"
            write_jsonl(path, shell_start())
            items = scan_transcript_file(path, NOW,
                                         process_alive=lambda: False)
            self.assertEqual(items, [])
            bg = wire_bg(items, NOW)
            self.assertIsNone(bg)
            # the session resolves to idle: bg=None never upgrades it
            self.assertEqual(with_background("idle", bg), "idle")
            self.assertEqual(with_background("working", bg), "working")

    def test_unresolvable_process_is_not_running(self) -> None:
        # a fake resolver that fails to resolve == the Show-on-PC resolver
        # answering "no_process": the item is not running.
        def resolver() -> bool:
            return False
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-unres.jsonl"
            write_jsonl(path, shell_start() + [
                assistant("s1", T0, [tu("tu-3", "Task", {"description": "scan"})])])
            self.assertEqual(
                scan_transcript_file(path, NOW, process_alive=resolver), [])

    def test_alive_process_items_still_counted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-alive.jsonl"
            write_jsonl(path, shell_start())
            items = scan_transcript_file(path, NOW,
                                         process_alive=lambda: True)
            self.assertEqual(len(items), 1)
            bg = wire_bg(items, NOW)
            assert bg is not None
            self.assertEqual(bg["tasks"][0]["title"], "build apk")
            self.assertEqual(with_background("idle", bg), "background")

    def test_scanner_gate_applied_per_call_not_cached(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-cache-gate.jsonl"
            write_jsonl(path, shell_start())
            scanner = BgScanner()
            self.assertEqual(
                len(scanner.scan(path, NOW, process_alive=lambda: True)), 1)
            # process died between scans: the cache never resurrects it
            self.assertEqual(
                scanner.scan(path, NOW, process_alive=lambda: False), [])
            # and the pure process_gone gate still drops everything
            self.assertEqual(scanner.scan(path, NOW, process_gone=True), [])

    def test_full_path_wire_row_with_failing_resolver(self) -> None:
        # the full path that produces the wire row: provider snapshot ->
        # sessions_wire -> with_background; fake resolver that fails to
        # resolve => no bg on the wire and the session stays idle.
        snap = self._snapshot_with_resolver(lambda sid, cwd: False)
        entry = snap["sessions"][0]
        self.assertIsNone(entry["bg"])
        self.assertEqual(entry["state"], "idle")
        self.assertEqual(snap["counts"], {"running": 0, "waiting": 0, "idle": 1})

    def test_full_path_wire_row_with_alive_resolver(self) -> None:
        snap = self._snapshot_with_resolver(lambda sid, cwd: True)
        entry = snap["sessions"][0]
        self.assertEqual(entry["state"], "background")
        self.assertEqual(entry["bg"], {
            "tasks": [{"title": "build apk", "kind": "shell", "elapsedS": 115}],
            "agents": [],
        })

    @staticmethod
    def _snapshot_with_resolver(resolver) -> dict:
        from agent.providers.claude import ClaudeProvider
        from agent.store import Store
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            logdir = root / "projects"
            logdir.mkdir()
            sid, cwd = "sid-bg-live1", "C:\\work\\fakeproj"
            write_jsonl(logdir / "work-fakeproj" / f"{sid}.jsonl", [
                {"type": "user", "sessionId": sid, "cwd": cwd,
                 "timestamp": "2026-12-02T14:58:00Z",
                 "message": {"role": "user", "content":
                             [{"type": "text", "text": "build it"}]}},
                {"type": "assistant", "sessionId": sid, "cwd": cwd,
                 "timestamp": "2026-12-02T14:58:50Z", "requestId": "req-1",
                 "message": {"id": "msg-1", "role": "assistant",
                             "model": "claude-sonnet-5-5",
                             "stop_reason": "tool_use",
                             "content": [{"type": "tool_use", "id": "tu-1",
                                          "name": "Bash",
                                          "input": {"command": "gradlew",
                                                    "description": "build apk",
                                                    "run_in_background": True}}]}},
                {"type": "user", "sessionId": sid, "cwd": cwd,
                 "timestamp": "2026-12-02T14:58:51Z",
                 "message": {"role": "user", "content":
                             [{"type": "tool_result", "tool_use_id": "tu-1",
                               "content": "Command running in background "
                                          "with ID: bg-1."}]},
                 "toolUseResult": {"backgroundTaskId": "bg-1"}},
                {"type": "assistant", "sessionId": sid, "cwd": cwd,
                 "timestamp": "2026-12-02T14:58:55Z", "requestId": "req-2",
                 "message": {"id": "msg-2", "role": "assistant",
                             "model": "claude-sonnet-5-5",
                             "stop_reason": "end_turn",
                             "content": [{"type": "text", "text": "done"}]}},
            ])
            store = Store(root / "state.db")
            try:
                cfg = make_config(
                    paths={"claudeLogRoot": str(logdir)},
                    pollIntervals={"claudeLimitsSeconds": 10 ** 9},
                )
                provider = ClaudeProvider(cfg, process_alive=resolver)
                now = utc(2026, 12, 2, 15, 0, 0)
                seed_limits_attempt(store, now)
                provider.ingest(store, now)
                return provider.snapshot(store, utc(2026, 12, 2, 15, 0, 45),
                                         {}, cfg)
            finally:
                store.close()

class TestStaleTranscript(unittest.TestCase):
    """V11 safety net: > 6 h without a transcript write drops shells/agents."""

    def _aged(self, path: Path, seconds: float) -> None:
        t = (NOW - timedelta(seconds=seconds)).timestamp()
        os.utime(path, (t, t))

    def test_old_transcript_drops_shell_and_agent(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-stale.jsonl"
            write_jsonl(path, shell_start() + [
                assistant("s1", T0, [tu("tu-3", "Task", {"description": "scan"})])])
            self._aged(path, TRANSCRIPT_STALE_SECONDS + 60)
            self.assertEqual(scan_transcript_file(path, NOW), [])
            self.assertIsNone(wire_bg([], NOW))
            self.assertEqual(with_background("idle", None), "idle")

    def test_fresh_transcript_keeps_items(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-fresh.jsonl"
            write_jsonl(path, shell_start())
            self._aged(path, 60)  # written a minute ago
            items = scan_transcript_file(path, NOW)
            self.assertEqual(len(items), 1)
            self.assertEqual(wire_bg(items, NOW)["tasks"][0]["title"], "build apk")

    def test_monitor_not_dropped_by_stale_rule(self) -> None:
        # monitors keep their own expiry and are exempt from the 6 h rule
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-stale-mon.jsonl"
            write_jsonl(path, [
                assistant("s1", T0, [tu("tu-2", "Monitor", {
                    "description": "watch logs", "command": "tail -f log",
                    "timeout_ms": 3600000})]),
                user("s1", T0, [tr("tu-2", "Monitor started (task m-1, expires in 60m")],
                     {"taskId": "m-1", "timeoutMs": 3600000, "persistent": False}),
            ])
            self._aged(path, TRANSCRIPT_STALE_SECONDS + 60)
            bg = wire_bg(scan_transcript_file(path, NOW), NOW)
            assert bg is not None
            self.assertEqual(bg["tasks"], [{
                "title": "watch logs", "kind": "monitor",
                "elapsedS": 60, "expiresInS": 3540}])
            self.assertEqual(bg["agents"], [])

    def test_monitor_expiry_still_drops_item(self) -> None:
        # monitors keep their own expiry even on a fresh transcript
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-mon-exp.jsonl"
            write_jsonl(path, [
                assistant("s1", "2026-12-04T10:00:00Z", [tu("tu-2", "Monitor", {
                    "description": "watch logs", "command": "tail -f log",
                    "timeout_ms": 3600000})]),
                user("s1", "2026-12-04T10:00:01Z",
                     [tr("tu-2", "Monitor started (task m-1, expires in 60m")],
                     {"taskId": "m-1", "timeoutMs": 3600000, "persistent": False}),
            ])
            self._aged(path, 60)
            # 10:00 + 60m = 11:00 <= NOW (12:00) -> expired
            self.assertEqual(scan_transcript_file(path, NOW), [])

    def test_scanner_cache_stale_filter_runs_per_call(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-cache-stale.jsonl"
            write_jsonl(path, shell_start())
            self._aged(path, 60 * 60)  # 1 h old: fresh
            scanner = BgScanner()
            self.assertEqual(len(scanner.scan(path, NOW)), 1)
            # cache hit (size/mtime unchanged) but 7 h later: stale -> dropped
            self.assertEqual(
                scanner.scan(path, NOW + timedelta(hours=7)), [])

class TestIncrementalBg(unittest.TestCase):
    """Finding 3: appends feed the per-file state without re-parsing tails."""

    def test_append_catchup_never_re_bootstraps_the_tail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-inc.jsonl"
            write_jsonl(path, shell_start())
            scanner = BgScanner()
            calls: list[str] = []
            import agent.background as bg_module
            orig = bg_module._read_tail_lines

            def counting(p):
                calls.append(str(p))
                return orig(p)

            with mock.patch("agent.background._read_tail_lines", counting):
                first = scanner.scan(path, NOW)
                self.assertEqual(len(first), 1)
                self.assertEqual(len(calls), 1)  # bootstrap once

                # feed-based increment: same as the ingest pipeline does
                rec = notify("s1", "2026-12-04T11:59:30Z", "bg-1", "tu-1")
                append_jsonl(path, [rec])
                scanner.feed(path, rec, end=path.stat().st_size,
                             mtime=path.stat().st_mtime)
                items = scanner.scan(path, NOW, check_file=False)
                self.assertEqual(items, [])
                self.assertEqual(len(calls), 1)  # no tail re-read at all

    def test_check_file_catchup_reads_only_appended_bytes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "sid-delta.jsonl"
            write_jsonl(path, shell_start())
            scanner = BgScanner()
            self.assertEqual(len(scanner.scan(path, NOW)), 1)

            reads: list[int] = []
            orig_open = Path.open

            def counting_open(self, *args, **kwargs):
                f = orig_open(self, *args, **kwargs)
                if str(self).endswith(".jsonl"):
                    orig_read = f.read

                    def read(n=-1):
                        data = orig_read(n)
                        reads.append(len(data))
                        return data

                    class Recorder:
                        def __init__(self, base):
                            self._base = base

                        def seek(self, *a):
                            return self._base.seek(*a)

                        def read(self, n=-1):
                            return read(n)

                        def __enter__(self):
                            return self

                        def __exit__(self, *exc):
                            return self._base.__exit__(*exc)

                    return Recorder(f)
                return f

            rec = notify("s1", "2026-12-04T11:59:30Z", "bg-1", "tu-1")
            before = path.stat().st_size
            append_jsonl(path, [rec])
            appended = path.stat().st_size - before
            with mock.patch.object(Path, "open", counting_open):
                items = scanner.scan(path, NOW)  # check_file=True catch-up
            self.assertEqual(items, [])  # notify dropped the shell
            self.assertEqual(reads, [appended])  # only the appended bytes
            self.assertLess(reads[0], before)  # append-proportional, not tail

    def test_sidechain_head_reread_only_when_sidechain_changes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sid = "sid-side-inc"
            path = root / "proj" / f"{sid}.jsonl"
            write_jsonl(path, [
                assistant(sid, T0, [tu("tu-4", "Task", {"description": "deep"})],
                          model="claude-sonnet-4"),
                user(sid, T0, [tr("tu-4", "Async agent launched successfully")],
                     {"isAsync": True, "status": "async_launched",
                      "agentId": "a-side-inc", "resolvedModel": ""}),
            ])
            side = path.parent / sid / "subagents" / "agent-a-side-inc.jsonl"
            write_jsonl(side, [
                assistant("a-side-inc", T0, [{"type": "text", "text": "hi"}],
                          model="claude-opus-4-1-20250805"),
            ])
            scanner = BgScanner()
            calls: list[str] = []
            import agent.background as bg_module
            orig = bg_module._sidechain_model

            def counting(p, agent_id):
                calls.append(agent_id)
                return orig(p, agent_id)

            with mock.patch("agent.background._sidechain_model", counting):
                items = scanner.scan(path, NOW)
                self.assertEqual(items[0]["model"], "claude-opus-4-1-20250805")
                self.assertEqual(len(calls), 1)

                # unchanged sidechain: cached, no head re-read
                scanner.scan(path, NOW + timedelta(seconds=30))
                self.assertEqual(len(calls), 1)

                # the sidechain changes (its records arrive via ingest):
                # the cached model entry is invalidated exactly once
                scanner.feed(side, {"type": "progress"})
                items = scanner.scan(path, NOW)
                self.assertEqual(items[0]["model"], "claude-opus-4-1-20250805")
                self.assertEqual(len(calls), 2)

    def test_fed_state_never_bakes_the_fallback_model(self) -> None:
        # a later sidechain model must still override a parent fallback
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sid = "sid-fallback"
            path = root / "proj" / f"{sid}.jsonl"
            write_jsonl(path, [
                assistant(sid, T0, [tu("tu-4", "Task", {"description": "d"})],
                          model="claude-sonnet-4"),
                user(sid, T0, [tr("tu-4", "Async agent launched successfully")],
                     {"isAsync": True, "status": "async_launched",
                      "agentId": "a-fb", "resolvedModel": ""}),
            ])
            scanner = BgScanner()
            self.assertEqual(scanner.scan(path, NOW)[0]["model"],
                             "claude-sonnet-4")
            side = path.parent / sid / "subagents" / "agent-a-fb.jsonl"
            write_jsonl(side, [assistant("a-fb", T0,
                                        [{"type": "text", "text": "hi"}],
                                        model="claude-opus-4-1-20250805")])
            scanner.feed(side, {"type": "progress"})
            self.assertEqual(scanner.scan(path, NOW)[0]["model"],
                             "claude-opus-4-1-20250805")


class TestShortModel(unittest.TestCase):
    def test_vendor_and_date_stripped(self) -> None:
        self.assertEqual(short_model("claude-sonnet-5-5"), "sonnet-5-5")
        self.assertEqual(short_model("claude-sonnet-4-20250514"), "sonnet-4")
        self.assertEqual(short_model("sonnet"), "sonnet")
        self.assertIsNone(short_model(""))
        self.assertIsNone(short_model(None))


if __name__ == "__main__":
    unittest.main()
