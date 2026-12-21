"""SSE event hub: bounded per-client queues and a replay ring.

Locking rule: EventHub lock may wrap core.lock (subscribe), never the reverse.
Callers must release core.lock before hub.mark_dirty.
"""

from __future__ import annotations

import queue
import threading
import time
from collections import deque
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import TYPE_CHECKING, Any, Callable

from agent.store import rfc3339

if TYPE_CHECKING:  # pragma: no cover - typing only (avoids an import cycle)
    from agent.server import AgentCore

DEBOUNCE_SECONDS = 0.5
RING_SIZE = 100
DEFAULT_QUEUE_SIZE = 64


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
