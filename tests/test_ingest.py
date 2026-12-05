"""Ingest: offset resume, incomplete trailing line, truncation/rotation, caps, restart."""

from __future__ import annotations

import os
import sqlite3
import tempfile
import time
import unittest
from pathlib import Path

from agent.ingest import (
    JsonlReader,
    LineRecord,
    apply_session_fields,
    extract_session_fields,
    file_identity,
    normalize_cwd,
    sanitize_tool_target,
)
from agent.providers.base import opaque_session_id
from agent.store import Store

from tests.helpers import append_jsonl, fixture_records, write_jsonl


class IngestCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.logdir = self.root / "logs"
        self.logdir.mkdir()
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        self.collected: list[str] = []
        self.reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024)

    def on_record(self, rec: LineRecord) -> None:
        self.collected.append(rec.data.get("text", rec.raw.decode("utf-8")))

    def tick(self):
        return self.reader.tick([self.logdir], self.on_record)

    def file(self, name: str = "a.jsonl") -> Path:
        return self.logdir / name


class TestPartialAppend(IngestCase):
    def test_reads_only_new_bytes(self) -> None:
        write_jsonl(self.file(), [{"text": "one"}, {"text": "two"}])
        stats = self.tick()
        self.assertEqual(self.collected, ["one", "two"])
        self.assertEqual(stats.records, 2)

        append_jsonl(self.file(), [{"text": "three"}])
        stats = self.tick()
        self.assertEqual(self.collected, ["one", "two", "three"])
        self.assertEqual(stats.records, 1)  # only new bytes parsed

        # no change -> no records
        stats = self.tick()
        self.assertEqual(stats.records, 0)
        self.assertEqual(len(self.collected), 3)

    def test_offset_points_past_complete_lines(self) -> None:
        write_jsonl(self.file(), [{"text": "one"}])
        self.tick()
        row = self.store.get_file(str(self.file()))
        assert row is not None
        raw = self.file().read_bytes()
        self.assertEqual(row["offset"], len(raw))  # full file consumed


class TestIncompleteTrailingLine(IngestCase):
    def test_holds_back_until_newline(self) -> None:
        path = self.file()
        path.write_bytes(b'{"text":"one"}\n{"text":"part')
        self.tick()
        self.assertEqual(self.collected, ["one"])
        row = self.store.get_file(str(path))
        assert row is not None
        self.assertEqual(row["offset"], len(b'{"text":"one"}\n'))

        # completing the line flushes it on the next tick
        path.write_bytes(b'{"text":"one"}\n{"text":"partial"}\n')
        self.tick()
        self.assertEqual(self.collected, ["one", "partial"])

    def test_no_newline_at_all(self) -> None:
        path = self.file()
        path.write_bytes(b'{"text":"never"')
        self.tick()
        self.assertEqual(self.collected, [])
        path.write_bytes(b'{"text":"never"}\n')
        self.tick()
        self.assertEqual(self.collected, ["never"])


class TestTruncationAndRotation(IngestCase):
    def test_truncation_rereads_from_zero(self) -> None:
        path = self.file()
        write_jsonl(path, [{"text": "alpha"}, {"text": "beta"}, {"text": "gamma"}])
        self.tick()
        self.assertEqual(self.collected, ["alpha", "beta", "gamma"])

        # truncate: new size < stored offset
        write_jsonl(path, [{"text": "alpha"}, {"text": "beta"}])
        stats = self.tick()
        self.assertEqual(stats.resets, 1)
        self.assertEqual(self.collected,
                         ["alpha", "beta", "gamma", "alpha", "beta"])

    def test_rotation_by_identity_change(self) -> None:
        path = self.file()
        write_jsonl(path, [{"text": "old-1"}, {"text": "old-2"}])
        self.tick()
        self.assertEqual(self.collected, ["old-1", "old-2"])

        # replace file with a longer one (size > offset would skip without identity)
        path.unlink()
        write_jsonl(path, [{"text": "new-1-longer-line"}, {"text": "new-2-longer-line"}])
        stats = self.tick()
        self.assertEqual(stats.resets, 1)
        self.assertEqual(self.collected[-2:], ["new-1-longer-line", "new-2-longer-line"])


