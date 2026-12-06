"""Provider contract, normalized usage observation, pricing and window helpers."""

from __future__ import annotations

import hashlib
import re
from abc import ABC, abstractmethod
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Iterable, Sequence

from agent.config import resolve_price
from agent.ingest import JsonlReader, LineRecord, TickStats, sanitize_title_text
from agent.state import (
    LimitView,
    SessionView,
    StateTimings,
    counts_from_states,
    resolve_pet_state,
    resolve_session_state,
    with_background,
)
from agent.store import Store, parse_rfc3339, rfc3339

_ASK_TOOL_RE = re.compile(
    r"AskUser|ExitPlanMode|RequestPermission|RequestUserInput|Approval|Notification|AskFor",
    re.IGNORECASE,
)


def is_ask_tool(name: str | None) -> bool:
    """True for tool names that block on a user question / approval."""
    if not name:
        return False
    return bool(_ASK_TOOL_RE.search(str(name)))


def opaque_session_id(source_id: str) -> str:
    """Non-reversible wire id: first 8 hex of sha256(source id)."""
    digest = hashlib.sha256(str(source_id).encode("utf-8")).hexdigest()[:8]
    return f"s-{digest}"


def project_basename(cwd: Any) -> str:
    """Basename of a cwd (both separators); empty for missing/blank."""
    if not cwd:
        return ""
    text = str(cwd).replace("\\", "/").rstrip("/")
    if not text:
        return ""
    return text.rsplit("/", 1)[-1]


