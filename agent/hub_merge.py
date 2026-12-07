"""Pure hub merge: the local snapshot plus peer snapshots -> one served snapshot.

No I/O, no clocks: the caller passes each peer's last good snapshot and its
age in seconds. A peer older than PEER_STALE_SECONDS (or never seen) is
offline: its sessions, totals, limits and notifications are dropped, while its
host still appears in `hosts`. With no peers the local snapshot is returned
unchanged (contract: single-PC behaviour is byte for byte the same).
"""

from __future__ import annotations

import copy
import json
from typing import Any, Iterable, Sequence

from agent.store import parse_rfc3339

PEER_STALE_SECONDS = 30.0
PEER_ID_PREFIX = "p~"
NOTIFICATION_LIMIT = 20

# Most urgent first. Pet states: worried > waiting > working > done > idle > sleeping.
PET_PRIORITY = ("worried", "waiting", "working", "done", "idle", "sleeping")
# Provider state: a provider with data on any PC is "ok" (data present wins).
PROVIDER_STATE_PRIORITY = ("ok", "no_data")
# Session rank, same order the agent uses for sessions[] (state.py / base.py).
SESSION_RANK = {"waiting": 0, "working": 1, "background": 2, "done": 3, "idle": 4}

_BUCKET_INT_FIELDS = ("inputTokens", "cacheReadTokens", "cacheWriteTokens", "outputTokens")

# Per-publish or per-tick values that change without any real state change.
# They are excluded from the change fingerprint so an idle peer does not bump
# the hub revision (and push SSE) on every poll.
_VOLATILE_KEYS = frozenset({
    "observedAt", "revision", "elapsedS", "expiresInS", "lastSeen",
    "lastAttemptAt", "elapsedPercent", "emittedAt", "at",
})


def peer_session_id(peer_name: str, session_id: str) -> str:
    """Hub-side id of a peer session: `p~<peerName>~<id>` (contract v1)."""
    return f"{PEER_ID_PREFIX}{peer_name}~{session_id}"


def split_peer_session_id(raw: str) -> tuple[str, str] | None:
    """(peerName, id) for a `p~` hub id; None for a local id."""
    if not isinstance(raw, str) or not raw.startswith(PEER_ID_PREFIX):
        return None
    peer, sep, sid = raw[len(PEER_ID_PREFIX):].partition("~")
    if not sep or not peer or not sid:
        return None
    return peer, sid


def most_urgent_pet(states: Iterable[Any]) -> str:
    known = [s for s in states if isinstance(s, str) and s in PET_PRIORITY]
    if not known:
        return "idle"
    return min(known, key=PET_PRIORITY.index)


def _most_urgent_provider_state(states: Iterable[Any]) -> str:
    known = [s for s in states if isinstance(s, str) and s in PROVIDER_STATE_PRIORITY]
    if not known:
        return "ok"
    return min(known, key=PROVIDER_STATE_PRIORITY.index)


def _ts(value: Any) -> float:
    dt = parse_rfc3339(value) if isinstance(value, str) else None
    return dt.timestamp() if dt is not None else float("-inf")


def _sum_bucket(buckets: Sequence[dict[str, Any] | None]) -> dict[str, Any]:
    out: dict[str, Any] = {f: 0 for f in _BUCKET_INT_FIELDS}
    costs: list[float] = []
    for b in buckets:
        if not isinstance(b, dict):
            continue
        for f in _BUCKET_INT_FIELDS:
            out[f] += int(b.get(f) or 0)
        cost = b.get("costUsd")
        if isinstance(cost, (int, float)) and not isinstance(cost, bool):
            costs.append(float(cost))
    # costUsd null = unpriced: only an all-unpriced sum stays null.
    out["costUsd"] = sum(costs) if costs else None
    return out


def _sum_day_costs(series: Sequence[Sequence[Any] | None]) -> list[float | None] | None:
    present = [s for s in series if isinstance(s, list)]
    if not present:
        return None
    width = max(len(s) for s in present)
    out: list[float | None] = []
    for i in range(width):
        vals = [float(s[i]) for s in present
                if i < len(s) and isinstance(s[i], (int, float)) and not isinstance(s[i], bool)]
        out.append(sum(vals) if vals else None)
    return out


class _Host:
    __slots__ = ("name", "snap", "peer", "online", "last_seen")

    def __init__(self, name: str, snap: dict[str, Any] | None, peer: str | None,
                 online: bool, last_seen: str | None) -> None:
        self.name = name
        self.snap = snap
        self.peer = peer
        self.online = online
        self.last_seen = last_seen


def _merge_limits(group: list[tuple[_Host, dict[str, Any]]]) -> list[dict[str, Any]]:
    """Per window kind, the window from the freshest PC (newest observedAt).

    Limits are per account, so they are picked, never summed. Ties keep the
    earlier host in `group` (hub first).
    """
    best: dict[str, tuple[float, dict[str, Any]]] = {}
    order: list[str] = []
    for host, prov in group:
        stamp = _ts(host.snap.get("observedAt")) if host.snap else float("-inf")
        for window in prov.get("limits") or []:
            if not isinstance(window, dict):
                continue
            kind = str(window.get("kind"))
            if kind not in best:
                order.append(kind)
                best[kind] = (stamp, copy.deepcopy(window))
            elif stamp > best[kind][0]:
                best[kind] = (stamp, copy.deepcopy(window))
    return [best[k][1] for k in order]


