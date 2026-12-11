"""Hub side of the multi-PC view: poll peers, keep their last good snapshot, forward open/end.

Outbound only: the hub opens HTTPS connections to the configured peers and
nothing else. Every peer connection trusts exactly one certificate (the
peer's public cert file) and must present that same leaf byte for byte; the
hostname check is off because the pin is the trust. The bearer token is sent
only after that handshake. Tokens, IPs and cert paths never reach a log line.
"""

from __future__ import annotations

import json
import logging
import os
import re
import ssl
import threading
import time
from http.client import HTTPException, HTTPSConnection
from pathlib import Path
from typing import Any, Callable
from urllib.parse import urlsplit

from agent.config import REPO_ROOT
from agent.hub_merge import PEER_STALE_SECONDS, fingerprint, merge_snapshots

log = logging.getLogger("agent.peers")

POLL_SECONDS = 2.0
BACKOFF_SECONDS = 10.0
FETCH_TIMEOUT_SECONDS = 3.0
FORWARD_OPEN_TIMEOUT_SECONDS = 8.0
FORWARD_END_TIMEOUT_SECONDS = 18.0
JANITOR_SECONDS = 1.0
MAX_BODY_BYTES = 4 * 1024 * 1024
_SESSION_ID_RE = re.compile(r"^s-[0-9a-f]{8}$")


class PeerSetupError(RuntimeError):
    """A peer entry cannot be used (cert unreadable); message is safe to print."""


class PeerClient:
    """One configured peer: pinned TLS context, last good snapshot, failure count."""

    def __init__(self, spec: dict[str, Any]) -> None:
        self.name = str(spec["name"])
        parts = urlsplit(str(spec["url"]))
        self.host = str(parts.hostname)
        self.port = int(parts.port or 0)
        self._token = str(spec["token"]).strip()  # secret: never logged or repr'd
        cert = Path(os.path.expandvars(os.path.expanduser(str(spec["certPath"]))))
        if not cert.is_absolute():
            cert = REPO_ROOT / cert
        try:
            pem = cert.read_text(encoding="ascii")
        except (OSError, ValueError):
            raise PeerSetupError(f"peer {self.name}: certPath is not readable") from None
        if "BEGIN CERTIFICATE" not in pem:
            raise PeerSetupError(f"peer {self.name}: certPath is not a PEM certificate")
        self._pin_der = ssl.PEM_cert_to_DER_cert(pem)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False  # the pin below is the trust, not the name
        ctx.verify_mode = ssl.CERT_REQUIRED
        ctx.load_verify_locations(cadata=pem)  # trust = this one cert only
        self._ctx = ctx
        # Mutable state below is guarded by PeerHub's lock.
        self.snapshot: dict[str, Any] | None = None
        self.received_at: float | None = None  # time.monotonic() of last good poll
        self.failures = 0
        self.fp: str | None = None

    def connect(self, timeout: float) -> HTTPSConnection:
        conn = HTTPSConnection(self.host, self.port, timeout=timeout, context=self._ctx)
        try:
            conn.connect()  # fails closed on an untrusted chain
            sock = conn.sock
            if sock is None or sock.getpeercert(binary_form=True) != self._pin_der:
                raise ssl.SSLError("peer certificate does not match the pin")
        except BaseException:
            conn.close()
            raise
        return conn

    def fetch(self) -> dict[str, Any]:
        """Local-scope snapshot from the peer. Raises on any failure (no detail kept)."""
        conn = self.connect(FETCH_TIMEOUT_SECONDS)
        try:
            conn.request("GET", "/v1/snapshot?scope=local",
                         headers={"Authorization": f"Bearer {self._token}"})
            resp = conn.getresponse()
            if resp.status != 200:
                raise OSError(f"HTTP {resp.status}")
            raw = resp.read(MAX_BODY_BYTES + 1)
            if len(raw) > MAX_BODY_BYTES:
                raise ValueError("peer snapshot too large")
            data = json.loads(raw.decode("utf-8"))
        finally:
            conn.close()
        if not isinstance(data, dict):
            raise ValueError("peer snapshot is not an object")
        return data

    def forward(self, action: str, session_id: str) -> tuple[int, dict[str, Any]]:
        """POST /v1/sessions/<id>/<action> on the peer; (status, body). Raises on transport failure."""
        timeout = FORWARD_OPEN_TIMEOUT_SECONDS if action == "open" else FORWARD_END_TIMEOUT_SECONDS
        conn = self.connect(timeout)
        try:
            conn.request("POST", f"/v1/sessions/{session_id}/{action}", body=b"",
                         headers={"Authorization": f"Bearer {self._token}",
                                  "Content-Length": "0"})
            resp = conn.getresponse()
            raw = resp.read(64 * 1024 + 1)
            if len(raw) > 64 * 1024:
                raise ValueError("peer reply too large")
            body = json.loads(raw.decode("utf-8")) if raw else {}
            if not isinstance(body, dict):
                raise ValueError("peer reply is not an object")
            return int(resp.status), body
        finally:
            conn.close()


