"""G27: running background work (shells, monitors, subagents) parsed from transcripts.

Pure, bounded, unit-testable: `scan_background` walks parsed transcript lines
and returns the RUNNING items only (nothing finished is ever kept);
`wire_bg` shapes them into the contract `bg` object at publish time. The file
helpers add two bounded looks: a tail-biased read of the transcript and the
subagent sidechain model lookup.

Bounds (enforced in `wire_bg`):
- at most 20 items per session on the wire (tasks + agents combined; the most
  recently started 20 are kept, older ones are dropped);
- titles at most 80 chars, single line, markup-cleaned and secret-redacted via
  agent.ingest.sanitize_title_text;
- no command text anywhere except a fallback title (first 60 chars of the
  command, sanitized); no paths outside the title.

V11 liveness gates: a background item counts only while the session's own
Claude process is alive (`process_alive` resolver; unresolved = not running)
AND its session transcript is fresh (mtime within TRANSCRIPT_STALE_SECONDS,
then shells/agents drop - monitors keep their own expiry).

Per-file scan bound (tail-biased so stop signals are never missed): the last
1 MiB / 20 000 lines of a transcript. A long-running item that started outside
that window is not reported. ponytail: raise both caps if a live session ever
hides a real running item.
"""

from __future__ import annotations

import json
import os
import re
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Iterable, Mapping

from agent.ingest import sanitize_title_text
from agent.store import parse_rfc3339

MAX_WIRE_ITEMS = 20
TITLE_MAX_CHARS = 80
COMMAND_FALLBACK_CHARS = 60
# V11 safety net: shells/agents whose session transcript has not been written
# for this long are dropped at scan time (monitors keep their own expiry).
TRANSCRIPT_STALE_SECONDS = 6 * 3600

# ponytail: bounded per-file scan window (tail-biased; see module docstring).
_TAIL_BYTES = 1024 * 1024
_TAIL_LINES = 20_000
# ponytail: bounded working set / lookup caches; raise if a session outgrows them.
_MAX_LIVE_ITEMS = 500
_MAX_PENDING_USES = 256
_SIDECACHE_MAX = 256

_BG_ID_RE = re.compile(r"Command running in background with ID:\s*([^\s.]+)")
# titles that carry no real information: never use them to overwrite a real one
_GENERIC_TITLES = frozenset({"Shell", "Monitor", "Subagent"})
_MONITOR_START_RE = re.compile(
    r"Monitor started\s*\(?\s*task\s+([^,\s)]+)(?:[^)]*?expires in\s+(\d+)\s*m)?", re.I)
_TASK_ID_RE = re.compile(r"<task-id>\s*([^<\s]+)\s*</task-id>", re.I)
_TOOL_USE_ID_RE = re.compile(r"<tool-use-id>\s*([^<\s]+)\s*</tool-use-id>", re.I)
_NOTIFY_MARKER_RE = re.compile(r"<\s*task-notification", re.I)
_DATE_SUFFIX_RE = re.compile(r"-\d{8}$")


def short_model(model: Any) -> str | None:
    """Compact model label for the wire: `claude-sonnet-5-5` -> `sonnet-5-5`.

    Strips a leading `claude-` vendor prefix and a trailing `-YYYYMMDD` date;
    bare aliases like `sonnet` pass through. Empty -> None (never "unknown").
    """
    s = str(model or "").strip()
    if not s:
        return None
    if s.startswith("claude-"):
        s = s[len("claude-"):]
    s = _DATE_SUFFIX_RE.sub("", s)
    return s or None


def _blocks(content: Any) -> list[Any]:
    return content if isinstance(content, list) else []


def _text_of(content: Any) -> str:
    """Text of a message/tool_result content: string or list of text blocks."""
    if isinstance(content, str):
        return content
    parts: list[str] = []
    for b in _blocks(content):
        if isinstance(b, str):
            parts.append(b)
        elif isinstance(b, dict) and b.get("type") in ("text", "output", None):
            parts.append(str(b.get("text") or b.get("content") or ""))
    return "\n".join(p for p in parts if p)


