"""Demo scenario: deterministic fake feed on an isolated store, real provider IDs.

`DemoClaudeProvider` / `DemoCodexProvider` are the production providers with
ingest replaced by the scenario writer: snapshots, transitions, notification
harvesting and SSE all run through the production paths under the real ids
"claude" and "codex". Only Claude transitions to waiting/done produce live
events (the phone turns those into selectable banners).

The desk is invented and moves: six fake projects, both providers mixed on the
same projects, seeded working/waiting/done/idle/background states, per-session
background work (subagents, shells, monitors whose countdowns tick with `now`),
spread quota bars, and two live 60 s loops -- a working->waiting->done banner
cycle and a working->background->idle motion loop, each with a distinct session
id per cycle. Background objects are derived from `now` via `wire_bg`, so
elapsed times grow and monitor expiries tick down on every snapshot.

Scenes (all repeatable):

  default  - every animation-table tool class plus the no-tool thinking and
             other-tool fallbacks, done, waiting, idle under and over 60
             minutes, a standing background session, overcapacity (more
             sessions than fit), both providers' limits and costs at the
             prototype levels, and the two live loops.
  ten      - exactly ten animated claude tiles (no "+N more" cell).
  overflow - more sessions than the wire limit: sessionTotal > len(sessions).
  empty    - zero sessions (providers report no_data).
  bigspend - default, but the Claude 7-day spend is $12,345.67 (wide figures).
"""

from __future__ import annotations

import threading
from datetime import datetime, timedelta
from typing import Any

from agent.background import wire_bg
from agent.providers.base import (
    apply_state_change,
    make_observation,
    opaque_session_id,
    session_cost_usd,
)
from agent.providers.claude import ClaudeProvider
from agent.providers.codex import CodexProvider
from agent.store import Store, rfc3339

SCENES = ("default", "ten", "overflow", "empty", "bigspend")

CYCLE_SECONDS = 60.0
CYCLE_WAITING_AT = 20.0
CYCLE_DONE_AT = 40.0
# second loop (same 60 s cadence): working -> background -> idle, 20 s each
LOOP_BG_AT = 20.0
LOOP_IDLE_AT = 40.0

_CLAUDE = "claude"
_CODEX = "codex"
_CLAUDE_MODEL = "claude-sonnet-4"
_CODEX_MODEL = "gpt-5"

# Prototype labels and 7-day cost history (oldest first, today last).
_CLAUDE_PLAN_LABEL = "Max 5x"
_CODEX_PLAN_LABEL = "Pro"
_CLAUDE_WEEK = [1.42, 1.88, 0.96, 2.31, 1.75, 1.29, 2.17]
_CODEX_WEEK = [0.30, 0.62, 0.0, 1.10, 0.45, 0.71, 0.84]
# bigspend scene only: 7-day sum 12,345.67 (wide spend figures for layout checks).
_BIGSPEND_WEEK = [1700.0, 1700.0, 1700.0, 1700.0, 1700.0, 1700.0, 2145.67]

# Invented project names: the only project labels the demo ever emits.
PROJECTS = ("nebula-api", "pixel-garden", "rust-ledger", "ml-notebooks",
            "docs-site", "orbit-dashboard")
CYCLE_PROJECT = "nebula-api"     # banner loop (working -> waiting -> done)
LOOP_PROJECT = "ml-notebooks"    # motion loop (working -> background -> idle)

