"""Codex provider: %USERPROFILE%/.codex/sessions/**/rollout-*.jsonl -> contract snapshot."""

from __future__ import annotations

import hashlib
import json
import logging
from datetime import datetime
from pathlib import Path
from typing import Any

from agent.ingest import FsWatcher, HistoryIndex, JsonlReader, LineRecord
from agent.providers.base import (
    Provider,
    TailReader,
    aggregate_observations,
    apply_state_change,
    make_observation,
    opaque_session_id,
    pet_state_for,
    project_basename,
    resets_at_to_rfc3339,
    session_cost_usd,
    seven_day_start_utc,
    sessions_wire,
    source_object,
    wire_limits,
)
from agent.state import LimitView, StateTimings, counts_from_states
from agent.store import Store, parse_rfc3339, rfc3339

# Status/sample counts only: never prompt text, paths, or tokens.
log = logging.getLogger("agent.providers.codex")
log.addHandler(logging.NullHandler())

PROVIDER_ID = "codex"
_WINDOW_KINDS = {300: ("five_hour", "5-hour"), 10080: ("weekly", "Weekly")}


def _payload(data: dict[str, Any]) -> dict[str, Any]:
    p = data.get("payload")
    return p if isinstance(p, dict) else data


def _as_int(value: Any) -> int:
    try:
        return max(0, int(value or 0))
    except (TypeError, ValueError):
        return 0


def _norm_totals(raw: Any) -> dict[str, int] | None:
    if not isinstance(raw, dict):
        return None
    fields = ("input_tokens", "cached_input_tokens", "output_tokens",
              "reasoning_output_tokens", "total_tokens")
    return {f: _as_int(raw.get(f)) for f in fields}


def _totals_equal(a: dict[str, int], b: dict[str, int]) -> bool:
    return all(a.get(k, 0) == b.get(k, 0) for k in set(a) | set(b))


def _diff_totals(prev: dict[str, int], cur: dict[str, int],
                 max_plausible: int) -> dict[str, int] | None:
    """Per-field cumulative diff; None when not plausible (reset / fork jump)."""
    diff: dict[str, int] = {}
    for key in set(prev) | set(cur):
        delta = cur.get(key, 0) - prev.get(key, 0)
        if delta < 0:
            return None  # counter reset
        diff[key] = delta
    if max(diff.values(), default=0) > max_plausible:
        return None  # implausible jump: inherited/forked history
    return diff


def _window_seconds(minutes: int) -> int | None:
    """Codex window duration from window_minutes; unknown -> None (never 0)."""
    return minutes * 60 if minutes > 0 else None


def _rate_window(kind: str, label: str, w: dict[str, Any],
                 minutes: int) -> dict[str, Any]:
    return {
        "kind": kind,
        "usedPercent": float(w.get("used_percent", w.get("usedPercent", 0.0)) or 0.0),
        # real codex emits resets_at as a numeric epoch; wire contract wants RFC3339
        "resetsAt": resets_at_to_rfc3339(w.get("resets_at", w.get("resetsAt"))),
        "label": label,
        "windowSeconds": _window_seconds(minutes),
    }


def _rate_windows_from(obj: Any) -> list[dict[str, Any]] | None:
    """Extract windows from a rate_limits-ish object (windows[] or primary/secondary)."""
    if not isinstance(obj, dict):
        return None
    windows: list[dict[str, Any]] = []
    raw_list = obj.get("windows")
    if isinstance(raw_list, list):
        for w in raw_list:
            if not isinstance(w, dict):
                continue
            minutes = _as_int(w.get("window_minutes") or w.get("windowMinutes"))
            kind, label = _WINDOW_KINDS.get(minutes, ("model_weekly", f"{minutes}m weekly"))
            windows.append(_rate_window(kind, label, w, minutes))
        return windows or None
    # primary/secondary shape (primary=5h, secondary=weekly when minutes absent)
    for key, fallback_minutes in (("primary", 300), ("secondary", 10080)):
        w = obj.get(key)
        if not isinstance(w, dict):
            continue
        minutes = _as_int(w.get("window_minutes") or w.get("windowMinutes") or fallback_minutes)
        kind, label = _WINDOW_KINDS.get(minutes, ("model_weekly", f"{minutes}m weekly"))
        windows.append(_rate_window(kind, label, w, minutes))
    if not windows and "window_minutes" in obj:
        minutes = _as_int(obj.get("window_minutes"))
        kind, label = _WINDOW_KINDS.get(minutes, ("model_weekly", f"{minutes}m weekly"))
        windows.append(_rate_window(kind, label, obj, minutes))
    return windows or None