class TestRestartPersistence(IngestCase):
    def test_offsets_survive_reopen(self) -> None:
        path = self.file()
        write_jsonl(path, [{"text": "one"}, {"text": "two"}])
        self.tick()
        self.store.close()

        store2 = Store(self.root / "state.db")
        self.addCleanup(store2.close)
        reader2 = JsonlReader(store2)
        got: list[str] = []
        reader2.tick([self.logdir], lambda r: got.append(r.data["text"]))
        self.assertEqual(got, [])  # offset persisted: nothing re-read

        append_jsonl(path, [{"text": "three"}])
        reader2.tick([self.logdir], lambda r: got.append(r.data["text"]))
        self.assertEqual(got, ["three"])

    def test_transaction_rolls_back_offset_on_handler_error(self) -> None:
        path = self.file()
        write_jsonl(path, [{"text": "one"}, {"text": "two"}])

        def boom(rec: LineRecord) -> None:
            raise RuntimeError("handler failed")

        with self.assertRaises(RuntimeError):
            self.reader.tick([self.logdir], boom)
        row = self.store.get_file(str(path))
        self.assertTrue(row is None or row["offset"] == 0)

        # handler works now: both records still available
        self.tick()
        self.assertEqual(self.collected, ["one", "two"])


class TestBounds(IngestCase):
    def test_max_files_per_tick(self) -> None:
        for i in range(7):
            write_jsonl(self.logdir / f"f{i}.jsonl", [{"text": f"file{i}"}])
        reader = JsonlReader(self.store, max_files=3, max_bytes=1024 * 1024)
        got: list[str] = []
        stats = reader.tick([self.logdir], lambda r: got.append(r.data["text"]))
        self.assertEqual(len(got), 3)
        self.assertEqual(stats.files_read, 3)
        self.assertEqual(stats.files_seen, 7)
        # next ticks pick up the rest (bounded per tick, not dropped)
        reader.tick([self.logdir], lambda r: got.append(r.data["text"]))
        reader.tick([self.logdir], lambda r: got.append(r.data["text"]))
        self.assertEqual(len(got), 7)

    def test_max_bytes_per_tick_progresses(self) -> None:
        path = self.file()
        path.write_bytes(b'{"text":"ab"}\n{"text":"cdefghijklmn"}\n')
        reader = JsonlReader(self.store, max_files=50, max_bytes=4)
        got: list[str] = []
        for _ in range(10):
            reader.tick([self.logdir], lambda r: got.append(r.data["text"]))
            if len(got) == 2:
                break
        self.assertEqual(got, ["ab", "cdefghijklmn"])

    def test_newest_files_first(self) -> None:
        old = self.logdir / "old.jsonl"
        new = self.logdir / "new.jsonl"
        write_jsonl(old, [{"text": "older"}])
        write_jsonl(new, [{"text": "newer"}])
        # force mtime order
        import os
        os.utime(old, (1_000_000_000, 1_000_000_000))
        os.utime(new, (2_000_000_000, 2_000_000_000))
        reader = JsonlReader(self.store, max_files=1, max_bytes=1024 * 1024)
        got: list[str] = []
        reader.tick([self.logdir], lambda r: got.append(r.data["text"]))
        self.assertEqual(got, ["newer"])

    def test_missing_root_is_quiet(self) -> None:
        stats = self.reader.tick([self.root / "nope"], self.on_record)
        self.assertEqual(stats.files_seen, 0)
        self.assertEqual(stats.errors, [])

    def test_bad_json_line_skipped_without_stalling(self) -> None:
        path = self.file()
        path.write_bytes(b'{"text":"ok"}\nnot-json-at-all\n{"text":"after"}\n')
        stats = self.tick()
        self.assertEqual(self.collected, ["ok", "after"])
        self.assertEqual(stats.parse_errors, 1)


