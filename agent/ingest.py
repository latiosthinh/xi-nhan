"""Incremental JSONL reader: per-file offsets, rotation/truncation, bounded ticks.

Consumption model (findings 1+2): history is indexed once per root; filesystem
changes land in a bounded, deduplicated dirty queue and only that queue is
consumed on later polls. Observation registers BEFORE the initial enumeration
and reconciles on overflow, restart or root replacement. Reads are append-only
past a durable complete-line offset and an unchanged file version is never
re-opened, so an unchanged poll costs zero history walks, zero transcript
opens and zero per-path DB lookups (with a watcher present).
"""

from __future__ import annotations

import json
import os
import queue
import re
import struct
import threading
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Iterator, NamedTuple, Sequence
from urllib.parse import urlparse

from agent.config import DEFAULTS, resolve_context_size
from agent.store import Store, parse_rfc3339, rfc3339

_LINE_SCAN_CAP = 1024 * 1024  # ponytail: lines longer than budget+1MB stall; raise if seen
_RECENT_SECONDS = 7 * 86400.0  # drain chases files this recent; older history waits
_DRAIN_MAX_SECONDS = 20.0  # task bound: ~20-30 s max before printing what we have
_DRAIN_MAX_TICKS = 200  # safety net for frozen clocks

# stop_reason values that close a turn (shared with provider state inference).
TURN_CLOSE_STOPS = frozenset({"end_turn", "stop_sequence", "max_tokens"})


@dataclass
class LineRecord:
    path: str
    offset: int  # byte offset of the line start within the file
    raw: bytes
    data: dict[str, Any]
    mtime: float = 0.0  # file mtime at read time (background freshness)


@dataclass
class TickStats:
    files_seen: int = 0
    files_read: int = 0
    records: int = 0
    bytes_read: int = 0
    resets: int = 0
    parse_errors: int = 0
    errors: list[str] = field(default_factory=list)


def file_identity(st: os.stat_result) -> str:
    """Rotation heuristic: stable file identity (device + inode).

    ctime is deliberately NOT part of the identity: on some filesystems it
    changes on ordinary writes, which used to replay whole files. Legacy rows
    stored "ino:ctime_ns"; _identity_matches still honours those on the inode.
    """
    ino = int(getattr(st, "st_ino", 0) or 0)
    dev = int(getattr(st, "st_dev", 0) or 0)
    if ino:
        return f"i{dev}:{ino}"
    return f"c{int(getattr(st, 'st_ctime_ns', 0) or 0)}"  # ponytail: no-inode FS


def _identity_matches(stored: str | None, st: os.stat_result) -> bool:
    """True when the stored identity still names this file (legacy rows too)."""
    if not stored:
        return True  # legacy row without identity: size-based checks apply
    if stored == file_identity(st):
        return True
    if stored[:1] in ("i", "c"):
        return False
    # legacy "ino:ctime_ns": the inode half is the stable one
    return stored.split(":", 1)[0] == str(int(getattr(st, "st_ino", 0) or 0))


# ---------------------------------------------------------------------------
# filesystem observation + dirty queue
# ---------------------------------------------------------------------------

class WatchEvent(NamedTuple):
    kind: str  # "change" | "overflow"
    path: str  # full path of the changed file, or the root on overflow


class FsWatcher:
    """Recursive observation of one or more roots (win32 below).

    Events are hints: they may duplicate or arrive late. Losing one only
    delays consumption until the next reconcile (overflow/restart/replacement).
    """

    on_event: Callable[[], None] | None = None

    def add_root(self, root: Path) -> bool:
        raise NotImplementedError

    def poll(self) -> list[WatchEvent]:
        raise NotImplementedError

    def close(self) -> None:
        pass


_FILE_ACTION_REMOVED = 2
_FILE_ACTION_MODIFIED = 3
_NOTIFY_FILTER = 0x0000011F  # name|dir|size|last_write|creation (subtree)
_ERROR_NOTIFY_ENUM_DIR = 1022
_MAX_WATCH_EVENTS = 8192


def _parse_notifications(data: bytes) -> Iterator[tuple[int, str]]:
    off = 0
    while off + 12 <= len(data):
        next_off, action, name_len = struct.unpack_from("<III", data, off)
        name = data[off + 12:off + 12 + name_len].decode("utf-16-le", "replace")
        yield action, name.rstrip("\x00")
        if not next_off:
            break
        off += next_off