def line_hash(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()[:16]


class TailReader(JsonlReader):
    """JsonlReader over explicit known files only (no directory glob).

    Shares the files-table offsets with full-discovery drains, so live tails
    and full ingest can alternate on the same paths without double-reading.
    With a watcher the dirty queue answers "changed?" without re-checking
    every tracked path: an unchanged poll performs zero stats, opens and
    per-path DB lookups.
    """

    def read_paths(self, paths: Iterable[str],
                   on_record: Callable[[LineRecord], None]) -> TickStats:
        stats = TickStats()
        marks: dict[str, Any] = {}
        touched: list[str] = []
        try:
            for raw in paths:
                path = Path(raw)
                key = str(path)
                touched.append(key)
                if self._index.watcher is not None:
                    dirty = self._index.take_key(key)
                    known = self._index.versions.get(key)
                    if not dirty and known is not None and not known.truncated:
                        continue  # unchanged tracked tail: no stat at all
                try:
                    st = path.stat()
                except OSError:
                    continue
                try:
                    done = self._process(path, st, on_record, stats, marks, cap=None)
                except OSError as exc:
                    stats.errors.append(f"{path}: {exc}")
                    done = False
                if not done:
                    self._index.requeue_front([key])
        except BaseException:
            self._index.requeue_front([k for k in touched if k not in marks])
            raise
        self._index.apply(marks)
        return stats


# ---------------------------------------------------------------------------
# pricing / buckets
# ---------------------------------------------------------------------------

def empty_bucket() -> dict[str, Any]:
    return {
        "inputTokens": 0,
        "cacheReadTokens": 0,
        "cacheWriteTokens": 0,
        "outputTokens": 0,
        "costUsd": None,
    }


def bucket_cost(by_model: dict[str, dict[str, int]], price_table: dict[str, dict[str, float]]) -> float | None:
    """Cost for summed per-model token buckets.

    No tokens at all -> None (contract: zero usage without pricing is not $0).
    Any non-zero model without a price -> None (never invent 0).
    """
    has_tokens = any(
        b.get("inputTokens") or b.get("cacheReadTokens") or b.get("cacheWriteTokens") or b.get("outputTokens")
        for b in by_model.values()
    )
    if not has_tokens:
        return None
    total = 0.0
    for model, b in by_model.items():
        i = int(b.get("inputTokens", 0))
        cr = int(b.get("cacheReadTokens", 0))
        cw = int(b.get("cacheWriteTokens", 0))
        o = int(b.get("outputTokens", 0))
        if not (i or cr or cw or o):
            continue
        price = resolve_price(price_table, model)
        if not price:
            return None
        total += (
            i * float(price["input"])
            + cr * float(price["cacheRead"])
            + cw * float(price["cacheWrite"])
            + o * float(price["output"])
        ) / 1_000_000.0
    return round(total, 6)


def finalize_bucket(by_model: dict[str, dict[str, int]],
                    price_table: dict[str, dict[str, float]]) -> dict[str, Any]:
    out = empty_bucket()
    for b in by_model.values():
        out["inputTokens"] += int(b.get("inputTokens", 0))
        out["cacheReadTokens"] += int(b.get("cacheReadTokens", 0))
        out["cacheWriteTokens"] += int(b.get("cacheWriteTokens", 0))
        out["outputTokens"] += int(b.get("outputTokens", 0))
    out["costUsd"] = bucket_cost(by_model, price_table)
    return out


def _blank_model_bucket() -> dict[str, int]:
    return {"inputTokens": 0, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 0}


def session_cost_usd(store: Store, provider_id: str, opaque_id: str,
                     price_table: dict[str, dict[str, float]]) -> float | None:
    """Session-lifetime cost from deduplicated observations, grouped by model.

    Disjoint buckets per model are priced once each (input, cache_read,
    cache_creation/write, output never overlap). Unpriced model or no usage
    -> None (contract: unknown cost, not $0).
    """
    buckets = store.session_model_buckets(provider_id, opaque_id)
    by_model = {
        model: {
            "inputTokens": b["input_tokens"],
            "cacheReadTokens": b["cache_read_tokens"],
            "cacheWriteTokens": b["cache_write_tokens"],
            "outputTokens": b["output_tokens"],
        }
        for model, b in buckets.items()
    }
    return bucket_cost(by_model, price_table)


def local_date(dt_utc: datetime) -> date:
    """PC-local calendar date of a UTC instant (attribution by recorded time)."""
    if dt_utc.tzinfo is None:
        dt_utc = dt_utc.replace(tzinfo=timezone.utc)
    return dt_utc.astimezone().date()


def seven_day_dates(now: datetime) -> list[date]:
    """Trailing 7 local dates including today, oldest first."""
    today = local_date(now)
    return [today - timedelta(days=i) for i in range(6, -1, -1)]


def seven_day_start_utc(now: datetime) -> str:
    """Earliest UTC instant covering the trailing 7 local dates (local midnight of day-6)."""
    oldest = seven_day_dates(now)[0]
    local_midnight = datetime.combine(oldest, datetime.min.time()).astimezone()
    return rfc3339(local_midnight)


def aggregate_observations(rows: Iterable[dict[str, Any]],
                           price_table: dict[str, dict[str, float]],
                           now: datetime) -> dict[str, Any]:
    """Split rows into today / sevenDay totals + todayByModel + dayCosts (local dates)."""
    today = local_date(now)
    dates = seven_day_dates(now)
    seven = set(dates)
    day_index = {d: i for i, d in enumerate(dates)}
    today_by_model: dict[str, dict[str, int]] = {}
    seven_by_model: dict[str, dict[str, int]] = {}
    day_by_model: list[dict[str, dict[str, int]]] = [{} for _ in dates]
    for row in rows:
        ts = parse_rfc3339(row.get("ts_utc"))
        if ts is None:
            continue
        d = local_date(ts)
        model = str(row.get("model") or "")
        if d not in seven:
            continue
        for target in (seven_by_model, day_by_model[day_index[d]]):
            b = target.setdefault(model, _blank_model_bucket())
            b["inputTokens"] += int(row.get("input_tokens") or 0)
            b["cacheReadTokens"] += int(row.get("cache_read_tokens") or 0)
            b["cacheWriteTokens"] += int(row.get("cache_write_tokens") or 0)
            b["outputTokens"] += int(row.get("output_tokens") or 0)
        if d == today:
            tb = today_by_model.setdefault(model, _blank_model_bucket())
            tb["inputTokens"] += int(row.get("input_tokens") or 0)
            tb["cacheReadTokens"] += int(row.get("cache_read_tokens") or 0)
            tb["cacheWriteTokens"] += int(row.get("cache_write_tokens") or 0)
            tb["outputTokens"] += int(row.get("output_tokens") or 0)
    today_bucket = finalize_bucket(today_by_model, price_table)
    seven_bucket = finalize_bucket(seven_by_model, price_table)
    today_by_model_list = [
        {"model": model, "bucket": finalize_bucket({model: b}, price_table)}
        for model, b in sorted(today_by_model.items())
    ]
    return {
        "today": today_bucket,
        "sevenDay": seven_bucket,
        "todayByModel": today_by_model_list,
        "dayCosts": [bucket_cost(by_model, price_table) for by_model in day_by_model],
    }


# ---------------------------------------------------------------------------
# observation + provider contract
# ---------------------------------------------------------------------------

class Observation(dict):
    """Normalized usage row: dict so it drops straight into Store.add_observation."""

    FIELDS = (
        "provider", "source_id", "session_opaque", "project", "ts_utc", "model",
        "input_tokens", "cache_read_tokens", "cache_write_tokens", "output_tokens",
        "dedup_key",
    )

    def __init__(self, *, provider: str, source_id: str, session_opaque: str,
                 project: str, ts_utc: str, model: str, input_tokens: int,
                 cache_read_tokens: int, cache_write_tokens: int, output_tokens: int,
                 dedup_key: str) -> None:
        super().__init__(
            provider=provider,
            source_id=source_id,
            session_opaque=session_opaque,
            project=project,
            ts_utc=ts_utc,
            model=model,
            input_tokens=int(input_tokens),
            cache_read_tokens=int(cache_read_tokens),
            cache_write_tokens=int(cache_write_tokens),
            output_tokens=int(output_tokens),
            dedup_key=dedup_key,
        )


def make_observation(*, provider: str, source_id: str, session_opaque: str,
                     project: str, ts: datetime, model: str,
                     input_tokens: int = 0, cache_read_tokens: int = 0,
                     cache_write_tokens: int = 0, output_tokens: int = 0,
                     dedup_key: str) -> Observation:
    return Observation(
        provider=provider,
        source_id=source_id,
        session_opaque=session_opaque,
        project=project,
        ts_utc=rfc3339(ts),
        model=model,
        input_tokens=input_tokens,
        cache_read_tokens=cache_read_tokens,
        cache_write_tokens=cache_write_tokens,
        output_tokens=output_tokens,
        dedup_key=dedup_key,
    )


def apply_state_change(store: Store, *, provider: str, opaque_id: str, source_id: str,
                       new_state: str | None, ts: datetime, project: str | None = None,
                       model: str | None = None,
                       pending_tools: list[Any] | None = None,
                       dedup_suffix: str) -> None:
    """Upsert session row; record a transition (deduped) when state changes."""
    ts_s = rfc3339(ts)
    row = store.get_session(provider, opaque_id)
    old_state = row["state"] if row else "unknown"
    entered = None
    if new_state is not None and new_state != old_state:
        store.add_transition(
            dedup_key=f"{provider}|tr|{opaque_id}|{new_state}|{ts_s}|{dedup_suffix}",
            provider=provider,
            opaque_id=opaque_id,
            from_state=old_state,
            to_state=new_state,
            at_utc=ts_s,
        )
        entered = ts_s
    store.upsert_session(
        provider=provider,
        opaque_id=opaque_id,
        source_id=source_id,
        project=project,
        model=model,
        state=new_state,
        last_activity=ts_s,
        entered_state_at=entered,
        pending_tools=pending_tools,
    )


def infer_error_kind(error: str | None) -> str | None:
    """errorKind for a legacy error string without an explicit kind.

    Contract mapping: credentials/expiry -> sign_in_expired; rate limit ->
    rate_limited; connection/timeout/DNS -> network; anything else -> unknown.
    None when there is no error at all.
    """
    if not error:
        return None
    text = str(error).lower()
    if any(w in text for w in ("credential", "sign in", "sign-in", "token expired",
                               "expired", "not logged in", "auth")):
        return "sign_in_expired"
    if "rate limit" in text or "429" in text or "too many" in text:
        return "rate_limited"
    if any(w in text for w in ("network", "timeout", "timed out", "connection",
                               "dns", "unreachable")):
        return "network"
    return "unknown"

def source_object(*, id: str, label: str, last_success_at: str | None,
                  last_attempt_at: str | None, now: datetime,
                  budget_seconds: float, error: str | None = None,
                  error_kind: str | None = None,
                  retry_after_seconds: float | None = None) -> dict[str, Any]:
    stale = True
    success = parse_rfc3339(last_success_at) if last_success_at else None
    if success is not None:
        stale = (now - success).total_seconds() > budget_seconds
    freshness: dict[str, Any] = {
        "lastSuccessAt": last_success_at,
        "lastAttemptAt": last_attempt_at,
        "stale": stale,
        "error": error,
    }
    if error:
        # Machine-readable reason; omitted when error is null (contract: the
        # fields are null/absent without a failure to explain).
        freshness["errorKind"] = error_kind or infer_error_kind(error)
        freshness["retryAfterSeconds"] = (
            float(retry_after_seconds)
            if freshness["errorKind"] == "rate_limited"
            and retry_after_seconds is not None
            else None
        )
    return {"id": id, "label": label, "freshness": freshness}


# ---------------------------------------------------------------------------
# session wire emission (ranking / bounding / activity)
# ---------------------------------------------------------------------------

# Rank: waiting, working, background, done, idle; unknown sorts at the very end.
SESSION_RANK = {"waiting": 0, "working": 1, "background": 2, "done": 3, "idle": 4, "unknown": 5}

# ponytail: full-population fetch cap for counts/sessionTotal; raise if ever hit.
POPULATION_CAP = 10_000

# R11: scheduled-task / task-notification markup carries a task NAME. Raw rows
# keep `<scheduled-task name="...">` / `<task-id>...` shapes; rows cleaned by
# agent.ingest.clean_markup_text keep `scheduled-task "..."` / `task-id ...`.
# V10: only recognized raw markup or its known cleaned representation counts.
# Ordinary prose that merely mentions these words is never task markup.
# ponytail: a prose line that STARTS with `task-notification <word>` is
# indistinguishable from the cleaned paired form; add an id-shape heuristic
# if real prompts ever hit that.
_TASK_MARKER_RE = re.compile(
    r"<\s*/?\s*(?:scheduled-task|task-notification|task-id)(?![\w.:-])"
    r"|(?<![\w.-])scheduled-task\s+\"[^\"]*\""
    r"|^\s*task-id\b"
    r"|^\s*task-notification\s+[^\s<>\"']+",
    re.I)
# V1: attributes are parsed ONCE, with a real tokenizer, and only on the one
# explicitly supported tag. The attribute must be named EXACTLY `name` --
# `display-name` / `task-name` / any `*name` suffix can never match.
_TASK_TAG_RE = re.compile(r"<\s*scheduled-task(?![\w.:-])(?P<attrs>[^<>]*)", re.I)
_TASK_ATTR_RE = re.compile(
    r"(?P<aname>[\w:-]+)\s*=\s*(?:\"(?P<dq>[^\"]*)\"|'(?P<sq>[^']*)'|(?P<bare>[^\s>]+))")
_TASK_ID_RAW_RE = re.compile(r"<task-id[^<>]*>\s*([^<\s]+)", re.I)
_TASK_ID_CLEAN_RE = re.compile(r"\btask-id\s+[\"']?([^\"'\s<]+)", re.I)
_TASK_QUOTED_NAME_RE = re.compile(
    r"(?<![\w.-])scheduled-task\s+\"([^\"]+)\"", re.I)
_TASK_NOTIFY_BARE_RE = re.compile(
    r"^\s*task-notification\s+(?!task-id\b)([^\s<>\"']+)", re.I)


def scheduled_task_name(text: Any) -> str | None:
    """Task NAME when text is scheduled-task / task-notification markup.

    V1: the `name` attribute of the scheduled-task tag, selected by exact
    attribute name (`display-name` / `task-name` never match), or the
    `task-id` value for task-notification forms -- raw or already
    markup-cleaned. None for ordinary text. Never raises.
    """
    try:
        s = str(text or "")
        if not _TASK_MARKER_RE.search(s):
            return None
        m = _TASK_TAG_RE.search(s)
        if m:
            for a in _TASK_ATTR_RE.finditer(m.group("attrs")):
                if a.group("aname").lower() != "name":
                    continue
                val = a.group("dq")
                if val is None:
                    val = a.group("sq") if a.group("sq") is not None else (a.group("bare") or "")
                out = sanitize_title_text(val)
                if out:
                    return out
        for rx in (_TASK_ID_RAW_RE, _TASK_ID_CLEAN_RE,
                   _TASK_QUOTED_NAME_RE, _TASK_NOTIFY_BARE_RE):
            m = rx.search(s)
            if m:
                for g in m.groups():
                    if g:
                        return sanitize_title_text(g) or None
        return None
    except Exception:
        return None


def _is_task_markup(text: Any) -> bool:
    return bool(_TASK_MARKER_RE.search(str(text or "")))


def _tool_label(tool_name: str | None, tool_target: str | None) -> str | None:
    if not tool_name:
        return None
    name = sanitize_title_text(tool_name)
    target = sanitize_title_text(tool_target) if tool_target else ""
    if not name:
        return target or None
    return f"{name}: {target}" if target else name


def turn_duration_label(seconds: float) -> str:
    """`42s` under a minute, `4m 12s` at/above (done activity)."""
    total = max(0, int(float(seconds)))
    if total < 60:
        return f"{total}s"
    return f"{total // 60}m {total % 60}s"


def session_activity(state: str, *, tool_name: str | None, tool_target: str | None,
                     last_turn_duration_seconds: float | None,
                     last_seen: datetime | None,
                     title: str | None = None) -> str:
    """Display-safe activity line (never a prompt, command line, path, secret).

    Markup cleaned AND secret-redacted like titles/tools, so plain-text
    secret runs in old stored tool rows never reach the wire. R11: a
    scheduled-task / task-notification session is prefixed `Scheduled`
    (e.g. `Scheduled` + `Idle since 12:44` joined by the dot separator),
    or just `Scheduled` when there is no other activity to show.
    """
    dot = chr(0xB7)  # "·" separator; built at runtime to keep literals ASCII
    tool = _tool_label(tool_name, tool_target)
    if state == "waiting":
        line = f"Needs approval {dot} {tool}" if tool else "Needs approval"
    elif state == "done":
        line = ("Finished" if last_turn_duration_seconds is None
                else f"Finished {dot} {turn_duration_label(last_turn_duration_seconds)} turn")
    elif state == "working":
        line = tool or "Thinking"
    elif last_seen is not None:
        line = f"Idle since {last_seen.astimezone():%H:%M}"
    else:
        line = "Idle"
    if any(_is_task_markup(t) for t in (title, tool_name, tool_target)):
        line = f"Scheduled {dot} {line}" if line and line != "Idle" else "Scheduled"
    return sanitize_title_text(line)


def _active_turn_start(row: dict[str, Any]) -> str | None:
    """turn_started_at while the turn is still open; null = no active turn."""
    started = row.get("turn_started_at")
    if not started:
        return None
    ended = row.get("turn_ended_at")
    if not ended:
        return started
    start_dt = parse_rfc3339(started)
    end_dt = parse_rfc3339(ended)
    if start_dt is None or end_dt is None or start_dt > end_dt:
        return started
    return None


def _session_title(row: dict[str, Any]) -> str:
    """Wire title (never null): stored title, else "Session HH:MM" (PC-local).

    The stored title is the transcript summary/title entry or the first user
    prompt (sanitized, one line); see agent.ingest.sanitize_title_text.
    Rows stored before markup cleaning existed stay dirty, so the wire
    re-cleans AND re-redacts here regardless of when the row was ingested.
    R11: a scheduled-task / task-notification title shows the task NAME
    (e.g. `youtube-shorts-post`), never the markup.
    """
    raw = row.get("title") or ""
    task = scheduled_task_name(raw)
    if task:
        return task
    title = sanitize_title_text(raw)
    if title:
        return title
    start = parse_rfc3339(row.get("started_at") or row.get("last_activity"))
    if start is not None:
        return f"Session {start.astimezone():%H:%M}"
    return "Session"

def _wire_session(row: dict[str, Any], resolved: str,
                  token_totals: dict[str, int],
                  bg: dict[str, Any] | None = None) -> dict[str, Any]:
    """One contract sessions[] entry; absent measurements stay None (never 0).

    G27: `bg` is the per-session background-work object (or None when nothing
    runs -- providers that pass no bg simply get "bg": None).
    """
    opaque = str(row.get("opaque_id") or "")
    tool_name = str(row.get("tool_name") or "") or None
    tool_target = str(row.get("tool_target") or "") or None
    tool = (sanitize_title_text(tool_name) or None) if resolved in ("working", "waiting") and tool_name else None
    last_at = row.get("last_activity_at") or row.get("last_activity")
    return {
        "opaqueId": opaque,
        "project": str(row.get("project") or ""),
        "title": _session_title(row),
        "state": resolved,
        "lastActivity": row.get("last_activity"),
        "model": str(row.get("model") or "") or None,
        "tokens": token_totals.get(opaque),
        "tool": tool,
        "activity": session_activity(
            resolved, tool_name=tool_name, tool_target=tool_target,
            last_turn_duration_seconds=row.get("last_turn_duration_seconds"),
            last_seen=parse_rfc3339(last_at),
            title=str(row.get("title") or ""),
        ),
        "lastActivityAt": last_at,
        "startedAt": row.get("started_at"),
        "turnStartedAt": _active_turn_start(row),
        "lastTurnDurationSeconds": row.get("last_turn_duration_seconds"),
        "contextUsedTokens": row.get("context_used_tokens"),
        "contextSizeTokens": row.get("context_size_tokens"),
        "costUsd": row.get("cost_usd"),
        "bg": bg,
    }


def _session_sort_key(entry: tuple[SessionView, str, dict[str, Any]]) -> tuple[Any, ...]:
    view, resolved, _wire = entry
    return (SESSION_RANK.get(resolved, SESSION_RANK["unknown"]),
            -view.last_activity.timestamp(), view.opaque_id)


def _retained(resolved: str, view: SessionView, now: datetime,
              timings: StateTimings) -> bool:
    """A pinned notification target survives truncation only while live/recent."""
    if resolved != "idle":
        return True
    return (now - view.last_activity).total_seconds() <= timings.sleep_seconds


def sessions_wire(store: Store, provider_id: str, now: datetime,
                  timings: StateTimings, *, limit: int = 20,
                  keep_ids: Sequence[str] = (),
                  bg_by_opaque: dict[str, dict[str, Any] | None] | None = None
                  ) -> tuple[list[dict[str, Any]], list[str]]:
    """Ranked+bounded contract sessions[] + resolved states of the FULL population.

    Returns (wire, states): `wire` is ranked (waiting > working > background >
    done > idle; real activity time desc; opaqueId asc) then bounded to
    `limit`, keeping `keep_ids` notification targets that are still
    live/recent, and re-sorted by rank. `states` is every eligible session's
    resolved state BEFORE truncation so callers compute counts and
    sessionTotal over the true population. Missing measurements are None
    (never 0). Ended sessions (ended_at set) drop off the wire until new
    transcript activity re-opens them. G27: `bg_by_opaque` maps opaqueId ->
    the contract bg object; a session whose base resolution is idle but whose
    bg runs resolves to "background" (see agent.state.with_background).
    """
    rows = store.list_sessions(provider_id, limit=POPULATION_CAP)
    token_totals = store.session_token_totals(provider_id)
    entries: list[tuple[SessionView, str, dict[str, Any]]] = []
    for row in rows:
        if row.get("ended_at"):
            continue
        view = SessionView.from_row(row)
        bg = (bg_by_opaque or {}).get(view.opaque_id) or None
        resolved = with_background(resolve_session_state(view, now, timings), bg)
        entries.append((view, resolved, _wire_session(row, resolved, token_totals, bg=bg)))
    entries.sort(key=_session_sort_key)
    states = [resolved for _view, resolved, _wire in entries]
    keep = {str(k) for k in keep_ids or ()}
    pinned = [e for e in entries
              if e[0].opaque_id in keep and _retained(e[1], e[0], now, timings)]
    pinned_ids = {e[0].opaque_id for e in pinned}
    rest = [e for e in entries if e[0].opaque_id not in pinned_ids]
    selected = pinned + rest[:max(0, limit - len(pinned))]
    selected.sort(key=_session_sort_key)
    return [wire for _view, _resolved, wire in selected], states


def session_views(store: Store, provider_id: str) -> list[SessionView]:
    return [SessionView.from_row(r) for r in store.list_sessions(provider_id, limit=50)
            if not r.get("ended_at")]


def pet_state_for(store: Store, provider_id: str, now: datetime,
                  timings: StateTimings, limits: Sequence[LimitView]) -> str:
    views = session_views(store, provider_id)
    return resolve_pet_state(views, limits, now, timings)


# Canonical limit-window durations when the source only names the window kind
# (Claude: short window = 5 hours, weekly / model-weekly = 7 days).
WINDOW_SECONDS_BY_KIND = {
    "five_hour": 5 * 3600,
    "weekly": 7 * 86400,
    "model_weekly": 7 * 86400,
}


def window_elapsed_percent(resets_at: str | None, window_seconds: float | None,
                           observed_at: str | None) -> float | None:
    """Share of a known active limit window already passed at observed_at.

    Contract formula: clamp(100 * (observedAt - (resetsAt - windowSeconds))
    / windowSeconds, 0, 100). Unknown reset or duration -> None (never 0).
    """
    if not resets_at or not observed_at or not window_seconds:
        return None
    reset = parse_rfc3339(resets_at)
    observed = parse_rfc3339(observed_at)
    if reset is None or observed is None:
        return None
    start = reset.timestamp() - float(window_seconds)
    percent = 100.0 * (observed.timestamp() - start) / float(window_seconds)
    return max(0.0, min(100.0, percent))


def resets_at_to_rfc3339(value: Any) -> str | None:
    """resetsAt source value -> contract RFC3339 UTC (G7: never a raw epoch).

    Codex rate_limits carry `resets_at` as a numeric epoch (seconds or
    milliseconds). Strings pass through untouched (fetchers already emit
    RFC3339); unset/zero/junk stays None (unknown, never "epoch 0").
    """
    if isinstance(value, str):
        return value or None
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    epoch = float(value)
    if epoch <= 0:
        return None
    if epoch >= 1e11:  # millisecond timestamps
        epoch /= 1000.0
    try:
        parsed = datetime.fromtimestamp(epoch, tz=timezone.utc)
    except (OverflowError, OSError, ValueError):
        return None
    return parsed.isoformat().replace("+00:00", "Z")


def wire_limits(meta_windows: Any, observed_at: str | None = None) -> list[dict[str, Any]]:
    """provider_meta windows -> contract limits[] (tolerates fetcher shape).

    windowSeconds comes from the source (e.g. Codex window_minutes) or the
    kind's canonical duration; a window without a known reset has no known
    bounds at all (contract: unknown stays null). elapsedPercent is computed
    at snapshot time (observed_at) per the contract formula. resetsAt is
    normalized to RFC3339 here so meta persisted with a numeric epoch (older
    agents) still heals at the wire boundary. An expired window keeps its
    elapsed resetsAt (usedPercent 0.0) so clients render "reset" (R9).
    """
    if not isinstance(meta_windows, list):
        return []
    out: list[dict[str, Any]] = []
    for w in meta_windows:
        if not isinstance(w, dict):
            continue
        kind = str(w.get("kind") or "five_hour")
        resets_at = resets_at_to_rfc3339(w.get("resetsAt", w.get("resets_at")))
        used = float(w.get("usedPercent", w.get("used_percent", 0.0)) or 0.0)
        # Reset rule (Claude and Codex): a window whose reset time has passed
        # shows 0%; a stale high value never outlives it. R9: the ELAPSED
        # resetsAt stays on the wire (never cleared, never replaced by an
        # invented next reset) -- clients render "reset" from a past resetsAt.
        if resets_at is not None and observed_at:
            reset_dt = parse_rfc3339(resets_at)
            now_dt = parse_rfc3339(observed_at)
            if reset_dt is not None and now_dt is not None and reset_dt <= now_dt:
                used = 0.0
        seconds = w.get("windowSeconds")
        if seconds is None:
            seconds = WINDOW_SECONDS_BY_KIND.get(kind)
        known = resets_at is not None and seconds is not None
        out.append({
            "kind": kind,
            "usedPercent": used,
            "resetsAt": resets_at,
            "label": str(w.get("label") or ""),
            "windowSeconds": seconds if known else None,
            "elapsedPercent": (
                window_elapsed_percent(resets_at, seconds, observed_at) if known else None
            ),
        })
    return out


class Provider(ABC):
    """Provider contract: identity + ingest + snapshot (contract/v1.md provider object)."""

    id: str = ""
    display_name: str = ""
    logo_key: str = ""
    pet_key: str = ""

    def __init__(self, cfg: Any = None) -> None:
        from agent.config import Config
        self.cfg = cfg if cfg is not None else Config.from_dict({})

    @abstractmethod
    def ingest(self, store: Store, now: datetime) -> None:
        """Read sources; produce normalized observations + session transitions."""

    def live_tail(self, store: Store, now: datetime) -> None:
        """Fast re-read of already-tracked session tails; default: nothing.

        Full recursive discovery and remote limit fetches stay on the slower
        ingest cadence; live tails run at pollIntervals.liveTailSeconds.
        """
        return None

    @abstractmethod
    def snapshot(self, store: Store, now: datetime,
                 price_table: dict[str, dict[str, float]],
                 cfg: Any) -> dict[str, Any]:
        """Assemble the contract provider object."""
