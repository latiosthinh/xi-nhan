"""Idle-poll cost + incremental reads (findings 1 and 2).

Dirty-queue semantics (duplicate events, overflow reconcile, backlog
fairness, registration-before-enumeration, root replacement, restart) and
the incremental read properties (append-only bytes, stable identity, linear
line offsets), proven with counting stat/open wrappers: an unchanged poll
performs zero history walks, zero transcript opens and zero per-path DB
lookups.
"""

from __future__ import annotations

import os
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from agent.ingest import (
    FsWatcher,
    JsonlReader,
    LineRecord,
    WatchEvent,
    file_identity,
)
from agent.providers.claude import ClaudeProvider
from agent.store import Store

from tests.helpers import (
    append_jsonl,
    make_config,
    seed_limits_attempt,
    utc,
    write_jsonl,
)


class FakeWatcher(FsWatcher):
    """Deterministic event source: tests push events explicitly."""

    def __init__(self) -> None:
        self.events: list[WatchEvent] = []
        self.roots: list[str] = []

    def add_root(self, root: Path) -> bool:
        self.roots.append(str(root))
        return True

    def poll(self) -> list[WatchEvent]:
        out, self.events = self.events, []
        return out

    def push(self, path: Path, kind: str = "change") -> None:
        self.events.append(WatchEvent(kind, str(path)))


class OpCounter:
    """Counts .jsonl opens/stats/globs and per-path files-table lookups."""

    def __init__(self, store: Store) -> None:
        self.store = store
        self.opens = 0
        self.stats = 0
        self.globs = 0
        self.get_files = 0

    def __enter__(self) -> "OpCounter":
        self._open = Path.open
        self._stat = Path.stat
        self._glob = Path.glob
        self._get = self.store.get_file
        counter = self

        def counting_open(path_self, *args, **kwargs):
            if str(path_self).lower().endswith(".jsonl"):
                counter.opens += 1
            return counter._open(path_self, *args, **kwargs)

        def counting_stat(path_self, *args, **kwargs):
            if str(path_self).lower().endswith(".jsonl"):
                counter.stats += 1
            return counter._stat(path_self, *args, **kwargs)

        def counting_glob(path_self, *args, **kwargs):
            counter.globs += 1
            return counter._glob(path_self, *args, **kwargs)

        def counting_get(path):
            counter.get_files += 1
            return counter._get(path)

        self._patches = [
            mock.patch.object(Path, "open", counting_open),
            mock.patch.object(Path, "stat", counting_stat),
            mock.patch.object(Path, "glob", counting_glob),
        ]
        for p in self._patches:
            p.start()
        self.store.get_file = counting_get  # type: ignore[assignment]
        return self

    def __exit__(self, *exc: object) -> None:
        for p in self._patches:
            p.stop()
        self.store.get_file = self._get  # type: ignore[assignment]

    def assert_quiet(self, case: unittest.TestCase) -> None:
        case.assertEqual(self.globs, 0, "history walk ran")
        case.assertEqual(self.stats, 0, "per-file stat ran")
        case.assertEqual(self.opens, 0, "transcript opened")
        case.assertEqual(self.get_files, 0, "per-path DB lookup ran")


class IdleCase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.logdir = self.root / "logs"
        self.logdir.mkdir()
        self.store = Store(self.root / "state.db")
        self.addCleanup(self.store.close)
        self.collected: list[str] = []
        self.watcher = FakeWatcher()

    def on_record(self, rec: LineRecord) -> None:
        self.collected.append(rec.data.get("text", ""))

    def file(self, name: str = "a.jsonl") -> Path:
        return self.logdir / name