class WinDirWatcher(FsWatcher):
    """ReadDirectoryChangesW observation; one blocking worker thread per root.

    ponytail: one thread per root is fine for 1-2 roots; a WaitForMultipleObjects
    loop would scale better if more roots ever appear.
    """

    def __init__(self) -> None:
        self._events: queue.Queue[WatchEvent] = queue.Queue()
        self._threads: list[threading.Thread] = []
        self._handles: list[Any] = []
        self._closed = False
        self._overflowed = False

    @staticmethod
    def _kernel32() -> Any:
        import ctypes
        kernel32 = ctypes.windll.kernel32
        kernel32.CreateFileW.restype = ctypes.c_void_p
        kernel32.CreateFileW.argtypes = [
            ctypes.c_wchar_p, ctypes.c_uint32, ctypes.c_uint32,
            ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_void_p]
        kernel32.ReadDirectoryChangesW.restype = ctypes.c_int32
        kernel32.ReadDirectoryChangesW.argtypes = [
            ctypes.c_void_p, ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int32,
            ctypes.c_uint32, ctypes.POINTER(ctypes.c_uint32),
            ctypes.c_void_p, ctypes.c_void_p]
        kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
        kernel32.GetLastError.restype = ctypes.c_uint32
        kernel32.OpenThread.restype = ctypes.c_void_p
        kernel32.OpenThread.argtypes = [ctypes.c_uint32, ctypes.c_int32,
                                        ctypes.c_uint32]
        kernel32.CancelSynchronousIo.restype = ctypes.c_int32
        kernel32.CancelSynchronousIo.argtypes = [ctypes.c_void_p]
        return kernel32

    def add_root(self, root: Path) -> bool:
        if os.name != "nt" or self._closed:
            return False
        kernel32 = self._kernel32()
        FILE_LIST_DIRECTORY = 0x0001
        share = 0x0001 | 0x0002 | 0x0004  # READ | WRITE | DELETE
        OPEN_EXISTING = 3
        FILE_FLAG_BACKUP_SEMANTICS = 0x02000000  # open a directory
        handle = kernel32.CreateFileW(
            str(root), FILE_LIST_DIRECTORY, share, None, OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS, None)
        if not handle or handle == 0xFFFFFFFFFFFFFFFF:
            return False
        self._handles.append(handle)
        t = threading.Thread(target=self._watch, args=(root, handle),
                             name="fs-watch", daemon=True)
        self._threads.append(t)
        t.start()
        return True

    def _push(self, event: WatchEvent) -> None:
        if self._events.qsize() >= _MAX_WATCH_EVENTS:
            if not self._overflowed:
                self._overflowed = True
                self._events.put(WatchEvent("overflow", ""))
            return
        self._events.put(event)
        if self.on_event is not None:
            try:
                self.on_event()
            except Exception:
                pass

    def _watch(self, root: Path, handle: Any) -> None:
        import ctypes
        kernel32 = self._kernel32()
        buf = ctypes.create_string_buffer(65536)
        while not self._closed:
            n = ctypes.c_uint32(0)
            ok = kernel32.ReadDirectoryChangesW(
                handle, buf, len(buf), True, _NOTIFY_FILTER,
                ctypes.byref(n), None, None)
            if not ok:
                if kernel32.GetLastError() == _ERROR_NOTIFY_ENUM_DIR:
                    # buffer overflow: tell the consumer to reconcile this root
                    self._push(WatchEvent("overflow", str(root)))
                    continue
                break  # handle closed or root vanished
            count = int(n.value)
            if not count:
                continue
            for action, rel in _parse_notifications(buf.raw[:count]):
                if action == _FILE_ACTION_REMOVED:
                    continue  # deletion needs no read; truncation shows as size
                p = root / rel
                if p.suffix.lower() == ".jsonl":
                    self._push(WatchEvent("change", str(p)))

    def poll(self) -> list[WatchEvent]:
        out: list[WatchEvent] = []
        while True:
            try:
                out.append(self._events.get_nowait())
            except queue.Empty:
                return out

    def close(self) -> None:
        self._closed = True
        kernel32 = self._kernel32()
        # Unblock the workers first: closing a directory handle with an
        # in-flight synchronous ReadDirectoryChangesW would deadlock.
        for t in self._threads:
            try:
                th = kernel32.OpenThread(0x0001, False, t.ident)  # TERMINATE
                if th:
                    kernel32.CancelSynchronousIo(th)
                    kernel32.CloseHandle(th)
            except Exception:
                pass
        for handle in self._handles:
            try:
                kernel32.CloseHandle(handle)
            except Exception:
                pass
        self._handles = []
        for t in self._threads:
            t.join(timeout=1.0)
        self._threads = []


def make_watcher() -> FsWatcher | None:
    """Platform watcher (win32); None -> callers fall back to stat sweeps."""
    if os.name != "nt":
        return None
    try:
        return WinDirWatcher()
    except Exception:
        return None


@dataclass(frozen=True)
class FileVersion:
    """Last examined file version: identity + how far consumption reached."""
    size: int
    mtime_ns: int
    ino: int
    offset: int  # durable offset at the last complete newline
    truncated: bool  # budget-stopped with complete bytes still pending


def _version_of(st: os.stat_result) -> tuple[int, int, int]:
    return (int(st.st_size), int(st.st_mtime_ns), int(getattr(st, "st_ino", 0) or 0))