class TestPerFileCap(IngestCase):
    def test_huge_file_cannot_starve_smaller_one_behind_it(self) -> None:
        # newest file is huge; an older-but-recent file must still be read
        # in the SAME tick (cap = max(64KB, max_bytes//4)).
        huge = self.logdir / "huge.jsonl"
        small = self.logdir / "small.jsonl"
        write_jsonl(small, [{"text": "small-first"}])
        write_jsonl(huge, [{"text": "x" * 40} for _ in range(4000)])  # ~170KB
        import os
        os.utime(small, (1_000_000_000, 1_000_000_000))
        os.utime(huge, (2_000_000_000, 2_000_000_000))  # huge is newer -> first
        reader = JsonlReader(self.store, max_files=50, max_bytes=100_000)
        got: list[str] = []
        stats = reader.tick([self.logdir], lambda r: got.append(r.data["text"]))
        self.assertIn("small-first", got)  # reached despite huge file first
        self.assertLess(stats.bytes_read, 170_000)  # huge was capped, not fully read
        # huge still pending -> next tick continues it
        row = self.store.get_file(str(huge))
        assert row is not None
        self.assertLess(int(row["offset"]), huge.stat().st_size)


class TestDrain(IngestCase):
    """drain(): bounded loop until the recent set is consumed (fake clocks)."""

    def _tick_counter_clock(self, step: float = 10.0):
        calls = {"n": 0}

        def clock() -> float:
            calls["n"] += 1
            return calls["n"] * step
        return clock, calls

    def test_drain_finishes_recent_set_in_one_tick(self) -> None:
        write_jsonl(self.file("a.jsonl"), [{"text": "one"}, {"text": "two"}])
        write_jsonl(self.file("b.jsonl"), [{"text": "three"}])
        import os
        os.utime(self.file("a.jsonl"), (1_000_000_100, 1_000_000_100))
        os.utime(self.file("b.jsonl"), (2_000_000_000, 2_000_000_000))
        clock, calls = self._tick_counter_clock()
        stats = self.reader.drain([self.logdir], self.on_record, clock=clock,
                                  max_seconds=20.0)
        # newest-first order: b.jsonl (newer mtime) is read first
        self.assertEqual(self.collected, ["three", "one", "two"])
        self.assertEqual(stats.records, 3)
        self.assertEqual(calls["n"], 1)  # pending check failed -> no deadline burn

    def test_fake_multi_file_clock_bounds_loop(self) -> None:
        # recent file far bigger than one tick's budget: loop must stop on the
        # fake deadline instead of chasing until fully consumed.
        big = self.file("big.jsonl")
        write_jsonl(big, [{"text": "y" * 30} for _ in range(4000)])  # ~140KB
        reader = JsonlReader(self.store, max_files=50, max_bytes=4096)
        clock, calls = self._tick_counter_clock(step=10.0)
        got: list[str] = []
        stats = reader.drain([self.logdir], lambda r: got.append(r.data["text"]),
                             clock=clock, max_seconds=25.0, max_ticks=50)
        self.assertGreater(len(got), 0)
        self.assertLess(len(got), 4000)          # deadline hit before completion
        self.assertLessEqual(calls["n"], 4)      # ~start + one per pending check
        self.assertGreaterEqual(stats.bytes_read, 4096)

    def test_old_files_outside_recent_window_do_not_hold_drain(self) -> None:
        old = self.file("old.jsonl")
        write_jsonl(old, [{"text": "z" * 30} for _ in range(4000)])  # ~140KB
        import os
        import time as _time
        past = _time.time() - 30 * 86400
        os.utime(old, (past, past))
        reader = JsonlReader(self.store, max_files=50, max_bytes=4096)
        clock, calls = self._tick_counter_clock(step=10.0)
        got: list[str] = []
        reader.drain([self.logdir], lambda r: got.append(r.data["text"]),
                     clock=clock, max_seconds=25.0, max_ticks=50)
        # old file partially read by the first tick, but drain must not loop:
        # it is outside the recent window -> pending_recent is False.
        self.assertGreater(len(got), 0)
        self.assertLess(len(got), 4000)
        self.assertEqual(calls["n"], 1)


# ---------------------------------------------------------------------------
# session columns: migration + transcript field extraction (task 2a)
# ---------------------------------------------------------------------------

