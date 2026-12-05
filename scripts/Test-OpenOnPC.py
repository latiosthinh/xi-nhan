#!/usr/bin/env python3
"""Evidence capture for POST /v1/sessions/{opaqueId}/open ("Open on PC").

Usage:
  py scripts/Test-OpenOnPC.py <opaqueId>

Steps:
  1. Resolve port/token via the existing pairing mechanism (config.json /
     XPX_* env / runtime store auth:token) — same path as hook_adapter.
  2. Sample foreground window HWND + sanitized title BEFORE the request.
  3. Send authenticated POST /v1/sessions/{opaqueId}/open (empty body).
  4. Sample foreground HWND + sanitized title AFTER.
  5. Correlate with the agent's safe request log (method/path/status only)
     when a log source is available (XPX_AGENT_LOG or runtime/agent.log).
  6. Append sanitized JSON evidence under runtime/evidence/.

Titles are sanitized (home path, tokens, non-printables) before any write.
The script never sends PID/HWND/keystrokes — opaque id only.
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import re
import ssl
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

MAX_TITLE = 120
_SECRET_RE = re.compile(
    r"(?i)\b(bearer|token|password|api[_-]?key|secret)([=:]\s*|\s+)([^\s,;]+)",
)


# ---------------------------------------------------------------------------
# pairing (mirrors scripts/hook_adapter.resolve_endpoint)
# ---------------------------------------------------------------------------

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

    cfg_path = REPO_ROOT / "config.json"
    cfg: dict[str, Any] = {}
    if cfg_path.is_file():
        try:
            loaded = json.loads(cfg_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                cfg = loaded
        except (OSError, json.JSONDecodeError, ValueError):
            cfg = {}
    if not port:
        raw_port = cfg.get("port")
        if isinstance(raw_port, int) and 1 <= raw_port <= 65535:
            port = int(raw_port)
    if not token:
        pairing = cfg.get("pairingToken")
        if isinstance(pairing, str) and pairing and not pairing.startswith("REPLACE_"):
            token = pairing

    if not token:
        try:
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


# ---------------------------------------------------------------------------
# foreground sampling + sanitization
# ---------------------------------------------------------------------------

def sample_foreground() -> dict[str, Any]:
    """HWND + title of the current foreground root window (Windows only)."""
    if sys.platform != "win32":
        return {"hwnd": None, "title": "", "error": "not_windows"}
    try:
        u32 = ctypes.windll.user32
        hwnd = int(u32.GetForegroundWindow() or 0)
        if not hwnd:
            return {"hwnd": None, "title": ""}
        root = int(u32.GetAncestor(hwnd, 2) or hwnd)
        buf = ctypes.create_unicode_buffer(512)
        u32.GetWindowTextW(root, buf, 512)
        return {"hwnd": root, "title": sanitize_title(buf.value)}
    except Exception as exc:  # noqa: BLE001 — evidence must not crash
        return {"hwnd": None, "title": "", "error": exc.__class__.__name__}


def sanitize_title(title: str) -> str:
    """Strip secrets/home paths/non-printables; cap length. Never raw PII paths."""
    text = str(title or "")
    home = str(Path.home())
    if home and home not in ("\\", "/"):
        text = text.replace(home, "%HOME%")
    # Generic user profile segment (C:\Users\<name>)
    text = re.sub(
        r"(?i)([A-Z]:\\Users\\)[^\\/:*?\"<>|\s]+",
        r"\1%USER%",
        text,
    )
    text = _SECRET_RE.sub(lambda m: f"{m.group(1)}{m.group(2)}***", text)
    text = "".join(ch if ch.isprintable() else " " for ch in text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) > MAX_TITLE:
        text = text[: MAX_TITLE - 3] + "..."
    return text


def sanitize_for_json(obj: Any) -> Any:
    if isinstance(obj, dict):
        return {str(k): sanitize_for_json(v) for k, v in obj.items()}
    if isinstance(obj, list):
        return [sanitize_for_json(v) for v in obj]
    if isinstance(obj, str):
        return sanitize_title(obj) if len(obj) > 8 else obj
    return obj


# ---------------------------------------------------------------------------
# agent safe-request log correlation
# ---------------------------------------------------------------------------

def _log_candidates() -> list[Path]:
    paths: list[Path] = []
    env = os.environ.get("XPX_AGENT_LOG")
    if env:
        paths.append(Path(env))
    paths.append(REPO_ROOT / "runtime" / "agent.log")
    paths.append(REPO_ROOT / "runtime" / "agent.err.log")
    return paths


def correlate_agent_log(opaque_id: str, *, since_epoch: float) -> dict[str, Any]:
    """Find agent log lines mentioning this open request (safe method/path only)."""
    needle = f"/v1/sessions/{opaque_id}/open"
    hits: list[dict[str, Any]] = []
    source: str | None = None
    for path in _log_candidates():
        if not path.is_file():
            continue
        try:
            # Bounded tail read (last 256 KiB).
            data = path.read_bytes()[-256_1024:]
            text = data.decode("utf-8", errors="replace")
        except OSError:
            continue
        source = str(path)
        for line in text.splitlines():
            if needle in line or (opaque_id in line and "/open" in line):
                hits.append({"line": sanitize_title(line)[:240]})
        if hits:
            break
    return {
        "logPath": source,
        "matchedLines": hits[-5:],
        "requestedAtEpoch": since_epoch,
    }


# ---------------------------------------------------------------------------
# request
# ---------------------------------------------------------------------------

def post_open(port: int, token: str, opaque_id: str,
              timeout: float = 5.0) -> dict[str, Any]:
    # R4: the loopback agent serves HTTPS (self-signed, verification disabled
    # for PC self-talk) with an HTTP fallback - try https first, fall back on
    # SSL/connection failure. A delivered 4xx/5xx is final.
    body_text = ""
    status = 0
    settled = False
    last_error: Exception | None = None
    started = datetime.now(timezone.utc)
    for scheme in ("https", "http"):
        url = f"{scheme}://127.0.0.1:{port}/v1/sessions/{opaque_id}/open"
        req = urllib.request.Request(url, data=b"", method="POST")
        req.add_header("Authorization", f"Bearer {token}")
        req.add_header("Content-Length", "0")
        try:
            ctx = (ssl._create_unverified_context() if scheme == "https"
                   else None)
            with urllib.request.urlopen(req, timeout=timeout,
                                        context=ctx) as resp:
                body_text = resp.read().decode("utf-8", errors="replace")
                status = int(resp.status)
            settled = True
        except urllib.error.HTTPError as exc:
            try:
                body_text = exc.read().decode("utf-8", errors="replace")
            finally:
                exc.close()
            status = int(exc.code)
            settled = True
        except (urllib.error.URLError, OSError) as exc:
            last_error = exc
        if settled:
            break
    if not settled:
        return {
            "urlPath": f"/v1/sessions/{opaque_id}/open",
            "status": 0,
            "error": (last_error.__class__.__name__ if last_error
                      else "URLError"),
            "at": started.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "body": None,
        }
    parsed: Any = None
    try:
        parsed = json.loads(body_text) if body_text else None
    except json.JSONDecodeError:
        parsed = None
    return {
        "urlPath": f"/v1/sessions/{opaque_id}/open",
        "status": status,
        "at": started.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "body": sanitize_for_json(parsed) if parsed is not None
        else sanitize_title(body_text)[:200],
    }


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def run(opaque_id: str) -> int:
    opaque_id = str(opaque_id or "").strip()
    if not opaque_id or any(c in opaque_id for c in "/\\?%"):
        print("invalid opaqueId", file=sys.stderr)
        return 2

    port, token = resolve_endpoint()
    if not token:
        print("no pairing token (config/store empty)", file=sys.stderr)
        return 2

    before = sample_foreground()
    t0 = datetime.now(timezone.utc)
    epoch0 = t0.timestamp()
    result = post_open(port, token, opaque_id)
    after = sample_foreground()
    correlation = correlate_agent_log(opaque_id, since_epoch=epoch0)

    focused = bool(
        isinstance(result.get("body"), dict)
        and result["body"].get("focused") is True
    )
    foreground_changed = (
        before.get("hwnd") is not None
        and after.get("hwnd") is not None
        and before.get("hwnd") != after.get("hwnd")
    )

    evidence = sanitize_for_json({
        "tool": "Test-OpenOnPC",
        "at": t0.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "opaqueId": opaque_id,
        "port": port,
        "before": before,
        "request": result,
        "after": after,
        "foregroundChanged": foreground_changed,
        "agentLog": correlation,
        "verdict": (
            "pass" if focused and foreground_changed
            else "partial" if focused
            else "fail"
        ),
    })

    out_dir = REPO_ROOT / "runtime" / "evidence"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / "open-on-pc.jsonl"
    with out_path.open("a", encoding="utf-8") as fh:
        fh.write(json.dumps(evidence, ensure_ascii=False) + "\n")

    print(json.dumps(evidence, indent=2, ensure_ascii=False))
    print(f"evidence appended: {out_path}", file=sys.stderr)
    if result.get("status") in (0, 404):
        return 1
    return 0 if evidence["verdict"] == "pass" else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="Test-OpenOnPC",
        description="Evidence for POST /v1/sessions/{opaqueId}/open",
    )
    parser.add_argument("opaque_id", nargs="?",
                        help="session opaqueId (e.g. s-abcd1234)")
    parser.add_argument("--session", dest="session", metavar="OPAQUEID",
                        help="session opaqueId (same as the positional form)")
    args = parser.parse_args(argv)
    opaque_id = args.session or args.opaque_id
    if not opaque_id:
        parser.error("a session opaqueId is required (positional or --session)")
    return run(opaque_id)


if __name__ == "__main__":
    raise SystemExit(main())