# (tool name, tool target, source id, project) - every animation-table tool.
_CLAUDE_TOOLS: tuple[tuple[str, str, str, str], ...] = (
    ("Edit", "PlayerActivity.kt", "demo-claude-edit", "nebula-api"),
    ("Write", "build.gradle.kts", "demo-claude-write", "pixel-garden"),
    ("NotebookEdit", "analysis.ipynb", "demo-claude-notebook", "ml-notebooks"),
    ("Bash", "gradlew", "demo-claude-bash", "rust-ledger"),
    ("Agent", "reviewer", "demo-claude-agent", "docs-site"),
    ("Task", "searcher", "demo-claude-task", "orbit-dashboard"),
    ("Read", "PlayerActivity.kt", "demo-claude-read", "nebula-api"),
    ("Grep", "TODO", "demo-claude-grep", "pixel-garden"),
    ("Glob", "*.kt", "demo-claude-glob", "rust-ledger"),
    ("WebFetch", "docs", "demo-claude-webfetch", "ml-notebooks"),
    ("WebSearch", "kotlin flow", "demo-claude-websearch", "docs-site"),
    ("mcp__github__create_issue", "issue", "demo-claude-mcp", "orbit-dashboard"),
    ("LSP", "diagnostics", "demo-claude-lsp", "nebula-api"),
)
# Fallbacks: no-tool thinking (tool=None -> "Thinking") and an other-tool tile.
_THINKING_SOURCE = "demo-claude-thinking"
_OTHER_SOURCE = "demo-claude-other"
_OTHER_TOOL = "TodoWrite"

DEMO_EDIT_SOURCE = "demo-claude-edit"  # stable handle for tests/tools

# Standing background work per source: (kind, title, model, started_s, expires_s).
# started_s is relative to the seed instant (negative = already running);
# expires_s is the monitor expiry relative to the seed instant. wire_bg derives
# elapsedS / expiresInS from `now`, so every timer on the wire moves.
_BG_ITEMS: dict[str, tuple[tuple[str, str, str | None, float, float | None], ...]] = {
    "demo-claude-edit": (
        ("shell", "gradle assemble debug", None, -360.0, None),
        ("agent", "review refactor", _CLAUDE_MODEL, -180.0, None),
    ),
    "demo-claude-bash": (
        ("monitor", "watch test run", None, -120.0, 720.0),
    ),
    "demo-claude-bg": (
        ("agent", "audit schema drift", _CLAUDE_MODEL, -1500.0, None),
        ("monitor", "watch build queue", None, -900.0, 3000.0),
    ),
    "demo-codex-bash": (
        ("agent", "map endpoints", _CODEX_MODEL, -540.0, None),
        ("monitor", "watch db migrations", None, -300.0, 1980.0),
    ),
}
# The motion loop's own bg work runs only during its background phase.
_LOOP_BG_ITEMS: tuple[tuple[str, str, str | None, float, float | None], ...] = (
    ("shell", "sync fixtures", None, 0.0, None),
    ("monitor", "watch replay", None, 0.0, LOOP_IDLE_AT),
)
# Cheap deterministic churn: one tile rotates its tool target while it lives.
_CHURN_SOURCE = "demo-claude-grep"
_CHURN_TARGETS = ("TODO", "FIXME", "HACK", "XXX")
_CHURN_SECONDS = 8.0


def _tile(source: str, *, provider: str = _CLAUDE, project: str = "nebula-api",
          state: str = "working", tool: str | None = None, target: str = "",
          age: float = 0.0, turn: float | None = None,
          model: str = _CLAUDE_MODEL, live: bool = True) -> dict[str, Any]:
    return {
        "source": source, "provider": provider, "project": project,
        "state": state, "tool": tool, "target": target,
        "age": float(age), "turn": turn, "model": model, "live": live,
    }