SESSION_FIELD_COLUMNS = (
    "cwd", "tool_id", "tool_name", "tool_target", "started_at", "last_activity_at",
    "turn_started_at", "turn_ended_at", "last_turn_duration_seconds",
    "context_used_tokens", "context_size_tokens", "cost_usd",
)

# sessions rows from the fixture (see tests/fixtures/claude_session_fields.jsonl)
SID_BASH = "sid-fields-bash-0001"
SID_EDIT = "sid-fields-edit-0002"
SID_OLD = "sid-fields-old-0003"


class TestSessionColumnsMigration(unittest.TestCase):
    """Migration from a populated HEAD-format database: transactional + idempotent."""

    # HEAD schema (pre session-columns): only the tables the migration touches.
    OLD_HEAD_SCHEMA = """
    CREATE TABLE sessions (
      provider TEXT NOT NULL,
      opaque_id TEXT NOT NULL,
      source_id TEXT NOT NULL,
      project TEXT NOT NULL DEFAULT '',
      model TEXT NOT NULL DEFAULT '',
      state TEXT NOT NULL DEFAULT 'unknown',
      last_activity TEXT NOT NULL,
      entered_state_at TEXT,
      pending_tools TEXT NOT NULL DEFAULT '[]',
      PRIMARY KEY (provider, opaque_id)
    );
    CREATE TABLE notifications (
      id TEXT PRIMARY KEY,
      provider_id TEXT NOT NULL,
      session_id TEXT NOT NULL,
      project TEXT NOT NULL DEFAULT '',
      kind TEXT NOT NULL,
      occurred_at TEXT NOT NULL
    );
    CREATE TABLE provider_meta (
      key TEXT PRIMARY KEY,
      value TEXT NOT NULL
    );
    """

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.db = Path(self._tmp.name) / "state.db"

    def seed_head_db(self) -> None:
        conn = sqlite3.connect(self.db)
        try:
            conn.executescript(self.OLD_HEAD_SCHEMA)
            conn.execute(
                """INSERT INTO sessions (provider, opaque_id, source_id, project, model,
                                         state, last_activity, entered_state_at, pending_tools)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ("claude", "s-head-0001", "sid-head-0001", "xperia-ai-dock",
                 "claude-sonnet-4", "working", "2026-12-01T10:00:00Z",
                 "2026-12-01T10:00:00Z", '[{"id":"tu-head-1","name":"Bash"}]'),
            )
            conn.execute(
                """INSERT INTO notifications (id, provider_id, session_id, project, kind, occurred_at)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                ("n-head-1", "claude", "s-head-0001", "xperia-ai-dock",
                 "waiting", "2026-12-01T10:05:00Z"),
            )
            conn.commit()
        finally:
            conn.close()

    @staticmethod
    def session_columns(store: Store) -> set[str]:
        return {r["name"] for r in store.conn.execute("PRAGMA table_info(sessions)")}

    def test_migration_from_populated_head_database(self) -> None:
        self.seed_head_db()
        store = Store(self.db)
        self.addCleanup(store.close)

        cols = self.session_columns(store)
        for name in SESSION_FIELD_COLUMNS:
            self.assertIn(name, cols)

        # old data preserved; new columns default to NULL (missing != zero)
        row = store.get_session("claude", "s-head-0001")
        assert row is not None
        self.assertEqual(row["project"], "xperia-ai-dock")
        self.assertEqual(row["last_activity"], "2026-12-01T10:00:00Z")
        self.assertEqual(row["pending_tools"], '[{"id":"tu-head-1","name":"Bash"}]')
        self.assertIsNone(row["cwd"])
        self.assertIsNone(row["started_at"])
        self.assertIsNone(row["context_used_tokens"])
        self.assertIsNone(row["cost_usd"])

        self.assertEqual(store.get_meta("schema_version"), 2)
        notes = store.notifications()
        self.assertEqual(len(notes), 1)
        self.assertEqual(notes[0]["id"], "n-head-1")

        # idempotent: reopen runs migration gate again without changing anything
        store.close()
        store2 = Store(self.db)
        self.addCleanup(store2.close)
        self.assertEqual(store2.get_meta("schema_version"), 2)
        row2 = store2.get_session("claude", "s-head-0001")
        assert row2 is not None
        self.assertEqual(row2["last_activity"], "2026-12-01T10:00:00Z")
        self.assertEqual(len(store2.notifications()), 1)
        for name in SESSION_FIELD_COLUMNS:
            self.assertIn(name, self.session_columns(store2))

    def test_fresh_database_gets_columns_and_version(self) -> None:
        store = Store(self.db)
        self.addCleanup(store.close)
        for name in SESSION_FIELD_COLUMNS:
            self.assertIn(name, self.session_columns(store))
        self.assertEqual(store.get_meta("schema_version"), 2)