class HistoryIndex:
    """Per-root file versions + bounded, deduplicated dirty queue.

    Observation (the watch) registers BEFORE the initial enumeration so
    writes during the walk still enqueue; queue overflow, process restart and
    root replacement all reconcile with a fresh walk. Duplicate events are
    absorbed by the queue's dedup set; dirty paths stay queued until budgets
    permit progress.
    """

    def __init__(self, *, watcher: FsWatcher | None = None,
                 max_queue: int = 4096) -> None:
        self.watcher = watcher
        self.versions: dict[str, FileVersion] = {}
        self._dirty: OrderedDict[str, None] = OrderedDict()
        self._roots: dict[str, int] = {}  # root -> dir inode (replacement check)
        self._unwatched: set[str] = set()  # roots the watcher refused
        self._reconcile: set[str] = set()
        self._max_queue = max_queue

    # -- dirty queue ------------------------------------------------------
    def enqueue(self, path: str) -> None:
        if self.watcher is None:
            return  # stat-sweep mode re-discovers everything each tick
        if path in self._dirty:
            return  # dedup
        if len(self._dirty) >= self._max_queue:
            # queue overflow: recover the dropped paths via reconcile
            self._reconcile.update(self._roots)
            return
        self._dirty[path] = None

    def take_dirty(self) -> list[str]:
        out = list(self._dirty)
        self._dirty.clear()
        return out

    def take_key(self, key: str) -> bool:
        return self._dirty.pop(key, None) is not None

    def requeue_front(self, paths: Sequence[str]) -> None:
        """Untouched budget leftovers keep their place at the queue head."""
        if self.watcher is None or not paths:
            return
        merged: OrderedDict[str, None] = OrderedDict()
        for key in paths:
            merged[key] = None
        for key in self._dirty:
            merged.setdefault(key, None)
        self._dirty = merged

    def apply(self, marks: dict[str, FileVersion]) -> None:
        """Commit examination marks only after the tick completed cleanly."""
        self.versions.update(marks)
        if self.watcher is not None:
            for key, ver in marks.items():
                if ver.truncated:
                    self.enqueue(key)  # stay queued until fully consumed

    def invalidate(self, path: str) -> None:
        self.versions.pop(str(path), None)
        self.enqueue(str(path))

    def dirty_keys(self) -> list[str]:
        return list(self._dirty)

    # -- roots -------------------------------------------------------------
    def prepare_root(self, root: Path) -> bool:
        """Register observation first; True when a (re)walk is due.

        Walks happen on first sight (restart), on reconcile flags (overflow),
        when the root directory itself was replaced, and always for roots the
        watcher refused (per-root stat-sweep fallback).
        """
        key = str(root)
        try:
            ino = int(getattr(root.stat(), "st_ino", 0) or 0)
        except OSError:
            return False  # missing root: quiet
        seen = self._roots.get(key)
        if seen is None:
            ok = False
            if self.watcher is not None:
                ok = self.watcher.add_root(root)  # BEFORE enumeration
                if not ok:
                    self._unwatched.add(key)
            self._roots[key] = ino
            return True
        if seen != ino:
            self._roots[key] = ino  # root replaced
            self._reconcile.discard(key)
            return True
        if key in self._reconcile:
            self._reconcile.discard(key)
            return True
        return key in self._unwatched  # no observation: walk every tick

    def seed(self, found: Sequence[Path]) -> None:
        """Post-walk queue fill: everything pending gets its chance (dedup)."""
        for f in found:
            self.enqueue(str(f))

    def pump(self, pattern: str = "**/*.jsonl") -> None:
        """Pull watcher events into the queue; overflow flags reconcile."""
        if self.watcher is None:
            return
        base = pattern.rsplit("/", 1)[-1]
        for ev in self.watcher.poll():
            if ev.kind == "overflow":
                if ev.path:
                    self._reconcile.add(ev.path)
                else:
                    self._reconcile.update(self._roots)
                continue
            p = Path(ev.path)
            if p.match(pattern) or Path(p.name).match(base):
                self.enqueue(ev.path)