class TestUnchangedPollCost(IdleCase):
    def test_unchanged_event_poll_is_free(self) -> None:
        write_jsonl(self.file("a.jsonl"), [{"text": "one"}])
        write_jsonl(self.file("b.jsonl"), [{"text": "two"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        stats = reader.tick([self.logdir], self.on_record)  # cold index once
        self.assertEqual(sorted(self.collected), ["one", "two"])
        self.assertGreater(stats.files_seen, 0)

        with OpCounter(self.store) as ops:
            stats = reader.tick([self.logdir], self.on_record)
        ops.assert_quiet(self)
        self.assertEqual(stats.records, 0)
        self.assertEqual(sorted(self.collected), ["one", "two"])

    def test_unchanged_compat_poll_has_zero_opens_and_db_lookups(self) -> None:
        # Without a watcher each tick still walks, but unchanged files are
        # skipped in memory: zero opens and zero per-path DB lookups.
        write_jsonl(self.file("a.jsonl"), [{"text": "one"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024)
        reader.tick([self.logdir], self.on_record)
        with OpCounter(self.store) as ops:
            stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(ops.opens, 0)
        self.assertEqual(ops.get_files, 0)
        self.assertEqual(stats.records, 0)

    def test_provider_unchanged_ingest_poll_is_free(self) -> None:
        write_jsonl(self.logdir / "proj" / "s.jsonl", [{
            "type": "user", "sessionId": "sid-idle-1", "cwd": "C:\\work\\p",
            "timestamp": "2026-12-02T10:00:00Z",
            "message": {"role": "user", "content": [{"type": "text", "text": "go"}]},
        }])
        now = utc(2026, 12, 2, 15, 0, 0)
        cfg = make_config(
            paths={"claudeLogRoot": str(self.logdir)},
            pollIntervals={"claudeLimitsSeconds": 10 ** 9},
        )
        provider = ClaudeProvider(cfg, process_alive=lambda s, c: True,
                                  watcher=self.watcher)
        seed_limits_attempt(self.store, now)
        provider.ingest(self.store, now)  # cold discovery once

        with OpCounter(self.store) as ops:
            provider.ingest(self.store, now)  # unchanged normal poll
        ops.assert_quiet(self)

        # live tail of tracked files is equally quiet when nothing changed
        with OpCounter(self.store) as ops:
            provider.live_tail(self.store, now)
        ops.assert_quiet(self)


class TestDirtyQueue(IdleCase):
    def test_duplicate_events_consume_once_then_skip_free(self) -> None:
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)  # register + empty index
        path = self.file("a.jsonl")
        write_jsonl(path, [{"text": "one"}])
        self.watcher.push(path)
        self.watcher.push(path)  # duplicate event
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["one"])
        self.assertEqual(stats.files_read, 1)

        # a late duplicate for an unchanged file: no open, no DB lookup
        self.watcher.push(path)
        with OpCounter(self.store) as ops:
            stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(ops.opens, 0)
        self.assertEqual(ops.get_files, 0)
        self.assertEqual(stats.files_read, 0)

    def test_overflow_reconciles_and_recovers_dropped_paths(self) -> None:
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader._index._max_queue = 3
        reader.tick([self.logdir], self.on_record)
        for i in range(5):
            p = self.file(f"f{i}.jsonl")
            write_jsonl(p, [{"text": f"rec{i}"}])
            self.watcher.push(p)  # 2 of 5 events exceed the queue bound
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(sorted(self.collected),
                         ["rec0", "rec1", "rec2", "rec3", "rec4"])
        self.assertEqual(stats.records, 5)

    def test_backlog_fairness_budget_leftovers_stay_queued(self) -> None:
        reader = JsonlReader(self.store, max_files=2, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)
        for i in range(5):
            p = self.file(f"q{i}.jsonl")
            write_jsonl(p, [{"text": f"q{i}"}])
            self.watcher.push(p)
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(stats.files_read, 2)
        self.assertEqual(self.collected, ["q0", "q1"])  # FIFO, bounded
        self.assertEqual(len(reader._index.dirty_keys()), 3)  # leftovers kept
        reader.tick([self.logdir], self.on_record)
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["q0", "q1", "q2", "q3", "q4"])

    def test_registration_precedes_initial_enumeration(self) -> None:
        order: list[str] = []
        watcher = FakeWatcher()
        orig_add = watcher.add_root

        def add_root(root: Path) -> bool:
            order.append("observe")
            return orig_add(root)

        watcher.add_root = add_root  # type: ignore[assignment]
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=watcher)
        orig_glob = Path.glob

        def counting_glob(self, pattern):  # noqa: ANN001
            order.append("enumerate")
            return orig_glob(self, pattern)

        with mock.patch.object(Path, "glob", counting_glob):
            reader.tick([self.logdir], self.on_record)
        self.assertIn("observe", order)
        self.assertIn("enumerate", order)
        self.assertLess(order.index("observe"), order.index("enumerate"))

    def test_root_replacement_triggers_reconcile(self) -> None:
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        write_jsonl(self.file("a.jsonl"), [{"text": "old"}])
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["old"])

        # replace the root directory itself (new directory identity)
        old_ino = int(getattr(self.logdir.stat(), "st_ino", 0) or 0)
        shutil.rmtree(self.logdir)
        self.logdir.mkdir()
        write_jsonl(self.file("b.jsonl"), [{"text": "new"}])
        if int(getattr(self.logdir.stat(), "st_ino", 0) or 0) == old_ino:
            # extremely rare same-inode reuse: simulate the replacement marker
            reader._index._roots[str(self.logdir)] = old_ino + 1
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["old", "new"])

    def test_restart_reconciles_without_reopening_consumed_files(self) -> None:
        path = self.file("a.jsonl")
        write_jsonl(path, [{"text": "one"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)

        # a fresh process: cold index, but consumed files are not re-opened
        watcher2 = FakeWatcher()
        reader2 = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                              watcher=watcher2)
        with OpCounter(self.store) as ops:
            stats = reader2.tick([self.logdir], self.on_record)
        self.assertEqual(ops.opens, 0)  # offsets + identity live in the DB
        self.assertEqual(ops.get_files, 1)  # one cold lookup per file
        self.assertEqual(stats.records, 0)

        append_jsonl(path, [{"text": "two"}])
        watcher2.push(path)
        stats = reader2.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["one", "two"])
        self.assertEqual(stats.records, 1)

    def test_budget_cut_file_stays_queued_until_consumed(self) -> None:
        reader = JsonlReader(self.store, max_files=50, max_bytes=4096,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)
        path = self.file("big.jsonl")
        write_jsonl(path, [{"text": "x" * 20} for _ in range(400)])  # ~12KB
        self.watcher.push(path)
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(len(reader._index.dirty_keys()), 1)  # truncated
        for _ in range(5):
            reader.tick([self.logdir], self.on_record)
        self.assertEqual(len(self.collected), 400)  # fair progress, none lost
        self.assertEqual(reader._index.dirty_keys(), [])