class FieldsCase(IngestCase):
    """Fixture-driven session field extraction through the JSONL reader."""

    def write_fields_fixture(self) -> Path:
        path = self.file("fields.jsonl")
        write_jsonl(path, fixture_records("claude_session_fields.jsonl"))
        return path

    def drain_fields(self) -> None:
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024)

        def on(rec: LineRecord) -> None:
            sid = rec.data.get("sessionId")
            if isinstance(sid, str) and sid:
                apply_session_fields(self.store, provider="claude",
                                     opaque_id=opaque_session_id(sid),
                                     source_id=sid, data=rec.data)

        reader.drain([self.logdir], on)

    def apply(self, rec: dict) -> None:
        sid = rec.get("sessionId")
        assert isinstance(sid, str) and sid
        apply_session_fields(self.store, provider="claude",
                             opaque_id=opaque_session_id(sid),
                             source_id=sid, data=rec)

    def session(self, source_id: str) -> dict:
        row = self.store.get_session("claude", opaque_session_id(source_id))
        assert row is not None, f"session {source_id} missing"
        return row


class TestSessionFieldIngest(FieldsCase):
    def test_repeat_ingestion_is_idempotent(self) -> None:
        self.write_fields_fixture()
        self.drain_fields()
        before = {sid: dict(self.session(sid)) for sid in (SID_BASH, SID_EDIT, SID_OLD)}

        # rebuild path: force a full re-read of the same bytes
        path = self.file("fields.jsonl")
        st = path.stat()
        self.store.save_file(str(path), size=st.st_size, mtime=st.st_mtime, offset=0,
                             identity=file_identity(st), last_read_at=None)
        self.drain_fields()
        after = {sid: dict(self.session(sid)) for sid in (SID_BASH, SID_EDIT, SID_OLD)}
        self.assertEqual(before, after)

        # spot checks on the extracted state (fresh bash session)
        bash = after[SID_BASH]
        self.assertEqual(bash["started_at"], "2026-12-02T10:00:00Z")
        self.assertEqual(bash["last_activity_at"], "2026-12-02T10:00:20Z")
        self.assertEqual(bash["cwd"], "C:/work/xperia-ai-dock")
        self.assertIsNone(bash["tool_id"])  # last tool_result cleared it
        # latest assistant usage: 250 + 60 + 2000
        self.assertEqual(bash["context_used_tokens"], 2310)

    def test_timestampless_metadata_does_not_advance_last_activity(self) -> None:
        self.write_fields_fixture()
        self.drain_fields()
        bash = self.session(SID_BASH)
        self.assertEqual(bash["last_activity_at"], "2026-12-02T10:00:20Z")
        self.assertEqual(bash["started_at"], "2026-12-02T10:00:00Z")

        meta = next(r for r in fixture_records("claude_session_fields.jsonl")
                    if r.get("type") == "summary")
        fields = extract_session_fields(meta)
        self.assertNotIn("last_activity_at", fields)
        self.assertNotIn("started_at", fields)
        self.assertEqual(fields.get("cwd"), "C:/work/xperia-ai-dock")

        self.apply(meta)  # re-applying the metadata record changes nothing
        bash = self.session(SID_BASH)
        self.assertEqual(bash["last_activity_at"], "2026-12-02T10:00:20Z")
        self.assertEqual(bash["started_at"], "2026-12-02T10:00:00Z")

    def test_file_mtime_is_not_used_for_last_activity(self) -> None:
        path = self.write_fields_fixture()
        future = time.time() + 40 * 86400  # far future mtime
        os.utime(path, (future, future))
        self.drain_fields()
        self.assertEqual(self.session(SID_BASH)["last_activity_at"],
                         "2026-12-02T10:00:20Z")
        self.assertEqual(self.session(SID_OLD)["last_activity_at"],
                         "2026-11-20T08:00:30Z")
        self.assertEqual(self.session(SID_OLD)["started_at"],
                         "2026-11-20T08:00:00Z")

    def test_older_backfill_enriches_start_but_not_tool_state(self) -> None:
        sid = "sid-backfill-0001"
        newer = {
            "type": "assistant", "sessionId": sid, "cwd": r"C:\work\proj",
            "timestamp": "2026-12-02T12:00:00Z",
            "message": {"role": "assistant", "content": [
                {"type": "tool_use", "id": "tu-new", "name": "Bash",
                 "input": {"command": "./gradlew test"}}]},
        }
        self.apply(newer)
        row = self.session(sid)
        self.assertEqual(row["started_at"], "2026-12-02T12:00:00Z")
        self.assertEqual(row["tool_id"], "tu-new")
        self.assertEqual(row["tool_name"], "Bash")
        self.assertEqual(row["tool_target"], "test")

        older = {
            "type": "assistant", "sessionId": sid, "cwd": r"C:\work\proj",
            "timestamp": "2026-12-02T11:00:00Z",
            "message": {"role": "assistant", "content": [
                {"type": "tool_use", "id": "tu-old", "name": "Edit",
                 "input": {"file_path": r"C:\work\proj\Old.kt"}}]},
        }
        self.apply(older)
        row = self.session(sid)
        self.assertEqual(row["started_at"], "2026-12-02T11:00:00Z")  # enriched
        self.assertEqual(row["last_activity_at"], "2026-12-02T12:00:00Z")
        self.assertEqual(row["tool_id"], "tu-new")  # newer tool state kept
        self.assertEqual(row["tool_name"], "Bash")
        self.assertEqual(row["tool_target"], "test")

        # an older tool_result must not clear the newer tool either
        older_result = {
            "type": "user", "sessionId": sid,
            "timestamp": "2026-12-02T11:30:00Z",
            "message": {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "tu-new", "content": "x"}]},
        }
        self.apply(older_result)
        self.assertEqual(self.session(sid)["tool_id"], "tu-new")

        # a fresh tool_result still clears it
        self.apply({**older_result, "timestamp": "2026-12-02T12:01:00Z"})
        self.assertIsNone(self.session(sid)["tool_id"])

    def test_tool_target_sanitization(self) -> None:
        # file basename
        self.assertEqual(
            sanitize_tool_target("Edit", {"file_path": r"C:\work\proj\src\PlayerActivity.kt"}),
            "PlayerActivity.kt",
        )
        self.assertEqual(
            sanitize_tool_target("Write", {"file_path": "/home/u/proj/main.py"}),
            "main.py",
        )
        # URL host
        self.assertEqual(
            sanitize_tool_target("WebFetch", {"url": "https://example.com/a/b?q=1"}),
            "example.com",
        )
        # recognized build command -> task name
        self.assertEqual(
            sanitize_tool_target("Bash", {"command": "./gradlew assembleDebug"}),
            "assembleDebug",
        )
        self.assertEqual(
            sanitize_tool_target("Bash", {"command": "npm run build"}),
            "build",
        )
        # arbitrary shell -> no target
        self.assertIsNone(sanitize_tool_target("Bash", {"command": "rm -rf build/tmp && echo done"}))
        self.assertIsNone(sanitize_tool_target("Bash", {"command": "curl https://evil.example/x"}))
        # MCP / unknown -> tool name alone (no target)
        self.assertIsNone(sanitize_tool_target("mcp__filesystem__read_file", {"path": "/etc/passwd"}))
        self.assertIsNone(sanitize_tool_target("MysteryTool", {"file_path": "/a/b.txt"}))

        # end-to-end: active tool carries the sanitized target on the row
        self.apply({
            "type": "assistant", "sessionId": "sid-sanitize-0001",
            "timestamp": "2026-12-02T14:00:00Z",
            "message": {"role": "assistant", "content": [
                {"type": "tool_use", "id": "tu-san-1", "name": "Bash",
                 "input": {"command": "./gradlew assembleDebug"}}]},
        })
        row = self.session("sid-sanitize-0001")
        self.assertEqual(row["tool_id"], "tu-san-1")
        self.assertEqual(row["tool_name"], "Bash")
        self.assertEqual(row["tool_target"], "assembleDebug")

    def test_cwd_extraction_and_normalization(self) -> None:
        self.assertEqual(normalize_cwd(r"C:\work\fakeproj"), "C:/work/fakeproj")
        self.assertEqual(normalize_cwd("/home/dev/proj/"), "/home/dev/proj")
        self.assertEqual(normalize_cwd(r"C:\work\sample"), "C:/work/sample")
        self.assertIsNone(normalize_cwd(None))
        self.assertIsNone(normalize_cwd(""))
        self.assertIsNone(normalize_cwd("   "))

        # end-to-end: fixture cwd lands normalized on each session row
        self.write_fields_fixture()
        self.drain_fields()
        self.assertEqual(self.session(SID_BASH)["cwd"], "C:/work/xperia-ai-dock")
        self.assertEqual(self.session(SID_EDIT)["cwd"], "/home/dev/clean-tv")
        self.assertEqual(self.session(SID_OLD)["cwd"], "C:/work/sample")