class JsonlReader:
    """Reads only new bytes past the stored offset; one writer store for progress.

    Offset always points at the start of the first unconsumed byte and only
    advances past complete newlines. An unchanged file version (same size,
    mtime and inode since the last examination) is never re-opened or looked
    up in the DB, and a partially consumed file resumes at the durable offset
    on growth instead of re-reading an unchanged tail.
    """

    def __init__(self, store: Store, *, max_files: int = 200,
                 max_bytes: int = 5 * 1024 * 1024,
                 index: HistoryIndex | None = None,
                 watcher: FsWatcher | None = None) -> None:
        self.store = store
        self.max_files = max_files
        self.max_bytes = max_bytes
        self._index = index if index is not None else HistoryIndex(watcher=watcher)

    def discover(self, roots: Sequence[str | Path],
                 pattern: str = "**/*.jsonl") -> list[Path]:
        """Newest files first (live tails win); missing roots are skipped."""
        found: list[tuple[float, Path]] = []
        for root in roots:
            base = Path(root)
            if not base.is_dir():
                continue
            try:
                for f in base.glob(pattern):
                    try:
                        st = f.stat()
                    except OSError:
                        continue
                    if f.is_file():
                        found.append((st.st_mtime, f))
            except OSError:
                continue
        found.sort(key=lambda item: item[0], reverse=True)
        return [f for _, f in found]

    def tick(self, roots: Sequence[str | Path],
             on_record: Callable[[LineRecord], None],
             *, pattern: str = "**/*.jsonl") -> TickStats:
        """Process up to max_files / max_bytes of new data. Offset+writes commit together.

        With a watcher, only the dirty queue is consumed (cold/overflow
        reconciles walk once). Without one (tests, watcher-less fallback) each
        tick walks the roots but skips unchanged files in memory before any
        DB lookup or open. Each file gets at most max_bytes//4 (>=64KB) per
        tick so one huge mid-queue file cannot starve smaller files behind it.
        """
        stats = TickStats()
        marks: dict[str, FileVersion] = {}
        touched: list[str] = []
        try:
            self._run_tick(roots, on_record, pattern, stats, marks, touched)
        except BaseException:
            # A failed tick must replay: unmarked files stay dirty.
            self._index.requeue_front([k for k in touched if k not in marks])
            raise
        self._index.apply(marks)
        return stats

    def _run_tick(self, roots: Sequence[str | Path],
                  on_record: Callable[[LineRecord], None], pattern: str,
                  stats: TickStats, marks: dict[str, FileVersion],
                  touched: list[str]) -> None:
        self._index.pump(pattern)
        if self._index.watcher is not None:
            work: list[Path] = []
            for root in roots:
                if self._index.prepare_root(Path(root)):
                    found = self.discover([root], pattern=pattern)  # the walk
                    stats.files_seen += len(found)
                    self._index.seed(found)
                    work.extend(found)
            queued = self._index.take_dirty()
            seen = {str(p) for p in work}
            work.extend(Path(k) for k in queued if k not in seen)
        else:
            work = self.discover(roots, pattern=pattern)
            stats.files_seen = len(work)
        per_file_cap = max(64 * 1024, self.max_bytes // 4)
        leftover: list[str] = []
        for i, path in enumerate(work):
            if stats.files_read >= self.max_files or stats.bytes_read >= self.max_bytes:
                leftover = [str(p) for p in work[i:]]
                break
            key = str(path)
            touched.append(key)
            try:
                st = path.stat()
            except OSError:
                continue  # vanished mid-tick
            try:
                done = self._process(path, st, on_record, stats, marks, cap=per_file_cap)
            except OSError as exc:
                stats.errors.append(f"{path}: {exc}")
                done = False
            if not done:
                leftover.append(key)  # budgets or errors: keep it queued
        self._index.requeue_front(leftover)

    def pending_recent(self, roots: Sequence[str | Path], *,
                       pattern: str = "**/*.jsonl",
                       since_epoch: float) -> bool:
        """True when any recent file still has unread bytes (index memory only)."""
        since_ns = since_epoch * 1e9
        root_paths = [Path(r) for r in roots]

        def under(key: str) -> bool:
            try:
                p = Path(key)
            except ValueError:
                return False
            return any(p == r or r in p.parents for r in root_paths)

        for key, ver in self._index.versions.items():
            if not under(key):
                continue
            if (ver.truncated or ver.offset < ver.size) and ver.mtime_ns >= since_ns:
                return True
        for key in self._index.dirty_keys():
            if not under(key):
                continue
            ver = self._index.versions.get(key)
            if ver is None or ver.mtime_ns >= since_ns:
                return True
        return False

    def drain(self, roots: Sequence[str | Path],
              on_record: Callable[[LineRecord], None],
              *, pattern: str = "**/*.jsonl",
              clock: Callable[[], float] | None = None,
              max_seconds: float = _DRAIN_MAX_SECONDS,
              recent_seconds: float = _RECENT_SECONDS,
              max_ticks: int = _DRAIN_MAX_TICKS) -> TickStats:
        """Repeat tick() until the recent set is consumed or the deadline hits.

        Honest consistent cut for --once: newest files first (tick order),
        looped until no recent file has pending bytes, bounded by max_seconds
        so deep history / live tails that never settle cannot stall the
        snapshot. clock() supplies deadline seconds (tests inject fakes).
        """
        now = clock or time.monotonic
        deadline = now() + max_seconds
        total = TickStats()
        ticks = 0
        while ticks < max_ticks:
            s = self.tick(roots, on_record, pattern=pattern)
            ticks += 1
            total.files_seen = max(total.files_seen, s.files_seen)
            total.files_read += s.files_read
            total.records += s.records
            total.bytes_read += s.bytes_read
            total.resets += s.resets
            total.parse_errors += s.parse_errors
            total.errors.extend(s.errors)
            # Nothing consumable (mid-line tails only): waiting won't help this cut.
            if s.records == 0 and s.resets == 0 and s.parse_errors == 0:
                break
            if not self.pending_recent(roots, pattern=pattern,
                                       since_epoch=time.time() - recent_seconds):
                break
            if now() >= deadline:
                break
        return total

    # -- per-file ---------------------------------------------------------
    def _process(self, path: Path, st: os.stat_result,
                 on_record: Callable[[LineRecord], None], stats: TickStats,
                 marks: dict[str, FileVersion], *, cap: int | None) -> bool:
        """Examine one file; True when its version mark is final for this tick."""
        key = str(path)
        known = self._index.versions.get(key)
        if (known is not None and not known.truncated
                and (known.size, known.mtime_ns, known.ino) == _version_of(st)):
            return True  # unchanged since the last examination: no DB, no open
        return self._read_file(path, st, on_record, stats, marks, cap=cap)

    def _read_file(self, path: Path, st: os.stat_result,
                   on_record: Callable[[LineRecord], None], stats: TickStats,
                   marks: dict[str, FileVersion], *,
                   cap: int | None = None) -> bool:
        key = str(path)
        row = self.store.get_file(key)
        identity = file_identity(st)
        ino = int(getattr(st, "st_ino", 0) or 0)
        offset = 0
        reset = False
        if row is not None:
            offset = int(row["offset"])
            if st.st_size < offset:
                reset = True  # truncation
            elif row["identity"] and not _identity_matches(row["identity"], st):
                reset = True  # rotation / replaced file
            elif not row["identity"] and st.st_size < int(row["size"]):
                reset = True  # legacy row without identity
        if reset:
            offset = 0
            stats.resets += 1

        if (not reset and row is not None and row["identity"]
                and offset == st.st_size):
            # Fully consumed and the identity still matches: remember the
            # version in memory and never open the file.
            marks[key] = FileVersion(st.st_size, st.st_mtime_ns, ino, offset, False)
            return True

        remaining_budget = max(0, self.max_bytes - stats.bytes_read)
        if cap is not None:
            remaining_budget = min(remaining_budget, cap)
        if remaining_budget <= 0:
            return False  # budgets: stays dirty

        with path.open("rb") as f:
            f.seek(offset)
            to_read = max(0, st.st_size - offset)
            data = f.read(min(remaining_budget, to_read))
            if b"\n" not in data and to_read > len(data):
                # Soft budget: extend to the next newline so offsets always
                # progress even when the budget is smaller than one line.
                data += f.read(min(_LINE_SCAN_CAP, to_read - len(data)))

        stats.files_read += 1
        stats.bytes_read += len(data)

        last_nl = data.rfind(b"\n")
        if last_nl < 0:
            # No complete new line: keep the durable offset, and remember the
            # examined version so an unchanged tail is never re-opened.
            self._maybe_save(path, st, offset, identity, reset, stats)
            marks[key] = FileVersion(st.st_size, st.st_mtime_ns, ino, offset, False)
            return True

        complete = data[: last_nl + 1]
        new_offset = offset + last_nl + 1
        cursor = offset  # running byte cursor over ALL lines: linear, not quadratic
        for line in complete.split(b"\n")[:-1]:  # trailing "" after final \n
            line_offset = cursor
            cursor += len(line) + 1
            if not line.strip():
                continue
            try:
                parsed = json.loads(line.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                stats.parse_errors += 1
                continue
            if not isinstance(parsed, dict):
                stats.parse_errors += 1
                continue
            stats.records += 1
            on_record(LineRecord(path=key, offset=line_offset, raw=line,
                                 data=parsed, mtime=st.st_mtime))

        self.store.save_file(
            key, size=st.st_size, mtime=st.st_mtime, offset=new_offset,
            identity=identity, last_read_at=rfc3339(datetime.now(timezone.utc)),
        )
        # Budget cut mid-file leaves complete bytes pending -> stay queued.
        truncated = offset + len(data) < st.st_size
        marks[key] = FileVersion(st.st_size, st.st_mtime_ns, ino, new_offset, truncated)
        return not truncated

    def _maybe_save(self, path: Path, st: os.stat_result, offset: int,
                    identity: str, reset: bool, stats: TickStats) -> None:
        key = str(path)
        row = self.store.get_file(key)
        if row is None or reset or int(row["offset"]) != offset:
            self.store.save_file(
                key, size=st.st_size, mtime=st.st_mtime, offset=offset,
                identity=identity, last_read_at=rfc3339(datetime.now(timezone.utc)),
            )


# ---------------------------------------------------------------------------
# session field extraction (transcript record -> session columns)
# ---------------------------------------------------------------------------

_SHELL_TOOLS = frozenset({
    "bash", "shell", "run_terminal_cmd", "terminal", "exec",
    "powershell", "zsh", "cmd",
})
_URL_TOOLS = frozenset({
    "webfetch", "websearch", "web_search", "fetch", "browser_navigate",
    "navigate", "http_request",
})
_FILE_TOOLS = frozenset({
    "edit", "write", "read", "multiedit", "notebookedit", "notebookread",
    "notebook_create", "glob", "grep", "ls", "view", "create",
    "str_replace_editor", "file_edit", "file_read", "file_write",
})
# Shell commands only yield a target when they name a recognized build tool;
# everything else (arbitrary shell / MCP / unknown) stores no target.
_BUILD_TOOLS = frozenset({
    "gradle", "gradlew", "mvn", "npm", "yarn", "pnpm", "make", "cargo",
    "go", "pytest", "ctest", "dotnet", "msbuild", "ninja", "cmake",
})
_BUILD_SKIP_TOKENS = frozenset({"run"})  # npm/yarn/pnpm runner word


def normalize_cwd(cwd: Any) -> str | None:
    """Working directory -> forward slashes, trailing slash stripped (roots kept)."""
    if not isinstance(cwd, str):
        return None
    text = cwd.strip().replace("\\", "/")
    if not text:
        return None
    while len(text) > 1 and text.endswith("/") and not text.endswith(":/"):
        text = text[:-1]
    return text


def _command_target(command: str) -> str | None:
    """Task name of a recognized build command; None for arbitrary shell."""
    tokens = command.strip().split()
    if not tokens:
        return None
    tool = tokens[0].replace("\\", "/").rsplit("/", 1)[-1]  # ./gradlew -> gradlew
    if tool not in _BUILD_TOOLS:
        return None
    skip = _BUILD_SKIP_TOKENS if tool in {"npm", "yarn", "pnpm"} else frozenset()
    for tok in tokens[1:]:
        if tok.startswith("-") or tok in skip:
            continue
        return tok
    return None


def sanitize_tool_target(tool_name: Any, tool_input: Any) -> str | None:
    """Display target: file basename | URL host | build task name; else None.

    Arbitrary shell, MCP and unknown tools store the tool name alone
    (no target) so paths/commands never leak into the wire activity.
    """
    key = str(tool_name or "").lower()
    inp = tool_input if isinstance(tool_input, dict) else {}
    if key in _SHELL_TOOLS:
        cmd = inp.get("command")
        return _command_target(cmd) if isinstance(cmd, str) else None
    if key in _URL_TOOLS:
        url = inp.get("url") or inp.get("uri")
        if isinstance(url, str) and url:
            return urlparse(url).hostname
        return None
    if key in _FILE_TOOLS:
        for path_key in ("file_path", "filePath", "path"):
            value = inp.get(path_key)
            if isinstance(value, str) and value:
                return value.replace("\\", "/").rstrip("/").rsplit("/", 1)[-1] or None
        return None
    return None


def _blocks_of(data: dict[str, Any]) -> list[Any]:
    msg = data.get("message")
    content = msg.get("content") if isinstance(msg, dict) else None
    if not isinstance(content, list):
        content = data.get("content")
    return content if isinstance(content, list) else []


def _tokens(value: Any) -> int:
    try:
        return max(0, int(value or 0))
    except (TypeError, ValueError):
        return 0

# ---------------------------------------------------------------------------
# title text: one display line, secrets stripped (prompts may appear ONLY here)
# ---------------------------------------------------------------------------

# Secret-looking runs replaced with "...": API keys (sk-... and friends), KEY=
# or KEY: values, bearer tokens, JWTs, long hex and long base64-ish blobs.
_TITLE_SECRET_RES: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"(?i)([A-Za-z0-9_]*(?:api[_-]?key|token|secret|password|passwd|credential)[A-Za-z0-9_]*\s*[=:]\s*)(\S+)"),
     r"\1..."),
    (re.compile(r"(?i)(\bbearer\s+)(\S+)"), r"\1..."),
    (re.compile(r"(?i)\b(?:sk|rk|pk)-[-_A-Za-z0-9]{6,}"), "..."),
    (re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{6,}"), "..."),
    (re.compile(r"\bgithub_pat_[A-Za-z0-9_]{6,}"), "..."),
    (re.compile(r"(?i)\bxox[baprs]-[A-Za-z0-9-]{6,}"), "..."),
    (re.compile(r"\b(?:AKIA|ASIA)[A-Z0-9]{12,}"), "..."),
    (re.compile(r"\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"), "..."),
    (re.compile(r"\b[0-9a-fA-F]{32,}\b"), "..."),
    (re.compile(r"[A-Za-z0-9+/=_-]{40,}"), "..."),
)

