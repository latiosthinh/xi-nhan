"""Hub merge (pure): sums, freshest limits, offline drop, id rewrite, notifications, urgency."""

from __future__ import annotations

import copy
import unittest
from typing import Any

from agent.hub_merge import (
    NOTIFICATION_LIMIT,
    PEER_STALE_SECONDS,
    fingerprint,
    merge_snapshots,
    most_urgent_pet,
    peer_session_id,
    split_peer_session_id,
)

ZERO = {"inputTokens": 0, "cacheReadTokens": 0, "cacheWriteTokens": 0,
        "outputTokens": 0, "costUsd": None}


def bucket(inp: int = 0, cost: float | None = None) -> dict[str, Any]:
    return {"inputTokens": inp, "cacheReadTokens": 0, "cacheWriteTokens": 0,
            "outputTokens": 0, "costUsd": cost}


def session(sid: str, state: str = "idle", project: str = "app") -> dict[str, Any]:
    return {"opaqueId": sid, "project": project, "state": state, "lastActivity": "2026-12-07T10:00:00Z",
            "model": None, "tokens": None, "title": sid, "activity": "Thinking"}


def window(kind: str, used: float) -> dict[str, Any]:
    return {"kind": kind, "usedPercent": used, "resetsAt": None, "label": kind,
            "windowSeconds": None, "elapsedPercent": None}


def provider(pid: str = "claude", *, sessions=(), limits=(), inp: int = 0, cost=None,
             counts=None, state="ok", pet="idle", plan="Max", day_costs=None,
             by_model=None, total=None) -> dict[str, Any]:
    return {
        "id": pid, "displayName": pid.title(), "logoKey": pid, "petKey": pid,
        "sources": [], "limits": list(limits),
        "totals": {"today": bucket(inp, cost), "sevenDay": bucket(inp * 2, cost),
                   "dayCosts": day_costs if day_costs is not None else [None] * 6 + [cost]},
        "todayByModel": by_model or [{"model": "m1", "bucket": bucket(inp, cost)}],
        "sessions": list(sessions),
        "sessionTotal": total if total is not None else len(sessions),
        "planLabel": plan, "state": state, "petState": pet,
        "counts": counts or {"running": 0, "waiting": 0, "idle": 0},
    }


def snap(host: str, observed: str = "2026-12-07T10:00:00Z", *, providers=(), counts=None,
         pet="idle", notifications=()) -> dict[str, Any]:
    return {
        "schemaVersion": 1, "streamId": f"stream-{host}", "revision": 7,
        "observedAt": observed, "timeZone": "Asia/Bangkok", "hostName": host,
        "providers": list(providers),
        "counts": counts or {"running": 0, "waiting": 0, "idle": 0},
        "petState": pet, "notifications": list(notifications),
    }


def notif(nid: str, sid: str, at: str) -> dict[str, Any]:
    return {"id": nid, "providerId": "claude", "sessionId": sid, "project": "app",
            "kind": "finished", "occurredAt": at}