# ---------------------------------------------------------------------------
# context occupancy + size, turn duration (task 2c)
# ---------------------------------------------------------------------------

def usage_record(sid: str, ts: str, *, model: str = "claude-sonnet-4",
                 input_tokens: int = 100, cache_read: int = 500,
                 cache_creation: int = 40, output: int = 25,
                 stop: str | None = "end_turn") -> dict:
    return {
        "type": "assistant", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
        "timestamp": ts, "requestId": f"req-{sid}-{ts}",
        "message": {"id": f"msg-{sid}-{ts}", "role": "assistant", "model": model,
                    "stop_reason": stop, "content": [{"type": "text", "text": "ok"}],
                    "usage": {"input_tokens": input_tokens,
                              "cache_read_input_tokens": cache_read,
                              "cache_creation_input_tokens": cache_creation,
                              "output_tokens": output}},
    }


def prompt_record(sid: str, ts: str) -> dict:
    return {
        "type": "user", "sessionId": sid, "cwd": "C:\\work\\fakeproj",
        "timestamp": ts,
        "message": {"role": "user", "content": [{"type": "text", "text": "go"}]},
    }


class TestContextFields(FieldsCase):
    def test_context_used_is_prompt_side_excluding_output(self) -> None:
        fields = extract_session_fields(usage_record(
            "sid-ctx-0001", "2026-12-02T10:00:00Z",
            input_tokens=100, cache_read=500, cache_creation=40, output=25))
        # input + cache_read + cache_creation (100+500+40); output 25 excluded
        self.assertEqual(fields["context_used_tokens"], 640)

    def test_context_size_known_model(self) -> None:
        fields = extract_session_fields(
            usage_record("sid-ctx-0002", "2026-12-02T10:00:00Z",
                         model="claude-sonnet-4"))
        self.assertEqual(fields["context_size_tokens"], 200_000)
        fields = extract_session_fields(
            usage_record("sid-ctx-0003", "2026-12-02T10:00:00Z",
                         model="claude-opus-5-5"))
        self.assertEqual(fields["context_size_tokens"], 1_000_000)

    def test_context_size_unknown_model_is_null_not_zero(self) -> None:
        fields = extract_session_fields(
            usage_record("sid-ctx-0004", "2026-12-02T10:00:00Z",
                         model="mystery-model"))
        self.assertIsNone(fields["context_size_tokens"])
        self.assertIn("context_size_tokens", fields)  # present-but-unknown

    def test_context_table_override_wins(self) -> None:
        fields = extract_session_fields(
            usage_record("sid-ctx-0005", "2026-12-02T10:00:00Z",
                         model="mystery-model"),
            context_table={"mystery-model": 12345})
        self.assertEqual(fields["context_size_tokens"], 12345)

    def test_latest_usage_wins_and_size_persisted(self) -> None:
        self.apply(usage_record("sid-ctx-0006", "2026-12-02T10:00:00Z",
                                input_tokens=1, cache_read=1, cache_creation=1,
                                output=1, stop="tool_use"))
        self.apply(usage_record("sid-ctx-0006", "2026-12-02T10:00:05Z",
                                input_tokens=250, cache_read=2000, cache_creation=60,
                                output=40))
        row = self.session("sid-ctx-0006")
        self.assertEqual(row["context_used_tokens"], 2310)  # 250+2000+60
        self.assertEqual(row["context_size_tokens"], 200_000)