def _rec_text(rec: Mapping[str, Any]) -> str:
    msg = rec.get("message")
    content = msg.get("content") if isinstance(msg, dict) else rec.get("content")
    return _text_of(content)


def _tool_use_result(rec: Mapping[str, Any]) -> dict[str, Any]:
    v = rec.get("toolUseResult")
    return v if isinstance(v, dict) else {}


def _pick_title(inp: Mapping[str, Any], fallback: str) -> str:
    """Title = description; else first 60 chars of the command (sanitized later)."""
    desc = inp.get("description")
    if isinstance(desc, str) and desc.strip():
        return desc
    cmd = inp.get("command")
    if isinstance(cmd, str) and cmd.strip():
        return cmd[:COMMAND_FALLBACK_CHARS]
    return fallback


def _item(kind: str, *, item_id: str, tool_use_id: str, title: str,
          started: datetime, expires: datetime | None = None,
          model: str | None = None, async_: bool = False) -> dict[str, Any]:
    return {
        "kind": kind,
        "id": item_id,
        "tool_use_id": tool_use_id,
        "title": title,
        "started_at": started,
        "expires_at": expires,
        "model": model,
        "async": async_,
    }


def _is_running(item: Mapping[str, Any], now: datetime) -> bool:
    exp = item.get("expires_at")
    return not (isinstance(exp, datetime) and exp <= now)