# Markup cleaning: one tag per match, complete (">") or open-ended at end of
# string ("\Z"); ">" inside quoted attribute values must not terminate it.
_MARKUP_TAG_RE = re.compile(
    r"""<(?P<close>/)?(?P<name>[A-Za-z][\w.:-]*)"""
    r"""(?P<attrs>(?:\s+[^\s<>=/]+(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+))?)*)"""
    r"""\s*(?P<self>/)?(?:>|\Z)"""
)
_MARKUP_ATTR_RE = re.compile(
    r"""\s+(?P<aname>[^\s<>=/]+)"""
    r"""(?:\s*=\s*(?:"(?P<dq>[^"]*)"|'(?P<sq>[^']*)'|(?P<bare>[^\s>]+)))?"""
)


def _display_attrs(tag_name: str, attrs: str) -> list[str]:
    """Allow-listed readable attribute values: `name` on task tags ONLY.

    Every other attribute is dropped whole (name AND value) so secret marker
    text (password=/token=/api_key=) and its value can never survive.
    """
    if "task" not in tag_name.lower():
        return []
    vals: list[str] = []
    for m in _MARKUP_ATTR_RE.finditer(attrs or ""):
        if m.group("aname").lower() != "name":
            continue
        val = m.group("dq")
        if val is None:
            val = m.group("sq") if m.group("sq") is not None else (m.group("bare") or "")
        vals.append(f'"{val}"')
    return vals


