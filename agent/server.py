"""Loopback/LAN HTTP server: snapshot assembly, SSE hub, hooks, collection loop.

Locking rule: EventHub lock may wrap core.lock (subscribe), never the reverse.
Callers must release core.lock before hub.mark_dirty.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import queue
import re
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import threading
import time
import uuid
from collections import deque
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable
from urllib.parse import parse_qs, unquote, urlparse

from agent.config import REPO_ROOT, Config
from agent.providers.base import (
    Provider,
    apply_state_change,
    opaque_session_id,
    session_views,
)
from agent.state import (
    LimitView,
    SessionView,
    StateTimings,
    resolve_pet_state,
    resolve_session_state,
)
from agent.peers import PeerHub
from agent.store import Store, parse_rfc3339, rfc3339

log = logging.getLogger("agent.server")

SCHEMA_VERSION = 1
HEARTBEAT_SECONDS = 15.0
DEBOUNCE_SECONDS = 0.5
RING_SIZE = 100
DEFAULT_QUEUE_SIZE = 64
LOCK_FILENAME = "agent.lock"

# POST /v1/sessions/{opaqueId}/open (contract v1). Auth runs before route
# lookup on both listeners; the resolver runs OUTSIDE the store lock and is
# bounded by OPEN_TIMEOUT_SECONDS.
OPEN_TIMEOUT_SECONDS = 5.0
_OPEN_PATH_RE = re.compile(r"^/v1/sessions/(?P<id>[^/]+)/open$")
_OPEN_ID_RE = re.compile(r"^s-[0-9a-f]{8}$")  # opaque_session_id grammar
_OPEN_REASONS = frozenset(
    {"no_process", "ambiguous_window", "window_gone", "foreground_denied"})

# POST /v1/sessions/{opaqueId}/end (contract v1, C9). Same auth + guards as
# /open; the ender runs OUTSIDE the store lock and is bounded by
# END_TIMEOUT_SECONDS (grace 5 s + terminate fits inside it).
END_TIMEOUT_SECONDS = 15.0
_END_PATH_RE = re.compile(r"^/v1/sessions/(?P<id>[^/]+)/end$")
# Hub routing of a peer's session (`p~<peerName>~<id>`), hub only.
_PEER_ROUTE_RE = re.compile(
    r"^/v1/sessions/p~(?P<peer>[^~/]+)~(?P<id>[^/~]+)/(?P<action>open|end|new)$")

# POST /v1/sessions/{opaqueId}/new (contract v1): start a new Claude Code
# session at the session's own cwd with the fixed first prompt. Same auth and
# peer rules as /open; at most one per session per NEW_RATE_SECONDS.
NEW_RATE_SECONDS = 10.0
_NEW_PATH_RE = re.compile(r"^/v1/sessions/(?P<id>[^/]+)/new$")
_NEW_PROMPT = "hi"
_new_lock = threading.Lock()
_new_last: dict[str, float] = {}
_END_REASONS = frozenset(
    {"no_process", "ambiguous_window", "desktop_app_session", "host_process",
     "timeout"})
# Human sentences (bounded) for the failure body; the desktop case is the
# contract's required clear message. `no_process` is composed per request by
# _end_failure_message (it names the project, G1).
_END_MESSAGES = {
    "session_gone": "That session is no longer known to the agent.",
    "desktop_app_session": "Can't end desktop-app sessions from the dock.",
    "ambiguous_window": "More than one process matches that session; not ending anything.",
    "host_process": "Refusing to end a terminal host process.",
    "timeout": "The session did not end in time.",
}

def _end_failure_message(reason: str, project: str) -> str:
    """Bounded user sentence for an /end failure (full sentence on the wire)."""
    if reason == "no_process":
        who = str(project or "").strip() or "the session"
        return f"Couldn't match {who}'s process safely; end it on the PC"
    return _END_MESSAGES.get(reason, "")

def _new_session_argv(cwd: str) -> list[str] | None:
    """Argv that opens a visible terminal at `cwd` running `claude hi`.

    Windows Terminal when `wt.exe` is on PATH; otherwise cmd.exe. cmd reparses
    its command line, so a cwd with a quote or a cmd metacharacter is refused
    on that fallback path only (None).
    """
    wt = shutil.which("wt.exe")
    if wt:
        return [wt, "-d", cwd, "claude", _NEW_PROMPT]
    if any(ch in cwd for ch in '"&|<>^%'):
        return None
    return ["cmd.exe", "/c", "start", "", "/D", cwd,
            "cmd.exe", "/k", "claude", _NEW_PROMPT]


def _launch_detached(argv: list[str], cwd: str) -> None:
    """Start the terminal detached from the agent. Argument list, no shell."""
    flags = 0
    if sys.platform == "win32":
        flags = (subprocess.CREATE_NEW_PROCESS_GROUP  # type: ignore[attr-defined]
                 | subprocess.DETACHED_PROCESS)  # type: ignore[attr-defined]
    subprocess.Popen(argv, cwd=cwd, close_fds=True,
                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                     stderr=subprocess.DEVNULL, creationflags=flags)


def _wake() -> None:
    """Wake the PC display before /open or /new; a failure never fails the request."""
    try:
        from agent.window_focus import wake_display
        wake_display()
    except Exception:  # noqa: BLE001 - waking is best effort
        log.info("wake outcome=error")


def _new_rate_ok(raw_id: str, now: float) -> bool:
    """True (and records `now`) when this session has no /new in the last window."""
    with _new_lock:
        last = _new_last.get(raw_id)
        if last is not None and now - last < NEW_RATE_SECONDS:
            return False
        _new_last[raw_id] = now
        return True


def _other_sessions(store: Any, row: dict[str, Any]) -> list[dict[str, Any]]:
    """Same-cwd sibling sessions (excluding `row`) - safety input for /end (G1).

    The end resolver refuses a cwd-only match when any sibling on that cwd
    started newer than the session being ended.
    """
    cwd = str(row.get("cwd") or "")
    if not cwd:
        return []
    out: list[dict[str, Any]] = []
    for other in store.sessions_with_cwd(cwd):
        if (str(other.get("provider")) == str(row.get("provider"))
                and str(other.get("opaque_id")) == str(row.get("opaque_id"))):
            continue
        out.append({
            "opaqueId": str(other.get("opaque_id") or ""),
            "provider": str(other.get("provider") or ""),
            "startedAt": other.get("started_at"),
            "lastActivityAt": other.get("last_activity_at") or other.get("last_activity"),
        })
    return out

# Allowlisted hook metadata: everything else (prompt/transcript/tool payloads) is dropped.
HOOK_FIELDS = ("eventId", "sessionId", "project", "state", "occurredAt", "model", "providerId")
HOOK_STATES = frozenset({"working", "waiting", "idle", "done"})


class LanSetupError(RuntimeError):
    """LAN listener could not start; message is safe to print (no secrets/paths)."""


# ---------------------------------------------------------------------------
# small helpers
# ---------------------------------------------------------------------------

def is_loopback(host: str | None) -> bool:
    if not host:
        return False
    h = str(host).strip().lower()
    return h == "localhost" or h == "::1" or h.startswith("127.")


def detect_timezone(cfg: Any) -> str:
    tz = (getattr(cfg, "time_zone", "") or "").strip()
    if tz:
        return tz
    # ponytail: Windows tzname is a display name ("SE Asia Standard Time"),
    # not IANA; set config.timeZone for an exact IANA id.
    name = datetime.now().astimezone().tzname() or ""
    return name or "UTC"


def host_display_name() -> str:
    """PC short display name (contract `hostName`; open response `host`)."""
    return socket.gethostname() or "pc"

def detect_lan_address() -> str:
    """Best-effort LAN IPv4 of this PC (contract optional `lanAddress`).

    UDP-socket trick: connect() on a UDP socket sends no packets, the OS just
    picks the egress interface. Short timeout; "" on any failure - offline
    machines must not crash the snapshot path.
    """
    s = None
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(1.0)
        s.connect(("8.8.8.8", 53))
        return str(s.getsockname()[0])
    except Exception:
        return ""
    finally:
        if s is not None:
            try:
                s.close()
            except Exception:
                pass


def _stale_flag(last_success: Any, now: datetime, budget: float) -> bool:
    ts = parse_rfc3339(last_success) if isinstance(last_success, str) else None
    if ts is None:
        return True  # missing source is stale (missing != zero)
    return (now - ts).total_seconds() > budget


def notif_wire(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": row.get("id"),
        "providerId": row.get("provider_id"),
        "sessionId": row.get("session_id"),
        "project": row.get("project") or "",
        "kind": row.get("kind"),
        "occurredAt": row.get("occurred_at"),
    }


def build_providers(cfg: Config, *, demo: bool = False,
                    store: Store | None = None,
                    scenario: Any = None) -> list[Provider]:
    if demo:
        from agent.providers.demo import build_demo_providers
        return build_demo_providers(cfg, store=store, scenario=scenario)
    from agent.ingest import make_watcher
    # One filesystem observation shared by both providers; None (watcher-less
    # platform) falls back to per-tick stat sweeps at the same API.
    watcher = make_watcher()
    out: list[Provider] = []
    if cfg.provider_enabled("claude"):
        from agent.providers.claude import ClaudeProvider
        out.append(ClaudeProvider(cfg, watcher=watcher))
    if cfg.provider_enabled("codex"):
        from agent.providers.codex import CodexProvider
        out.append(CodexProvider(cfg, watcher=watcher))
    return out


# Token validity (the one rule, used everywhere): a configured token is a
# PLACEHOLDER when empty/whitespace, starting with REPLACE_, or equal to the
# value config.example.json ships for that key; TOO SHORT below 32 chars.
# Never log or print token material - lengths/hashes only.
MIN_TOKEN_LEN = 32
EXAMPLE_PAIRING_TOKEN = "REPLACE_WITH_PAIRING_TOKEN"
EXAMPLE_LAN_TOKEN = "REPLACE_WITH_LAN_TOKEN"


def token_problem(token: str | None, example: str = "") -> str | None:
    """"placeholder" | "short" | None. No token material ever leaves here."""
    t = str(token or "").strip()
    if (not t or t.startswith("REPLACE_")
            or t in (EXAMPLE_PAIRING_TOKEN, EXAMPLE_LAN_TOKEN)
            or (example and t == example)):
        return "placeholder"
    if len(t) < MIN_TOKEN_LEN:
        return "short"
    return None


def resolve_loopback_token(cfg: Config, store: Store | None = None) -> str:
    token = str(cfg.get("pairingToken") or "")
    if token_problem(token, EXAMPLE_PAIRING_TOKEN) != "placeholder":
        return token
    if store is not None:
        saved = store.get_meta("auth:token")
        if isinstance(saved, str) and saved:
            return saved
        token = secrets.token_urlsafe(32)
        store.set_meta("auth:token", token)
        return token
    return secrets.token_urlsafe(32)


def resolve_lan_token(cfg: Config, store: Store | None = None) -> str:  # noqa: ARG001
    """Effective CONFIGURED LAN token: lan.token, else pairingToken.

    Store fallback deliberately removed: the phone is provisioned with the
    configured value only, so a store-generated token must never satisfy the
    LAN check (it would open the listener with a secret the phone lacks).
    """
    token = str(cfg.get("lan.token") or "")
    if token.strip():
        return token
    return str(cfg.get("pairingToken") or "")


def auth_ok(authorization: str | None, expected: str) -> bool:
    if not authorization or not expected:
        return False
    if not authorization.startswith("Bearer "):
        return False
    return secrets.compare_digest(authorization[7:].strip(), expected)


# ---------------------------------------------------------------------------
# core: snapshot assembly + change detection
# ---------------------------------------------------------------------------

class AgentCore:
    """Owns store/providers/streamId/revision; assembles contract snapshots."""

    def __init__(self, cfg: Config, store: Store, providers: list[Provider], *,
                 stream_id: str | None = None, started: datetime | None = None,
                 absorb_history: bool = True, demo: bool = False,
                 demo_host: str | None = None) -> None:
        self.cfg = cfg
        self.demo_host = demo_host or "MY-PC"
        self.store = store
        self.providers = list(providers)
        self.stream_id = stream_id or str(uuid.uuid4())
        self.started = started or datetime.now(timezone.utc)
        self.demo = demo
        self.lock = threading.RLock()
        self._published: set[str] = set()
        self._fp = ""
        # Idle-CPU gating (finding 4): row-derived work runs only when the
        # store's CONTENT revision moves -- polling metadata (attempt stamps,
        # reader offsets, the revision counter itself) never invalidates
        # cached transition/fingerprint/token-aggregation work -- and the
        # time-dependent parts only change at tracked lease/hold/stale
        # crossings, so an unchanged detect is O(1).
        self._fp_static: str | None = None
        self._fp_rev = -1
        self._fp_rows: list[tuple[str, dict[str, Any]]] = []
        self._fp_cache: str | None = None
        self._fp_next: datetime | None = None
        self._harvest_rev = -1
        with self.lock:
            if self.store.get_meta("revision") is None:
                self.store.set_meta("revision", 1)
            if absorb_history:
                # Missing notifications for old transitions are created silently
                # so a daemon restart never re-broadcasts history.
                self._harvest_locked()
                self._published = {n["id"] for n in self.store.notifications(limit=200)}
            self._fp = self._fingerprint_locked(self.started)

    # -- revision ---------------------------------------------------------
    def revision(self) -> int:
        with self.lock:
            return int(self.store.get_meta("revision") or 1)

    def _bump_locked(self) -> int:
        cur = int(self.store.get_meta("revision") or 1) + 1
        self.store.set_meta("revision", cur)
        return cur

    # -- notifications ----------------------------------------------------
    def _harvest_locked(self) -> list[dict[str, Any]]:
        """Transitions -> notifications (deduped); diff all ids vs published set.

        Demo transitions ride the same pipeline under the real provider ids;
        history (including seeded demo transitions) is absorbed silently by
        __init__, so only live transitions are ever returned here. With no
        content write since the last harvest nothing can be new (transitions
        and notifications are content-derived), so the queries are skipped.
        """
        rev = self.store.content_rev
        if rev == self._harvest_rev:
            return []
        for t in self.store.list_transitions(limit=200):
            if t.get("to_state") not in ("waiting", "done"):
                continue
            kind = "waiting" if t["to_state"] == "waiting" else "finished"
            nid = "n-" + hashlib.sha256(
                ("tr|" + str(t.get("dedup_key"))).encode("utf-8")
            ).hexdigest()[:16]
            if nid in self._published:
                continue  # already harvested: skip get_session + insert round-trip
            sess = self.store.get_session(str(t["provider"]), str(t["opaque_id"])) or {}
            created = self.store.add_notification(
                id=nid, provider_id=str(t["provider"]),
                session_id=str(t["opaque_id"]),
                project=str(sess.get("project") or ""), kind=kind,
                occurred_at=str(t["at_utc"]),
            )
            if created:
                log.info("transition->notification kind=%s provider=%s",
                         kind, t["provider"])
        rows = self.store.notifications(limit=200)
        new = [notif_wire(n) for n in rows if n["id"] not in self._published]
        self._published.update(n["id"] for n in rows)
        self._harvest_rev = self.store.content_rev  # after the inserts above
        return new

    # -- fingerprint ------------------------------------------------------
    def _freshness_parts_locked(self, provider_id: str, now: datetime,
                                budget: float) -> list[str]:
        """(stale, error) per source: crosses publish, raw stamps never do."""
        out: list[str] = []
        success = self.store.get_meta(f"{provider_id}:local_log_last_success")
        err = self.store.get_meta(f"{provider_id}:local_log_error")
        out.append(f"{provider_id}|local|{int(_stale_flag(success, now, budget))}"
                   f"|{err if isinstance(err, str) else ''}")
        observed: Any = None
        for key in (f"{provider_id}:limits", f"{provider_id}:rate_windows"):
            meta = self.store.get_meta(key)
            if isinstance(meta, dict):
                observed = meta.get("observedAt")
                break
        rerr = self.store.get_meta(f"{provider_id}:limits_error")
        out.append(f"{provider_id}|remote|{int(_stale_flag(observed, now, budget))}"
                   f"|{rerr if isinstance(rerr, str) else ''}")
        return out

    def _fingerprint_static_locked(self) -> list[str]:
        """Row-derived fingerprint parts (populations, notifications, token
        sums, raw session fields, limit windows): change only on writes."""
        parts: list[str] = [str(self.store.observation_count())]
        parts.extend(str(n["id"]) for n in self.store.notifications(limit=200))
        for p in self.providers:
            totals = self.store.session_token_totals(p.id)
            for opaque in sorted(totals):
                parts.append(f"{p.id}|tok|{opaque}|{totals[opaque]}")
            for row in self.store.list_sessions(p.id, limit=100):
                parts.append(
                    f"{row['provider']}|{row['opaque_id']}|{row['state']}"
                    f"|{row.get('tool_name') or ''}|{row.get('tool_target') or ''}"
                    f"|{row.get('project') or ''}|{row.get('model') or ''}"
                    f"|{row.get('ended_at') or ''}|{row.get('title') or ''}")
            for key in (f"{p.id}:limits", f"{p.id}:rate_windows"):
                meta = self.store.get_meta(key)
                if isinstance(meta, dict) and meta.get("windows") is not None:
                    parts.append(json.dumps(meta.get("windows"), sort_keys=True, default=str))
                    break
        return parts

    def _next_crossing_locked(self, now: datetime) -> datetime | None:
        """Earliest future instant a time-driven fingerprint part can flip.

        Tracked crossings: the per-session resolve boundaries (work lease /
        done hold / sleep window) and the freshness stale flags. Crossing
        exactly once publishes each time-driven transition exactly once.
        """
        timings = StateTimings.from_config(self.cfg)
        budget = float(getattr(self.cfg, "freshness_budget_seconds", 900))
        candidates: list[datetime] = []
        for _pid, row in self._fp_rows:
            view = SessionView.from_row(row)
            resolved = resolve_session_state(view, now, timings)
            limit = (
                timings.done_hold_seconds if resolved == "done"
                else timings.sleep_seconds if resolved == "waiting"
                else timings.work_lease_seconds if resolved == "working"
                else None
            )
            if limit is not None:
                crossing = view.last_activity + timedelta(seconds=limit)
                if crossing > now:
                    candidates.append(crossing)
        for p in self.providers:
            stamps: list[Any] = [self.store.get_meta(f"{p.id}:local_log_last_success")]
            for key in (f"{p.id}:limits", f"{p.id}:rate_windows"):
                meta = self.store.get_meta(key)
                if isinstance(meta, dict):
                    stamps.append(meta.get("observedAt"))
            for stamp in stamps:
                ts = parse_rfc3339(stamp) if isinstance(stamp, str) else None
                if ts is None:
                    continue  # already stale (or unknown): no future flip
                crossing = ts + timedelta(seconds=budget)
                if crossing > now:
                    candidates.append(crossing)
        return min(candidates) if candidates else None

    def _fingerprint_locked(self, now: datetime | None = None) -> str:
        """Content-only change detection.

        Includes: populations, notifications, raw+resolved session state, tool
        name/target (same-state tool changes), per-session token sums (revised
        usage), limit windows, freshness (stale flag + error). Excludes:
        snapshot assembly time, raw freshness stamps, and interpolated
        countdowns: those drift every tick without being changes.

        Split for idle cost: the row-derived parts are cached until the
        store's CONTENT revision moves (polling metadata never invalidates
        them), and the time-dependent parts (resolved state under the work
        lease / done hold, freshness stale flags) only change at the tracked
        crossings -- between crossings an unchanged poll returns the cached
        fingerprint without walking a single row.
        """
        now = now or datetime.now(timezone.utc)
        rev = self.store.content_rev
        if (self._fp_cache is not None and rev == self._fp_rev
                and (self._fp_next is None or now < self._fp_next)):
            return self._fp_cache
        if self._fp_static is None or rev != self._fp_rev:
            self._fp_rev = rev
            self._fp_static = "\x1f".join(self._fingerprint_static_locked())
            self._fp_rows = [(p.id, r) for p in self.providers
                             for r in self.store.list_sessions(p.id, limit=100)]
        timings = StateTimings.from_config(self.cfg)
        budget = float(getattr(self.cfg, "freshness_budget_seconds", 900))
        dyn: list[str] = []
        for pid, row in self._fp_rows:
            resolved = resolve_session_state(SessionView.from_row(row), now, timings)
            dyn.append(f"{pid}|{row['opaque_id']}|{resolved}")
        for p in self.providers:
            dyn.extend(self._freshness_parts_locked(p.id, now, budget))
        self._fp_cache = self._fp_static + "\x1fdyn\x1f" + "\x1f".join(dyn)
        self._fp_next = self._next_crossing_locked(now)
        return self._fp_cache

    def next_transition_at(self, now: datetime | None = None) -> datetime | None:
        """Next lease/hold/stale crossing (or None: nothing time-driven)."""
        with self.lock:
            self._fingerprint_locked(now or datetime.now(timezone.utc))
            return self._fp_next

    def detect_changes(self, now: datetime | None = None) -> tuple[list[dict[str, Any]], bool]:
        """Harvest + fingerprint; bump revision eagerly when anything changed."""
        with self.lock:
            new = self._harvest_locked()
            fp = self._fingerprint_locked(now)
            changed = bool(new) or fp != self._fp
            if changed:
                self._fp = fp
                self._bump_locked()
            return new, changed

    # -- snapshot ---------------------------------------------------------
    def assemble(self, now: datetime | None = None) -> dict[str, Any]:
        now = now or datetime.now(timezone.utc)
        if self.demo:
            # Demo screenshots must not leak machine specifics (repo rule):
            # neutral host name and RFC1918 example address, never the real PC.
            host_name = self.demo_host
            lan_address = "192.168.1.50"
        else:
            host_name = host_display_name()
            lan_address = detect_lan_address()
        with self.lock:
            rev = int(self.store.get_meta("revision") or 1)
            wires = [p.snapshot(self.store, now, self.cfg.price_table, self.cfg)
                     for p in self.providers]
            counts = {"running": 0, "waiting": 0, "idle": 0}
            for w in wires:
                c = w.get("counts") or {}
                for k in counts:
                    counts[k] += int(c.get(k, 0) or 0)
            if len(wires) == 1:
                # Single provider: reuse its (possibly demo-compressed) pet state.
                pet = str(wires[0].get("petState") or "idle")
            else:
                views = []
                limit_views: list[LimitView] = []
                timings = StateTimings.from_config(self.cfg)
                for w in wires:
                    views.extend(session_views(self.store, str(w["id"])))
                    for lw in w.get("limits") or []:
                        limit_views.append(LimitView(
                            kind=str(lw.get("kind", "five_hour")),
                            used_percent=float(lw.get("usedPercent", 0.0)),
                            label=str(lw.get("label", "")),
                            resets_at=lw.get("resetsAt"),
                        ))
                pet = resolve_pet_state(views, limit_views, now, timings,
                                        agent_started=self.started)
            notifs = [notif_wire(n) for n in self.store.notifications(limit=20)]
            body: dict[str, Any] = {
                "schemaVersion": SCHEMA_VERSION,
                "streamId": self.stream_id,
                "revision": rev,
                "observedAt": rfc3339(now),
                "timeZone": detect_timezone(self.cfg),
                "hostName": host_name,
                "providers": wires,
                "counts": counts,
                "petState": pet,
                "notifications": notifs,
            }
            if self.demo:
                # G25: demo snapshots are marked so the app never caches them.
                body["demo"] = True
            if lan_address:
                # G24 DHCP: the phone learns the PC's LAN IPv4 from this
                # optional field; omitted when undetectable (offline PC).
                body["lanAddress"] = lan_address
            return body

    # -- hooks ------------------------------------------------------------
    def process_hook(self, data: Any, *, remote: str) -> tuple[int, dict[str, Any]]:
        """Allowlisted metadata only; same transition pipeline as ingest."""
        if not is_loopback(remote):
            return 403, {"error": "forbidden"}
        if not isinstance(data, dict):
            return 400, {"error": "bad_request", "message": "body must be a JSON object"}
        payload = {k: data[k] for k in HOOK_FIELDS if k in data}
        sid = payload.get("sessionId")
        state = payload.get("state")
        if not isinstance(sid, str) or not sid:
            return 400, {"error": "bad_request", "message": "sessionId required"}
        if state not in HOOK_STATES:
            return 400, {"error": "bad_request",
                         "message": "state must be working|waiting|idle|done"}
        provider = payload.get("providerId")
        provider = provider if isinstance(provider, str) and provider else "claude"
        event_id = payload.get("eventId")
        suffix = (
            hashlib.sha256(str(event_id).encode("utf-8")).hexdigest()[:16]
            if isinstance(event_id, str) and event_id else "hook"
        )
        occurred = payload.get("occurredAt")
        ts = parse_rfc3339(occurred) if isinstance(occurred, str) else None
        ts = ts or datetime.now(timezone.utc)
        project = payload.get("project") if isinstance(payload.get("project"), str) else None
        model = payload.get("model") if isinstance(payload.get("model"), str) else None
        opaque = opaque_session_id(sid)
        with self.lock:
            apply_state_change(
                self.store, provider=provider, opaque_id=opaque, source_id=sid,
                new_state=str(state), ts=ts, project=project, model=model,
                pending_tools=None, dedup_suffix=suffix,
            )
        return 200, {"ok": True}


# ---------------------------------------------------------------------------
# SSE hub
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class _Event:
    rev: int
    kind: str  # snapshot | notification | heartbeat
    data: dict[str, Any]


class _Client:
    def __init__(self, maxsize: int) -> None:
        self.queue: queue.Queue = queue.Queue(maxsize=maxsize)
        self.dropped = False


class EventHub:
    """Bounded per-client queues + ~100-event replay ring; never blocks collection."""

    def __init__(self, core: AgentCore, *, debounce: float = DEBOUNCE_SECONDS,
                 queue_size: int = DEFAULT_QUEUE_SIZE, ring_size: int = RING_SIZE,
                 flusher: bool = True,
                 view: Callable[[], dict[str, Any]] | None = None,
                 revision: Callable[[], int] | None = None) -> None:
        self.core = core
        # What the phone sees: the local snapshot, or the hub's merged one.
        self._view = view if view is not None else core.assemble
        self._revision = revision if revision is not None else core.revision
        self.debounce = debounce
        self.queue_size = queue_size
        self._lock = threading.Lock()
        self._ring: deque[_Event] = deque(maxlen=ring_size)
        self._clients: set[_Client] = set()
        self._pending: list[dict[str, Any]] = []
        self._dirty_since: float | None = None
        self._stop = threading.Event()
        self._flusher_thread: threading.Thread | None = None
        if flusher:
            self._flusher_thread = threading.Thread(
                target=self._flush_loop, name="sse-flush", daemon=True)
            self._flusher_thread.start()

    # -- change feed ------------------------------------------------------
    def mark_dirty(self, notifications: list[dict[str, Any]] | None = None) -> None:
        with self._lock:
            if notifications:
                self._pending.extend(notifications)
            if self._dirty_since is None:
                self._dirty_since = time.monotonic()

    def _flush_loop(self) -> None:
        while not self._stop.wait(0.05):
            self.maybe_flush()

    def maybe_flush(self) -> None:
        """Debounced broadcast: pending notifications + one snapshot event.

        Notification events carry `emittedAt` (additive) so the phone harness
        can correlate the event id with the real emission time for latency
        measurement; snapshot events use `observedAt` for the same purpose.
        """
        with self._lock:
            if self._dirty_since is None:
                return
            if time.monotonic() - self._dirty_since < self.debounce:
                return
            pending = self._pending
            self._pending = []
            self._dirty_since = None
        snap = self._view()  # core.lock outside hub.lock
        rev = int(snap["revision"])
        emitted_at = rfc3339(datetime.now(timezone.utc))
        events = [_Event(rev, "notification", {**n, "emittedAt": emitted_at})
                  for n in pending]
        snapshot_ev = _Event(rev, "snapshot", snap)
        events.append(snapshot_ev)
        with self._lock:
            for ev in events:
                self._ring.append(ev)
                for client in list(self._clients):
                    try:
                        client.queue.put_nowait(ev)
                    except queue.Full:
                        self._rebaseline_locked(client, snapshot_ev)

    def _rebaseline_locked(self, client: _Client, snapshot_ev: _Event) -> None:
        try:
            while True:
                client.queue.get_nowait()
        except queue.Empty:
            pass
        try:
            client.queue.put_nowait(snapshot_ev)
        except queue.Full:  # pragma: no cover - queue was just emptied
            client.dropped = True
            try:
                client.queue.put_nowait(None)
            except queue.Full:
                pass

    # -- clients ----------------------------------------------------------
    def current_revision(self) -> int:
        return int(self._revision())

    def subscribe(self, last_event_id: str | None) -> _Client:
        client = _Client(self.queue_size)
        snap = self._view()
        baseline = _Event(int(snap["revision"]), "snapshot", snap)
        resume: list[_Event] = []
        with self._lock:
            if last_event_id is None:
                pass  # initial snapshot only
            else:
                try:
                    cursor = int(str(last_event_id).strip())
                except (TypeError, ValueError):
                    cursor = None
                if cursor is not None and cursor <= baseline.rev:
                    gap = False
                    if self._ring:
                        oldest = self._ring[0].rev
                        gap = cursor < oldest - 1
                    if not gap:
                        resume = [ev for ev in self._ring if ev.rev > cursor]
                if not resume:
                    # Cannot resume (too old / lost state / fresh cursor) -> baseline.
                    pass
            for ev in resume:
                try:
                    client.queue.put_nowait(ev)
                except queue.Full:  # pragma: no cover - fresh empty queue
                    break
            if not resume:
                try:
                    client.queue.put_nowait(baseline)
                except queue.Full:  # pragma: no cover
                    client.dropped = True
            self._clients.add(client)
        return client

    def unsubscribe(self, client: _Client) -> None:
        with self._lock:
            self._clients.discard(client)

    @property
    def client_count(self) -> int:
        with self._lock:
            return len(self._clients)

    def stop(self) -> None:
        self._stop.set()
        if self._flusher_thread is not None:
            self._flusher_thread.join(timeout=2.0)


# ---------------------------------------------------------------------------
# HTTP handler
# ---------------------------------------------------------------------------

def _run_resolver_bounded(resolver: Callable[[dict[str, Any]], Any],
                          fields: dict[str, Any], timeout: float) -> Any:
    """Run the window resolver on a worker thread; never block past `timeout`."""
    box: list[Any] = []

    def run() -> None:
        try:
            box.append(("ok", resolver(fields)))
        except Exception as exc:  # noqa: BLE001 - surfaced to the caller
            box.append(("err", exc))

    worker = threading.Thread(target=run, name="open-resolver", daemon=True)
    worker.start()
    worker.join(timeout)
    if worker.is_alive() or not box:
        raise TimeoutError("resolver timed out")
    kind, value = box[0]
    if kind == "err":
        raise value
    return value


def make_handler(core: AgentCore, hub: EventHub, *, token: str,
                 lan_only: bool = False,
                 resolver: Callable[[dict[str, Any]], Any] | None = None,
                 open_timeout: float = OPEN_TIMEOUT_SECONDS,
                 ender: Callable[[dict[str, Any]], Any] | None = None,
                 end_timeout: float = END_TIMEOUT_SECONDS,
                 peers: PeerHub | None = None) -> type[BaseHTTPRequestHandler]:
    """Factory: token auth on every request (before route lookup on both
    listeners); the LAN variant serves GET + POST /v1/sessions/{id}/{open,end,new}
    only. With `peers` (hub) the default snapshot is the merged view and
    `p~` ids are forwarded; `?scope=local` always answers this PC only."""

    class Handler(BaseHTTPRequestHandler):
        server_version = "XiNhan/1.0"
        sys_version = ""

        # -- logging: method/path/status only, never headers/tokens -------
        def log_message(self, format: str, *args: Any) -> None:
            # self.path/self.command are missing on unparsed/malformed requests.
            raw_path = getattr(self, "path", "") or ""
            path = urlparse(raw_path).path or "-"
            command = getattr(self, "command", None) or "?"
            log.info("%s %s %s", command, path, format % args)

        def handle_one_request(self) -> None:
            try:
                super().handle_one_request()
            except Exception:  # never dump request headers
                log.exception("request failed method=%s", self.command or "?")

        # -- helpers ------------------------------------------------------
        def _send_json(self, code: int, payload: dict[str, Any]) -> None:
            body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass

        def _authorized(self) -> bool:
            return auth_ok(self.headers.get("Authorization"), token)

        def _require_auth(self) -> bool:
            if self._authorized():
                return True
            self._send_json(401, {"error": "unauthorized"})
            return False

        def _write_sse(self, event: str, data: dict[str, Any], rev: int) -> None:
            line = (
                f"id: {rev}\nevent: {event}\n"
                f"data: {json.dumps(data, separators=(',', ':'))}\n\n"
            )
            self.wfile.write(line.encode("utf-8"))

        def _body_present(self) -> bool:
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                return False
            return length > 0

        # -- routes -------------------------------------------------------
        def do_GET(self) -> None:  # noqa: N802
            parsed = urlparse(self.path)
            path = unquote(parsed.path)  # clients may percent-encode "~" in p~ ids
            if not self._require_auth():
                return
            if path == "/v1/snapshot":
                local_only = (parse_qs(parsed.query).get("scope") or [""])[-1] == "local"
                snap = core.assemble()
                if peers is not None and not local_only:
                    snap = peers.view(snap)
                self._send_json(200, snap)
            elif path == "/v1/events":
                self._handle_events()
            elif (_OPEN_PATH_RE.match(path) or _END_PATH_RE.match(path)
                  or _NEW_PATH_RE.match(path)):
                self._send_json(405, {"error": "method_not_allowed"})
            else:
                self._send_json(404, {"error": "not_found"})

        def do_POST(self) -> None:  # noqa: N802
            path = unquote(urlparse(self.path).path)
            if path == "/v1/hooks/claude" and not lan_only:
                # Loopback check before auth so non-loopback cannot probe tokens.
                remote = self.client_address[0] if self.client_address else ""
                if not is_loopback(remote):
                    self._send_json(403, {"error": "forbidden"})
                    return
                if not self._require_auth():
                    return
                self._handle_hook(remote)
                return
            # Auth BEFORE route lookup on both listeners (USB loopback + LAN).
            if not self._require_auth():
                return
            m = _PEER_ROUTE_RE.match(path)
            if m and peers is not None:
                self._handle_peer_route(m.group("peer"), m.group("id"),
                                        m.group("action"))
                return
            m = _OPEN_PATH_RE.match(path)
            if m:
                self._handle_open(m.group("id"))
                return
            m = _END_PATH_RE.match(path)
            if m:
                self._handle_end(m.group("id"))
                return
            m = _NEW_PATH_RE.match(path)
            if m:
                self._handle_new(m.group("id"))
                return
            if path in ("/v1/snapshot", "/v1/events", "/v1/hooks/claude"):
                self._send_json(405, {"error": "method_not_allowed"})
            else:
                self._send_json(404, {"error": "not_found"})

        def do_PUT(self) -> None:  # noqa: N802
            self._wrong_method()

        def do_DELETE(self) -> None:  # noqa: N802
            self._wrong_method()

        def do_PATCH(self) -> None:  # noqa: N802
            self._wrong_method()

        def _wrong_method(self) -> None:
            if not self._require_auth():
                return
            path = urlparse(self.path).path
            known = (path in ("/v1/snapshot", "/v1/events", "/v1/hooks/claude")
                     or _OPEN_PATH_RE.match(path)
                     or _END_PATH_RE.match(path)
                     or _NEW_PATH_RE.match(path))
            code = 405 if known else 404
            key = "method_not_allowed" if known else "not_found"
            self._send_json(code, {"error": key})

        # -- open on PC ---------------------------------------------------
        def _handle_open(self, raw_id: str) -> None:
            """POST /v1/sessions/{opaqueId}/open (empty body, contract v1).

            Lookup under the store lock, COPY the fields, release the lock,
            then resolve/focus. Demo answers before any Windows API call.
            """
            if not _OPEN_ID_RE.match(raw_id):
                log.info("open id=- host_type=- outcome=not_found")
                self._send_json(404, {"focused": False, "reason": "session_gone"})
                return
            if self._body_present():
                self._send_json(400, {"error": "bad_request",
                                      "message": "body must be empty"})
                return
            with core.lock:
                row = core.store.get_session("claude", raw_id)
                fields = None if row is None else {
                    "opaqueId": raw_id,
                    "sourceId": str(row.get("source_id") or ""),
                    "cwd": str(row.get("cwd") or ""),
                }
            if fields is None:
                log.info("open id=%s host_type=- outcome=not_found", raw_id)
                self._send_json(404, {"focused": False, "reason": "session_gone"})
                return
            if core.demo:
                # Contract demo body; never touches a Windows API.
                log.info("open id=%s host_type=- outcome=demo", raw_id)
                self._send_json(200, {"demo": True, "focused": False})
                return
            _wake()
            if resolver is None:
                from agent.window_focus import focus_session_window
                fn: Callable[[dict[str, Any]], Any] = focus_session_window
            else:
                fn = resolver
            try:
                result = _run_resolver_bounded(fn, fields, open_timeout)
            except TimeoutError:
                log.info("open id=%s host_type=- outcome=timeout", raw_id)
                self._send_json(503, {"focused": False, "reason": "timeout"})
                return
            except Exception:
                log.info("open id=%s host_type=- outcome=error", raw_id)
                self._send_json(500, {"error": "internal"})
                return
            host_type = str(getattr(result, "host", "") or "-")
            if getattr(result, "focused", False):
                log.info("open id=%s host_type=%s outcome=focused",
                         raw_id, host_type)
                self._send_json(200, {
                    "focused": True,
                    "host": host_display_name(),
                    "windowTitle": str(getattr(result, "window_title", "") or ""),
                    "demo": False,
                })
                return
            reason = str(getattr(result, "reason", "") or "")
            if reason not in _OPEN_REASONS:
                reason = "no_process"
            log.info("open id=%s host_type=%s outcome=%s", raw_id, host_type, reason)
            self._send_json(409, {"focused": False, "reason": reason})

        # -- new session on PC --------------------------------------------
        def _handle_new(self, raw_id: str) -> None:
            """POST /v1/sessions/{opaqueId}/new (empty body, contract v1).

            Uses ONLY the server-known cwd of the session: no path, command or
            prompt comes from the request. Launches Claude Code detached in a
            new visible terminal with the fixed prompt.
            """
            if not _OPEN_ID_RE.match(raw_id):
                log.info("new id=- outcome=not_found")
                self._send_json(404, {"started": False, "reason": "session_gone"})
                return
            if self._body_present():
                self._send_json(400, {"error": "bad_request",
                                      "message": "body must be empty"})
                return
            with core.lock:
                row = core.store.get_session("claude", raw_id)
                fields = None if row is None else {
                    "cwd": str(row.get("cwd") or ""),
                    "project": str(row.get("project") or ""),
                }
            if fields is None:
                log.info("new id=%s outcome=not_found", raw_id)
                self._send_json(404, {"started": False, "reason": "session_gone"})
                return
            if core.demo:
                log.info("new id=%s outcome=demo", raw_id)
                self._send_json(200, {"demo": True, "started": False})
                return
            if not _new_rate_ok(raw_id, time.monotonic()):
                log.info("new id=%s outcome=too_soon", raw_id)
                self._send_json(409, {"started": False, "reason": "too_soon"})
                return
            _wake()
            cwd = fields["cwd"]
            if not cwd or not os.path.isdir(cwd):
                log.info("new id=%s outcome=no_folder", raw_id)
                self._send_json(409, {"started": False, "reason": "no_folder"})
                return
            if shutil.which("claude") is None:
                log.info("new id=%s outcome=no_claude", raw_id)
                self._send_json(409, {"started": False, "reason": "no_claude"})
                return
            argv = _new_session_argv(cwd)
            if argv is None:
                log.info("new id=%s outcome=no_folder", raw_id)
                self._send_json(409, {"started": False, "reason": "no_folder"})
                return
            try:
                _launch_detached(argv, cwd)
            except Exception:
                log.info("new id=%s outcome=error", raw_id)
                self._send_json(500, {"error": "internal"})
                return
            log.info("new id=%s outcome=started", raw_id)
            self._send_json(200, {"started": True, "project": fields["project"]})

        # -- end on PC ----------------------------------------------------
        def _detect_and_publish(self) -> None:
            new, changed = core.detect_changes()
            if changed:
                hub.mark_dirty(new)

        def _handle_end(self, raw_id: str) -> None:
            """POST /v1/sessions/{opaqueId}/end (empty body, contract v1, C9).

            Ends ONLY the Claude Code process the /open resolver would focus
            (the ender runs outside the store lock, bounded). Success marks the
            session ended in the store so it drops off the wire for good (G4).
            The ender gets the session's start/activity stamps, the work lease
            and its same-cwd siblings so /end can refuse unsafe matches (G1);
            a `mark_ended` failure drops a dead session from the list without
            killing anything. Demo answers without touching any process and
            drops the session from the demo list.
            """
            if not _OPEN_ID_RE.match(raw_id):
                log.info("end id=- host_type=- outcome=not_found")
                self._send_json(404, {"ended": False, "reason": "session_gone",
                                      "message": _END_MESSAGES["session_gone"]})
                return
            if self._body_present():
                self._send_json(400, {"error": "bad_request",
                                      "message": "body must be empty"})
                return
            with core.lock:
                row = core.store.get_session("claude", raw_id)
                fields = None if row is None else {
                    "opaqueId": raw_id,
                    "sourceId": str(row.get("source_id") or ""),
                    "cwd": str(row.get("cwd") or ""),
                    "startedAt": row.get("started_at"),
                    "lastActivityAt": (row.get("last_activity_at")
                                       or row.get("last_activity")),
                    "workLeaseSeconds": float(core.cfg.work_lease_seconds),
                    "otherSessions": _other_sessions(core.store, row),
                }
                project = str(row.get("project") or "") if row is not None else ""
            if fields is None:
                log.info("end id=%s host_type=- outcome=not_found", raw_id)
                self._send_json(404, {"ended": False, "reason": "session_gone",
                                      "message": _END_MESSAGES["session_gone"]})
                return
            if core.demo:
                # Contract demo body; never touches any process.
                with core.lock:
                    core.store.mark_session_ended("claude", raw_id)
                    for p in core.providers:
                        hook = getattr(p, "on_session_ended", None)
                        if callable(hook):
                            hook(fields["sourceId"])
                self._detect_and_publish()
                log.info("end id=%s host_type=- outcome=demo", raw_id)
                self._send_json(200, {"ended": True, "project": project})
                return
            if ender is None:
                from agent.window_focus import end_session_process
                fn: Callable[[dict[str, Any]], Any] = end_session_process
            else:
                fn = ender
            try:
                result = _run_resolver_bounded(fn, fields, end_timeout)
            except TimeoutError:
                log.info("end id=%s host_type=- outcome=timeout", raw_id)
                self._send_json(503, {"ended": False, "reason": "timeout",
                                      "message": _END_MESSAGES["timeout"]})
                return
            except Exception:
                log.info("end id=%s host_type=- outcome=error", raw_id)
                self._send_json(500, {"error": "internal"})
                return
            host_type = str(getattr(result, "host", "") or "-")
            if getattr(result, "ended", False):
                with core.lock:
                    core.store.mark_session_ended("claude", raw_id)
                self._detect_and_publish()
                log.info("end id=%s host_type=%s outcome=ended", raw_id, host_type)
                self._send_json(200, {"ended": True, "project": project})
                return
            reason = str(getattr(result, "reason", "") or "")
            if reason not in _END_REASONS:
                reason = "no_process"
            if getattr(result, "mark_ended", False):
                # G1 stale cleanup: nothing matched safely and the transcript
                # went quiet past the work lease. The tile goes away; the PC
                # is left alone.
                with core.lock:
                    core.store.mark_session_ended("claude", raw_id)
                self._detect_and_publish()
                log.info("end id=%s host_type=%s outcome=no_process_marked_ended",
                         raw_id, host_type)
            else:
                log.info("end id=%s host_type=%s outcome=%s", raw_id, host_type, reason)
            self._send_json(503 if reason == "timeout" else 409,
                            {"ended": False, "reason": reason,
                             "message": _end_failure_message(reason, project)})

        # -- hub routing to a peer ---------------------------------------
        def _handle_peer_route(self, peer_name: str, raw_id: str, action: str) -> None:
            """Forward open/end for `p~<peer>~<id>` to that PC as `<id>` (hub only).

            Unknown, offline or malformed peers answer the same `session_gone`
            shape the contract uses for an unknown session.
            """
            if self._body_present():
                self._send_json(400, {"error": "bad_request",
                                      "message": "body must be empty"})
                return
            result = peers.forward(peer_name, action, raw_id) if peers else None
            if result is None:
                log.info("%s peer route outcome=session_gone", action)
                if action == "open":
                    self._send_json(404, {"focused": False, "reason": "session_gone"})
                elif action == "new":
                    self._send_json(404, {"started": False, "reason": "session_gone"})
                else:
                    self._send_json(404, {"ended": False, "reason": "session_gone",
                                          "message": _END_MESSAGES["session_gone"]})
                return
            status, body = result
            if status == 503 and not body:
                log.info("%s peer route outcome=timeout", action)
                if action == "open":
                    self._send_json(503, {"focused": False, "reason": "timeout"})
                elif action == "new":
                    self._send_json(503, {"started": False, "reason": "timeout"})
                else:
                    self._send_json(503, {"ended": False, "reason": "timeout",
                                          "message": _END_MESSAGES["timeout"]})
                return
            log.info("%s peer route outcome=forwarded status=%s", action, status)
            self._send_json(status, body)

        # -- bodies -------------------------------------------------------
        def _read_body(self) -> bytes:
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                return b""
            if length <= 0 or length > 64 * 1024:
                return b""
            return self.rfile.read(length)

        def _handle_hook(self, remote: str) -> None:
            raw = self._read_body()
            try:
                data = json.loads(raw.decode("utf-8")) if raw else None
            except (UnicodeDecodeError, json.JSONDecodeError):
                self._send_json(400, {"error": "bad_request",
                                      "message": "invalid JSON"})
                return
            code, payload = core.process_hook(data, remote=remote)
            if code == 200:
                new, changed = core.detect_changes()
                if changed:
                    hub.mark_dirty(new)
            self._send_json(code, payload)

        # -- SSE ----------------------------------------------------------
        def _handle_events(self) -> None:
            client = hub.subscribe(self.headers.get("Last-Event-ID"))
            try:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(b"retry: 2000\n\n")
                self.wfile.flush()
                while not client.dropped:
                    try:
                        ev = client.queue.get(timeout=HEARTBEAT_SECONDS)
                    except queue.Empty:
                        rev = hub.current_revision()
                        self._write_sse(
                            "heartbeat",
                            {"revision": rev, "at": rfc3339(datetime.now(timezone.utc))},
                            rev,
                        )
                        self.wfile.flush()
                        continue
                    if ev is None:
                        break
                    self._write_sse(ev.kind, dict(ev.data), ev.rev)
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError, ValueError):
                pass
            finally:
                hub.unsubscribe(client)

    return Handler


# ---------------------------------------------------------------------------
# LAN TLS
# ---------------------------------------------------------------------------

def resolve_cert_paths(cert_path: str) -> tuple[Path, Path]:
    p = Path(os.path.expandvars(os.path.expanduser(str(cert_path))))
    if not p.is_absolute():
        p = REPO_ROOT / p
    key = p.with_suffix(".key") if p.suffix else Path(str(p) + ".key")
    return p, key


def ensure_lan_certs(cert_path: str) -> tuple[Path, Path] | str:
    """(cert, key) or a clear error string; generates a pair only via openssl."""
    cert, key = resolve_cert_paths(cert_path)
    if cert.is_file() and key.is_file():
        return cert, key
    openssl = shutil.which("openssl")
    if not openssl:
        return (f"LAN enabled but {cert.name} / {key.name} missing and openssl "
                "was not found on PATH; install openssl, drop pre-made certs "
                "next to the config, or set lan.enabled=false")
    try:
        cert.parent.mkdir(parents=True, exist_ok=True)
        proc = subprocess.run(
            [openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
             "-keyout", str(key), "-out", str(cert), "-days", "365",
             "-subj", "/CN=xperia-ai-dock"],
            capture_output=True, timeout=60,
        )
    except (OSError, subprocess.TimeoutExpired):
        return "LAN certificate generation failed (openssl could not run)"
    if proc.returncode != 0 or not cert.is_file() or not key.is_file():
        return "LAN certificate generation failed (openssl reported an error)"
    return cert, key


def wrap_https(httpd: ThreadingHTTPServer, cert: Path, key: Path) -> None:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(cert), str(key))
    httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)


# ---------------------------------------------------------------------------
# server
# ---------------------------------------------------------------------------

class AgentServer:
    """Loopback (+ optional LAN) listeners + collection loop (+ adb reverse)."""

    def __init__(self, core: AgentCore, *, token: str, port: int = 0,
                 host: str = "127.0.0.1", lan: dict[str, Any] | None = None,
                 lan_token: str | None = None, collect: bool = True,
                 usb: bool = False, usb_port: int | None = None,
                 adb_path: str | None = None, serial: str | None = None,
                 hub_options: dict[str, Any] | None = None,
                 demo: bool = False,
                 open_resolver: Callable[[dict[str, Any]], Any] | None = None,
                 open_timeout: float = OPEN_TIMEOUT_SECONDS,
                 end_resolver: Callable[[dict[str, Any]], Any] | None = None,
                 end_timeout: float = END_TIMEOUT_SECONDS,
                 peer_hub: PeerHub | None = None) -> None:
        self.core = core
        self.token = token
        self.peer_hub = peer_hub
        view = (None if peer_hub is None
                else (lambda: peer_hub.view(core.assemble())))
        revision = None if peer_hub is None else peer_hub.revision
        self.hub = EventHub(core, view=view, revision=revision,
                            **(hub_options or {}))
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._threads: list[threading.Thread] = []
        # Queued-work wakeup: filesystem events wake the collector so dirty
        # paths are consumed immediately instead of waiting for a deadline.
        for p in self.core.providers:
            w = getattr(p, "watcher", None)
            if w is not None:
                w.on_event = self._wake.set
        self._collect = collect
        self._demo = demo
        self._started = False

        handler = make_handler(core, self.hub, token=token, lan_only=False,
                               resolver=open_resolver, open_timeout=open_timeout,
                               ender=end_resolver, end_timeout=end_timeout,
                               peers=peer_hub)
        self.httpd = ThreadingHTTPServer((host, port), handler)
        self.httpd.daemon_threads = True
        self.port = int(self.httpd.server_address[1])

        # R4: the loopback listener speaks TLS with the SAME provisioned cert
        # pair the phone pins (lan.certPath -> pushed as files/lan_cert.pem):
        # the USB bearer is only ever sent after a pinned handshake authenticates
        # this PC, so a plain-HTTP impostor on the phone's loopback port never
        # receives it. No cert can be produced (no openssl, no files) -> ONE
        # warning and plain HTTP as a PC-local fallback; the app stays
        # fail-closed (it never sends the bearer without the pinned handshake).
        self.loopback_https = False
        cert_path = str(self.core.cfg.lan.get("certPath") or "certs/lan.pem")
        pair = ensure_lan_certs(cert_path)
        if isinstance(pair, str):
            log.warning("loopback listener serving plain HTTP as PC-local "
                        "fallback (no TLS cert: %s)", pair)
        else:
            try:
                wrap_https(self.httpd, pair[0], pair[1])
                self.loopback_https = True
            except Exception as exc:  # noqa: BLE001 - fallback must not kill startup
                log.warning("loopback listener serving plain HTTP as PC-local "
                            "fallback (TLS setup failed: %s)",
                            exc.__class__.__name__)

        self.lan_httpd: ThreadingHTTPServer | None = None
        self.lan_port: int | None = None
        if lan and lan.get("enabled"):
            if token_problem(lan_token) is not None:
                # Configured-token refusal (placeholder/short): loopback and
                # USB keep serving. One line, no token material. NOT a
                # LanSetupError - that would kill the whole agent.
                log.warning("LAN listener not started: pairing token is a "
                            "placeholder or too short; run "
                            "scripts/Enable-Wifi.ps1")
            else:
                try:
                    self._start_lan(lan, lan_token or token, host,
                                    resolver=open_resolver,
                                    open_timeout=open_timeout,
                                    ender=end_resolver, end_timeout=end_timeout)
                except LanSetupError:
                    self.httpd.server_close()
                    self.hub.stop()
                    raise

        self._usb = usb
        self._usb_port = usb_port if usb_port is not None else self.port
        self._adb_path = adb_path
        self._serial = serial

    def _start_lan(self, lan: dict[str, Any], token: str, host: str, *,
                   resolver: Callable[[dict[str, Any]], Any] | None = None,
                   open_timeout: float = OPEN_TIMEOUT_SECONDS,
                   ender: Callable[[dict[str, Any]], Any] | None = None,
                   end_timeout: float = END_TIMEOUT_SECONDS) -> None:
        bind = str(lan.get("bindAddress") or "0.0.0.0")
        want_port = self.port
        if bind == host:
            bind = "0.0.0.0"
        handler = make_handler(self.core, self.hub, token=token, lan_only=True,
                               resolver=resolver, open_timeout=open_timeout,
                               ender=ender, end_timeout=end_timeout,
                               peers=self.peer_hub)
        last_err: OSError | None = None
        for candidate in (want_port, want_port + 1):
            try:
                self.lan_httpd = ThreadingHTTPServer((bind, candidate), handler)
                break
            except OSError as exc:
                last_err = exc
        if self.lan_httpd is None:
            raise LanSetupError(
                f"LAN listener could not bind {bind} port {want_port} "
                f"({last_err.__class__.__name__})")
        self.lan_httpd.daemon_threads = True
        self.lan_port = int(self.lan_httpd.server_address[1])
        result = ensure_lan_certs(str(lan.get("certPath") or "certs/lan.pem"))
        if isinstance(result, str):
            self.lan_httpd.server_close()
            self.lan_httpd = None
            self.lan_port = None
            raise LanSetupError(result)
        cert, key = result
        wrap_https(self.lan_httpd, cert, key)

    # -- lifecycle --------------------------------------------------------
    def start(self) -> None:
        if self._started:
            return
        self._started = True
        self._threads.append(threading.Thread(
            target=self.httpd.serve_forever, kwargs={"poll_interval": 0.2},
            name="http-loopback", daemon=True))
        if self.lan_httpd is not None:
            self._threads.append(threading.Thread(
                target=self.lan_httpd.serve_forever, kwargs={"poll_interval": 0.2},
                name="http-lan", daemon=True))
        if self._collect:
            self._threads.append(threading.Thread(
                target=self._collect_loop, name="collect", daemon=True))
        if self._usb:
            from agent import usb as usb_module
            self._threads.append(threading.Thread(
                target=usb_module.usb_loop,
                kwargs={
                    "stop": self._stop,
                    "port": self._usb_port,
                    "adb_path": self._adb_path,
                    "serial": self._serial,
                },
                name="usb", daemon=True))
        if self.peer_hub is not None:
            self.peer_hub.start(on_change=lambda: self.hub.mark_dirty())
        for t in self._threads:
            t.start()
        log.info("listening loopback=%s://127.0.0.1:%s lan=%s",
                 "https" if self.loopback_https else "http", self.port,
                 self.lan_port if self.lan_port is not None else "off")

    def stop(self) -> None:
        self._stop.set()
        self._wake.set()
        for p in self.core.providers:
            w = getattr(p, "watcher", None)
            if w is not None:
                w.close()
        self.hub.stop()
        if self.peer_hub is not None:
            self.peer_hub.stop()
        if self._started:
            # shutdown() blocks forever when serve_forever never ran.
            self.httpd.shutdown()
            if self.lan_httpd is not None:
                self.lan_httpd.shutdown()
        self.httpd.server_close()
        if self.lan_httpd is not None:
            self.lan_httpd.server_close()
        for t in self._threads:
            t.join(timeout=3.0)
        self._started = False
        log.info("stopped")

    def serve_forever(self) -> None:
        self.start()
        try:
            while not self._stop.wait(0.5):
                pass
        finally:
            self.stop()

    # -- collection -------------------------------------------------------
    def _collect_loop(self) -> None:
        cfg = self.core.cfg
        ingest_every = float(cfg.poll_interval("ingestSeconds", 5))
        live_every = float(cfg.live_tail_seconds)
        demo_every = 1.0
        next_ingest = time.monotonic() + 0.2
        next_live = time.monotonic() + 0.2
        next_demo = time.monotonic() + 0.2
        while not self._stop.is_set():
            now = datetime.now(timezone.utc)
            mono = time.monotonic()
            if self._demo:
                if mono >= next_demo:
                    next_demo = mono + demo_every
                    for p in self.core.providers:
                        try:
                            p.ingest(self.core.store, now)
                        except Exception:
                            log.exception("demo ingest failed provider=%s", p.id)
            else:
                if mono >= next_live:
                    # Fast cadence: tails of already-tracked sessions only. Full
                    # recursive discovery + remote limits stay on the slower tick.
                    next_live = mono + live_every
                    for p in self.core.providers:
                        try:
                            p.live_tail(self.core.store, now)
                        except Exception:
                            log.exception("live tail failed provider=%s", p.id)
                if mono >= next_ingest:
                    next_ingest = mono + ingest_every
                    for p in self.core.providers:
                        try:
                            p.ingest(self.core.store, now)
                        except Exception:
                            log.exception("ingest failed provider=%s", p.id)
            # Detection is O(1) while nothing changed (cached fingerprint);
            # time-driven transitions publish exactly once at their tracked
            # lease/hold/stale crossing.
            new, changed = self.core.detect_changes(now)
            if changed:
                log.info("change revision=%s notifications=%d",
                         self.core.revision(), len(new))
                self.hub.mark_dirty(new)
            # Wake for queued work (FS events), shutdown, or the next real
            # deadline: the configured poll cadence or a time-driven crossing.
            deadlines = [next_ingest, next_demo if self._demo else next_live]
            crossing = self.core.next_transition_at(now)
            if crossing is not None:
                deadlines.append(
                    time.monotonic() + max(0.0, (crossing - now).total_seconds()))
            timeout = max(0.0, min(deadlines) - time.monotonic())
            if self._wake.wait(timeout):
                self._wake.clear()
                # queued work is due now: run the pipeline immediately
                next_ingest = next_live = next_demo = time.monotonic()