class BgState:
    """Incremental, bounded background state for one transcript file.

    `feed` consumes parsed records in arrival (offset) order and is
    replay-safe: re-created items keep the earlier start and any real title,
    so overlapping batches or duplicate records never retime or resurrect
    work. `running` snapshots the RUNNING items at a fixed `now` (pure).
    """

    def __init__(self) -> None:
        self.items: dict[str, dict[str, Any]] = {}  # keyed by tool_use_id
        self.pending: dict[str, tuple[str, dict[str, Any], datetime]] = {}
        self.seen_parent: str | None = None
        self.last_ts: datetime | None = None

    # -- helpers ----------------------------------------------------------
    def _remember(self, tuid: str, name: str, inp: dict[str, Any],
                  ts: datetime) -> None:
        self.pending[tuid] = (name, inp, ts)
        while len(self.pending) > _MAX_PENDING_USES:
            self.pending.pop(next(iter(self.pending)))

    def _drop(self, tuid: str) -> None:
        self.items.pop(tuid, None)

    def _put(self, it: dict[str, Any]) -> None:
        """Create/replace one item: keep the earlier start and any real title.

        Re-creation for the same tool_use_id must never move `started_at`
        forward and never downgrade a real title to a generic fallback; the
        tool_result id-upgrade (pending shell -> real bg id) still applies.
        """
        old = self.items.get(it["tool_use_id"])
        if old is not None:
            it["started_at"] = min(old["started_at"], it["started_at"])
            if (it.get("title") in _GENERIC_TITLES
                    and old.get("title") not in _GENERIC_TITLES):
                it["title"] = old["title"]
            if (old["id"] != it["tool_use_id"]
                    and it["id"] == it["tool_use_id"]):
                it["id"] = old["id"]  # keep upgraded bg/task id over placeholder
        self.items[it["tool_use_id"]] = it
        while len(self.items) > _MAX_LIVE_ITEMS:
            self.items.pop(next(iter(self.items)))

    # -- ingestion --------------------------------------------------------
    def feed(self, lines: Iterable[Mapping[str, Any]],
             now: datetime | None = None) -> None:
        """Fold parsed transcript records into the state (one linear pass)."""
        fallback_ts = now or datetime.now(timezone.utc)
        for rec in lines:
            if not isinstance(rec, Mapping):
                continue
            typ = str(rec.get("type") or "")
            # api-request-blob records are API request echoes, not session events:
            # they replay earlier tool_use/tool_result blocks (and task-notification
            # text) with no timestamp and would resurrect or drop items. Skip.
            if typ.endswith("-blob"):
                continue
            msg = rec.get("message")
            msg = msg if isinstance(msg, dict) else {}
            parsed = parse_rfc3339(rec.get("timestamp"))
            if parsed is not None:
                self.last_ts = parsed
            ts = parsed or self.last_ts or fallback_ts
            content = msg.get("content", rec.get("content"))
            if typ == "assistant":
                m = msg.get("model")
                if isinstance(m, str) and m:
                    self.seen_parent = m

            # -- assistant (or any record carrying tool_use blocks) --
            for block in _blocks(content):
                if not (isinstance(block, dict) and block.get("type") == "tool_use"):
                    continue
                name = str(block.get("name") or "")
                tuid = str(block.get("id") or "")
                inp = block.get("input") if isinstance(block.get("input"), dict) else {}
                if not tuid:
                    continue
                self._remember(tuid, name, inp, ts)
                if name in ("TaskStop", "KillShell"):
                    want = str(inp.get("task_id") or inp.get("taskId") or "")
                    if want:
                        for key, it in list(self.items.items()):
                            if want in (it["id"], it["tool_use_id"]):
                                self._drop(key)
                elif name in ("Agent", "Task"):
                    model = str(inp.get("model") or "") or None
                    self._put(_item(
                        "agent", item_id=tuid, tool_use_id=tuid,
                        title=_pick_title(inp, str(inp.get("subagent_type") or "") or "Subagent"),
                        started=ts, model=model))
                elif name == "Monitor":
                    timeout_ms = inp.get("timeout_ms", inp.get("timeoutMs"))
                    expires = None
                    if isinstance(timeout_ms, (int, float)) and not isinstance(timeout_ms, bool):
                        expires = ts + timedelta(milliseconds=float(timeout_ms))
                    self._put(_item(
                        "monitor", item_id=tuid, tool_use_id=tuid,
                        title=_pick_title(inp, "Monitor"), started=ts, expires=expires))
                elif inp.get("run_in_background") is True:
                    self._put(_item(
                        "shell", item_id=tuid, tool_use_id=tuid,
                        title=_pick_title(inp, "Shell"), started=ts))

            # -- user: tool_results and task-notifications --
            if typ == "user" or msg.get("role") == "user":
                for block in _blocks(content):
                    if not (isinstance(block, dict) and block.get("type") == "tool_result"):
                        continue
                    tuid = str(block.get("tool_use_id") or "")
                    name, inp, start_ts = self.pending.pop(tuid, (None, {}, ts))
                    result = _tool_use_result(rec)
                    body = _text_of(block.get("content"))
                    started = start_ts if name is not None else ts

                    agent_id = str(result.get("agentId") or "")
                    is_async = bool(result.get("isAsync")) or str(result.get("status") or "") == "async_launched"
                    if name in ("Agent", "Task") or (is_async and agent_id):
                        if is_async and agent_id:
                            model = (str(inp.get("model") or "") or None
                                     or str(result.get("resolvedModel") or "") or None)
                            self._put(_item(
                                "agent", item_id=agent_id, tool_use_id=tuid,
                                title=_pick_title(inp, str(result.get("description") or "")
                                                  or str(inp.get("subagent_type") or "") or "Subagent"),
                                started=started, model=model, async_=True))
                        else:
                            self._drop(tuid)  # sync call finished
                        continue
                    bg_id = str(result.get("backgroundTaskId") or "")
                    m = _BG_ID_RE.search(body)
                    if not bg_id and m:
                        bg_id = m.group(1)
                    if name == "Monitor" or _MONITOR_START_RE.search(body):
                        mm = _MONITOR_START_RE.search(body)
                        item_id = (str(result.get("taskId") or "")
                                   or (mm.group(1) if mm else "") or tuid)
                        timeout_ms = result.get("timeoutMs")
                        expires: datetime | None = None
                        if isinstance(timeout_ms, (int, float)) and not isinstance(timeout_ms, bool):
                            expires = started + timedelta(milliseconds=float(timeout_ms))
                        elif mm and mm.group(2):
                            expires = started + timedelta(minutes=int(mm.group(2)))
                        elif name == "Monitor":
                            raw = inp.get("timeout_ms", inp.get("timeoutMs"))
                            if isinstance(raw, (int, float)) and not isinstance(raw, bool):
                                expires = started + timedelta(milliseconds=float(raw))
                        if mm or result.get("taskId"):
                            self._put(_item(
                                "monitor", item_id=item_id, tool_use_id=tuid,
                                title=_pick_title(inp, "Monitor"), started=started, expires=expires))
                        else:
                            self._drop(tuid)  # monitor never started
                        continue
                    if bg_id:
                        self._put(_item(
                            "shell", item_id=bg_id, tool_use_id=tuid,
                            title=_pick_title(inp, "Shell"), started=started))
                        continue
                    if tuid in self.items and self.items[tuid]["kind"] == "shell":
                        self._drop(tuid)  # background launch failed (no task id)

                text = _rec_text(rec)
                if _NOTIFY_MARKER_RE.search(text):
                    want_ids = (set(_TASK_ID_RE.findall(text))
                                | set(_TOOL_USE_ID_RE.findall(text)))
                    if want_ids:
                        for key, it in list(self.items.items()):
                            if it["id"] in want_ids or it["tool_use_id"] in want_ids:
                                self._drop(key)

    # -- snapshot ---------------------------------------------------------
    def running(self, now: datetime, *, process_gone: bool = False,
                process_alive: Callable[[], bool] | None = None,
                transcript_stale: bool = False,
                parent_model: str | None = None,
                agent_models: Mapping[str, str] | None = None) -> list[dict[str, Any]]:
        """Running items at `now`; model chain resolved on shallow copies.

        The fallback model is never baked into the state, so a later
        incremental recompute cannot mistake it for an explicit model (the
        sidechain override would otherwise stick as "explicit").
        """
        if process_gone or (process_alive is not None and not process_alive()):
            return []
        out: list[dict[str, Any]] = []
        for it in self.items.values():
            if not _is_running(it, now):
                continue
            if transcript_stale and it.get("kind") != "monitor":
                continue
            row = dict(it)
            if row.get("kind") == "agent":
                if row.get("model"):
                    row["model_explicit"] = True
                else:
                    row["model"] = ((agent_models or {}).get(str(row.get("id") or ""))
                                    or parent_model or self.seen_parent)
            out.append(row)
        return out