def _merge_provider(pid: str, group: list[tuple[_Host, dict[str, Any]]]) -> dict[str, Any]:
    first = group[0][1]
    out = copy.deepcopy(first)  # keeps any additive fields from the first PC
    out["id"] = pid
    out["state"] = _most_urgent_provider_state(p.get("state") for _, p in group)
    pets = [p.get("petState") for _, p in group if p.get("petState") is not None]
    if pets:
        out["petState"] = most_urgent_pet(pets)
    out["limits"] = _merge_limits(group)

    out["totals"] = {
        "today": _sum_bucket([(p.get("totals") or {}).get("today") for _, p in group]),
        "sevenDay": _sum_bucket([(p.get("totals") or {}).get("sevenDay") for _, p in group]),
        "dayCosts": _sum_day_costs([(p.get("totals") or {}).get("dayCosts") for _, p in group]),
    }

    by_model: dict[str, list[dict[str, Any]]] = {}
    for _, p in group:
        for row in p.get("todayByModel") or []:
            if isinstance(row, dict):
                by_model.setdefault(str(row.get("model")), []).append(row.get("bucket"))
    out["todayByModel"] = [
        {"model": model, "bucket": _sum_bucket(buckets)}
        for model, buckets in by_model.items()
    ]

    sessions: list[dict[str, Any]] = []
    total = 0
    counts = {"running": 0, "waiting": 0, "idle": 0}
    for host, p in group:
        rows = [s for s in p.get("sessions") or [] if isinstance(s, dict)]
        for s in rows:
            row = copy.deepcopy(s)
            row["host"] = host.name
            if host.peer is not None:
                row["opaqueId"] = peer_session_id(host.peer, str(s.get("opaqueId") or ""))
            sessions.append(row)
        st = p.get("sessionTotal")
        total += int(st) if isinstance(st, int) and not isinstance(st, bool) else len(rows)
        c = p.get("counts") or {}
        for k in counts:
            counts[k] += int(c.get(k, 0) or 0)
    sessions.sort(key=lambda s: SESSION_RANK.get(str(s.get("state")), len(SESSION_RANK)))
    out["sessions"] = sessions
    out["sessionTotal"] = total
    out["counts"] = counts
    return out


def merge_snapshots(local: dict[str, Any],
                    peers: Sequence[tuple[str, dict[str, Any] | None, float | None]]) -> dict[str, Any]:
    """Merged snapshot body (revision is set by the caller, see PeerHub).

    `peers` is [(peerName, lastGoodSnapshot or None, ageSeconds or None)].
    """
    if not peers:
        return copy.deepcopy(local)

    local_name = str(local.get("hostName") or "")
    hosts: list[_Host] = [_Host(local_name, local, None, True, local.get("observedAt"))]
    for peer_name, snap, age in peers:
        known = isinstance(snap, dict)
        online = known and age is not None and float(age) <= PEER_STALE_SECONDS
        name = str(snap.get("hostName") or peer_name) if known else peer_name
        hosts.append(_Host(name, snap if known else None, peer_name, bool(online),
                           snap.get("observedAt") if known else None))
    live = [h for h in hosts if h.online]

    provider_ids: list[str] = []
    for host in live:
        for prov in host.snap.get("providers") or []:
            pid = str(prov.get("id") or "")
            if pid and pid not in provider_ids:
                provider_ids.append(pid)
    providers = []
    for pid in provider_ids:
        group = [(h, p) for h in live for p in (h.snap.get("providers") or [])
                 if str(p.get("id") or "") == pid]
        providers.append(_merge_provider(pid, group))

    notifications: list[dict[str, Any]] = []
    for host in live:
        for n in host.snap.get("notifications") or []:
            if not isinstance(n, dict):
                continue
            row = copy.deepcopy(n)
            row["host"] = host.name
            if host.peer is not None and isinstance(row.get("sessionId"), str):
                row["sessionId"] = peer_session_id(host.peer, row["sessionId"])
            notifications.append(row)
    notifications.sort(key=lambda n: _ts(n.get("occurredAt")), reverse=True)

    counts = {"running": 0, "waiting": 0, "idle": 0}
    for host in live:
        for k in counts:
            counts[k] += int((host.snap.get("counts") or {}).get(k, 0) or 0)

    out = copy.deepcopy(local)
    out["providers"] = providers
    out["counts"] = counts
    out["petState"] = most_urgent_pet(h.snap.get("petState") for h in live)
    out["notifications"] = notifications[:NOTIFICATION_LIMIT]
    out["hosts"] = [
        {"name": h.name, "online": h.online, "lastSeen": h.last_seen}
        for h in hosts
    ]
    return out


def fingerprint(body: dict[str, Any]) -> str:
    """Stable change key of a merged body: volatile per-tick values removed."""
    def strip(node: Any) -> Any:
        if isinstance(node, dict):
            return {k: strip(v) for k, v in node.items() if k not in _VOLATILE_KEYS}
        if isinstance(node, list):
            return [strip(v) for v in node]
        return node
    return json.dumps(strip(body), sort_keys=True, separators=(",", ":"), default=str)