def _claude_tiles(scene: str, max_sessions: int) -> list[dict[str, Any]]:
    tiles = [_tile(src, tool=tool, target=target, project=project)
             for tool, target, src, project in _CLAUDE_TOOLS]
    if scene == "ten":
        return tiles[:10]
    tiles.append(_tile(_THINKING_SOURCE, project="docs-site"))  # no-tool thinking
    tiles.append(_tile(_OTHER_SOURCE, tool=_OTHER_TOOL, target="plan",
                       project="rust-ledger"))  # other-tool fallback
    tiles.append(_tile("demo-claude-idle30", state="idle", project="pixel-garden",
                       age=30 * 60.0, live=False))
    tiles.append(_tile("demo-claude-idle90", state="idle", project="ml-notebooks",
                       age=90 * 60.0, live=False))
    tiles.append(_tile("demo-claude-done", state="done", project="nebula-api",
                       age=5.0, turn=133.0))
    tiles.append(_tile("demo-claude-waiting", state="waiting", tool="Bash",
                       target="gradlew", project="docs-site", age=10.0))
    # standing background session: old idle turn, running subagent + monitor
    tiles.append(_tile("demo-claude-bg", state="idle", project="orbit-dashboard",
                       age=45 * 60.0, live=False))
    if scene == "overflow":
        need = max(max_sessions + 4, len(tiles) + 1) - len(tiles)
        for i in range(need):
            tool, target, _src, _proj = _CLAUDE_TOOLS[i % len(_CLAUDE_TOOLS)]
            tiles.append(_tile(f"demo-claude-extra-{i:02d}", tool=tool,
                               target=target,
                               project=PROJECTS[i % len(PROJECTS)]))
    return tiles


def _codex_tiles(scene: str) -> list[dict[str, Any]]:
    if scene != "default":
        return []
    return [
        _tile("demo-codex-bash", provider=_CODEX, project="nebula-api",
              tool="Bash", target="pytest", model=_CODEX_MODEL),
        _tile("demo-codex-idle30", provider=_CODEX, project="nebula-api",
              state="idle", age=30 * 60.0, model=_CODEX_MODEL, live=False),
        _tile("demo-codex-waiting", provider=_CODEX, project="rust-ledger",
              state="waiting", tool="Read", target="schema.sql", age=10.0,
              model=_CODEX_MODEL),
        _tile("demo-codex-done", provider=_CODEX, project="docs-site",
              state="done", age=5.0, turn=64.0, model=_CODEX_MODEL),
    ]


def _bg_item_dicts(
    specs: tuple[tuple[str, str, str | None, float, float | None], ...],
    anchor: datetime, key: str,
) -> list[dict[str, Any]]:
    """scan_background-shaped items so `wire_bg` shapes the contract object."""
    return [
        {
            "kind": kind,
            "id": f"{key}-{i}",
            "tool_use_id": f"{key}-{i}",
            "title": title,
            "started_at": anchor + timedelta(seconds=started),
            "expires_at": (anchor + timedelta(seconds=expires)
                           if expires is not None else None),
            "model": model,
            "async": False,
        }
        for i, (kind, title, model, started, expires) in enumerate(specs)
    ]