def clean_markup_text(text: Any) -> str:
    """Display line with angle-bracket tags reduced to readable text.

    `<foo ...>inner</foo>` keeps `inner`; a lone, self-closing or open-ended
    (unclosed) tag becomes its readable content -- tag name plus its
    allow-listed display attributes (`name` on scheduled-task-like tags only,
    e.g. `scheduled-task "youtube-shorts-post"`); every other attribute is
    dropped whole (name AND value). Stray closing tags drop. Never raises.
    """
    try:
        raw = str(text or "")
        items: list[tuple] = []
        pos = 0
        for m in _MARKUP_TAG_RE.finditer(raw):
            if m.start() > pos:
                items.append(("text", raw[pos:m.start()]))
            pos = m.end()
            name = m.group("name")
            if m.group("close"):
                items.append(("close", name))
                continue
            readable = " ".join([name] + _display_attrs(name, m.group("attrs") or ""))
            readable = f" {readable} "  # word padding; whitespace collapses later
            if m.group("self"):
                items.append(("text", readable))
            else:
                items.append(("open", name, readable))
        if pos < len(raw):
            items.append(("text", raw[pos:]))
        # pair opens with matching closes (top of stack only); a paired open
        # keeps just its inner text, an unpaired open keeps its readable form
        stack: list[int] = []
        for i, item in enumerate(items):
            if item[0] == "open":
                stack.append(i)
            elif item[0] == "close":
                if stack and items[stack[-1]][1] == item[1]:
                    stack.pop()
        out_parts = [item[1] if item[0] == "text" else item[2]
                     for i, item in enumerate(items)
                     if item[0] == "text" or item[0] == "open" and i in set(stack)]
        return re.sub(r"\s+", " ", "".join(out_parts)).strip()
    except Exception:
        return ""


