"""SQLite persistence: file offsets, observations, sessions, transitions, notifications, meta."""

from __future__ import annotations

import json
import os
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterator

SCHEMA = """
CREATE TABLE IF NOT EXISTS files (
  path TEXT PRIMARY KEY,
  size INTEGER NOT NULL DEFAULT 0,
  mtime REAL NOT NULL DEFAULT 0,
  offset INTEGER NOT NULL DEFAULT 0,
  identity TEXT NOT NULL DEFAULT '',
  last_read_at TEXT
);
CREATE TABLE IF NOT EXISTS observations (
  dedup_key TEXT PRIMARY KEY,
  provider TEXT NOT NULL,
  source_id TEXT NOT NULL,
  session_opaque TEXT NOT NULL,
  project TEXT NOT NULL DEFAULT '',
  ts_utc TEXT NOT NULL,
  model TEXT NOT NULL DEFAULT '',
  input_tokens INTEGER NOT NULL DEFAULT 0,
  cache_read_tokens INTEGER NOT NULL DEFAULT 0,
  cache_write_tokens INTEGER NOT NULL DEFAULT 0,
  output_tokens INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_obs_ts ON observations (ts_utc);
CREATE INDEX IF NOT EXISTS idx_obs_provider_ts ON observations (provider, ts_utc);
CREATE INDEX IF NOT EXISTS idx_obs_session ON observations (provider, session_opaque);
CREATE TABLE IF NOT EXISTS sessions (
  provider TEXT NOT NULL,
  opaque_id TEXT NOT NULL,
  source_id TEXT NOT NULL,
  project TEXT NOT NULL DEFAULT '',
  model TEXT NOT NULL DEFAULT '',
  state TEXT NOT NULL DEFAULT 'unknown',
  last_activity TEXT NOT NULL,
  entered_state_at TEXT,
  pending_tools TEXT NOT NULL DEFAULT '[]',
  cwd TEXT,
  tool_id TEXT,
  tool_name TEXT,
  tool_target TEXT,
  started_at TEXT,
  last_activity_at TEXT,
  turn_started_at TEXT,
  turn_ended_at TEXT,
  last_turn_duration_seconds REAL,
  context_used_tokens INTEGER,
  context_size_tokens INTEGER,
  cost_usd REAL,
  ended_at TEXT,
  title TEXT,
  title_source TEXT,
  PRIMARY KEY (provider, opaque_id)
);
CREATE TABLE IF NOT EXISTS transitions (
  dedup_key TEXT PRIMARY KEY,
  provider TEXT NOT NULL,
  opaque_id TEXT NOT NULL,
  from_state TEXT NOT NULL,
  to_state TEXT NOT NULL,
  at_utc TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trans_session ON transitions (provider, opaque_id, at_utc);
CREATE TABLE IF NOT EXISTS notifications (
  id TEXT PRIMARY KEY,
  provider_id TEXT NOT NULL,
  session_id TEXT NOT NULL,
  project TEXT NOT NULL DEFAULT '',
  kind TEXT NOT NULL,
  occurred_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_notif_occurred ON notifications (occurred_at);
CREATE TABLE IF NOT EXISTS provider_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
"""

# v1 = pre-session-columns baseline (implicit, no row written); v2 = session
# columns. Later additive columns (ended_at, title) ride the same version: the
# migration is gated by column existence, so an already-migrated v2 database
# still gains them on open. The marker value 2 is part of the test contract.
SCHEMA_VERSION = 2


def _is_polling_meta(key: str) -> bool:
    """True for bookkeeping stamps written on every poll.

    Polling metadata never counts as content: it must not invalidate cached
    transition/fingerprint work (the revision counter, reader bookkeeping and
    attempt stamps are the classic offenders). Anything that can change what
    the wire shows is content and does count -- e.g. local_log_last_success,
    whose age drives the freshness stale flag.
    """
    return (
        key in ("revision", "schema_version", "auth:token")
        or key.endswith(":local_log_last_attempt")
        or key.endswith(":fields_backfill_done")
        or key.endswith(":custom_title_backfill_done")
        or key.endswith(":limits_last_attempt")
    )