def scan_background(lines: Iterable[Mapping[str, Any]], now: datetime,
                    *, process_gone: bool = False,
                    process_alive: Callable[[], bool] | None = None,
                    transcript_stale: bool = False,
                    parent_model: str | None = None,
                    agent_models: Mapping[str, str] | None = None) -> list[dict[str, Any]]:
    """Running items from parsed transcript lines; fixed `now`, fully pure.

    Item kinds: "shell" (tool_use with `run_in_background`), "monitor"
    (`Monitor` tool), "agent" (`Agent`/`Task` still running: no tool_result
    yet, or an async launch awaiting its task-notification). An item stops at
    a `<task-notification>` for its task id OR tool_use id (any status), a
    `TaskStop`/`KillShell` for its id, monitor expiry (now >= expires_at), or
    `process_gone` / a falsy `process_alive()` (then nothing at all is
    reported). V11: `process_alive` is the injectable session-process
    resolver (Show-on-PC resolution; falsy = the process is not running) and
    `transcript_stale` drops shells/agents only (monitors keep their expiry).

    Model chain for agents: input `model` -> async `resolvedModel` ->
    `agent_models[agentId]` -> `parent_model` -> the lines' own last
    assistant `message.model`.
    """
    state = BgState()
    state.feed(lines, now)
    return state.running(now, process_gone=process_gone,
                         process_alive=process_alive,
                         transcript_stale=transcript_stale,
                         parent_model=parent_model, agent_models=agent_models)


