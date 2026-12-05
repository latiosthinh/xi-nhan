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
import re
from datetime import datetime, timedelta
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
    if process_gone or (process_alive is not None and not process_alive()):
        return []
    items: dict[str, dict[str, Any]] = {}  # keyed by tool_use_id
    pending: dict[str, tuple[str, dict[str, Any], datetime]] = {}
    seen_parent: str | None = None
    last_ts: datetime | None = None

    def _remember(tuid: str, name: str, inp: dict[str, Any], ts: datetime) -> None:
        pending[tuid] = (name, inp, ts)
        while len(pending) > _MAX_PENDING_USES:
            pending.pop(next(iter(pending)))

    def _drop(tuid: str) -> None:
        items.pop(tuid, None)

    def _put(it: dict[str, Any]) -> None:
        """Create/replace one item: keep the earlier start and any real title.

        Re-creation for the same tool_use_id must never move `started_at`
        forward and never downgrade a real title to a generic fallback; the
        tool_result id-upgrade (pending shell -> real bg id) still applies.
        """
        old = items.get(it["tool_use_id"])
        if old is not None:
            it["started_at"] = min(old["started_at"], it["started_at"])
            if (it.get("title") in _GENERIC_TITLES
                    and old.get("title") not in _GENERIC_TITLES):
                it["title"] = old["title"]
            if (old["id"] != it["tool_use_id"]
                    and it["id"] == it["tool_use_id"]):
                it["id"] = old["id"]  # keep upgraded bg/task id over placeholder
        items[it["tool_use_id"]] = it
        while len(items) > _MAX_LIVE_ITEMS:
            items.pop(next(iter(items)))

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
            last_ts = parsed
        ts = parsed or last_ts or now
        content = msg.get("content", rec.get("content"))
        if typ == "assistant":
            m = msg.get("model")
            if isinstance(m, str) and m:
                seen_parent = m

        # -- assistant (or any record carrying tool_use blocks) --
        for block in _blocks(content):
            if not (isinstance(block, dict) and block.get("type") == "tool_use"):
                continue
            name = str(block.get("name") or "")
            tuid = str(block.get("id") or "")
            inp = block.get("input") if isinstance(block.get("input"), dict) else {}
            if not tuid:
                continue
            _remember(tuid, name, inp, ts)
            if name in ("TaskStop", "KillShell"):
                want = str(inp.get("task_id") or inp.get("taskId") or "")
                if want:
                    for key, it in list(items.items()):
                        if want in (it["id"], it["tool_use_id"]):
                            _drop(key)
            elif name in ("Agent", "Task"):
                model = str(inp.get("model") or "") or None
                _put(_item(
                    "agent", item_id=tuid, tool_use_id=tuid,
                            title=_pick_title(inp, str(inp.get("subagent_type") or "") or "Subagent"),
                            started=ts, model=model))
            elif name == "Monitor":
                timeout_ms = inp.get("timeout_ms", inp.get("timeoutMs"))
                expires = None
                if isinstance(timeout_ms, (int, float)) and not isinstance(timeout_ms, bool):
                    expires = ts + timedelta(milliseconds=float(timeout_ms))
                _put(_item(
                    "monitor", item_id=tuid, tool_use_id=tuid,
                    title=_pick_title(inp, "Monitor"), started=ts, expires=expires))
            elif inp.get("run_in_background") is True:
                _put(_item(
                    "shell", item_id=tuid, tool_use_id=tuid,
                    title=_pick_title(inp, "Shell"), started=ts))

        # -- user: tool_results and task-notifications --
        if typ == "user" or msg.get("role") == "user":
            for block in _blocks(content):
                if not (isinstance(block, dict) and block.get("type") == "tool_result"):
                    continue
                tuid = str(block.get("tool_use_id") or "")
                name, inp, start_ts = pending.pop(tuid, (None, {}, ts))
                result = _tool_use_result(rec)
                body = _text_of(block.get("content"))
                started = start_ts if name is not None else ts

                agent_id = str(result.get("agentId") or "")
                is_async = bool(result.get("isAsync")) or str(result.get("status") or "") == "async_launched"
                if name in ("Agent", "Task") or (is_async and agent_id):
                    if is_async and agent_id:
                        model = (str(inp.get("model") or "") or None
                                 or str(result.get("resolvedModel") or "") or None
                                 or (agent_models or {}).get(agent_id))
                        _put(_item(
                            "agent", item_id=agent_id, tool_use_id=tuid,
                            title=_pick_title(inp, str(result.get("description") or "")
                                              or str(inp.get("subagent_type") or "") or "Subagent"),
                            started=started, model=model, async_=True))
                    else:
                        _drop(tuid)  # sync call finished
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
                        _put(_item(
                            "monitor", item_id=item_id, tool_use_id=tuid,
                            title=_pick_title(inp, "Monitor"), started=started, expires=expires))
                    else:
                        _drop(tuid)  # monitor never started
                    continue
                if bg_id:
                    _put(_item(
                        "shell", item_id=bg_id, tool_use_id=tuid,
                        title=_pick_title(inp, "Shell"), started=started))
                    continue
                if tuid in items and items[tuid]["kind"] == "shell":
                    _drop(tuid)  # background launch failed (no task id in the result)

            text = _rec_text(rec)
            if _NOTIFY_MARKER_RE.search(text):
                want_ids = (set(_TASK_ID_RE.findall(text))
                            | set(_TOOL_USE_ID_RE.findall(text)))
                if want_ids:
                    for key, it in list(items.items()):
                        if it["id"] in want_ids or it["tool_use_id"] in want_ids:
                            _drop(key)

    out = [it for it in items.values() if _is_running(it, now)]
    if transcript_stale:
        out = [it for it in out if it.get("kind") == "monitor"]
    for it in out:
        if it.get("kind") != "agent":
            continue
        if it.get("model"):
            it["model_explicit"] = True
        else:
            it["model"] = ((agent_models or {}).get(str(it.get("id") or ""))
                           or parent_model or seen_parent)
    return out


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


class BgScanner:
    """Per-file scan cache: re-scan a transcript only when (size, mtime) changed.

    Caches the RUNNING items of one file; expiry is re-evaluated at publish
    time by `wire_bg`, so a cached entry never resurrects finished work and
    never keeps an expired monitor past its stop. V11 gates are evaluated on
    EVERY call (the process can die and the transcript can age while the
    file bytes stay unchanged): `process_alive` and the 6 h staleness filter
    both apply to cached entries too.
    """

    def __init__(self) -> None:
        self._cache: dict[str, tuple[tuple[int, float], list[dict[str, Any]]]] = {}

    def scan(self, path: Path | str, now: datetime,
             *, process_gone: bool = False,
             process_alive: Callable[[], bool] | None = None
             ) -> list[dict[str, Any]]:
        if process_gone or (process_alive is not None and not process_alive()):
            return []
        p = Path(path)
        try:
            st = p.stat()
        except OSError:
            return []
        key = (st.st_size, st.st_mtime)
        cached = self._cache.get(str(p))
        if cached is not None and cached[0] == key:
            items = cached[1]
        else:
            # cache the raw items; the time-dependent staleness filter below
            # must run per call, so it never enters the cache
            items = scan_transcript_file(p, now, transcript_stale=False)
            self._cache[str(p)] = (key, items)
            while len(self._cache) > _SIDECACHE_MAX:
                self._cache.pop(next(iter(self._cache)))
        if _stale_transcript(st.st_mtime, now):
            items = [it for it in items if it.get("kind") == "monitor"]
        return items