# Columns added by the session-fields migrations (name, declaration).
_SESSION_COLUMNS: tuple[tuple[str, str], ...] = (
    ("cwd", "TEXT"),
    ("tool_id", "TEXT"),
    ("tool_name", "TEXT"),
    ("tool_target", "TEXT"),
    ("started_at", "TEXT"),
    ("last_activity_at", "TEXT"),
    ("turn_started_at", "TEXT"),
    ("turn_ended_at", "TEXT"),
    ("last_turn_duration_seconds", "REAL"),
    ("context_used_tokens", "INTEGER"),
    ("context_size_tokens", "INTEGER"),
    ("cost_usd", "REAL"),
    ("ended_at", "TEXT"),
    ("title", "TEXT"),
    ("title_source", "TEXT"),
)


def rfc3339(dt: datetime) -> str:
    """UTC RFC 3339 with Z suffix (seconds precision)."""
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_rfc3339(value: str | None) -> datetime | None:
    if not value or not isinstance(value, str):
        return None
    try:
        text = value.strip()
        if text.endswith(("Z", "z")):
            text = text[:-1] + "+00:00"
        dt = datetime.fromisoformat(text)
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt


def turn_duration_seconds(start: str | None, end: str | None) -> float | None:
    """Seconds from turn start to turn end; None when unknown or negative."""
    start_dt = parse_rfc3339(start)
    end_dt = parse_rfc3339(end)
    if start_dt is None or end_dt is None or end_dt < start_dt:
        return None
    return (end_dt - start_dt).total_seconds()

# Synthetic wire model of the C9 evidence harness: with zero tokens it is
# throwaway junk and must never show (G4).
_SYNTHETIC_MODEL = "<synthetic>"

def _path_key(path: Any) -> str:
    """Normalized path key: unified separators, trailing sep dropped, casefold."""
    return str(path or "").replace("\\", "/").rstrip("/").casefold()

def _temp_roots() -> tuple[str, ...]:
    """System temp roots: %TEMP% (or %TMP%) and %LOCALAPPDATA%\\Temp."""
    roots: list[str] = []
    temp = os.environ.get("TEMP") or os.environ.get("TMP") or ""
    if temp:
        roots.append(temp)
    local = os.environ.get("LOCALAPPDATA") or ""
    if local:
        roots.append(os.path.join(local, "Temp"))
    return tuple(roots)

def is_throwaway_cwd(cwd: Any) -> bool:
    """True for a cwd under the system temp folder (G4: never shown).

    Both roots (%TEMP%, %LOCALAPPDATA%\\Temp) match case-insensitively after
    normalization. The AppData/Local/Temp suffix also matches 8.3 short-name
    paths (C:/Users/LATIOS~1/...) that do not string-match the long roots.
    """
    key = _path_key(cwd)
    if not key:
        return False
    for root in _temp_roots():
        r = _path_key(root)
        if r and (key == r or key.startswith(r + "/")):
            return True
    return key.endswith("/appdata/local/temp") or "/appdata/local/temp/" in key