class DemoScenario:
    """Writes the scripted population and the live loops into the demo store.

    `seed()` runs before AgentCore absorbs history, so seeded transitions become
    notifications silently. `step()` advances the two live loops (banner:
    working -> waiting -> finished; motion: working -> background -> idle --
    distinct ids per cycle, created lazily on their first tick so a single
    `--once` cut shows exactly the seeded desk) and holds the active tiles'
    leases. It stays idempotent per timestamp and cheap per call.
    """

    def __init__(self, cfg: Any, scene: str = "default", *,
                 host_name: str | None = None) -> None:
        if scene not in SCENES:
            raise ValueError(f"unknown demo scene: {scene!r}")
        self.cfg = cfg
        self.scene = scene
        # Demo-only second PC (hub tests): its projects get a distinct suffix so
        # the same demo repo on two PCs shows as two projects.
        self._project_suffix = f"-{host_name.lower()}" if host_name else ""
        self.max_sessions = int(getattr(cfg, "max_sessions_per_provider", 20))
        self._lock = threading.RLock()
        self._started: datetime | None = None
        self._last_step: datetime | None = None
        self._cycle_state: tuple[int, str] | None = None
        self._loop_state: tuple[int, str] | None = None
        self._churn_idx = -1
        self._ended: set[str] = set()
        self._claude_tiles = _claude_tiles(scene, self.max_sessions)
        self._codex_tiles = _codex_tiles(scene)
        for t in self._claude_tiles + self._codex_tiles:
            t["project"] = self._project(t["project"])
        self._live_tiles = [
            t for t in self._claude_tiles + self._codex_tiles if t["live"]
        ]
        self._cycle = scene == "default"

    def _project(self, name: str) -> str:
        return name + self._project_suffix

    # -- helpers ----------------------------------------------------------
    def started(self, now: datetime) -> datetime:
        if self._started is None:
            self._started = now
        return self._started

    def mark_ended(self, source: str) -> None:
        """POST /end dropped this demo session: never write it again.

        Its store row is already marked ended (drops off the wire at once);
        stopping the synthetic writes keeps it from being re-opened by the
        next tick's last_activity_at churn.
        """
        with self._lock:
            self._ended.add(str(source or ""))

    def _ctx_size(self, model: str) -> int | None:
        table = getattr(self.cfg, "context_table", None)
        if isinstance(table, dict):
            return table.get(model)
        return None

    def _loop_phase(self, now: datetime) -> tuple[int, str]:
        elapsed = max(0.0, (now - self.started(now)).total_seconds())
        cycle_no = int(elapsed // CYCLE_SECONDS)
        within = elapsed % CYCLE_SECONDS
        phase = ("working" if within < LOOP_BG_AT
                 else "background" if within < LOOP_IDLE_AT else "idle")
        return cycle_no, phase

    def bg_for_sessions(self, provider: str, now: datetime) -> dict[str, Any]:
        """Contract `bg` object per opaque id (wire_bg-shaped), from `now`.

        Standing items anchor at the seed instant; the motion loop's items
        anchor at its cycle start and exist only during the background phase
        (expired monitors drop at publish time like any real feed).
        """
        with self._lock:
            out: dict[str, Any] = {}
            anchor = self._started or now
            for tile in self._claude_tiles + self._codex_tiles:
                if tile["provider"] != provider or tile["source"] in self._ended:
                    continue
                specs = _BG_ITEMS.get(tile["source"])
                if specs:
                    out[opaque_session_id(tile["source"])] = wire_bg(
                        _bg_item_dicts(specs, anchor, tile["source"]), now)
            if provider == _CLAUDE and self._cycle:
                cycle_no, phase = self._loop_phase(now)
                source = f"demo-loop-{cycle_no}"
                if phase == "background" and source not in self._ended:
                    cycle_start = anchor + timedelta(
                        seconds=CYCLE_SECONDS * cycle_no)
                    out[opaque_session_id(source)] = wire_bg(
                        _bg_item_dicts(_LOOP_BG_ITEMS, cycle_start, source), now)
            return out

    def _seed_meta(self, store: Store, now: datetime) -> None:
        now_s = rfc3339(now)
        # Same 1..3 min backdate as step(): the first snapshot before any
        # step() tick must already read "updated 1m/2m/3m ago", never 0m.
        fresh_at = rfc3339(now - timedelta(
            minutes=1 + int(now.timestamp() // 60) % 3))
        # Three Claude windows, prototype levels (28% / 62% / 9%).
        store.set_meta(f"{_CLAUDE}:limits", {
            "windows": [
                {"kind": "five_hour", "usedPercent": 28.0,
                 "resetsAt": rfc3339(now + timedelta(hours=2, minutes=15)),
                 "label": "5-hour"},
                {"kind": "weekly", "usedPercent": 62.0,
                 "resetsAt": rfc3339(now + timedelta(days=4)),
                 "label": "Weekly"},
                {"kind": "model_weekly", "usedPercent": 9.0,
                 "resetsAt": rfc3339(now + timedelta(days=4)),
                 "label": "Fable"},
            ],
            "observedAt": fresh_at,
            "planLabel": _CLAUDE_PLAN_LABEL,
        })
        # Codex: two windows, prototype levels (55% / 84%).
        store.set_meta(f"{_CODEX}:rate_windows", {
            "windows": [
                {"kind": "five_hour", "usedPercent": 55.0,
                 "resetsAt": rfc3339(now + timedelta(hours=2)),
                 "label": "5-hour"},
                {"kind": "weekly", "usedPercent": 84.0,
                 "resetsAt": rfc3339(now + timedelta(days=3)),
                 "label": "Weekly"},
            ],
            "observedAt": fresh_at,
        })
        # 7-day cost history (limits-page bar chart) comes from _CLAUDE_WEEK /
        # _CODEX_WEEK via the demo providers' snapshot() override.
        for pid in (_CLAUDE, _CODEX):
            store.set_meta(f"{pid}:local_log_last_success", now_s)
            store.set_meta(f"{pid}:local_log_last_attempt", now_s)
            store.set_meta(f"{pid}:local_log_error", None)

    def _add_usage(self, store: Store, *, provider: str, opaque: str,
                   source: str, project: str, model: str, ts: datetime,
                   dedup_key: str,
                   tokens: tuple[int, int, int, int] | None = None) -> None:
        if tokens is None:
            tokens = ((3000, 18000, 1200, 350) if provider == _CLAUDE
                      else (1500, 9000, 600, 800))
        obs = make_observation(
            provider=provider, source_id="local_log", session_opaque=opaque,
            project=project, ts=ts, model=model,
            input_tokens=tokens[0], cache_read_tokens=tokens[1],
            cache_write_tokens=tokens[2], output_tokens=tokens[3],
            dedup_key=dedup_key,
        )
        store.add_observation(obs, merge="max")
        store.merge_session_fields(
            provider=provider, opaque_id=opaque, source_id=source,
            fields={"cost_usd": session_cost_usd(store, provider, opaque,
                                                 self.cfg.price_table)},
        )

    def _seed_tile(self, store: Store, tile: dict[str, Any], now: datetime) -> None:
        provider = tile["provider"]
        source = tile["source"]
        opaque = opaque_session_id(source)
        ts = now - timedelta(seconds=tile["age"])
        ts_s = rfc3339(ts)
        pending = ([{"id": f"tool-{source}", "name": tile["tool"]}]
                   if tile["state"] == "waiting" and tile["tool"] else [])
        apply_state_change(
            store, provider=provider, opaque_id=opaque, source_id=source,
            new_state=tile["state"], ts=ts, project=tile["project"],
            model=tile["model"], pending_tools=pending, dedup_suffix="seed",
        )
        fields: dict[str, Any] = {
            "last_activity_at": ts_s,
            "started_at": rfc3339(ts - timedelta(minutes=7)),
            "cwd": "C:\\demo\\" + tile["project"],
            "context_used_tokens": 45000,
            "context_size_tokens": self._ctx_size(tile["model"]),
        }
        if tile["tool"]:
            fields.update({
                "tool_action": "use", "tool_id": f"tool-{source}",
                "tool_name": tile["tool"], "tool_target": tile["target"],
            })
        if tile["turn"]:
            fields.update({
                "turn_started_at": rfc3339(ts - timedelta(seconds=tile["turn"])),
                "turn_ended_at": ts_s,
            })
        store.merge_session_fields(provider=provider, opaque_id=opaque,
                                   source_id=source, fields=fields)
        self._add_usage(store, provider=provider, opaque=opaque, source=source,
                        project=tile["project"], model=tile["model"], ts=ts,
                        dedup_key=f"demo|{provider}|{source}|seed")

    def _seed_history(self, store: Store, now: datetime) -> None:
        """Older usage so totals.sevenDay is non-zero and above totals.today."""
        hist = (
            (_CLAUDE, "demo-claude-edit", _CLAUDE_MODEL, 2,
             (8000, 42000, 3000, 900)),
            (_CLAUDE, "demo-claude-bash", _CLAUDE_MODEL, 3,
             (6000, 30000, 2500, 700)),
            (_CODEX, "demo-codex-bash", _CODEX_MODEL, 2,
             (4000, 20000, 1500, 1800)),
            (_CODEX, "demo-codex-bash", _CODEX_MODEL, 4,
             (3500, 15000, 1200, 1500)),
        )
        for provider, source, model, days, tokens in hist:
            opaque = opaque_session_id(source)
            self._add_usage(store, provider=provider, opaque=opaque,
                            source=source, project=self._project("nebula-api"), model=model,
                            ts=now - timedelta(days=days),
                            dedup_key=f"demo|{provider}|{source}|hist{days}d",
                            tokens=tokens)

    # -- seeding ----------------------------------------------------------
    def seed(self, store: Store, now: datetime) -> None:
        """Write the scripted population. Run BEFORE AgentCore absorbs history.

        The live loops start lazily on their first `step()` tick (distinct
        session id per cycle), so a single `--once` cut is exactly the desk.
        """
        with self._lock:
            self.started(now)
            self._last_step = now
            if self.scene == "empty":
                return
            self._seed_meta(store, now)
            for tile in self._claude_tiles + self._codex_tiles:
                self._seed_tile(store, tile, now)
            self._seed_history(store, now)

    # -- live loops -------------------------------------------------------
    def step(self, store: Store, now: datetime) -> None:
        """Advance both loops and hold active leases. Idempotent per timestamp."""
        with self._lock:
            if self._started is None:
                self.seed(store, now)
                return
            if now == self._last_step:
                return
            self._last_step = now
            if self.scene == "empty":
                return
            now_s = rfc3339(now)
            for tile in self._live_tiles:
                if tile["source"] in self._ended:
                    continue  # ended sessions stay ended (see mark_ended)
                opaque = opaque_session_id(tile["source"])
                store.merge_session_fields(
                    provider=tile["provider"], opaque_id=opaque,
                    source_id=tile["source"], fields={"last_activity_at": now_s},
                )
            # Sources keep reporting: freshness stays live like a real feed.
            # Usage freshness tracks wall time 1..3 min back (cycling per
            # wall-clock minute): the header reads "updated 1m/2m/3m ago"
            # forever instead of aging past the freshness budget.
            fresh_at = rfc3339(now - timedelta(
                minutes=1 + int(now.timestamp() // 60) % 3))
            for key in (f"{_CLAUDE}:limits", f"{_CODEX}:rate_windows"):
                meta = store.get_meta(key)
                if isinstance(meta, dict):
                    meta["observedAt"] = fresh_at
                    store.set_meta(key, meta)
            for pid in (_CLAUDE, _CODEX):
                if not any(t["provider"] == pid for t in
                           self._claude_tiles + self._codex_tiles):
                    continue
                store.set_meta(f"{pid}:local_log_last_success", now_s)
                store.set_meta(f"{pid}:local_log_last_attempt", now_s)
            if self._cycle:
                # Loops start on the first real tick after start (not the
                # seeding call's own microsecond-delta step), so a single
                # `--once` cut is exactly the seeded desk.
                if (now - self.started(now)).total_seconds() >= 1.0:
                    self._advance_cycle(store, now)
                    self._advance_bg_loop(store, now)
                    self._churn(store, now)

    def _churn(self, store: Store, now: datetime) -> None:
        """Deterministic tiny churn: one tile rotates its tool target."""
        elapsed = max(0.0, (now - self.started(now)).total_seconds())
        idx = int(elapsed // _CHURN_SECONDS) % len(_CHURN_TARGETS)
        if idx == self._churn_idx or _CHURN_SOURCE in self._ended:
            return
        self._churn_idx = idx
        store.merge_session_fields(
            provider=_CLAUDE, opaque_id=opaque_session_id(_CHURN_SOURCE),
            source_id=_CHURN_SOURCE,
            fields={"tool_action": "use",
                    "tool_id": f"tool-{_CHURN_SOURCE}",
                    "tool_name": "Grep",
                    "tool_target": _CHURN_TARGETS[idx],
                    "last_activity_at": rfc3339(now)},
        )

    def _advance_cycle(self, store: Store, now: datetime) -> None:
        """Banner loop: one claude session per cycle, working -> waiting -> done."""
        elapsed = max(0.0, (now - self.started(now)).total_seconds())
        cycle_no = int(elapsed // CYCLE_SECONDS)
        within = elapsed % CYCLE_SECONDS
        phase = ("working" if within < CYCLE_WAITING_AT
                 else "waiting" if within < CYCLE_DONE_AT else "done")
        source = f"demo-cycle-{cycle_no}"
        opaque = opaque_session_id(source)
        now_s = rfc3339(now)
        if source in self._ended:
            self._cycle_state = (cycle_no, phase)  # ended: never write again
            return
        if self._cycle_state == (cycle_no, phase):
            store.merge_session_fields(
                provider=_CLAUDE, opaque_id=opaque, source_id=source,
                fields={"last_activity_at": now_s},
            )
            return
        first = store.get_session(_CLAUDE, opaque) is None
        cycle_start = self.started(now) + timedelta(seconds=CYCLE_SECONDS * cycle_no)
        pending: list[dict[str, Any]] = (
            [] if phase == "done" else [{"id": f"tool-cycle-{cycle_no}",
                                         "name": "Bash"}])
        apply_state_change(
            store, provider=_CLAUDE, opaque_id=opaque, source_id=source,
            new_state=phase, ts=now, project=self._project(CYCLE_PROJECT), model=_CLAUDE_MODEL,
            pending_tools=pending, dedup_suffix=f"cycle-{cycle_no}",
        )
        fields: dict[str, Any] = {"last_activity_at": now_s}
        if first:
            fields["started_at"] = rfc3339(cycle_start)
        if phase != "done":
            fields.update({
                "tool_action": "use", "tool_id": f"tool-cycle-{cycle_no}",
                "tool_name": "Bash", "tool_target": "gradlew",
            })
        store.merge_session_fields(provider=_CLAUDE, opaque_id=opaque,
                                   source_id=source, fields=fields)
        self._cycle_state = (cycle_no, phase)
        self._add_usage(store, provider=_CLAUDE, opaque=opaque, source=source,
                        project=self._project(CYCLE_PROJECT), model=_CLAUDE_MODEL, ts=now,
                        dedup_key=f"demo|cycle|{cycle_no}|{phase}")

    def _advance_bg_loop(self, store: Store, now: datetime) -> None:
        """Motion loop: one claude session per cycle, working -> background -> idle.

        The background phase is the raw idle state plus running `bg` work (the
        wire resolves that as "background"); its transition to idle is
        notification-silent (only waiting/done ever notify).
        """
        cycle_no, phase = self._loop_phase(now)
        source = f"demo-loop-{cycle_no}"
        opaque = opaque_session_id(source)
        now_s = rfc3339(now)
        if source in self._ended:
            self._loop_state = (cycle_no, phase)  # ended: never write again
            return
        if self._loop_state == (cycle_no, phase):
            store.merge_session_fields(
                provider=_CLAUDE, opaque_id=opaque, source_id=source,
                fields={"last_activity_at": now_s},
            )
            return
        first = store.get_session(_CLAUDE, opaque) is None
        cycle_start = self.started(now) + timedelta(seconds=CYCLE_SECONDS * cycle_no)
        apply_state_change(
            store, provider=_CLAUDE, opaque_id=opaque, source_id=source,
            new_state="working" if phase == "working" else "idle", ts=now,
            project=self._project(LOOP_PROJECT), model=_CLAUDE_MODEL, pending_tools=[],
            dedup_suffix=f"loop-{cycle_no}",
        )
        fields: dict[str, Any] = {
            "last_activity_at": now_s,
            "cwd": "C:\\demo\\" + self._project(LOOP_PROJECT),
        }
        if first:
            fields["started_at"] = rfc3339(cycle_start)
        if phase == "working":
            fields.update({
                "tool_action": "use", "tool_id": f"tool-loop-{cycle_no}",
                "tool_name": "Bash", "tool_target": "pytest",
            })
        store.merge_session_fields(provider=_CLAUDE, opaque_id=opaque,
                                   source_id=source, fields=fields)
        self._loop_state = (cycle_no, phase)
        if phase != "idle":
            self._add_usage(store, provider=_CLAUDE, opaque=opaque,
                            source=source, project=self._project(LOOP_PROJECT),
                            model=_CLAUDE_MODEL, ts=now,
                            dedup_key=f"demo|loop|{cycle_no}|{phase}")


def _prototype_totals(snap: dict[str, Any], week: list[float]) -> None:
    """B8: demo cost totals = the prototype week, bars/total/avg consistent."""
    totals = snap["totals"]
    totals["dayCosts"] = list(week)
    totals["today"]["costUsd"] = week[6]
    totals["sevenDay"]["costUsd"] = sum(week)

class DemoClaudeProvider(ClaudeProvider):
    """Production ClaudeProvider; ingest is the demo scenario writer."""

    def __init__(self, cfg: Any = None, scenario: DemoScenario | None = None) -> None:
        super().__init__(cfg)
        self.scenario = scenario if scenario is not None else DemoScenario(self.cfg)

    def ingest(self, store: Store, now: datetime) -> None:
        self.scenario.step(store, now)

    def live_tail(self, store: Store, now: datetime) -> None:  # noqa: ARG002
        return None

    def on_session_ended(self, source_id: str) -> None:
        self.scenario.mark_ended(source_id)

    def _bg_for_sessions(self, store: Store, now: datetime) -> dict[str, Any]:  # noqa: ARG002
        return self.scenario.bg_for_sessions(_CLAUDE, now)

    def snapshot(self, store: Store, now: datetime,
                 price_table: dict[str, dict[str, float]],
                 cfg: Any) -> dict[str, Any]:
        snap = super().snapshot(store, now, price_table, cfg)
        week = _BIGSPEND_WEEK if self.scenario.scene == "bigspend" else _CLAUDE_WEEK
        _prototype_totals(snap, week)
        return snap


class DemoCodexProvider(CodexProvider):
    """Production CodexProvider; ingest is the demo scenario writer."""

    def __init__(self, cfg: Any = None, scenario: DemoScenario | None = None) -> None:
        super().__init__(cfg)
        self.scenario = scenario if scenario is not None else DemoScenario(self.cfg)

    def ingest(self, store: Store, now: datetime) -> None:
        self.scenario.step(store, now)

    def live_tail(self, store: Store, now: datetime) -> None:  # noqa: ARG002
        return None

    def on_session_ended(self, source_id: str) -> None:
        self.scenario.mark_ended(source_id)

    def _bg_for_sessions(self, store: Store, now: datetime) -> dict[str, Any]:  # noqa: ARG002
        return self.scenario.bg_for_sessions(_CODEX, now)

    def snapshot(self, store: Store, now: datetime,
                 price_table: dict[str, dict[str, float]],
                 cfg: Any) -> dict[str, Any]:
        # CodexProvider.snapshot has no bg hook: attach the scenario's bg after
        # the production snapshot (idle + bg resolves to "background", matching
        # sessions_wire's with_background).
        snap = super().snapshot(store, now, price_table, cfg)
        _prototype_totals(snap, _CODEX_WEEK)
        snap["planLabel"] = _CODEX_PLAN_LABEL  # real Codex has no plan signal
        bg_by_opaque = self._bg_for_sessions(store, now) or {}
        for sess in snap.get("sessions") or []:
            bg = bg_by_opaque.get(str(sess.get("opaqueId") or ""))
            if bg:
                sess["bg"] = bg
                if sess.get("state") == "idle":
                    sess["state"] = "background"
        return snap


def build_demo_providers(cfg: Any, *, store: Store | None = None,
                         scenario: DemoScenario | None = None) -> list[Any]:
    """Real provider ids 'claude' and 'codex' on the shared (isolated) store."""
    scen = scenario if scenario is not None else DemoScenario(cfg)
    return [DemoClaudeProvider(cfg, scen), DemoCodexProvider(cfg, scen)]