def parent_model_from_lines(lines: Iterable[Mapping[str, Any]]) -> str | None:
    """Last assistant `message.model` seen in the session file (None if none)."""
    model: str | None = None
    for rec in lines:
        if not isinstance(rec, Mapping):
            continue
        if str(rec.get("type") or "") != "assistant":
            continue
        msg = rec.get("message")
        m = msg.get("model") if isinstance(msg, dict) else None
        if isinstance(m, str) and m:
            model = m
    return model


def wire_bg(items: Iterable[Mapping[str, Any]], now: datetime) -> dict[str, Any] | None:
    """Contract `bg` object at publish time; None when nothing is running.

    `elapsedS` = int(now - started); monitors carry `expiresInS` =
    max(0, int(expiresAt - now)) (expired monitors are dropped here). At most
    MAX_WIRE_ITEMS items total (tasks + agents), most recently started first.
    """
    live = [it for it in items if _is_running(it, now)]
    live.sort(key=lambda it: it.get("started_at") or now, reverse=True)
    live = live[:MAX_WIRE_ITEMS]
    tasks: list[dict[str, Any]] = []
    agents: list[dict[str, Any]] = []
    for it in live:
        elapsed = max(0, int(((now - it["started_at"]).total_seconds())))
        title = sanitize_title_text(it.get("title") or "")[:TITLE_MAX_CHARS]
        if not title:
            title = {"shell": "Shell", "monitor": "Monitor"}.get(str(it.get("kind")), "Subagent")
        if it.get("kind") in ("shell", "monitor"):
            task: dict[str, Any] = {
                "title": title,
                "kind": it["kind"],
                "elapsedS": elapsed,
            }
            exp = it.get("expires_at")
            if it.get("kind") == "monitor" and isinstance(exp, datetime):
                task["expiresInS"] = max(0, int((exp - now).total_seconds()))
            tasks.append(task)
        else:
            agents.append({
                "title": title,
                "model": short_model(it.get("model")),
                "elapsedS": elapsed,
            })
    if not tasks and not agents:
        return None
    return {"tasks": tasks, "agents": agents}


def _read_tail_lines(path: Path) -> list[dict[str, Any]]:
    """Bounded tail-biased line read (see module docstring for the bound)."""
    try:
        size = path.stat().st_size
        with path.open("rb") as f:
            if size > _TAIL_BYTES:
                f.seek(size - _TAIL_BYTES)
            data = f.read()
    except OSError:
        return []
    lines = data.splitlines()
    # a partially-read first line after the seek is dropped wholesale
    if size > _TAIL_BYTES and lines:
        lines = lines[1:]
    if len(lines) > _TAIL_LINES:
        lines = lines[-_TAIL_LINES:]
    out: list[dict[str, Any]] = []
    for raw in lines:
        try:
            out.append(json.loads(raw))
        except ValueError:
            continue
    return out


def _sidechain_model(session_path: Path, agent_id: str) -> str | None:
    """First assistant `message.model` of `subagents/agent-<id>.jsonl`, bounded."""
    if not agent_id:
        return None
    side = session_path.parent / session_path.stem / "subagents" / f"agent-{agent_id}.jsonl"
    try:
        with side.open("rb") as f:
            head = f.read(64 * 1024)
    except OSError:
        return None
    for raw in head.splitlines()[:200]:
        try:
            rec = json.loads(raw)
        except ValueError:
            continue
        if not isinstance(rec, dict) or str(rec.get("type") or "") != "assistant":
            continue
        msg = rec.get("message")
        m = msg.get("model") if isinstance(msg, dict) else None
        if isinstance(m, str) and m:
            return m
    return None


def _stale_transcript(mtime: float, now: datetime) -> bool:
    """V11 safety net: transcript not written within the last 6 h."""
    return (now.timestamp() - float(mtime)) > TRANSCRIPT_STALE_SECONDS


