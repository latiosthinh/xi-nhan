#!/usr/bin/env python3
"""Claude Code hook -> dock agent bridge.

Reads one hook JSON document on stdin, extracts allowlisted metadata only
(session id, cwd basename, event type, notification subtype, timestamp),
POSTs it to the loopback agent (/v1/hooks/claude) with a bearer token, and
exits 0 fast. Prompt, transcript, tool args and any other payload keys are
never read into the outbound body.

V5: the bearer crosses ONLY a pinned-HTTPS connection to the loopback
listener. The listener must present the exact provisioned agent certificate
(the same pair the phone pins via files/lan_cert.pem); anything else fails
closed. No plain-HTTP fallback with the bearer and no unverified TLS: any
process squatting the configured port must never see the credential.

Port/token resolution: XPX_HOOK_PORT / XPX_HOOK_TOKEN env, else repo
config.json (port / pairingToken), else runtime store auth:token, else
port 8765 with an empty token (the agent will 401; we still exit 0).
Cert pin: XPX_HOOK_CERT env, else config.json lan.certPath, else
certs/lan.pem - missing pin means the bearer is withheld entirely.

Exit code is always 0: hook failures must never break Claude Code.
"""

from __future__ import annotations

import hashlib
import json
import os
import ssl
import sys
from datetime import datetime, timezone
from http.client import HTTPException, HTTPSConnection
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]

# Claude hook event -> agent state (server HOOK_STATES allowlist).
EVENT_STATE = {
    "Notification": "waiting",
    "Stop": "done",
    "UserPromptSubmit": "working",
    "PreToolUse": "working",
}

# Outbound body keys only - mirrors agent.server.HOOK_FIELDS intersection.
ALLOWED_BODY_KEYS = ("eventId", "sessionId", "project", "state", "occurredAt", "providerId")


def _now_rfc3339() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def extract(payload: object) -> dict | None:
    """Allowlisted metadata from a Claude hook payload; None = drop."""
    if not isinstance(payload, dict):
        return None
    event = payload.get("hook_event_name") or payload.get("event") or ""
    if event not in EVENT_STATE:
        return None
    session = payload.get("session_id") or payload.get("sessionId")
    if not isinstance(session, str) or not session:
        return None

    # cwd basename only - the full path stays local.
    cwd = payload.get("cwd") or ""
    project = os.path.basename(str(cwd).rstrip("/\\")) if cwd else ""

    # Notification subtype: allowlisted scalar keys only, never `message`.
    subtype = ""
    for key in ("notification_subtype", "notificationType", "subtype"):
        value = payload.get(key)
        if isinstance(value, str) and value:
            subtype = value
            break

    ts = payload.get("timestamp")
    occurred = ts if isinstance(ts, str) and ts else _now_rfc3339()

    digest = hashlib.sha256(
        f"{session}|{event}|{subtype}|{occurred}".encode("utf-8")
    ).hexdigest()[:16]

    body = {
        "eventId": digest,
        "sessionId": session,
        "project": project,
        "state": EVENT_STATE[event],
        "occurredAt": occurred,
        "providerId": "claude",
    }
    return {k: body[k] for k in ALLOWED_BODY_KEYS}


def _repo_config() -> dict:
    """repo config.json as a dict ({} on any problem); never raises."""
    try:
        loaded = json.loads(
            (REPO_ROOT / "config.json").read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError, ValueError):
        return {}
    return loaded if isinstance(loaded, dict) else {}


def resolve_endpoint() -> tuple[int, str]:
    """(port, bearer token) from env -> config.json -> store; never raises."""
    port = 0
    token = ""
    env_port = os.environ.get("XPX_HOOK_PORT") or os.environ.get("XPX_AGENT_PORT")
    env_token = os.environ.get("XPX_HOOK_TOKEN") or os.environ.get("XPX_AGENT_TOKEN")
    if env_port:
        try:
            port = int(env_port)
        except ValueError:
            port = 0
    token = env_token or ""

    cfg = _repo_config()
    if not port:
        raw_port = cfg.get("port")
        if isinstance(raw_port, int) and 1 <= raw_port <= 65535:
            port = raw_port
    if not token:
        pairing = cfg.get("pairingToken")
        if isinstance(pairing, str) and pairing and not pairing.startswith("REPLACE_"):
            token = pairing

    if not token:
        # Fallback: auth token the running agent persisted in the store.
        try:
            if str(REPO_ROOT) not in sys.path:
                sys.path.insert(0, str(REPO_ROOT))
            from agent.config import load_config
            from agent.store import Store

            cfg_obj = load_config()
            store = Store(cfg_obj.store_path)
            try:
                saved = store.get_meta("auth:token")
                if isinstance(saved, str):
                    token = saved
            finally:
                store.close()
        except Exception:
            token = ""

    if not port:
        port = 8765
    return port, token


def resolve_pin() -> str | None:
    """PEM of the provisioned agent cert (the pair the listener serves and the
    phone pins): XPX_HOOK_CERT -> config.json lan.certPath -> certs/lan.pem.
    None = unavailable: the bearer is withheld entirely (fail closed)."""
    raw = os.environ.get("XPX_HOOK_CERT") or ""
    if not raw:
        lan = _repo_config().get("lan")
        if isinstance(lan, dict) and isinstance(lan.get("certPath"), str):
            raw = lan["certPath"]
    p = Path(os.path.expandvars(os.path.expanduser(raw or "certs/lan.pem")))
    if not p.is_absolute():
        p = REPO_ROOT / p
    try:
        text = p.read_text(encoding="ascii")
    except (OSError, UnicodeDecodeError):
        return None
    return text if "BEGIN CERTIFICATE" in text else None


def post(body: dict, port: int, token: str, pin_pem: str | None) -> None:
    """One PINNED-HTTPS POST; raises on any failure (V5, fail closed).

    The bearer is written to the socket only after the listener's leaf cert
    is byte-identical to the provisioned cert. There is NO plain-HTTP
    fallback and NO unverified TLS - a request that cannot authenticate the
    listener raises and the caller drops the hook event.
    """
    if not pin_pem:
        raise ValueError("no provisioned cert pin; bearer withheld")
    pin_der = ssl.PEM_cert_to_DER_cert(pin_pem)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False  # loopback literal, no DNS laxity
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.load_verify_locations(cadata=pin_pem)  # trust = the pin, nothing else
    data = json.dumps(body, separators=(",", ":")).encode("utf-8")
    # Short timeout: hooks must never stall Claude Code.
    conn = HTTPSConnection("127.0.0.1", port, timeout=1.0, context=ctx)
    try:
        conn.connect()  # handshake fails closed on an untrusted cert
        if conn.sock.getpeercert(binary_form=True) != pin_der:
            raise ssl.SSLError(
                "loopback listener cert does not match the provisioned pin")
        conn.request("POST", "/v1/hooks/claude", body=data, headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {token}",
        })
        conn.getresponse().read()  # a delivered 4xx/5xx is final
    finally:
        conn.close()


def main() -> int:
    try:
        raw = sys.stdin.read()
        if not raw.strip():
            return 0
        payload = json.loads(raw)
        body = extract(payload)
        if body is None:
            return 0
        port, token = resolve_endpoint()
        post(body, port, token, resolve_pin())
    except (OSError, ValueError, HTTPException):
        pass  # agent down / bad payload / pin failure: never break the hook chain
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
