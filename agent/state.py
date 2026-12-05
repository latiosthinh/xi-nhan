"""Session state machine + pet state resolution. Clocks are injectable everywhere."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Sequence

from agent.store import parse_rfc3339

SESSION_STATES = frozenset({"working", "waiting", "background", "idle", "done", "unknown"})
PET_STATES = frozenset({"idle", "working", "waiting", "done", "sleeping", "worried"})


@dataclass(frozen=True)
class StateTimings:
    inactivity_sleep_minutes: float = 10.0
    worry_percent: float = 90.0
    waiting_reaction_seconds: float = 30.0
    done_reaction_seconds: float = 45.0
    done_hold_seconds: float = 30.0
    work_lease_seconds: float = 60.0
    ambiguous_activity_timeout_seconds: float = 300.0

    @classmethod
    def from_config(cls, cfg: Any) -> "StateTimings":
        return cls(
            inactivity_sleep_minutes=float(getattr(cfg, "inactivity_sleep_minutes", 10.0)),
            worry_percent=float(getattr(cfg, "worry_percent", 90.0)),
            waiting_reaction_seconds=float(getattr(cfg, "waiting_reaction_seconds", 30.0)),
            done_reaction_seconds=float(getattr(cfg, "done_reaction_seconds", 45.0)),
            done_hold_seconds=float(getattr(cfg, "done_hold_seconds", 30.0)),
            work_lease_seconds=float(getattr(cfg, "work_lease_seconds", 60.0)),
            ambiguous_activity_timeout_seconds=float(
                getattr(cfg, "ambiguous_activity_timeout_seconds", 300.0)
            ),
        )

    @property
    def sleep_seconds(self) -> float:
        return self.inactivity_sleep_minutes * 60.0


@dataclass
class SessionView:
    provider: str
    opaque_id: str
    project: str
    state: str  # raw: working|waiting|idle|done|unknown
    last_activity: datetime
    entered_state_at: datetime | None = None
    model: str | None = None
    pending_tools: tuple[str, ...] = ()

    @classmethod
    def from_row(cls, row: dict[str, Any]) -> "SessionView":
        import json as _json
        pending_raw = row.get("pending_tools") or "[]"
        try:
            pending_items = _json.loads(pending_raw)
        except (TypeError, ValueError):
            pending_items = []
        names = tuple(
            str(t.get("name", "")) for t in pending_items
            if isinstance(t, dict)
        )
        last = (
            parse_rfc3339(row.get("last_activity_at"))
            or parse_rfc3339(row.get("last_activity"))
            or datetime.now(timezone.utc)
        )
        entered = parse_rfc3339(row.get("entered_state_at"))
        return cls(
            provider=str(row.get("provider", "")),
            opaque_id=str(row.get("opaque_id", "")),
            project=str(row.get("project", "")),
            state=str(row.get("state", "unknown")),
            last_activity=last,
            entered_state_at=entered,
            model=str(row.get("model") or "") or None,
            pending_tools=names,
        )


@dataclass(frozen=True)
class LimitView:
    kind: str
    used_percent: float
    label: str = ""
    resets_at: str | None = None


def resolve_session_state(view: SessionView, now: datetime,
                          timings: StateTimings) -> str:
    """Wire state for one session.

    Age is measured from the latest trustworthy record activity: the row's
    ``last_activity_at`` when present (renewal only by newer record
    timestamps), else legacy ``last_activity``.

    - Inferred working states (working with pending tools, working while
      "thinking" with an empty pending list, and fresh unknown) hold only an
      inactivity lease: at exactly work_lease_seconds of age (default 60.0)
      the session is no longer "working".
    - done holds for done_hold_seconds (default 30.0): at exactly
      done_hold_seconds of age the session is no longer "done".
    - waiting ages out to idle once no activity for the sleep window (so the pet
      can eventually sleep).
    """
    age = (now - view.last_activity).total_seconds()
    if view.state == "done":
        return "done" if age < timings.done_hold_seconds else "idle"
    if view.state == "waiting":
        return "waiting" if age < timings.sleep_seconds else "idle"
    if view.state in ("working", "unknown"):
        return "working" if age < timings.work_lease_seconds else "idle"
    return "idle"


def _entered_age(view: SessionView, now: datetime) -> float:
    ref = view.entered_state_at or view.last_activity
    return (now - ref).total_seconds()


def resolve_pet_state(sessions: Sequence[SessionView],
                      limits: Sequence[LimitView],
                      now: datetime,
                      timings: StateTimings,
                      *,
                      agent_started: datetime | None = None) -> str:
    """Precedence: new waiting/done reaction -> worried -> waiting -> working ->
    recent done -> sleeping -> idle.
    """
    # 1. brief new waiting / done reaction
    for view in sessions:
        if view.state == "waiting" and _entered_age(view, now) <= timings.waiting_reaction_seconds:
            return "waiting"
    for view in sessions:
        if view.state == "done" and _entered_age(view, now) <= timings.done_reaction_seconds:
            return "done"

    # 2. worried: any limit at/above worryPercent
    if any(limit.used_percent >= timings.worry_percent for limit in limits):
        return "worried"

    resolved = [(view, resolve_session_state(view, now, timings)) for view in sessions]
    if any(state == "waiting" for _, state in resolved):
        return "waiting"
    if any(state == "working" for _, state in resolved):
        return "working"
    if any(state == "done" for _, state in resolved):
        return "done"

    # 6. sleeping: no activity anywhere for inactivitySleepMinutes
    last_activity: datetime | None = None
    for view in sessions:
        if last_activity is None or view.last_activity > last_activity:
            last_activity = view.last_activity
    if last_activity is None:
        last_activity = agent_started
    if last_activity is not None and (now - last_activity).total_seconds() >= timings.sleep_seconds:
        return "sleeping"
    return "idle"


def counts_from_states(states: Sequence[str]) -> dict[str, int]:
    """Contract counts: done excluded; running = working sessions.

    G27: "background" folds into the contract `idle` count -- a session whose
    turn ended while background work runs would be idle (contract/v1.md).
    """
    running = sum(1 for s in states if s == "working")
    waiting = sum(1 for s in states if s == "waiting")
    idle = sum(1 for s in states if s in ("idle", "background"))
    return {"running": running, "waiting": waiting, "idle": idle}


def with_background(base_state: str, bg: Any) -> str:
    """G27 wire state: idle + running background work -> "background".

    `bg` is the contract bg object (or None). working/waiting/done stay as
    the base resolution says; "background" only ever upgrades idle.
    """
    if (base_state == "idle" and isinstance(bg, dict)
            and (bg.get("tasks") or bg.get("agents"))):
        return "background"
    return base_state