class TestTurnFields(FieldsCase):
    def test_turn_opens_on_prompt_and_closes_with_duration(self) -> None:
        self.apply(prompt_record("sid-turn-0001", "2026-12-02T10:00:00Z"))
        row = self.session("sid-turn-0001")
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:00:00Z")
        self.assertIsNone(row["turn_ended_at"])
        self.assertIsNone(row["last_turn_duration_seconds"])

        self.apply(usage_record("sid-turn-0001", "2026-12-02T10:00:20Z"))
        row = self.session("sid-turn-0001")
        self.assertEqual(row["turn_ended_at"], "2026-12-02T10:00:20Z")
        self.assertEqual(row["last_turn_duration_seconds"], 20.0)

    def test_prompt_reopen_resets_turn_started_at(self) -> None:
        self.apply(prompt_record("sid-turn-0002", "2026-12-02T10:00:00Z"))
        self.apply(usage_record("sid-turn-0002", "2026-12-02T10:00:10Z"))
        self.apply(prompt_record("sid-turn-0002", "2026-12-02T10:05:00Z"))
        row = self.session("sid-turn-0002")
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:05:00Z")  # re-opened
        self.assertEqual(row["last_turn_duration_seconds"], 10.0)  # last closed turn

    def test_close_without_known_start_has_null_duration(self) -> None:
        self.apply(usage_record("sid-turn-0003", "2026-12-02T10:00:30Z"))
        row = self.session("sid-turn-0003")
        self.assertEqual(row["turn_ended_at"], "2026-12-02T10:00:30Z")
        self.assertIsNone(row["last_turn_duration_seconds"])  # not measured

    def test_tool_use_stop_does_not_close_turn(self) -> None:
        self.apply(prompt_record("sid-turn-0004", "2026-12-02T10:00:00Z"))
        self.apply(usage_record("sid-turn-0004", "2026-12-02T10:00:05Z",
                                stop="tool_use"))
        row = self.session("sid-turn-0004")
        self.assertIsNone(row["turn_ended_at"])
        self.assertIsNone(row["last_turn_duration_seconds"])

    def test_completion_stops_all_close_turn(self) -> None:
        for i, stop in enumerate(("end_turn", "stop_sequence", "max_tokens")):
            sid = f"sid-turn-stop-{i}"
            self.apply(prompt_record(sid, "2026-12-02T10:00:00Z"))
            self.apply(usage_record(sid, "2026-12-02T10:00:03Z", stop=stop))
            row = self.session(sid)
            self.assertEqual(row["last_turn_duration_seconds"], 3.0, stop)

    def test_tool_result_is_not_a_new_turn(self) -> None:
        self.apply(prompt_record("sid-turn-0005", "2026-12-02T10:00:00Z"))
        self.apply({
            "type": "user", "sessionId": "sid-turn-0005",
            "timestamp": "2026-12-02T10:00:02Z",
            "message": {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "tu-x", "content": "ok"}]},
        })
        row = self.session("sid-turn-0005")
        self.assertEqual(row["turn_started_at"], "2026-12-02T10:00:00Z")  # unchanged


if __name__ == "__main__":
    unittest.main()