class PeerHub:
    """All peers of one hub: poll threads, merged view, revision, forwarding."""

    def __init__(self, specs: list[dict[str, Any]], *,
                 poll_seconds: float = POLL_SECONDS,
                 backoff_seconds: float = BACKOFF_SECONDS) -> None:
        self._peers = [PeerClient(spec) for spec in specs]
        self._by_name = {p.name: p for p in self._peers}
        self._poll_seconds = poll_seconds
        self._backoff_seconds = backoff_seconds
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []
        self._on_change: Callable[[], None] = lambda: None
        self._online_seen: dict[str, bool] = {}
        self._rev = 0
        self._merged_fp: str | None = None

    @classmethod
    def from_config(cls, cfg: Any) -> "PeerHub | None":
        specs = cfg.peers
        return cls(specs) if specs else None

    @property
    def names(self) -> list[str]:
        return [p.name for p in self._peers]

    # -- lifecycle --------------------------------------------------------
    def start(self, on_change: Callable[[], None]) -> None:
        self._on_change = on_change
        for peer in self._peers:
            t = threading.Thread(target=self._poll_loop, args=(peer,),
                                 name=f"peer-{peer.name}", daemon=True)
            self._threads.append(t)
        self._threads.append(threading.Thread(
            target=self._janitor_loop, name="peer-janitor", daemon=True))
        for t in self._threads:
            t.start()

    def stop(self) -> None:
        self._stop.set()
        for t in self._threads:
            t.join(timeout=3.0)
        self._threads = []

    # -- polling ----------------------------------------------------------
    def _poll_loop(self, peer: PeerClient) -> None:
        while not self._stop.is_set():
            try:
                snap = peer.fetch()
            except (OSError, ValueError, HTTPException) as exc:
                wait = self._record_failure(peer, exc.__class__.__name__)
            else:
                wait = self._record_success(peer, snap)
            self._stop.wait(wait)

    def _record_success(self, peer: PeerClient, snap: dict[str, Any]) -> float:
        fp = fingerprint(snap)
        with self._lock:
            changed = fp != peer.fp or peer.failures > 0
            peer.snapshot = snap
            peer.received_at = time.monotonic()
            peer.fp = fp
            peer.failures = 0
        if changed:
            log.info("peer poll ok name=%s", peer.name)
            self._on_change()
        return self._poll_seconds

    def _record_failure(self, peer: PeerClient, kind: str) -> float:
        with self._lock:
            peer.failures += 1
            count = peer.failures
        if count == 1:
            log.warning("peer poll failed name=%s error=%s", peer.name, kind)
        return self._backoff_seconds

    def _janitor_loop(self) -> None:
        """Marks the hub dirty when a peer crosses the offline threshold."""
        while not self._stop.wait(JANITOR_SECONDS):
            changed = False
            with self._lock:
                now = time.monotonic()
                for peer in self._peers:
                    online = self._online_locked(peer, now)
                    if self._online_seen.get(peer.name) != online:
                        self._online_seen[peer.name] = online
                        changed = True
            if changed:
                self._on_change()

    def _online_locked(self, peer: PeerClient, now: float) -> bool:
        return (peer.snapshot is not None and peer.received_at is not None
                and now - peer.received_at <= PEER_STALE_SECONDS)

    # -- merged view ------------------------------------------------------
    def view(self, local: dict[str, Any]) -> dict[str, Any]:
        """Merged snapshot for the phone; `revision` bumps only when its content changes."""
        with self._lock:
            now = time.monotonic()
            inputs = []
            for peer in self._peers:
                age = (now - peer.received_at) if peer.received_at is not None else None
                inputs.append((peer.name, peer.snapshot, age))
        body = merge_snapshots(local, inputs)
        fp = fingerprint(body)
        with self._lock:
            if self._merged_fp != fp:
                self._merged_fp = fp
                self._rev += 1
            body["revision"] = self._rev
        return body

    def revision(self) -> int:
        with self._lock:
            return self._rev

    # -- routing ----------------------------------------------------------
    def forward(self, peer_name: str, action: str, session_id: str) -> tuple[int, dict[str, Any]] | None:
        """Forward open/end/new to the owning peer.

        None = unknown or offline peer, or a malformed id (caller answers
        session_gone). (503, {}) = the peer did not answer in time.
        """
        if not _SESSION_ID_RE.match(session_id) or action not in ("open", "end", "new"):
            return None
        peer = self._by_name.get(peer_name)
        if peer is None:
            return None
        with self._lock:
            if not self._online_locked(peer, time.monotonic()):
                return None
        try:
            return peer.forward(action, session_id)
        except (OSError, ValueError, HTTPException) as exc:
            log.info("peer forward failed name=%s action=%s error=%s",
                     peer.name, action, exc.__class__.__name__)
            return 503, {}
