"""Claude provider: %USERPROFILE%/.claude/projects/**/*.jsonl -> contract snapshot."""

from __future__ import annotations

import hashlib
import json
from datetime import datetime
from pathlib import Path
from typing import Any, Callable

from agent.background import BgScanner, wire_bg
from agent.claude_limits import NO_TURN_ERROR
from agent.ingest import (
    TURN_CLOSE_STOPS,
    FsWatcher,
    HistoryIndex,
    JsonlReader,
    LineRecord,
    _title_candidate,
    apply_session_fields,
)
from agent.providers.base import (
    POPULATION_CAP,
    Provider,
    TailReader,
    aggregate_observations,
    apply_state_change,
    is_ask_tool,
    make_observation,
    opaque_session_id,
    pet_state_for,
    project_basename,
    session_cost_usd,
    seven_day_start_utc,
    sessions_wire,
    source_object,
    wire_limits,
)
from agent.state import LimitView, StateTimings, counts_from_states
from agent.store import Store, parse_rfc3339, rfc3339

PROVIDER_ID = "claude"

# How long a failed limits fetch may keep serving last-good meters on the wire.
LAST_GOOD_KEEP_SECONDS = 1800.0

# Backfill ingest chases every pending file once, not just the recent set.
_BACKFILL_CHASE_SECONDS = 3600.0 * 24 * 365

# stop_reason values that close a turn.
_COMPLETION_STOPS = TURN_CLOSE_STOPS


def _last_custom_title(path: Path) -> str | None:
    """Title of the last usable custom-title record in a transcript, or None.

    Scans backwards from the end so the newest rename wins; a blank record is
    skipped, as live ingest skips it. Non-JSON lines are ignored.
    """
    try:
        blob = path.read_bytes()
    except OSError:
        return None
    marker = b'"custom-title"'
    end = len(blob)
    while True:
        at = blob.rfind(marker, 0, end)
        if at < 0:
            return None
        start = blob.rfind(b"\n", 0, at) + 1
        stop = blob.find(b"\n", at)
        line = blob[start:stop if stop >= 0 else len(blob)]
        end = at
        try:
            data = json.loads(line)
        except ValueError:
            continue
        if isinstance(data, dict) and data.get("type") == "custom-title":
            title, _source = _title_candidate(data, None)
            if title:
                return title


def _message_of(data: dict[str, Any]) -> dict[str, Any]:
    msg = data.get("message")
    return msg if isinstance(msg, dict) else {}


def _content_blocks(msg: dict[str, Any], data: dict[str, Any]) -> list[Any]:
    content = msg.get("content", data.get("content"))
    return content if isinstance(content, list) else []


def _usage_of(msg: dict[str, Any]) -> dict[str, Any] | None:
    usage = msg.get("usage")
    return usage if isinstance(usage, dict) else None


def _as_int(value: Any) -> int:
    try:
        return max(0, int(value or 0))
    except (TypeError, ValueError):
        return 0


def _last_good_limits(meta: Any,
                      observed_at: str | None = None) -> tuple[list[dict[str, Any]], str | None, str | None]:
    """Stored limits meta -> (wire windows, last REAL success time, planLabel).

    Legacy failure records (error set, no meters) carry a fabricated
    observedAt from the failed attempt: they are not successes, so the
    timestamp is dropped instead of reported as lastSuccessAt.
    """
    if not isinstance(meta, dict):
        return [], None, None
    windows = wire_limits(meta.get("windows"), observed_at)
    observed = meta.get("observedAt")
    observed = observed if isinstance(observed, str) else None
    plan = meta.get("planLabel")
    plan = plan if isinstance(plan, str) else None
    if meta.get("error") and not windows:
        return [], None, plan
    return windows, observed, plan