class CodexProvider(Provider):
    id = PROVIDER_ID
    display_name = "Codex"
    logo_key = "logo_codex"
    pet_key = "pet_codex_gray"

    def __init__(self, cfg: Any = None,
                 watcher: FsWatcher | None = None) -> None:
        super().__init__(cfg)
        self._file_sessions: dict[str, str] = {}
        self._live_files: dict[str, None] = {}
        # Findings 1+4: one history index (versions + dirty queue) shared by
        # every reader of this provider, observed by the optional watcher.
        self.watcher = watcher
        self._history = HistoryIndex(watcher=watcher)

    @property
    def sessions_root(self) -> Path:
        return Path(self.cfg.codex_sessions_root)

    # -- live tails -------------------------------------------------------
    def _track_live_file(self, path: str) -> None:
        # ponytail: bounded tracked-tail set; raise the cap if churn exceeds it.
        self._live_files[path] = None
        while len(self._live_files) > 256:
            self._live_files.pop(next(iter(self._live_files)))

    def live_tail(self, store: Store, now: datetime) -> None:
        """Tail only already-tracked rollout files: no recursive discovery."""
        if not self._live_files:
            return
        reader = TailReader(store, max_files=self.cfg.ingest_max_files,
                            max_bytes=self.cfg.ingest_max_bytes,
                            index=self._history)

        def on_record(rec: LineRecord) -> None:
            self._apply_record(store, rec, now)

        with store.tx():
            reader.read_paths(list(self._live_files), on_record)

    # -- ingest -----------------------------------------------------------
    def ingest(self, store: Store, now: datetime) -> None:
        root = self.sessions_root
        reader = JsonlReader(store, max_files=self.cfg.ingest_max_files,
                             max_bytes=self.cfg.ingest_max_bytes,
                             index=self._history)

        def on_record(rec: LineRecord) -> None:
            self._apply_record(store, rec, now)

        if root.is_dir():
            with store.tx():
                reader.drain([root], on_record, pattern="**/rollout-*.jsonl")
                store.set_meta(f"{PROVIDER_ID}:local_log_last_attempt", rfc3339(now))
                store.set_meta(f"{PROVIDER_ID}:local_log_last_success", rfc3339(now))
                store.set_meta(f"{PROVIDER_ID}:local_log_error", None)
        else:
            with store.tx():
                store.set_meta(f"{PROVIDER_ID}:local_log_last_attempt", rfc3339(now))
                store.set_meta(f"{PROVIDER_ID}:local_log_error", "sessions directory not found")
        self._log_limits_path(store, root)

    def _log_limits_path(self, store: Store, root: Path) -> None:
        """G7: log the actual outcome of the Codex limits path.

        Codex limits have no HTTP fetch: they are the rate_limits samples the
        CLI writes into local rollout logs. Log what that path really produced
        (or why it could not) - never prompt text, paths, or tokens.
        """
        if not root.is_dir():
            log.warning("codex limits path: %s (local session log, no HTTP)",
                        "sessions directory not found")
            return
        rates = store.get_meta(f"{PROVIDER_ID}:rate_windows")
        if isinstance(rates, dict) and rates.get("windows"):
            log.info("codex limits path: %d window(s) as of %s (local session log, no HTTP)",
                     len(rates["windows"]), rates.get("observedAt"))
        else:
            log.info("codex limits path: no rate_limits samples in the local session log")

    # -- helpers ----------------------------------------------------------
    def _file_session(self, store: Store, rec: LineRecord) -> str | None:
        """Session id for this rollout file (meta event, line payload, or cached)."""
        data = rec.data
        payload = _payload(data)
        for candidate in (
            data.get("session_id"),
            payload.get("session_id"),
            payload.get("id") if data.get("type") == "session_meta" else None,
            payload.get("sessionId"),
        ):
            if isinstance(candidate, str) and candidate:
                return candidate
        cached = self._file_sessions.get(rec.path)
        if cached:
            return cached
        meta = store.get_meta(f"{PROVIDER_ID}:file_session:{rec.path}")
        if isinstance(meta, str) and meta:
            self._file_sessions[rec.path] = meta
            return meta
        return None

    def _remember_file_session(self, store: Store, path: str, sid: str) -> None:
        self._file_sessions[path] = sid
        store.set_meta(f"{PROVIDER_ID}:file_session:{path}", sid)

    def _maybe_store_rates(self, store: Store, windows: list[dict[str, Any]],
                           observed_at: str) -> None:
        """Retain the NEWEST rate sample regardless of which session produced it."""
        key = f"{PROVIDER_ID}:rate_windows"
        current = store.get_meta(key)
        if isinstance(current, dict):
            cur_ts = str(current.get("observedAt") or "")
            if cur_ts and observed_at < cur_ts:
                return  # older sample arriving later must not overwrite
        store.set_meta(key, {"observedAt": observed_at, "windows": windows})

    def _apply_record(self, store: Store, rec: LineRecord, now: datetime) -> None:
        self._track_live_file(rec.path)
        data = rec.data
        typ = data.get("type")
        payload = _payload(data)
        # codex CLI >= ~0.16x wraps events: {"type":"event_msg","payload":{"type":"token_count",...}}
        if typ == "event_msg" and isinstance(payload.get("type"), str):
            typ = payload["type"]
        ts = parse_rfc3339(data.get("timestamp")) or now
        ts_s = rfc3339(ts)
        suffix = hashlib.sha256(rec.raw).hexdigest()[:16]
        model_hint: str | None = None
        if isinstance(payload.get("model"), str) and payload["model"]:
            model_hint = payload["model"]

        if typ == "session_meta":
            sid = payload.get("id") or payload.get("session_id") or data.get("session_id")
            if isinstance(sid, str) and sid:
                self._remember_file_session(store, rec.path, sid)
                opaque = opaque_session_id(sid)
                apply_state_change(
                    store, provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                    new_state=None, ts=ts,
                    project=project_basename(payload.get("cwd")) or None,
                    dedup_suffix=suffix,
                )
                # session_meta is the session's real start time
                store.merge_session_fields(
                    provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                    fields={"started_at": ts_s, "last_activity_at": ts_s},
                )
            return

        sid = self._file_session(store, rec)
        if not sid:
            return
        opaque = opaque_session_id(sid)
        project = project_basename(payload.get("cwd")) or None

        if typ == "turn_context":
            apply_state_change(
                store, provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                new_state=None, ts=ts, project=project,
                model=model_hint, dedup_suffix=suffix,
            )
            return

        if typ == "task_started":
            apply_state_change(
                store, provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                new_state="working", ts=ts, project=project,
                model=model_hint, dedup_suffix=suffix,
            )
            # a task start opens the turn
            store.merge_session_fields(
                provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                fields={"last_activity_at": ts_s, "turn_started_at": ts_s},
            )
            return

        if typ == "task_complete":
            apply_state_change(
                store, provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                new_state="done", ts=ts, project=project, dedup_suffix=suffix,
            )
            # task completion closes the turn (duration derived from its start)
            store.merge_session_fields(
                provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
                fields={"last_activity_at": ts_s, "turn_ended_at": ts_s},
            )
            return

        if typ == "token_count":
            # usage lives under info.* (nested) or at top level (legacy shapes)
            info = payload.get("info") if isinstance(payload.get("info"), dict) else payload
            self._apply_usage(
                store, rec, sid, opaque, project, ts, ts_s,
                info.get("total_token_usage", payload.get("total_token_usage")),
                info.get("last_token_usage", payload.get("last_token_usage")),
                payload, suffix, model_hint,
            )
            return

        if typ == "token_usage_record":
            # newer CLI emits per-thread cumulative usage alongside token_count;
            # same baseline accounting so the pair bills each delta exactly once.
            self._apply_usage(
                store, rec, sid, opaque, project, ts, ts_s,
                payload.get("thread_token_usage"), payload.get("usage"),
                payload, suffix, model_hint,
            )
            return

        # rate_limits may ride on any event
        rates = payload.get("rate_limits")
        if rates is None and isinstance(payload.get("info"), dict):
            rates = payload["info"].get("rate_limits")
        windows = _rate_windows_from(rates)
        if windows:
            self._maybe_store_rates(store, windows, ts_s)

    def _apply_usage(self, store: Store, rec: LineRecord, sid: str, opaque: str,
                     project: str | None, ts: datetime, ts_s: str,
                     total_raw: Any, last_raw: Any, payload: dict[str, Any],
                     suffix: str, model_hint: str | None) -> None:
        total = _norm_totals(total_raw)
        last = _norm_totals(last_raw)
        if total is None and last is None:
            return

        baseline_key = f"{PROVIDER_ID}:baseline:{opaque}"
        stored = store.get_meta(baseline_key)
        baseline = stored.get("total") if isinstance(stored, dict) else None

        bill: dict[str, int] | None
        if not isinstance(baseline, dict):
            # First sighting: bill only this turn (last); inherited history is free.
            bill = last if last is not None else None
            seed = total if total is not None else last
            if seed is not None:
                store.set_meta(baseline_key, {"total": seed, "sessionId": sid})
        elif total is None:
            bill = None
        elif _totals_equal(baseline, total):
            bill = None  # repeated identical totals: no-op
        else:
            diff = _diff_totals(baseline, total, self.cfg.codex_max_plausible_tokens)
            if diff is None:
                bill = None  # reset / fork jump: re-baseline, never bill the jump
            else:
                bill = diff if any(diff.values()) else None
            store.set_meta(baseline_key, {"total": total, "sessionId": sid})

        model = model_hint or ""
        if not model:
            row = store.get_session(PROVIDER_ID, opaque)
            model = (row or {}).get("model") or ""

        if bill:
            cached = bill.get("cached_input_tokens", 0)
            # cached input is a SUBSET of input: split so nothing is double-billed
            input_total = bill.get("input_tokens", 0)
            non_cached = max(0, input_total - cached)
            obs = make_observation(
                provider=PROVIDER_ID,
                source_id="local_log",
                session_opaque=opaque,
                project=project or "",
                ts=ts,
                model=model,
                input_tokens=non_cached,
                cache_read_tokens=cached,
                cache_write_tokens=0,
                output_tokens=bill.get("output_tokens", 0),
                dedup_key=f"{PROVIDER_ID}|{opaque}|{suffix}",
            )
            store.add_observation(obs, merge="ignore")

        # rate windows often ride on token_count
        rates = payload.get("rate_limits")
        if rates is None and isinstance(payload.get("info"), dict):
            rates = payload["info"].get("rate_limits")
        windows = _rate_windows_from(rates)
        if windows:
            self._maybe_store_rates(store, windows, ts_s)

        apply_state_change(
            store, provider=PROVIDER_ID, opaque_id=opaque, source_id=sid,
            new_state="working", ts=ts, project=project,
            model=model_hint, dedup_suffix=suffix,
        )

        fields: dict[str, Any] = {}
        if last is not None:
            # prompt-side occupancy of the latest usage (input includes cached;
            # the next request's context is the prompt side, not the output)
            fields["last_activity_at"] = ts_s
            fields["context_used_tokens"] = _as_int(last.get("input_tokens"))
            fields["context_size_tokens"] = self.cfg.context_size_for(model)
        if bill:
            # session cost from deduplicated observations; unpriced stays null
            fields["last_activity_at"] = ts_s
            fields["cost_usd"] = session_cost_usd(
                store, PROVIDER_ID, opaque, self.cfg.price_table)
        if fields:
            store.merge_session_fields(
                provider=PROVIDER_ID, opaque_id=opaque, source_id=sid, fields=fields,
            )

    # -- snapshot ---------------------------------------------------------
    def snapshot(self, store: Store, now: datetime,
                 price_table: dict[str, dict[str, float]],
                 cfg: Any) -> dict[str, Any]:
        timings = StateTimings.from_config(cfg)
        budget = float(getattr(cfg, "freshness_budget_seconds", 900))

        rates_meta = store.get_meta(f"{PROVIDER_ID}:rate_windows")
        limit_wires: list[dict[str, Any]] = []
        observed_at: str | None = None
        if isinstance(rates_meta, dict):
            limit_wires = wire_limits(rates_meta.get("windows"), rfc3339(now))
            observed_at = rates_meta.get("observedAt")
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
        )
        counts = counts_from_states(states)
        pet = pet_state_for(store, PROVIDER_ID, now, timings, limit_views)

        last_success = store.get_meta(f"{PROVIDER_ID}:local_log_last_success")
        last_attempt = store.get_meta(f"{PROVIDER_ID}:local_log_last_attempt")
        local_error = store.get_meta(f"{PROVIDER_ID}:local_log_error")
        # Missing codex data: lastSuccessAt stays null (missing ≠ zero).
        #
        # G7: the usage source IS the local rate-limit samples. Its freshness
        # must reflect them (always-null lastSuccessAt made the source look
        # permanently stale, so the phone bar said "limits unavailable" even
        # with windows on the wire). When the data is missing or stale, carry
        # the exact reason (errorKind "unknown" blocks keyword mis-inference).
        rates_observed = (
            observed_at if isinstance(observed_at, str) and observed_at else None
        )
        rates_error: str | None = None
        rates_kind: str | None = None
        if rates_observed is None:
            if isinstance(local_error, str) and local_error:
                rates_error = f"no rate-limit data: {local_error}"
                rates_kind = "unknown"
        else:
            sample = parse_rfc3339(rates_observed)
            if sample is not None and (now - sample).total_seconds() > budget:
                rates_error = (
                    "rate limit data is stale - Codex last reported at "
                    + rates_observed
                )
                rates_kind = "unknown"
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
                last_success_at=rates_observed,
                last_attempt_at=(
                    rates_observed
                    or (last_attempt if isinstance(last_attempt, str) else None)
                ),
                now=now, budget_seconds=budget,
                error=rates_error,
                error_kind=rates_kind,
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
            # no non-secret plan metadata observed in Codex sources yet
            "planLabel": None,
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