class Store:
    """Single-writer SQLite store. One connection; transactions bundle offsets+writes."""

    def __init__(self, path: str | Path = "runtime/state.db") -> None:
        self.path_str = str(path)
        if self.path_str != ":memory:":
            Path(self.path_str).parent.mkdir(parents=True, exist_ok=True)
        # isolation_level=None: explicit BEGIN/COMMIT via tx() owns all transactions.
        self.conn = sqlite3.connect(self.path_str, check_same_thread=False,
                                    isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA foreign_keys=ON")
        with self.conn:
            self.conn.executescript(SCHEMA)
        self._migrate()
        # files-table row cache: tail readers poll every tracked file every
        # tick and only save_file/reset_file_offset mutate the table.
        self._file_cache: dict[str, dict[str, Any] | None] = {}
        # Content revision: bumped only by wire-visible row/meta mutations.
        # Polling metadata (attempt stamps, reader offsets, the revision
        # counter itself) never moves it, so cached transition/fingerprint
        # work survives an idle poll.
        self._content_rev = 0

    def _migrate(self) -> None:
        """Add missing session columns once; gated by column existence.

        Transactional (tx), idempotent (column existence check), resumable
        (the version marker is written only after all ALTERs commit). Never
        rebuilds the database, so notifications/transitions history survives.
        The marker check alone cannot gate: additive columns after the v2
        marker must still reach already-migrated v2 databases.
        """
        raw = self.get_meta("schema_version")
        try:
            version = int(raw) if raw is not None else 0
        except (TypeError, ValueError):
            version = 0
        existing = {r["name"] for r in self.conn.execute("PRAGMA table_info(sessions)")}
        missing = [(n, d) for n, d in _SESSION_COLUMNS if n not in existing]
        if version >= SCHEMA_VERSION and not missing:
            return
        with self.tx():
            for name, decl in missing:
                self.conn.execute(f"ALTER TABLE sessions ADD COLUMN {name} {decl}")
            self.set_meta("schema_version", SCHEMA_VERSION)

    # -- transactions -----------------------------------------------------
    @contextmanager
    def tx(self) -> Iterator[None]:
        """Bundle file offsets + observations + transitions into one commit."""
        self.conn.execute("BEGIN")
        try:
            yield
        except BaseException:
            self.conn.execute("ROLLBACK")
            raise
        else:
            self.conn.execute("COMMIT")

    def close(self) -> None:
        try:
            self.conn.close()
        except sqlite3.Error:
            pass

    @property
    def changes(self) -> int:
        """SQLite total row changes; reads never move it (idle-CPU gating)."""
        return int(self.conn.total_changes)

    @property
    def content_rev(self) -> int:
        """Monotonic content revision (wire-visible writes only)."""
        return self._content_rev

    def _touch_content(self) -> None:
        self._content_rev += 1

    # -- files ------------------------------------------------------------
    def get_file(self, path: str) -> dict[str, Any] | None:
        if path in self._file_cache:
            return self._file_cache[path]
        row = self.conn.execute("SELECT * FROM files WHERE path = ?", (path,)).fetchone()
        cached = dict(row) if row else None
        self._file_cache[path] = cached
        return cached

    def reset_file_offset(self, path: str) -> None:
        """Force the next read of this file to start over (idempotent replay).

        Re-reads are safe: observations/transitions dedup by key and session
        field merges keep earliest/latest clocks.
        """
        self.conn.execute("UPDATE files SET offset = 0 WHERE path = ?", (path,))
        self._file_cache.pop(path, None)

    def backfill_paths(self, provider: str) -> list[str]:
        """Transcript paths whose session rows predate field extraction.

        A row is deficient when started_at is missing, or later than its
        session's first observation timestamp: records read before the
        session-field extraction existed never re-fill, because the JSONL
        reader never re-reads consumed bytes. Path == {sessionId}.jsonl is
        how Claude Code names transcripts; unmatched ids yield no path
        (nothing to re-read).
        """
        rows = self.conn.execute(
            """SELECT s.source_id AS sid, s.started_at AS started,
                      MIN(o.ts_utc) AS first_obs
               FROM sessions s
               LEFT JOIN observations o
                 ON o.provider = s.provider AND o.session_opaque = s.opaque_id
               WHERE s.provider = ?
               GROUP BY s.opaque_id""",
            (provider,),
        ).fetchall()
        deficient = set()
        for r in rows:
            started = r["started"]
            first = r["first_obs"]
            if started is not None and (first is None or first >= started):
                continue
            sid = str(r["sid"] or "")
            if sid:
                deficient.add(sid)
        if not deficient:
            return []
        out: list[str] = []
        for f in self.conn.execute("SELECT path FROM files").fetchall():
            path = str(f["path"] or "")
            stem = path.replace("\\", "/").rsplit("/", 1)[-1]
            if stem.endswith(".jsonl") and stem[:-len(".jsonl")] in deficient:
                out.append(path)
        return out

    def save_file(self, path: str, *, size: int, mtime: float, offset: int,
                  identity: str, last_read_at: str | None = None) -> None:
        self.conn.execute(
            """INSERT INTO files (path, size, mtime, offset, identity, last_read_at)
               VALUES (?, ?, ?, ?, ?, ?)
               ON CONFLICT(path) DO UPDATE SET
                 size=excluded.size, mtime=excluded.mtime, offset=excluded.offset,
                 identity=excluded.identity, last_read_at=excluded.last_read_at""",
            (path, size, mtime, offset, identity, last_read_at),
        )
        self._file_cache.pop(path, None)

    # -- observations -----------------------------------------------------
    def add_observation(self, obs: dict[str, Any], *, merge: str = "ignore") -> bool:
        """Insert observation. merge='max' keeps the max per token bucket on conflict.

        Returns True when the row was inserted or merged, False when a duplicate
        was ignored (identical dedup_key, merge='ignore').
        """
        cols = (
            "dedup_key", "provider", "source_id", "session_opaque", "project",
            "ts_utc", "model", "input_tokens", "cache_read_tokens",
            "cache_write_tokens", "output_tokens", "created_at",
        )
        if "created_at" not in obs:
            obs = {**obs, "created_at": rfc3339(datetime.now(timezone.utc))}
        values = tuple(obs[c] for c in cols)
        placeholders = ", ".join("?" for _ in cols)
        if merge == "max":
            self.conn.execute(
                f"""INSERT INTO observations ({', '.join(cols)}) VALUES ({placeholders})
                    ON CONFLICT(dedup_key) DO UPDATE SET
                      input_tokens = MAX(input_tokens, excluded.input_tokens),
                      cache_read_tokens = MAX(cache_read_tokens, excluded.cache_read_tokens),
                      cache_write_tokens = MAX(cache_write_tokens, excluded.cache_write_tokens),
                      output_tokens = MAX(output_tokens, excluded.output_tokens)""",
                values,
            )
            self._touch_content()
            return True
        cur = self.conn.execute(
            f"""INSERT OR IGNORE INTO observations ({', '.join(cols)}) VALUES ({placeholders})""",
            values,
        )
        if cur.rowcount > 0:
            self._touch_content()
        return cur.rowcount > 0

    def get_observation(self, dedup_key: str) -> dict[str, Any] | None:
        row = self.conn.execute(
            "SELECT * FROM observations WHERE dedup_key = ?", (dedup_key,)
        ).fetchone()
        return dict(row) if row else None

    def query_observations(self, provider: str | None = None, *,
                           since_utc: str | None = None,
                           until_utc: str | None = None) -> list[dict[str, Any]]:
        sql = "SELECT * FROM observations"
        clauses: list[str] = []
        args: list[Any] = []
        if provider is not None:
            clauses.append("provider = ?")
            args.append(provider)
        if since_utc is not None:
            clauses.append("ts_utc >= ?")
            args.append(since_utc)
        if until_utc is not None:
            clauses.append("ts_utc < ?")
            args.append(until_utc)
        if clauses:
            sql += " WHERE " + " AND ".join(clauses)
        sql += " ORDER BY ts_utc ASC"
        return [dict(r) for r in self.conn.execute(sql, args).fetchall()]

    def session_token_totals(self, provider: str) -> dict[str, int]:
        rows = self.conn.execute(
            """SELECT session_opaque,
                      SUM(input_tokens + cache_read_tokens + cache_write_tokens + output_tokens) AS t
               FROM observations WHERE provider = ? GROUP BY session_opaque""",
            (provider,),
        ).fetchall()
        return {r["session_opaque"]: int(r["t"] or 0) for r in rows}

    def session_model_buckets(self, provider: str,
                              opaque_id: str) -> dict[str, dict[str, int]]:
        """Disjoint token buckets per model for one session (whole lifetime).

        Observations are already deduplicated (dedup_key), so each response is
        counted once; input / cache_read / cache_write / output never overlap.
        """
        rows = self.conn.execute(
            """SELECT model,
                      SUM(input_tokens) AS input_tokens,
                      SUM(cache_read_tokens) AS cache_read_tokens,
                      SUM(cache_write_tokens) AS cache_write_tokens,
                      SUM(output_tokens) AS output_tokens
               FROM observations
               WHERE provider = ? AND session_opaque = ?
               GROUP BY model""",
            (provider, opaque_id),
        ).fetchall()
        return {
            str(r["model"] or ""): {
                "input_tokens": int(r["input_tokens"] or 0),
                "cache_read_tokens": int(r["cache_read_tokens"] or 0),
                "cache_write_tokens": int(r["cache_write_tokens"] or 0),
                "output_tokens": int(r["output_tokens"] or 0),
            }
            for r in rows
        }

    # -- sessions ---------------------------------------------------------
    def get_session(self, provider: str, opaque_id: str) -> dict[str, Any] | None:
        row = self.conn.execute(
            "SELECT * FROM sessions WHERE provider = ? AND opaque_id = ?",
            (provider, opaque_id),
        ).fetchone()
        return dict(row) if row else None

    def upsert_session(self, *, provider: str, opaque_id: str, source_id: str,
                       project: str | None = None, model: str | None = None,
                       state: str | None = None, last_activity: str | None = None,
                       entered_state_at: str | None = None,
                       pending_tools: list[Any] | None = None) -> None:
        existing = self.get_session(provider, opaque_id)
        if existing is None:
            self.conn.execute(
                """INSERT INTO sessions (provider, opaque_id, source_id, project, model, state,
                                         last_activity, entered_state_at, pending_tools)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    provider, opaque_id, source_id,
                    project or "", model or "",
                    state or "unknown",
                    last_activity or rfc3339(datetime.now(timezone.utc)),
                    entered_state_at,
                    json.dumps(pending_tools if pending_tools is not None else []),
                ),
            )
            self._touch_content()
            return
        merged_project = project if project not in (None, "") else existing["project"]
        merged_model = model if model not in (None, "") else existing["model"]
        merged_state = state if state is not None else existing["state"]
        merged_last = existing["last_activity"]
        if last_activity and last_activity > merged_last:
            merged_last = last_activity
        merged_entered = existing["entered_state_at"]
        if entered_state_at is not None:
            merged_entered = entered_state_at
        merged_pending = (
            json.dumps(pending_tools) if pending_tools is not None else existing["pending_tools"]
        )
        self.conn.execute(
            """UPDATE sessions SET project=?, model=?, state=?, last_activity=?,
                                  entered_state_at=?, pending_tools=?
               WHERE provider=? AND opaque_id=?""",
            (merged_project, merged_model, merged_state, merged_last,
             merged_entered, merged_pending, provider, opaque_id),
        )
        self._touch_content()

    def set_session_last_activity(self, provider: str, opaque_id: str,
                                  last_activity: str) -> None:
        """Force last_activity (demo backdating / explicit correction)."""
        self.conn.execute(
            "UPDATE sessions SET last_activity = ? WHERE provider = ? AND opaque_id = ?",
            (last_activity, provider, opaque_id),
        )
        self._touch_content()

    def mark_session_ended(self, provider: str, opaque_id: str,
                           when: str | None = None) -> None:
        """Drop the session off the wire FOR GOOD (G4: never comes back).

        `when` is the end timestamp (RFC 3339 UTC). Later transcript records
        never clear the mark (see merge_session_fields).
        """
        self.conn.execute(
            "UPDATE sessions SET ended_at = ? WHERE provider = ? AND opaque_id = ?",
            (when or rfc3339(datetime.now(timezone.utc)), provider, opaque_id),
        )
        self._touch_content()

    def merge_session_fields(self, *, provider: str, opaque_id: str, source_id: str,
                             fields: dict[str, Any]) -> None:
        """Merge transcript-extracted session fields into the session row.

        Clock rules: started_at keeps the earliest record timestamp,
        last_activity_at the latest -- both from record timestamps only
        (never file mtime / collection time). Tool state, context tokens and
        turn markers only update when this record is not older than the
        stored activity, so an older backfill cannot clobber newer state.
        cwd seeds when missing; a fresh record may refresh it. context_size
        is presence-based (a known-unknown model stores NULL, never 0).
        cost_usd is a derived value: always overwritten when provided.

        Titles: a custom rename always wins (the latest one, renaming back
        included); a summary/title entry wins unless a custom title is stored;
        a prompt title only fills an empty title (first prompt wins). Tool
        noise never carries a title.

        Ended sessions: marked ended stays ended (G4) - no record ever
        clears ended_at, the session never comes back on the wire.
        """
        if not fields:
            return
        row = self.get_session(provider, opaque_id)
        ts = fields.get("last_activity_at")
        use_tool = fields.get("tool_action") == "use"
        if row is None:
            anchor = ts or fields.get("started_at")
            if not anchor:
                return  # no trustworthy time yet: nothing to anchor a row on
            self.conn.execute(
                """INSERT INTO sessions (provider, opaque_id, source_id, state, last_activity,
                                         pending_tools, cwd, started_at, last_activity_at,
                                         tool_id, tool_name, tool_target, context_used_tokens,
                                         context_size_tokens, turn_started_at, turn_ended_at,
                                         last_turn_duration_seconds, cost_usd,
                                         title, title_source)
                   VALUES (?, ?, ?, 'unknown', ?, '[]', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    provider, opaque_id, source_id, anchor,
                    fields.get("cwd"),
                    fields.get("started_at"),
                    ts,
                    fields.get("tool_id") if use_tool else None,
                    fields.get("tool_name") if use_tool else None,
                    fields.get("tool_target") if use_tool else None,
                    fields.get("context_used_tokens") if ts else None,
                    fields.get("context_size_tokens") if ts else None,
                    fields.get("turn_started_at") if ts else None,
                    fields.get("turn_ended_at") if ts else None,
                    turn_duration_seconds(fields.get("turn_started_at"),
                                          fields.get("turn_ended_at")) if ts else None,
                    fields.get("cost_usd") if "cost_usd" in fields else None,
                    fields.get("title") or None,
                    fields.get("title_source") or None,
                ),
            )
            self._touch_content()
            return
        updates: dict[str, Any] = {}
        old_last = row["last_activity_at"]
        fresh = ts is not None and (old_last is None or ts >= old_last)
        new_title = fields.get("title")
        if new_title:
            source = fields.get("title_source")
            if (source == "custom"
                    or (source == "summary" and row.get("title_source") != "custom")
                    or not row.get("title")):
                updates["title"] = new_title
                updates["title_source"] = source or "prompt"
        if fields.get("cwd") is not None and (row["cwd"] is None or fresh):
            updates["cwd"] = fields["cwd"]
        started = fields.get("started_at")
        if started and (row["started_at"] is None or started < row["started_at"]):
            updates["started_at"] = started
        if ts and (old_last is None or ts > old_last):
            updates["last_activity_at"] = ts
        if fresh:
            action = fields.get("tool_action")
            if action == "use":
                updates["tool_id"] = fields.get("tool_id")
                updates["tool_name"] = fields.get("tool_name")
                updates["tool_target"] = fields.get("tool_target")
            elif (action == "clear" and fields.get("tool_id")
                  and fields.get("tool_id") == row["tool_id"]):
                updates["tool_id"] = None
                updates["tool_name"] = None
                updates["tool_target"] = None
            if fields.get("context_used_tokens") is not None:
                updates["context_used_tokens"] = fields["context_used_tokens"]
            if "context_size_tokens" in fields:
                updates["context_size_tokens"] = fields["context_size_tokens"]
            if fields.get("turn_started_at"):
                # a fresh prompt re-opens the turn
                updates["turn_started_at"] = fields["turn_started_at"]
            if fields.get("turn_ended_at"):
                updates["turn_ended_at"] = fields["turn_ended_at"]
                duration = turn_duration_seconds(
                    fields.get("turn_started_at") or row["turn_started_at"],
                    fields["turn_ended_at"],
                )
                if duration is not None:
                    updates["last_turn_duration_seconds"] = duration
        if "cost_usd" in fields:
            updates["cost_usd"] = fields["cost_usd"]
        if not updates:
            return
        sets = ", ".join(f"{k} = ?" for k in updates)
        self.conn.execute(
            f"UPDATE sessions SET {sets} WHERE provider = ? AND opaque_id = ?",
            (*updates.values(), provider, opaque_id),
        )
        self._touch_content()

    def list_sessions(self, provider: str | None = None, *, limit: int = 50) -> list[dict[str, Any]]:
        """Visible sessions, newest activity first (hidden rows filtered out).

        Hidden (G4, never on the wire): sessions marked ended (ended forever),
        throwaway temp-folder cwds, and `<synthetic>` models with zero tokens.
        """
        if provider is None:
            rows = self.conn.execute(
                "SELECT * FROM sessions ORDER BY last_activity DESC LIMIT ?", (limit,)
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM sessions WHERE provider = ? ORDER BY last_activity DESC LIMIT ?",
                (provider, limit),
            ).fetchall()
        return [r for r in (dict(x) for x in rows) if not self._hidden_session(r)]

    def sessions_with_cwd(self, cwd: Any) -> list[dict[str, Any]]:
        """All stored sessions whose cwd normalizes to the same key.

        Safety input for /end process matching (G1): unfiltered - ended and
        hidden rows count too, any stored session sharing the cwd may own a
        process there. Bounded by last activity.
        """
        key = _path_key(cwd)
        if not key:
            return []
        rows = self.conn.execute(
            "SELECT * FROM sessions ORDER BY last_activity DESC LIMIT 500"
        ).fetchall()
        return [dict(r) for r in rows if _path_key(r["cwd"]) == key]

    def _session_token_sum(self, provider: str, opaque_id: str) -> int:
        row = self.conn.execute(
            """SELECT COALESCE(SUM(input_tokens + cache_read_tokens
                                   + cache_write_tokens + output_tokens), 0) AS t
               FROM observations WHERE provider = ? AND session_opaque = ?""",
            (provider, opaque_id),
        ).fetchone()
        return int(row["t"] or 0)

    def _hidden_session(self, row: Any) -> bool:
        """G4 visibility rules; True = never shown anywhere (snapshot/source)."""
        if row.get("ended_at"):
            return True  # ended sessions must never come back
        if is_throwaway_cwd(row.get("cwd")):
            return True  # throwaway temp-folder sessions
        if str(row.get("model") or "") == _SYNTHETIC_MODEL:
            return self._session_token_sum(
                str(row["provider"]), str(row["opaque_id"])) == 0
        return False

    # -- transitions ------------------------------------------------------
    def add_transition(self, *, dedup_key: str, provider: str, opaque_id: str,
                       from_state: str, to_state: str, at_utc: str) -> bool:
        cur = self.conn.execute(
            """INSERT OR IGNORE INTO transitions (dedup_key, provider, opaque_id,
                                                 from_state, to_state, at_utc)
               VALUES (?, ?, ?, ?, ?, ?)""",
            (dedup_key, provider, opaque_id, from_state, to_state, at_utc),
        )
        if cur.rowcount > 0:
            self._touch_content()
        return cur.rowcount > 0

    def list_transitions(self, provider: str | None = None, *, limit: int = 200) -> list[dict[str, Any]]:
        if provider is None:
            rows = self.conn.execute(
                "SELECT * FROM transitions ORDER BY at_utc DESC LIMIT ?", (limit,)
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM transitions WHERE provider = ? ORDER BY at_utc DESC LIMIT ?",
                (provider, limit),
            ).fetchall()
        return [dict(r) for r in rows]

    # -- notifications ----------------------------------------------------
    def add_notification(self, *, id: str, provider_id: str, session_id: str,
                         project: str, kind: str, occurred_at: str) -> bool:
        cur = self.conn.execute(
            """INSERT OR IGNORE INTO notifications (id, provider_id, session_id, project, kind, occurred_at)
               VALUES (?, ?, ?, ?, ?, ?)""",
            (id, provider_id, session_id, project, kind, occurred_at),
        )
        if cur.rowcount > 0:
            self._touch_content()
        return cur.rowcount > 0

    def notifications(self, *, limit: int = 50) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM notifications ORDER BY occurred_at DESC, id DESC LIMIT ?",
            (limit,),
        ).fetchall()
        return [dict(r) for r in rows]

    # -- provider meta ----------------------------------------------------
    def get_meta(self, key: str) -> Any | None:
        row = self.conn.execute("SELECT value FROM provider_meta WHERE key = ?", (key,)).fetchone()
        if row is None:
            return None
        try:
            return json.loads(row["value"])
        except json.JSONDecodeError:
            return row["value"]

    def set_meta(self, key: str, value: Any) -> None:
        """Write one meta value; unchanged values and polling stamps never
        count as content (they must not invalidate cached change detection)."""
        encoded = json.dumps(value, separators=(",", ":"))
        row = self.conn.execute(
            "SELECT value FROM provider_meta WHERE key = ?", (key,)
        ).fetchone()
        if row is not None and row["value"] == encoded:
            return
        self.conn.execute(
            """INSERT INTO provider_meta (key, value) VALUES (?, ?)
               ON CONFLICT(key) DO UPDATE SET value = excluded.value""",
            (key, encoded),
        )
        if not _is_polling_meta(key):
            self._touch_content()

    # -- housekeeping -----------------------------------------------------
    def observation_count(self, provider: str | None = None) -> int:
        if provider is None:
            row = self.conn.execute("SELECT COUNT(*) AS c FROM observations").fetchone()
        else:
            row = self.conn.execute(
                "SELECT COUNT(*) AS c FROM observations WHERE provider = ?", (provider,)
            ).fetchone()
        return int(row["c"])