def sanitize_title_text(text: Any) -> str:
    """One line of title text: markup cleaned, secret-looking runs as "..."."""
    out = clean_markup_text(text)
    for pattern, repl in _TITLE_SECRET_RES:
        out = pattern.sub(repl, out)
    return re.sub(r"\s+", " ", out).strip()

def trim_title(text: str, limit: int = 60) -> str:
    """One line of about `limit` chars (word-boundary soft cut)."""
    line = re.sub(r"\s+", " ", str(text or "")).strip()
    if len(line) <= limit:
        return line
    head = line[:limit]
    cut = head.rfind(" ")
    if cut >= limit // 2:
        head = head[:cut]
    return head.strip()

def _prompt_text(data: dict[str, Any]) -> str:
    """Concatenated text blocks of a user prompt (never tool payloads)."""
    msg = data.get("message")
    content = msg.get("content") if isinstance(msg, dict) else None
    if isinstance(content, str):
        return content
    if not isinstance(content, list):
        content = data.get("content")
    if isinstance(content, str):
        return content
    parts: list[str] = []
    for block in content if isinstance(content, list) else []:
        if isinstance(block, str):
            parts.append(block)
        elif isinstance(block, dict) and block.get("type") == "text":
            parts.append(str(block.get("text") or ""))
    return " ".join(p for p in parts if p.strip())

def _title_candidate(data: dict[str, Any],
                     clear_id: str | None) -> tuple[str | None, str | None]:
    """(title, source) from one record: "custom" rename, "summary" entry or
    first "prompt".

    Pure content rules; which one wins is decided at merge time (custom
    always updates, summary updates unless a custom title is stored, prompt
    only fills an empty title). Tool noise never carries a title.
    """
    typ = data.get("type")
    if typ == "custom-title":
        # the user's rename (/rename or the app): the LAST one in the file is
        # current; a blank rename carries no title
        raw = data.get("customTitle")
        if isinstance(raw, str) and raw.strip():
            text = sanitize_title_text(raw)
            if text:
                return text, "custom"
        return None, None
    if typ in ("summary", "title"):
        raw = data.get("summary") if isinstance(data.get("summary"), str) else data.get("title")
        if isinstance(raw, str) and raw.strip():
            return sanitize_title_text(raw), "summary"
        return None, None
    if clear_id is not None:
        return None, None  # tool results are answers, not prompts
    msg = data.get("message")
    msg = msg if isinstance(msg, dict) else {}
    is_assistant = (
        typ == "assistant" or msg.get("role") == "assistant"
        or isinstance(msg.get("usage"), dict)
    )
    if is_assistant:
        return None, None
    is_prompt = typ == "user" or msg.get("role") == "user" or bool(_blocks_of(data))
    if not is_prompt:
        return None, None
    text = _prompt_text(data)
    if not text.strip():
        return None, None
    return trim_title(sanitize_title_text(text)), "prompt"