def scan_transcript_file(path: Path | str, now: datetime,
                         *, process_gone: bool = False,
                         process_alive: Callable[[], bool] | None = None,
                         transcript_stale: bool | None = None) -> list[dict[str, Any]]:
    """`scan_background` over one transcript file, with sidechain/parent models.

    Model chain after the pure scan: sidechain model (per agentId) -> parent
    transcript model. Scan cost is bounded (tail read + at most one small
    sidechain head-read per unresolved agent item). V11 gates at scan time:
    `process_alive` (injectable session-process resolver) and the transcript
    mtime staleness check (`transcript_stale=None` derives it from mtime).
    """
    p = Path(path)
    try:
        st = p.stat()
    except OSError:
        return []
    if transcript_stale is None:
        transcript_stale = _stale_transcript(st.st_mtime, now)
    lines = _read_tail_lines(p)
    gone = process_gone or (process_alive is not None and not process_alive())
    items = scan_background(lines, now, process_gone=gone,
                            transcript_stale=transcript_stale)
    if gone or not items:
        return items
    parent = parent_model_from_lines(lines)
    side_cache: dict[str, str | None] = {}
    for it in items:
        if it.get("kind") != "agent" or it.get("model_explicit"):
            continue
        agent_id = str(it.get("id") or "")
        if agent_id not in side_cache:
            side_cache[agent_id] = _sidechain_model(p, agent_id)
        # sidechain model beats the parent fallback the scan already applied
        it["model"] = side_cache[agent_id] or it.get("model") or parent
    return items


class _FileBg:
    """Per-file background state: fed records, examined version, cached items."""

    def __init__(self) -> None:
        self.state = BgState()
        self.fed = 0  # byte offset of the first byte NOT yet folded into state
        self.version: tuple[int, int, int] | None = None  # (size, mtime_ns, ino)
        self.mtime: float = 0.0  # last known write time (staleness gate)
        self.items: list[dict[str, Any]] | None = None