class ClaudeProvider(Provider):
    id = PROVIDER_ID
    display_name = "Claude"
    logo_key = "logo_claude"
    pet_key = "pet_claude_orange"

    def __init__(self, cfg: Any = None,
                 process_alive: Callable[[str, str], bool] | None = None,
                 watcher: FsWatcher | None = None) -> None:
        super().__init__(cfg)
        self._live_files: dict[str, None] = {}
        # G27: bounded sid -> transcript path map (filled during ingest).
        self._sid_paths: dict[str, str] = {}
        self._custom_titles_backfilled = False  # in-memory: no meta read per tick
        self._bg_scanner = BgScanner()
        # Findings 1+4: one history index (versions + dirty queue) shared by
        # every reader of this provider, observed by the optional watcher.
        self.watcher = watcher
        self._history = HistoryIndex(watcher=watcher)
        # V11: injectable (source_id, cwd) -> bool; default = Show-on-PC
        # resolution in agent.window_focus (unresolved = not running).
        self._process_alive = process_alive

    # -- paths ------------------------------------------------------------
    @property
    def log_root(self) -> Path:
        return Path(self.cfg.claude_log_root)

    # -- live tails -------------------------------------------------------
    def _track_live_file(self, path: str) -> None:
        # ponytail: bounded tracked-tail set; raise the cap if churn exceeds it.
        self._live_files[path] = None
        while len(self._live_files) > 256:
            self._live_files.pop(next(iter(self._live_files)))

    def _remember_sid_path(self, sid: str, path: str) -> None:
        """G27: bounded sid -> main transcript path map (never a sidechain)."""
        p = Path(path)
        if "subagents" in p.parts:
            return  # sidechain records are not the session's transcript
        self._sid_paths[sid] = path
        # ponytail: bounded map; raise the cap if churn exceeds it.
        while len(self._sid_paths) > 256:
            self._sid_paths.pop(next(iter(self._sid_paths)))

    def _transcript_path(self, sid: str) -> Path | None:
        """Transcript file of a session: ingest-seen path, else one globbed hit.

        Fallback `log_root.glob("*/<sid>.jsonl")` matches the real layout
        (projects/<slug>/<sid>.jsonl) and runs only for sids ingest has never
        seen; the ingest-seen path is trusted without re-stat'ing so snapshot
        assembly does no per-candidate filesystem work.
        """
        seen = self._sid_paths.get(sid)
        if seen:
            return Path(seen)
        if not sid:
            return None
        try:
            hits = sorted(self.log_root.glob(f"*/{sid}.jsonl"))
        except OSError:
            return None
        if hits:
            self._sid_paths[sid] = str(hits[0])
            return hits[0]
        return None

    def live_tail(self, store: Store, now: datetime) -> None:
        """Tail only already-tracked session files: no discovery, no limits fetch."""
        if not self._live_files:
            return
        timings = StateTimings.from_config(self.cfg)
        reader = TailReader(store, max_files=self.cfg.ingest_max_files,
                            max_bytes=self.cfg.ingest_max_bytes,
                            index=self._history)

        def on_record(rec: LineRecord) -> None:
            self._apply_record(store, rec, now, timings)

        with store.tx():
            reader.read_paths(list(self._live_files), on_record)

    # -- ingest -----------------------------------------------------------
    def ingest(self, store: Store, now: datetime) -> None:
        root = self.log_root
        timings = StateTimings.from_config(self.cfg)
        reader = JsonlReader(store, max_files=self.cfg.ingest_max_files,
                             max_bytes=self.cfg.ingest_max_bytes,
                             index=self._history)

        def on_record(rec: LineRecord) -> None:
            self._apply_record(store, rec, now, timings)

        if root.is_dir():
            self._maybe_backfill_custom_titles(store, now)
            backfill = self._maybe_backfill_fields(store, now)
            with store.tx():
                if backfill:
                    reader.drain([root], on_record,
                                 recent_seconds=_BACKFILL_CHASE_SECONDS)
                else:
                    reader.drain([root], on_record)
                store.set_meta(f"{PROVIDER_ID}:local_log_last_attempt", rfc3339(now))
                store.set_meta(f"{PROVIDER_ID}:local_log_last_success", rfc3339(now))
                store.set_meta(f"{PROVIDER_ID}:local_log_error", None)
        else:
            with store.tx():
                store.set_meta(f"{PROVIDER_ID}:local_log_last_attempt", rfc3339(now))
                store.set_meta(f"{PROVIDER_ID}:local_log_error", "log directory not found")
        self._refresh_limits(store, now)

    def _maybe_backfill_fields(self, store: Store, now: datetime) -> bool:
        """One-shot re-read of transcripts whose rows predate field extraction.

        Sessions first ingested before startedAt/context/cost/title extraction
        existed keep NULLs forever: the JSONL reader never re-reads consumed
        bytes. Reset those files' offsets once so the normal drain replays
        them (observations/transitions dedup by key, clocks merge by
        earliest/latest, so the replay is idempotent). Returns True on the
        backfill pass so the drain chases all pending files, not just recent
        ones. Progress survives crashes: offsets advance as files are read.
        """
        if store.get_meta(f"{PROVIDER_ID}:fields_backfill_done") is not None:
            return False
        for path in store.backfill_paths(PROVIDER_ID):
            store.reset_file_offset(path)
            self._history.invalidate(path)  # version memory must not skip the replay
        store.set_meta(f"{PROVIDER_ID}:fields_backfill_done", rfc3339(now))
        return True

    def _maybe_backfill_custom_titles(self, store: Store, now: datetime) -> None:
        """One-shot: give existing sessions the current custom (renamed) title.

        Rows ingested before custom-title records were read never saw them, and
        the JSONL reader never re-reads consumed bytes. This sets the title
        only: the last usable custom-title line of each known transcript is
        merged as a title-only field set. No offsets are reset and no usage,
        cost or state is replayed, so nothing is counted twice.
        """
        if self._custom_titles_backfilled:
            return
        key = f"{PROVIDER_ID}:custom_title_backfill_done"
        if store.get_meta(key) is not None:
            self._custom_titles_backfilled = True
            return
        with store.tx():
            for row in store.list_sessions(PROVIDER_ID, limit=100_000):
                sid = str(row.get("source_id") or "")
                path = self._transcript_path(sid) if sid else None
                if path is None:
                    continue
                title = _last_custom_title(path)
                if title:
                    store.merge_session_fields(
                        provider=PROVIDER_ID, opaque_id=row["opaque_id"],
                        source_id=sid,
                        fields={"title": title, "title_source": "custom"},
                    )
            store.set_meta(key, rfc3339(now))
        self._custom_titles_backfilled = True

    def _refresh_limits(self, store: Store, now: datetime) -> None:
        """Read the dock-limits mod's file; absence is a plain-words reason.

        `claude:limits` holds LAST-GOOD only ({windows, observedAt}): written
        when the file holds a newer-or-equal sample, never overwritten by an
        unreadable file. A missing file or one without windows clears the
        meters and records the reason in `claude:limits_error`.
        """
        last_attempt_raw = store.get_meta(f"{PROVIDER_ID}:limits_last_attempt")
        last_attempt = parse_rfc3339(last_attempt_raw) if isinstance(last_attempt_raw, str) else None
        interval = self.cfg.poll_interval("claudeLimitsSeconds", 15)
        if last_attempt is not None and (now - last_attempt).total_seconds() < interval:
            return
        try:
            from agent.claude_limits import ClaudeLimitsFetcher  # lazy, optional
        except ImportError:
            return  # no fetcher module: not an attempt, no error to report
        store.set_meta(f"{PROVIDER_ID}:limits_last_attempt", rfc3339(now))
        try:
            fetcher = ClaudeLimitsFetcher(
                str(self.cfg.claude_limits_path),
                clock=lambda: now.timestamp(),
            )
            result = fetcher.fetch()
        except Exception as exc:  # a bad file never breaks ingest
            store.set_meta(f"{PROVIDER_ID}:limits_error", str(exc))
            store.set_meta(f"{PROVIDER_ID}:limits_error_kind", "unknown")
            store.set_meta(f"{PROVIDER_ID}:limits_retry_after", None)
            return
        if isinstance(result, dict) and result.get("corrupt"):
            # keep last-good values; with none yet, say what is missing
            if not _last_good_limits(store.get_meta(f"{PROVIDER_ID}:limits"))[0]:
                self._record_limits_error(store, NO_TURN_ERROR, "unknown", None)
            return
        if isinstance(result, dict) and not result.get("error"):
            observed = result.get("observedAt")
            observed = observed if isinstance(observed, str) else rfc3339(now)
            stored = store.get_meta(f"{PROVIDER_ID}:limits")
            stored_at = stored.get("observedAt") if isinstance(stored, dict) else None
            if isinstance(stored_at, str) and stored_at > observed:
                return  # an older sample never replaces a newer one
            plan = result.get("planLabel")
            store.set_meta(f"{PROVIDER_ID}:limits", {
                "windows": result.get("windows") or [],
                "observedAt": observed,
                "planLabel": plan if isinstance(plan, str) else None,
            })
            store.set_meta(f"{PROVIDER_ID}:limits_error", None)
            store.set_meta(f"{PROVIDER_ID}:limits_error_kind", None)
            store.set_meta(f"{PROVIDER_ID}:limits_retry_after", None)
        else:
            message = (
                str(result.get("error"))
                if isinstance(result, dict) and result.get("error")
                else "limits unavailable"
            )
            kind = result.get("errorKind") if isinstance(result, dict) else None
            retry = result.get("retryAfterSeconds") if isinstance(result, dict) else None
            if isinstance(result, dict) and result.get("dropWindows"):
                store.set_meta(f"{PROVIDER_ID}:limits", None)
            self._record_limits_error(
                store, message,
                kind if isinstance(kind, str) and kind else "unknown",
                float(retry)
                if isinstance(retry, (int, float)) and not isinstance(retry, bool)
                else None,
            )

    @staticmethod
    def _record_limits_error(store: Store, message: str, kind: str,
                             retry: float | None) -> None:
        store.set_meta(f"{PROVIDER_ID}:limits_error", message)
        store.set_meta(f"{PROVIDER_ID}:limits_error_kind", kind)
        store.set_meta(f"{PROVIDER_ID}:limits_retry_after", retry)

    # -- record handling --------------------------------------------------
    def _apply_record(self, store: Store, rec: LineRecord, now: datetime,
                      timings: StateTimings) -> None:
        self._track_live_file(rec.path)
        # Finding 3: append-proportional background state; a record arriving
        # for a sidechain invalidates its cached model entry.
        self._bg_scanner.feed(rec.path, rec.data,
                              end=rec.offset + len(rec.raw) + 1)
        data = rec.data
        sid = data.get("sessionId") or data.get("session_id")
        if not isinstance(sid, str) or not sid:
            return
        self._remember_sid_path(sid, rec.path)
        ts = parse_rfc3339(data.get("timestamp")) or now
        ts_s = rfc3339(ts)
        opaque = opaque_session_id(sid)
        project = project_basename(data.get("cwd"))
        apply_session_fields(
            store, provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
            data=data, context_table=self.cfg.context_table,
        )
        msg = _message_of(data)
        typ = data.get("type")
        is_assistant = (
            typ == "assistant"
            or msg.get("role") == "assistant"
            or _usage_of(msg) is not None
        )
        model = str(msg.get("model") or data.get("model") or "") or None
        suffix = hashlib.sha256(rec.raw).hexdigest()[:16]

        # -- usage observation (merge one assistant response, never sum) ---
        billed = False
        if is_assistant:
            usage = _usage_of(msg)
            if usage is not None:
                request_id = data.get("requestId")
                if request_id:
                    identity = f"req:{request_id}"
                else:
                    identity = (
                        f"msg:{sid}|{data.get('timestamp') or ''}"
                        f"|{msg.get('id') or ''}"
                    )
                obs = make_observation(
                    provider=PROVIDER_ID,
                    source_id="local_log",
                    session_opaque=opaque,
                    project=project,
                    ts=ts,
                    model=str(msg.get("model") or data.get("model") or ""),
                    input_tokens=_as_int(usage.get("input_tokens")),
                    cache_read_tokens=_as_int(usage.get("cache_read_input_tokens")),
                    cache_write_tokens=_as_int(usage.get("cache_creation_input_tokens")),
                    output_tokens=_as_int(usage.get("output_tokens")),
                    dedup_key=f"{PROVIDER_ID}|{identity}",
                )
                store.add_observation(obs, merge="max")
                billed = True

        # -- session state inference from the tail -------------------------
        row = store.get_session(PROVIDER_ID, opaque)
        try:
            pending: list[dict[str, Any]] = json.loads(row["pending_tools"]) if row else []
        except (TypeError, ValueError, KeyError):
            pending = []
        if not isinstance(pending, list):
            pending = []

        new_state: str | None = None

        if is_assistant:
            stop = msg.get("stop_reason") or data.get("stop_reason")
            tool_uses: list[dict[str, Any]] = []
            for block in _content_blocks(msg, data):
                if isinstance(block, dict) and block.get("type") == "tool_use":
                    tool_uses.append({
                        "id": block.get("id"),
                        "name": str(block.get("name") or ""),
                    })
            known_ids = {t.get("id") for t in pending if isinstance(t, dict)}
            for tu in tool_uses:
                if tu.get("id") not in known_ids:
                    pending.append(tu)
            if stop in _COMPLETION_STOPS:
                # Completion closes the turn: done (ages to idle later).
                pending = []
                new_state = "done"
            elif pending:
                # Outstanding tool_use: ask/approval -> waiting; ordinary call = activity.
                new_state = (
                    "waiting"
                    if any(is_ask_tool(t.get("name")) for t in pending if isinstance(t, dict))
                    else "working"
                )
            else:
                new_state = "working"
        elif typ == "user" or msg.get("role") == "user" or _content_blocks(msg, data):
            blocks = _content_blocks(msg, data)
            result_ids = {
                b.get("tool_use_id")
                for b in blocks
                if isinstance(b, dict) and b.get("type") == "tool_result"
            }
            if result_ids:
                pending = [
                    t for t in pending
                    if not (isinstance(t, dict) and t.get("id") in result_ids)
                ]
                new_state = (
                    "waiting"
                    if any(is_ask_tool(t.get("name")) for t in pending if isinstance(t, dict))
                    else "working"
                )
            else:
                # Real user prompt: new turn of activity.
                pending = []
                new_state = "working"

        if new_state is not None:
            apply_state_change(
                store,
                provider=PROVIDER_ID,
                opaque_id=opaque,
                source_id=sid,
                new_state=new_state,
                ts=ts,
                project=project or None,
                model=model,
                pending_tools=pending,
                dedup_suffix=suffix,
            )
        if billed:
            # Session cost is derived from the deduplicated observations;
            # unpriced models stay null -- never an invented $0.
            store.merge_session_fields(
                provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                fields={"cost_usd": session_cost_usd(
                    store, PROVIDER_ID, opaque, self.cfg.price_table)},
            )

    # -- snapshot ---------------------------------------------------------
    def _session_process_alive(self, sid: str, cwd: Any) -> bool:
        """V11: a bg item counts only while the session's own Claude process lives.

        Same resolver as Show on PC (source-id match / `_resolve_leaf` in
        agent.window_focus); an unresolvable process is not running. Tests
        inject `process_alive`; errors fail closed (not running).
        """
        if self._process_alive is not None:
            return bool(self._process_alive(sid, str(cwd or "")))
        try:
            from agent.window_focus import session_process_alive
            return session_process_alive(sid, str(cwd or ""))
        except Exception:
            return False

    def _bg_for_sessions(self, store: Store, now: datetime) -> dict[str, Any]:
        """G27: contract bg object per opaque session id (None = nothing runs).

        Finding 3: the per-file background state is fed during ingest, so
        snapshot assembly performs no transcript stats or reads on the hot
        path (check_file=False); an unseen file bootstraps once from the
        bounded tail rule. V11 gates (process alive, 6 h staleness) and
        monitor expiry are re-evaluated at every call / at publish time.
        """
        out: dict[str, Any] = {}
        for row in store.list_sessions(PROVIDER_ID, limit=POPULATION_CAP):
            if row.get("ended_at"):
                continue
            sid = str(row.get("source_id") or "")
            opaque = str(row.get("opaque_id") or "")
            path = self._transcript_path(sid)
            if path is None:
                continue
            cwd = str(row.get("cwd") or "")
            items = self._bg_scanner.scan(
                path, now, process_gone=bool(row.get("ended_at")),
                process_alive=lambda s=sid, c=cwd: self._session_process_alive(s, c),
                check_file=False)
            out[opaque] = wire_bg(items, now)
        return out

    def snapshot(self, store: Store, now: datetime,
                 price_table: dict[str, dict[str, float]],
                 cfg: Any) -> dict[str, Any]:
        timings = StateTimings.from_config(cfg)
        budget = float(getattr(cfg, "freshness_budget_seconds", 900))

        # windows: LAST-GOOD persisted by _refresh_limits (success only)
        limits_meta = store.get_meta(f"{PROVIDER_ID}:limits")
        limit_wires, observed_at, plan_label = _last_good_limits(
            limits_meta, rfc3339(now)
        )
        limits_error = store.get_meta(f"{PROVIDER_ID}:limits_error")
        if not isinstance(limits_error, str):
            # legacy records embedded the failure message in the limits blob
            embedded = limits_meta.get("error") if isinstance(limits_meta, dict) else None
            limits_error = embedded if isinstance(embedded, str) else None
        limits_attempt = store.get_meta(f"{PROVIDER_ID}:limits_last_attempt")
        limits_kind = store.get_meta(f"{PROVIDER_ID}:limits_error_kind")
        limits_kind = limits_kind if isinstance(limits_kind, str) else None
        limits_retry = store.get_meta(f"{PROVIDER_ID}:limits_retry_after")
        limits_retry = (
            float(limits_retry)
            if isinstance(limits_retry, (int, float))
            and not isinstance(limits_retry, bool)
            else None
        )
        # On failure, keep last-good meters (dimmed, "as of <lastSuccessAt>")
        # only while the real success is under 30 min old; after that the wire
        # drops to empty limits. Reset times of kept windows are preserved.
        if limits_error:
            success_at = parse_rfc3339(observed_at) if observed_at else None
            if (
                success_at is None
                or (now - success_at).total_seconds() >= LAST_GOOD_KEEP_SECONDS
            ):
                limit_wires = []
        limit_views = [
            LimitView(kind=w["kind"], used_percent=w["usedPercent"],
                      label=w.get("label", ""), resets_at=w.get("resetsAt"))
            for w in limit_wires
        ]

        since = seven_day_start_utc(now)
        rows = store.query_observations(PROVIDER_ID, since_utc=since)
        totals = aggregate_observations(rows, price_table, now)

        keep_ids = {
            str(n.get("session_id") or "")
            for n in store.notifications(limit=20)
            if n.get("provider_id") == PROVIDER_ID
        }
        sess_wire, states = sessions_wire(
            store, PROVIDER_ID, now, timings,
            limit=int(cfg.max_sessions_per_provider), keep_ids=keep_ids,
            bg_by_opaque=self._bg_for_sessions(store, now),
        )
        counts = counts_from_states(states)
        pet = pet_state_for(store, PROVIDER_ID, now, timings, limit_views)

        last_success = store.get_meta(f"{PROVIDER_ID}:local_log_last_success")
        last_attempt = store.get_meta(f"{PROVIDER_ID}:local_log_last_attempt")
        local_error = store.get_meta(f"{PROVIDER_ID}:local_log_error")
        sources = [
            source_object(
                id="local_log", label="Local session log",
                last_success_at=last_success if isinstance(last_success, str) else None,
                last_attempt_at=last_attempt if isinstance(last_attempt, str) else None,
                now=now, budget_seconds=budget,
                error=local_error if isinstance(local_error, str) else None,
            ),
            source_object(
                id="usage_api", label="Usage API",
                # lastSuccessAt only ever comes from a real successful fetch.
                last_success_at=observed_at,
                last_attempt_at=limits_attempt if isinstance(limits_attempt, str) else None,
                now=now, budget_seconds=budget,
                error=limits_error,
                error_kind=limits_kind,
                retry_after_seconds=limits_retry,
            ),
        ]

        has_data = bool(rows or sess_wire)
        return {
            "id": self.id,
            "displayName": self.display_name,
            "logoKey": self.logo_key,
            "petKey": self.pet_key,
            "state": "ok" if has_data else "no_data",
            "petState": pet,
            "planLabel": plan_label,
            "sources": sources,
            "limits": limit_wires,
            "totals": {
                "today": totals["today"],
                "sevenDay": totals["sevenDay"],
                "dayCosts": totals["dayCosts"],
            },
            "todayByModel": totals["todayByModel"],
            "sessions": sess_wire,
            "sessionTotal": len(states),
            "counts": counts,
        }