class HubMergeTest(unittest.TestCase):

    def test_empty_peer_list_returns_local_unchanged(self) -> None:
        local = snap("STUDIO", providers=[provider(sessions=[session("s-11111111")])],
                     counts={"running": 1, "waiting": 0, "idle": 0})
        merged = merge_snapshots(local, [])
        self.assertEqual(merged, local)
        self.assertNotIn("hosts", merged)

    def test_sums_counts_totals_models_and_day_costs(self) -> None:
        local = snap("STUDIO", providers=[provider(inp=100, cost=1.5, counts={"running": 1, "waiting": 0, "idle": 2},
                                                  day_costs=[1.0] * 7)],
                     counts={"running": 1, "waiting": 0, "idle": 2})
        peer = snap("LAPTOP", providers=[provider(inp=50, cost=0.5, counts={"running": 2, "waiting": 1, "idle": 0},
                                                 day_costs=[2.0] * 7)],
                    counts={"running": 2, "waiting": 1, "idle": 0})
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        self.assertEqual(merged["counts"], {"running": 3, "waiting": 1, "idle": 2})
        prov = merged["providers"][0]
        self.assertEqual(prov["totals"]["today"]["inputTokens"], 150)
        self.assertAlmostEqual(prov["totals"]["today"]["costUsd"], 2.0)
        self.assertEqual(prov["totals"]["dayCosts"], [3.0] * 7)
        self.assertEqual(prov["todayByModel"], [{"model": "m1", "bucket": bucket(150, 2.0)}])
        self.assertEqual(prov["counts"], {"running": 3, "waiting": 1, "idle": 2})

    def test_unpriced_stays_null_when_every_host_unpriced(self) -> None:
        local = snap("A", providers=[provider(inp=1, cost=None)])
        peer = snap("B", providers=[provider(inp=1, cost=None)])
        merged = merge_snapshots(local, [("b", peer, 0.0)])
        self.assertIsNone(merged["providers"][0]["totals"]["today"]["costUsd"])

    def test_sessions_concatenated_with_host_and_total_summed(self) -> None:
        local = snap("STUDIO", providers=[provider(sessions=[session("s-aaaaaaaa", "working")], total=3)])
        peer = snap("LAPTOP", providers=[provider(sessions=[session("s-bbbbbbbb", "waiting")], total=4)])
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        prov = merged["providers"][0]
        self.assertEqual([s["host"] for s in prov["sessions"]], ["LAPTOP", "STUDIO"])
        self.assertEqual(prov["sessionTotal"], 7)

    def test_freshest_limit_per_window_never_summed(self) -> None:
        local = snap("STUDIO", "2026-12-07T10:00:00Z",
                     providers=[provider(limits=[window("five_hour", 20.0)])])
        peer_newer = snap("LAPTOP", "2026-12-07T10:00:30Z",
                          providers=[provider(limits=[window("five_hour", 55.0), window("weekly", 9.0)])])
        merged = merge_snapshots(local, [("laptop", peer_newer, 1.0)])
        limits = {w["kind"]: w["usedPercent"] for w in merged["providers"][0]["limits"]}
        self.assertEqual(limits, {"five_hour": 55.0, "weekly": 9.0})

    def test_freshest_limit_keeps_local_when_it_is_newer(self) -> None:
        local = snap("STUDIO", "2026-12-07T10:05:00Z", providers=[provider(limits=[window("five_hour", 20.0)])])
        peer = snap("LAPTOP", "2026-12-07T10:00:00Z", providers=[provider(limits=[window("five_hour", 90.0)])])
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        self.assertEqual(merged["providers"][0]["limits"][0]["usedPercent"], 20.0)

    def test_offline_after_thirty_seconds_drops_sessions_keeps_host(self) -> None:
        local = snap("STUDIO", providers=[provider(sessions=[session("s-aaaaaaaa")])])
        peer = snap("LAPTOP", providers=[provider(sessions=[session("s-bbbbbbbb")], inp=500)],
                    counts={"running": 1, "waiting": 0, "idle": 0})
        at_edge = merge_snapshots(local, [("laptop", peer, PEER_STALE_SECONDS)])
        self.assertEqual(len(at_edge["providers"][0]["sessions"]), 2)
        self.assertTrue(at_edge["hosts"][1]["online"])
        late = merge_snapshots(local, [("laptop", peer, PEER_STALE_SECONDS + 1.0)])
        self.assertEqual([s["host"] for s in late["providers"][0]["sessions"]], ["STUDIO"])
        self.assertEqual(late["providers"][0]["totals"]["today"]["inputTokens"], 0)
        self.assertEqual(late["counts"], {"running": 0, "waiting": 0, "idle": 0})
        self.assertEqual(late["hosts"][1], {"name": "LAPTOP", "online": False,
                                             "lastSeen": "2026-12-07T10:00:00Z"})

    def test_never_seen_peer_is_offline_under_its_config_name(self) -> None:
        local = snap("STUDIO", providers=[provider()])
        merged = merge_snapshots(local, [("laptop", None, None)])
        self.assertEqual(merged["hosts"], [
            {"name": "STUDIO", "online": True, "lastSeen": "2026-12-07T10:00:00Z"},
            {"name": "laptop", "online": False, "lastSeen": None},
        ])

    def test_hosts_local_first_and_hostname_stays_hub(self) -> None:
        local = snap("STUDIO")
        merged = merge_snapshots(local, [("laptop", snap("LAPTOP"), 1.0)])
        self.assertEqual(merged["hostName"], "STUDIO")
        self.assertEqual([h["name"] for h in merged["hosts"]], ["STUDIO", "LAPTOP"])
        self.assertTrue(all(h["online"] for h in merged["hosts"]))

    def test_session_ids_rewritten_for_peers_only(self) -> None:
        local = snap("STUDIO", providers=[provider(sessions=[session("s-aaaaaaaa")])])
        peer = snap("LAPTOP", providers=[provider(sessions=[session("s-bbbbbbbb")])],
                    notifications=[notif("n-1", "s-bbbbbbbb", "2026-12-07T10:00:01Z")])
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        ids = [s["opaqueId"] for s in merged["providers"][0]["sessions"]]
        self.assertIn("s-aaaaaaaa", ids)
        self.assertIn("p~laptop~s-bbbbbbbb", ids)
        self.assertEqual(merged["notifications"][0]["sessionId"], "p~laptop~s-bbbbbbbb")

    def test_split_peer_session_id_round_trip(self) -> None:
        self.assertEqual(split_peer_session_id(peer_session_id("laptop", "s-bbbbbbbb")),
                         ("laptop", "s-bbbbbbbb"))
        self.assertIsNone(split_peer_session_id("s-aaaaaaaa"))
        self.assertIsNone(split_peer_session_id("p~laptop"))
        self.assertIsNone(split_peer_session_id("p~~s-1"))

    def test_notifications_newest_first_tagged_and_bounded(self) -> None:
        local = snap("STUDIO", notifications=[notif(f"l-{i}", "s-aaaaaaaa", f"2026-12-07T10:{i:02d}:00Z")
                                              for i in range(0, 30, 2)])
        peer = snap("LAPTOP", notifications=[notif(f"p-{i}", "s-bbbbbbbb", f"2026-12-07T10:{i:02d}:30Z")
                                             for i in range(1, 30, 2)])
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        notes = merged["notifications"]
        self.assertEqual(len(notes), NOTIFICATION_LIMIT)
        stamps = [n["occurredAt"] for n in notes]
        self.assertEqual(stamps, sorted(stamps, reverse=True))
        self.assertEqual({n["host"] for n in notes}, {"STUDIO", "LAPTOP"})

    def test_offline_peer_notifications_are_dropped(self) -> None:
        local = snap("STUDIO")
        peer = snap("LAPTOP", notifications=[notif("p-1", "s-bbbbbbbb", "2026-12-07T10:00:00Z")])
        merged = merge_snapshots(local, [("laptop", peer, 60.0)])
        self.assertEqual(merged["notifications"], [])

    def test_pet_urgency_order(self) -> None:
        self.assertEqual(most_urgent_pet(["idle", "sleeping"]), "idle")
        self.assertEqual(most_urgent_pet(["done", "working"]), "working")
        self.assertEqual(most_urgent_pet(["sleeping", "waiting", "worried"]), "worried")
        self.assertEqual(most_urgent_pet(["done", "sleeping"]), "done")
        self.assertEqual(most_urgent_pet([]), "idle")

    def test_top_level_pet_is_most_urgent_across_online_hosts(self) -> None:
        local = snap("STUDIO", pet="sleeping")
        peer = snap("LAPTOP", pet="waiting")
        self.assertEqual(merge_snapshots(local, [("laptop", peer, 1.0)])["petState"], "waiting")
        offline = merge_snapshots(local, [("laptop", peer, 99.0)])
        self.assertEqual(offline["petState"], "sleeping")

    def test_provider_state_prefers_data_on_any_host(self) -> None:
        local = snap("STUDIO", providers=[provider(state="no_data")])
        peer = snap("LAPTOP", providers=[provider(state="ok")])
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        self.assertEqual(merged["providers"][0]["state"], "ok")

    def test_plan_and_identity_come_from_first_host(self) -> None:
        local = snap("STUDIO", providers=[provider(plan=None)])
        peer = snap("LAPTOP", providers=[provider(plan="Pro")])
        merged = merge_snapshots(local, [("laptop", peer, 1.0)])
        self.assertIsNone(merged["providers"][0]["planLabel"])

    def test_provider_only_on_offline_peer_is_absent(self) -> None:
        local = snap("STUDIO", providers=[provider("claude")])
        peer = snap("LAPTOP", providers=[provider("codex", inp=5)])
        merged = merge_snapshots(local, [("laptop", peer, 60.0)])
        self.assertEqual([p["id"] for p in merged["providers"]], ["claude"])

    def test_fingerprint_ignores_per_tick_fields(self) -> None:
        a = snap("LAPTOP", "2026-12-07T10:00:00Z", providers=[provider(sessions=[
            dict(session("s-bbbbbbbb"), bg={"tasks": [{"title": "x", "kind": "shell", "elapsedS": 5}]})])])
        b = copy.deepcopy(a)
        b["observedAt"] = "2026-12-07T10:00:09Z"
        b["providers"][0]["sessions"][0]["bg"]["tasks"][0]["elapsedS"] = 14
        self.assertEqual(fingerprint(a), fingerprint(b))
        b["providers"][0]["sessions"][0]["state"] = "waiting"
        self.assertNotEqual(fingerprint(a), fingerprint(b))

    def test_merge_does_not_mutate_inputs(self) -> None:
        local = snap("STUDIO", providers=[provider(sessions=[session("s-aaaaaaaa")])])
        peer = snap("LAPTOP", providers=[provider(sessions=[session("s-bbbbbbbb")])])
        local_copy, peer_copy = copy.deepcopy(local), copy.deepcopy(peer)
        merge_snapshots(local, [("laptop", peer, 1.0)])
        self.assertEqual(local, local_copy)
        self.assertEqual(peer, peer_copy)


if __name__ == "__main__":
    unittest.main()