class BgScanner:
    """Per-file incremental background state (finding 3).

    New complete records are fed from the ingest pipeline (`feed`); a scan
    then costs zero reads and zero stats (check_file=False). Bootstrap uses
    the existing bounded tail rule; a changed file is caught up by reading
    only the appended bytes (append-proportional), and sidechain model heads
    are read once and re-read only when the sidechain itself changes.
    Expiry is re-evaluated at publish time by `wire_bg`, so a cached entry
    never resurrects finished work and never keeps an expired monitor past
    its stop. V11 gates are evaluated on EVERY call (the process can die and
    the transcript can age while the file bytes stay unchanged).
    """

    def __init__(self) -> None:
        self._files: dict[str, _FileBg] = {}
        self._side_models: dict[str, str | None] = {}

    # -- ingest pipeline --------------------------------------------------
    def feed(self, path: Path | str, record: Mapping[str, Any], *,
             end: int | None = None, mtime: float | None = None) -> None:
        """Fold one new complete record into the file's background state.

        A record arriving for a sidechain path invalidates that sidechain's
        cached model entry (the head must be re-read once).
        """
        key = str(path)
        entry = self._files.get(key)
        if entry is None:
            entry = _FileBg()
            self._files[key] = entry
            while len(self._files) > _SIDECACHE_MAX:
                self._files.pop(next(iter(self._files)))
        self._side_models.pop(key, None)  # sidechain changed -> model re-read
        if end is not None and end > entry.fed:
            entry.fed = end
        if mtime is not None:
            entry.mtime = max(entry.mtime, mtime)
        entry.state.feed([record])
        entry.items = None

    # -- bootstrap / catch-up --------------------------------------------
    def _bootstrap(self, p: Path, st: os.stat_result, entry: _FileBg) -> None:
        """Fold the bounded tail window (the existing tail rule) into state."""
        lines = _read_tail_lines(p)
        entry.state = BgState()
        entry.state.feed(lines)
        entry.fed = int(st.st_size)
        entry.version = (int(st.st_size), int(st.st_mtime_ns),
                         int(getattr(st, "st_ino", 0) or 0))
        entry.mtime = float(st.st_mtime)
        entry.items = None

    def _catch_up(self, p: Path, st: os.stat_result, entry: _FileBg) -> None:
        cur = (int(st.st_size), int(st.st_mtime_ns),
               int(getattr(st, "st_ino", 0) or 0))
        if entry.version == cur:
            return
        if (entry.version is None or cur[2] != entry.version[2]
                or st.st_size < entry.fed
                or st.st_size - entry.fed > _TAIL_BYTES):
            # new file, rotation, truncation or a delta beyond the tail bound:
            # re-bootstrap under the tail rule
            self._bootstrap(p, st, entry)
            return
        delta = int(st.st_size) - entry.fed
        if delta:
            with p.open("rb") as f:
                f.seek(entry.fed)
                data = f.read(delta)
            last_nl = data.rfind(b"\n")
            if last_nl >= 0:
                records: list[dict[str, Any]] = []
                for raw in data[: last_nl + 1].split(b"\n")[:-1]:
                    try:
                        rec = json.loads(raw)
                    except ValueError:
                        continue
                    if isinstance(rec, dict):
                        records.append(rec)
                entry.state.feed(records)
                entry.fed += last_nl + 1
        entry.version = cur
        entry.mtime = float(st.st_mtime)
        entry.items = None

    # -- sidechain models -------------------------------------------------
    @staticmethod
    def _side_path(session_path: Path, agent_id: str) -> str:
        return str(session_path.parent / session_path.stem / "subagents"
                   / f"agent-{agent_id}.jsonl")

    def _resolve_models(self, p: Path, items: list[dict[str, Any]]) -> None:
        """Sidechain model (cached until the sidechain changes) -> parent."""
        for it in items:
            if it.get("kind") != "agent" or it.get("model_explicit"):
                continue
            agent_id = str(it.get("id") or "")
            if not agent_id:
                continue
            side = self._side_path(p, agent_id)
            if side not in self._side_models:
                self._side_models[side] = _sidechain_model(p, agent_id)
                while len(self._side_models) > _SIDECACHE_MAX:
                    self._side_models.pop(next(iter(self._side_models)))
            it["model"] = self._side_models[side] or it.get("model")

    # -- scan --------------------------------------------------------------
    def scan(self, path: Path | str, now: datetime,
             *, process_gone: bool = False,
             process_alive: Callable[[], bool] | None = None,
             transcript_stale: bool | None = None,
             check_file: bool = True) -> list[dict[str, Any]]:
        """Running items for one transcript file.

        check_file=True (standalone use) stats the file and catches up on
        change; check_file=False trusts the fed state (ingest owns reading),
        so snapshot assembly performs no filesystem work on the hot path.
        """
        if process_gone or (process_alive is not None and not process_alive()):
            return []
        p = Path(path)
        key = str(p)
        entry = self._files.get(key)
        st: os.stat_result | None = None
        if entry is None or entry.version is None or check_file:
            # version None = fed but never bootstrapped: the tail rule covers
            # pre-restart history the reader offsets will never replay.
            try:
                st = p.stat()
            except OSError:
                return []
            if entry is None:
                entry = _FileBg()
                self._files[key] = entry
                while len(self._files) > _SIDECACHE_MAX:
                    self._files.pop(next(iter(self._files)))
            if entry.version is None:
                self._bootstrap(p, st, entry)
            else:
                self._catch_up(p, st, entry)
        if transcript_stale is None:
            transcript_stale = _stale_transcript(
                st.st_mtime if st is not None else entry.mtime, now)
        if entry.items is None:
            entry.items = entry.state.running(now, transcript_stale=False)
        items = entry.items
        if transcript_stale:
            items = [it for it in items if it.get("kind") == "monitor"]
        if any(it.get("kind") == "agent" and not it.get("model_explicit")
               for it in items):
            self._resolve_models(p, items)
        return items