def extract_session_fields(data: dict[str, Any],
                           *, context_table: dict[str, Any] | None = None) -> dict[str, Any]:
    """Session fields from one transcript record (pure; no store, no clock).

    Timestamps come only from the record itself: a missing/unparseable
    timestamp contributes nothing, so reading/restarting/polling cannot
    advance the session clock. Returns {} when there is nothing to merge.

    context_used_tokens is the prompt-side occupancy of the latest assistant
    usage -- input + cache_read + cache_creation. Output is excluded: the
    next request's context is the prompt side, not the response just
    generated. context_size_tokens resolves the record's model against the
    context table (config default unless a table is passed); a known-unknown
    model yields None (unknown capacity -- NEVER 0).

    Turn markers: a real user prompt opens a turn (turn_started_at); an
    assistant record with a completion stop_reason closes it (turn_ended_at;
    merge_session_fields derives the duration from the stored turn start).

    Title: a summary/title entry yields title_source="summary"; a real user
    prompt yields a sanitized one-line ~60-char title_source="prompt" (which
    merge_session_fields applies only when no title is stored yet).
    """
    out: dict[str, Any] = {}
    cwd = normalize_cwd(data.get("cwd"))
    if cwd is not None:
        out["cwd"] = cwd
    ts = parse_rfc3339(data.get("timestamp"))
    ts_s: str | None = None
    if ts is not None:
        # normalized fixed-width RFC3339: lexicographic compare == chronological
        ts_s = rfc3339(ts)
        out["started_at"] = ts_s
        out["last_activity_at"] = ts_s
    tool_use: dict[str, Any] | None = None
    clear_id: str | None = None
    for block in _blocks_of(data):
        if not isinstance(block, dict):
            continue
        if block.get("type") == "tool_use":
            tool_use = block  # last block wins within one record
        elif block.get("type") == "tool_result" and block.get("tool_use_id"):
            clear_id = str(block["tool_use_id"])
    if tool_use is not None:
        name = str(tool_use.get("name") or "")
        out["tool_action"] = "use"
        out["tool_id"] = tool_use.get("id")
        out["tool_name"] = name
        out["tool_target"] = sanitize_tool_target(name, tool_use.get("input"))
    elif clear_id is not None:
        out["tool_action"] = "clear"
        out["tool_id"] = clear_id
    msg = data.get("message")
    msg = msg if isinstance(msg, dict) else {}
    usage = msg.get("usage")
    if isinstance(usage, dict):
        # context = prompt side of the latest assistant usage (not output)
        out["context_used_tokens"] = (
            _tokens(usage.get("input_tokens"))
            + _tokens(usage.get("cache_creation_input_tokens"))
            + _tokens(usage.get("cache_read_input_tokens"))
        )
        table = context_table if context_table is not None else DEFAULTS.get("contextTable", {})
        out["context_size_tokens"] = resolve_context_size(
            table, str(msg.get("model") or data.get("model") or "")
        )
    if ts_s is not None:
        is_assistant = (
            data.get("type") == "assistant"
            or msg.get("role") == "assistant"
            or isinstance(usage, dict)
        )
        if is_assistant:
            stop = msg.get("stop_reason") or data.get("stop_reason")
            if stop in TURN_CLOSE_STOPS:
                out["turn_ended_at"] = ts_s
        else:
            blocks = _blocks_of(data)
            is_prompt = (
                data.get("type") == "user" or msg.get("role") == "user" or bool(blocks)
            )
            if is_prompt and clear_id is None:
                # real user prompt (tool_results are answers, not new turns)
                out["turn_started_at"] = ts_s
    title_text, title_source = _title_candidate(data, clear_id)
    if title_text:
        out["title"] = title_text
        out["title_source"] = title_source
    return out


def apply_session_fields(store: Store, *, provider: str, opaque_id: str,
                         source_id: str, data: dict[str, Any],
                         context_table: dict[str, Any] | None = None) -> None:
    """Extract one record's session fields and merge them into the store."""
    fields = extract_session_fields(data, context_table=context_table)
    if fields:
        store.merge_session_fields(
            provider=provider, opaque_id=opaque_id,
            source_id=source_id, fields=fields,
        )