class TestIncrementalReads(IdleCase):
    def test_one_appended_line_reads_only_that_line(self) -> None:
        path = self.file("a.jsonl")
        write_jsonl(path, [{"text": "one"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)

        line = b'{"text":"two"}\n'
        with path.open("ab") as f:
            f.write(line)
        self.watcher.push(path)
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["one", "two"])
        self.assertEqual(stats.bytes_read, len(line))

    def test_incomplete_tail_not_reopened_until_growth(self) -> None:
        path = self.file("a.jsonl")
        path.write_bytes(b'{"text":"one"}\n{"text":"par')
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["one"])

        # unchanged tail: a re-check (even a duplicate event) costs nothing
        self.watcher.push(path)
        with OpCounter(self.store) as ops:
            stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(ops.opens, 0)
        self.assertEqual(stats.bytes_read, 0)

        # growth completes the line: only that line's bytes are read
        tail = b'tial"}\n'
        with path.open("ab") as f:
            f.write(tail)
        self.watcher.push(path)
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["one", "partial"])
        self.assertEqual(stats.bytes_read, len(b'{"text":"par') + len(tail))

    def test_malformed_lines_keep_offsets_linear(self) -> None:
        path = self.file("a.jsonl")
        parts: list[bytes] = []
        expected_offsets: list[int] = []
        expected_texts: list[str] = []
        pos = 0
        for i in range(200):
            if i % 7 == 3:
                raw = b"not-json-at-all"
            elif i % 11 == 5:
                raw = b""  # blank line
            else:
                raw = f'{{"text":"r{i}"}}'.encode("utf-8")
                expected_offsets.append(pos)
                expected_texts.append(f"r{i}")
            parts.append(raw)
            pos += len(raw) + 1
        path.write_bytes(b"\n".join(parts) + b"\n")
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        offsets: list[int] = []

        def on_record(rec: LineRecord) -> None:
            offsets.append(rec.offset)
            self.collected.append(rec.data.get("text", ""))

        reader.tick([self.logdir], on_record)
        self.assertEqual(self.collected, expected_texts)
        self.assertEqual(offsets, expected_offsets)

    def test_equal_size_replacement_is_a_reset(self) -> None:
        path = self.file("a.jsonl")
        write_jsonl(path, [{"text": "aaa"}, {"text": "bbb"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["aaa", "bbb"])

        repl = self.root / "repl.jsonl"
        write_jsonl(repl, [{"text": "xxx"}, {"text": "yyy"}])  # same size
        self.assertEqual(repl.stat().st_size, path.stat().st_size)
        os.replace(repl, path)
        self.watcher.push(path)
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(stats.resets, 1)
        self.assertEqual(self.collected[-2:], ["xxx", "yyy"])

    def test_truncation_resets_in_event_mode(self) -> None:
        path = self.file("a.jsonl")
        write_jsonl(path, [{"text": "alpha"}, {"text": "beta"}, {"text": "gamma"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)
        self.assertEqual(self.collected, ["alpha", "beta", "gamma"])

        write_jsonl(path, [{"text": "one"}])  # truncate below the offset
        self.watcher.push(path)
        stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(stats.resets, 1)
        self.assertEqual(self.collected[-1], "one")

    def test_identity_ignores_ctime_churn(self) -> None:
        # legacy "ino:ctime" identities with a churned ctime must not replay
        path = self.file("a.jsonl")
        write_jsonl(path, [{"text": "one"}])
        reader = JsonlReader(self.store, max_files=50, max_bytes=1024 * 1024,
                             watcher=self.watcher)
        reader.tick([self.logdir], self.on_record)
        st = path.stat()
        legacy = f"{getattr(st, 'st_ino', 0)}:{int(st.st_ctime_ns) + 999}"
        self.store.save_file(str(path), size=st.st_size, mtime=st.st_mtime,
                             offset=st.st_size, identity=legacy)
        reader._index.invalidate(str(path))
        self.watcher.push(path)
        with OpCounter(self.store) as ops:
            stats = reader.tick([self.logdir], self.on_record)
        self.assertEqual(ops.opens, 0)  # no spurious replay
        self.assertEqual(stats.resets, 0)
        self.assertEqual(self.collected, ["one"])
        # the modern identity has no volatile ctime component at all
        self.assertNotIn(str(int(st.st_ctime_ns)), file_identity(st))


class TestWinDirWatcher(unittest.TestCase):
    """Live win32 observation: events arrive for changed jsonl files."""

    @unittest.skipUnless(os.name == "nt", "win32 ReadDirectoryChangesW")
    def test_events_arrive_for_changed_jsonl(self) -> None:
        import time
        from agent.ingest import WinDirWatcher

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "w"
            root.mkdir()
            watcher = WinDirWatcher()
            self.addCleanup(watcher.close)
            self.assertTrue(watcher.add_root(root))
            (root / "x.jsonl").write_bytes(b"{}\n")
            events: list[WatchEvent] = []
            deadline = time.time() + 5.0
            while time.time() < deadline:
                events += watcher.poll()
                if any(e.path.endswith("x.jsonl") for e in events):
                    break
                time.sleep(0.02)
            self.assertTrue(any(e.kind == "change" and e.path.endswith("x.jsonl")
                                for e in events), events)

    @unittest.skipUnless(os.name == "nt", "win32 ReadDirectoryChangesW")
    def test_missing_root_is_refused(self) -> None:
        from agent.ingest import WinDirWatcher

        watcher = WinDirWatcher()
        self.addCleanup(watcher.close)
        self.assertFalse(watcher.add_root(Path("Q:/does/not/exist/xperia")))


if __name__ == "__main__":
    unittest.main()
