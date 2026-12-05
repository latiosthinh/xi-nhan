"""Incremental JSONL reader: per-file offsets, rotation/truncation, bounded ticks."""

from __future__ import annotations

import json
import os
import re
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Sequence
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
    """Rotation heuristic: inode + ctime ns (both change when a file is replaced)."""
    return f"{getattr(st, 'st_ino', 0)}:{getattr(st, 'st_ctime_ns', 0)}"


class JsonlReader:
    """Reads only new bytes past the stored offset; one writer store for progress.

    Offset always points at the start of the first unconsumed byte; an incomplete
    trailing line is simply not advanced past, so it is re-read next tick.
    """

    def __init__(self, store: Store, *, max_files: int = 200,
                 max_bytes: int = 5 * 1024 * 1024) -> None:
        self.store = store
        self.max_files = max_files
        self.max_bytes = max_bytes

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
        return [f for _, f in found]  # ponytail: full scan; cap processed files below

    def tick(self, roots: Sequence[str | Path],
             on_record: Callable[[LineRecord], None],
             *, pattern: str = "**/*.jsonl") -> TickStats:
        """Process up to max_files / max_bytes of new data. Offset+writes commit together.

        Files already fully consumed and unchanged are skipped for free so they
        cannot starve other files of the per-tick file budget. Each file gets at
        most max_bytes//4 (>=64KB) per tick so one huge mid-queue file cannot
        starve newer/smaller files behind it.
        """
        stats = TickStats()
        files = self.discover(roots, pattern=pattern)
        stats.files_seen = len(files)
        per_file_cap = max(64 * 1024, self.max_bytes // 4)
        for path in files:
            if stats.files_read >= self.max_files or stats.bytes_read >= self.max_bytes:
                break
            if self._is_current(path):
                continue
            try:
                self._read_file(path, on_record, stats, cap=per_file_cap)
            except OSError as exc:
                stats.errors.append(f"{path}: {exc}")
        return stats

    def pending_recent(self, roots: Sequence[str | Path], *,
                       pattern: str = "**/*.jsonl",
                       since_epoch: float) -> bool:
        """True when any file modified at/after since_epoch still has unread bytes."""
        for path in self.discover(roots, pattern=pattern):  # mtime desc
            try:
                st = path.stat()
            except OSError:
                continue
            if st.st_mtime < since_epoch:
                break  # rest are older too
            if not self._is_current(path):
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

        Honest consistent cut for --once: newest files first (tick order), looped
        until no recent file has pending bytes, bounded by max_seconds so deep
        history / live tails that never settle cannot stall the snapshot.
        clock() supplies deadline seconds (monotonic-style; tests inject fakes).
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
            # Checked before pending_recent: with no progress, both branches break,
            # so the second full directory glob is dead work. (identical outcomes)
            if s.records == 0 and s.resets == 0 and s.parse_errors == 0:
                break
            if not self.pending_recent(roots, pattern=pattern,
                                       since_epoch=time.time() - recent_seconds):
                break
            if now() >= deadline:
                break
        return total

    def _is_current(self, path: Path) -> bool:
        """True when the file is fully consumed and its identity is unchanged."""
        try:
            st = path.stat()
        except OSError:
            return True  # vanished: nothing to read this tick
        row = self.store.get_file(str(path))
        if row is None:
            return False
        offset = int(row["offset"])
        if offset != st.st_size:
            return False  # growth, truncation, or incomplete tail pending
        if row["identity"] and row["identity"] != file_identity(st):
            return False  # replaced under the same path
        return True

    def _read_file(self, path: Path, on_record: Callable[[LineRecord], None],
                   stats: TickStats, *, cap: int | None = None) -> None:
        key = str(path)
        try:
            st = path.stat()
        except FileNotFoundError:
            # Rotated away; keep the row so a future replacement is detected by identity.
            return
        row = self.store.get_file(key)
        offset = 0
        identity = file_identity(st)
        reset = False
        if row is not None:
            offset = int(row["offset"])
            if st.st_size < offset:
                reset = True  # truncation
            elif row["identity"] and row["identity"] != identity:
                reset = True  # rotation / replaced file
            elif not row["identity"] and st.st_size < int(row["size"]):
                reset = True  # legacy row without identity
        if reset:
            offset = 0
            stats.resets += 1

        remaining_budget = max(0, self.max_bytes - stats.bytes_read)
        if cap is not None:
            remaining_budget = min(remaining_budget, cap)
        if remaining_budget <= 0:
            return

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
            # No complete new line: keep offset, incomplete tail waits for next tick.
            self._maybe_save(path, st, offset, identity, reset, stats)
            return

        complete = data[: last_nl + 1]
        new_offset = offset + last_nl + 1
        lines = complete.split(b"\n")
        for idx, line in enumerate(lines[:-1]):  # trailing "" after final \n
            if not line.strip():
                continue
            line_offset = offset + sum(len(l) + 1 for l in lines[:idx])
            try:
                parsed = json.loads(line.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                stats.parse_errors += 1
                continue
            if not isinstance(parsed, dict):
                stats.parse_errors += 1
                continue
            stats.records += 1
            on_record(LineRecord(path=key, offset=line_offset, raw=line, data=parsed))

        self.store.save_file(
            key, size=st.st_size, mtime=st.st_mtime, offset=new_offset,
            identity=identity, last_read_at=rfc3339(datetime.now(timezone.utc)),
        )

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
    """(title, source) from one record: "summary" entry or first "prompt".

    Pure content rules; which one wins is decided at merge time (summary
    always updates, prompt only fills an empty title). Tool noise never
    carries a title.
    """
    typ = data.get("type")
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
