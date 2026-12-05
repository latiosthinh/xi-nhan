#!/usr/bin/env python3
"""Evidence capture for POST /v1/sessions/{opaqueId}/end ("End on PC", C9).

Usage:
  py scripts/Test-EndOnPC.py [--dry-run] [--agent-port N]

Flow:
  1. Create a fresh empty temp directory (%TEMP%\\dock-end-test-<ts>).
  2. Start a throwaway `claude` session in it (own console) and send one
     tiny prompt so a transcript record exists.
  3. Record the claude process tree BEFORE.
  4. Resolve the agent (runtime/agent.lock daemon when it serves /end, else
     our own `py -m agent` run on a different port; the user's daemon is
     NEVER killed). Pairing material is resolved in-process and never printed.
  5. REFUSE the end call unless the resolved target PID is inside the tree
     this script spawned AND its cwd equals the temp directory.
  6. POST /v1/sessions/{opaqueId}/end; record the tree AFTER.
  7. Correlate the agent's safe log line ("end id=... outcome=...").

Output is only: PASS/FAIL, PID numbers, the agent log line, the HTTP response.
Tokens/credentials are never printed; only processes this script started are
ever ended.

Dry-run: everything except the end POST (the throwaway is closed via stdin
EOF, never terminated).
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import signal
import ssl
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from urllib import error as urllib_error
from urllib import request as urllib_request

REPO_ROOT = Path(__file__).resolve().parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

DEFAULT_AGENT_PORT = 8793
TRANSCRIPT_ROOT = Path.home() / ".claude" / "projects"

# ---------------------------------------------------------------------------
# pairing (mirrors scripts/hook_adapter.resolve_endpoint; value never printed)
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

def resolve_agent_token(port: int) -> str:
    """Token of a `py -m agent` run against the real config (in-process)."""
    try:
        from agent.config import load_config
        from agent.server import resolve_loopback_token
        from agent.store import Store

        cfg = load_config()
        store = Store(cfg.store_path)
        try:
            return resolve_loopback_token(cfg, store)
        finally:
            store.close()
    except Exception:
        _port, token = resolve_endpoint()
        return token

# ---------------------------------------------------------------------------
# throwaway claude session (this script's own process tree only)
# ---------------------------------------------------------------------------

def find_claude_exe() -> str | None:
    return shutil.which("claude") or (
        str(Path.home() / ".local" / "bin" / "claude.exe")
        if (Path.home() / ".local" / "bin" / "claude.exe").is_file() else None
    )

def spawn_throwaway(claude_exe: str, tmpdir: Path) -> tuple[subprocess.Popen, str]:
    """Own-console `claude` print/stream-json session; stdin kept open."""
    sid = str(uuid.uuid4())
    cmd = [
        claude_exe, "-p",
        "--input-format", "stream-json",
        "--output-format", "stream-json",
        "--verbose", "--restricted",
        "--session-id", sid,
    ]
    proc = subprocess.Popen(
        cmd, cwd=str(tmpdir),
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        creationflags=getattr(subprocess, "CREATE_NEW_CONSOLE", 0),
    )

    def _drain(stream: Any) -> None:
        try:
            for _line in iter(stream.readline, b""):
                pass
        except (OSError, ValueError):
            pass

    threading.Thread(target=_drain, args=(proc.stdout,), daemon=True).start()
    threading.Thread(target=_drain, args=(proc.stderr,), daemon=True).start()
    return proc, sid

def send_prompt(proc: subprocess.Popen, text: str) -> bool:
    if proc.stdin is None:
        return False
    payload = {"type": "user",
               "message": {"role": "user",
                           "content": [{"type": "text", "text": text}]}}
    try:
        proc.stdin.write((json.dumps(payload) + "\n").encode("utf-8"))
        proc.stdin.flush()
        return True
    except (OSError, ValueError):
        return False

def close_throwaway(proc: subprocess.Popen) -> None:
    """Graceful wind-down of our own process: stdin EOF first, never a host."""
    try:
        if proc.stdin is not None:
            proc.stdin.close()
    except (OSError, ValueError):
        pass
    try:
        proc.wait(timeout=8)
    except subprocess.TimeoutExpired:
        pass

def kill_spawn_tree(proc: subprocess.Popen) -> list[int]:
    """Terminate ONLY the tree this script spawned (cleanup when end failed)."""
    from agent.window_focus import _Win32Probe

    probe = _Win32Probe()
    root = int(proc.pid)
    procs = list(probe.list_processes())
    children: dict[int, list[int]] = {}
    for p in procs:
        children.setdefault(int(p.ppid or 0), []).append(int(p.pid))
    doomed = [root]
    stack = [root]
    while stack:
        cur = stack.pop()
        for child in children.get(cur, []):
            if child not in doomed:
                doomed.append(child)
                stack.append(child)
    killed: list[int] = []
    for pid in reversed(doomed):  # deepest first
        if probe.process_creation_time(pid) is not None:
            probe.terminate_process(pid)
            killed.append(pid)
    return killed

# ---------------------------------------------------------------------------
# transcript + process resolution
# ---------------------------------------------------------------------------

def find_transcript(tmpdir: Path, since_epoch: float,
                    session_id: str) -> str | None:
    """Our throwaway's transcript (record cwd == tmpdir); sid verified.

    Only our own session file is ever opened: the filename is the known
    session id, with a stamped-directory scan as fallback.
    """
    key = str(tmpdir).replace("\\", "/").rstrip("/").casefold()
    if not TRANSCRIPT_ROOT.is_dir():
        return None
    candidates = list(TRANSCRIPT_ROOT.glob(f"**/{session_id}.jsonl"))
    if not candidates:
        stamp = tmpdir.name  # dock-end-test-<ts>; survives path encoding
        candidates = [
            f for d in TRANSCRIPT_ROOT.glob(f"*{stamp}*") if d.is_dir()
            for f in d.glob("*.jsonl")
        ]
    for path in candidates:
        try:
            st = path.stat()
        except OSError:
            continue
        if st.st_mtime < since_epoch - 1:
            continue
        try:
            with path.open("rb") as f:
                head = f.read(64 * 1024)
        except OSError:
            continue
        # Our --session-id names the file: any record's sessionId must match,
        # and a cwd, when present, must be the temp directory.
        saw_record = False
        for raw in head.split(b"\n")[:20]:
            if not raw.strip():
                continue
            try:
                rec = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                continue
            if not isinstance(rec, dict):
                continue
            saw_record = True
            sid = str(rec.get("sessionId") or "")
            if sid and sid != session_id:
                saw_record = False  # wrong session: never this file
                break
            cwd = str(rec.get("cwd") or "").replace("\\", "/").rstrip("/").casefold()
            if cwd and cwd != key:
                saw_record = False
                break
        if saw_record:
            return str(path)
    return None

def claude_processes() -> list[Any]:
    from agent.window_focus import _Win32Probe, _is_claude_like

    probe = _Win32Probe()
    return [p for p in probe.list_processes() if _is_claude_like(p)]

def spawn_tree(root_pid: int) -> set[int]:
    from agent.window_focus import _Win32Probe

    procs = list(_Win32Probe().list_processes())
    children: dict[int, list[int]] = {}
    for p in procs:
        children.setdefault(int(p.ppid or 0), []).append(int(p.pid))
    out = {int(root_pid)}
    stack = [int(root_pid)]
    while stack:
        cur = stack.pop()
        for child in children.get(cur, []):
            if child not in out:
                out.add(child)
                stack.append(child)
    return out

def resolve_target(tmpdir: Path, root_pid: int) -> tuple[int | None, str]:
    """(pid, ok_reason). Exactly one claude-like process in our tmpdir, inside
    our own spawn tree, with a live cwd equal to the temp directory."""
    from agent.window_focus import _Win32Probe, _cwd_key

    key = _cwd_key(str(tmpdir))
    hits = [p for p in claude_processes() if p.cwd and _cwd_key(p.cwd) == key]
    if not hits:
        return None, "no claude process with cwd == temp dir"
    if len(hits) > 1:
        return None, "ambiguous: more than one claude process in the temp dir"
    target = hits[0]
    tree = spawn_tree(root_pid)
    if int(target.pid) not in tree:
        return None, "resolved target is outside the spawned tree"
    probe = _Win32Probe()
    live_cwd = probe._cwd(int(target.pid))
    if not live_cwd or _cwd_key(live_cwd) != key:
        return None, "resolved target cwd is not the temp directory"
    return int(target.pid), "ok"

# ---------------------------------------------------------------------------
# agent handle: user daemon (read-only) or our own run; never both, never kill
# ---------------------------------------------------------------------------

class AgentHandle:
    def __init__(self, kind: str, port: int, token: str,
                 log_path: Path, proc: subprocess.Popen | None = None,
                 server: Any = None, store: Any = None) -> None:
        self.kind = kind
        self.port = port
        self.token = token
        self.log_path = log_path
        self.proc = proc
        self.server = server
        self.store = store

    def stop(self) -> None:
        """Stop ONLY what this script started."""
        if self.server is not None:
            try:
                self.server.stop()
            except Exception:
                pass
            if self.store is not None:
                try:
                    self.store.close()
                except Exception:
                    pass
        if self.proc is not None:
            try:
                self.proc.send_signal(signal.SIGBREAK)
                self.proc.wait(timeout=15)  # graceful: lets it release its lock
            except (OSError, ValueError, subprocess.TimeoutExpired):
                pass
            if self.proc.poll() is None:
                try:
                    self.proc.kill()  # our own process only
                    self.proc.wait(timeout=4)
                except (OSError, subprocess.TimeoutExpired):
                    pass

# R4: the loopback agent serves HTTPS (self-signed; verification disabled for
# PC self-talk) with an HTTP fallback. Try https first, fall back to http on
# SSL/connection failure. A delivered 4xx/5xx is final - the agent answered.
_UNVERIFIED = ssl._create_unverified_context()


def _open_first(port: int, path: str, *, method: str = "GET", token: str = "",
                timeout: float = 8.0) -> tuple[int, str, str]:
    """(status, body_text, err_class) from the first scheme that answers.

    status 0 with err_class = both HTTPS and HTTP failed to connect.
    """
    err_class = ""
    for scheme in ("https", "http"):
        data = b"" if method != "GET" else None
        req = urllib_request.Request(
            f"{scheme}://127.0.0.1:{port}{path}", data=data, method=method)
        req.add_header("Authorization", f"Bearer {token}")
        if method != "GET":
            req.add_header("Content-Length", "0")
        try:
            ctx = _UNVERIFIED if scheme == "https" else None
            with urllib_request.urlopen(req, timeout=timeout,
                                        context=ctx) as resp:
                return (int(resp.status),
                        resp.read().decode("utf-8", "replace"), "")
        except urllib_error.HTTPError as exc:
            try:
                raw = exc.read().decode("utf-8", "replace")
            finally:
                exc.close()
            return int(exc.code), raw, ""
        except (urllib_error.URLError, OSError) as exc:
            err_class = exc.__class__.__name__
    return 0, "", err_class


def _post(port: int, token: str, path: str, timeout: float = 10.0) -> tuple[int, Any]:
    status, raw, err_class = _open_first(port, path, method="POST",
                                         token=token, timeout=timeout)
    if status == 0:
        return 0, {"error": err_class or "URLError"}
    try:
        return status, json.loads(raw) if raw else None
    except json.JSONDecodeError:
        return status, None

def _snapshot_ok(port: int, token: str) -> bool:
    status, _raw, _err = _open_first(port, "/v1/snapshot", token=token,
                                     timeout=5)
    return status == 200

def _daemon_serves_end(port: int, token: str) -> bool:
    status, body = _post(port, token, "/v1/sessions/s-00000000/end")
    return status == 404 and isinstance(body, dict) and body.get("reason") == "session_gone"

def start_agent(preferred_port: int, log_path: Path) -> AgentHandle:
    """User daemon when it already serves /end (read-only), else our own run.

    The user's daemon is never killed. A stale lock (dead pid) is left alone;
    our own run steals it exactly like a normal `py -m agent` start would.
    """
    from agent.__main__ import daemon_running

    info = daemon_running()
    if info is not None:
        port = int(info.get("port") or 8765)
        token = resolve_agent_token(port)
        if _snapshot_ok(port, token) and _daemon_serves_end(port, token):
            return AgentHandle("daemon", port, token, log_path)
        # Daemon predates the /end endpoint: fall through to our own agent
        # (different port, read-only toward the daemon, never killing it).

    # Our own real agent run: `py -m agent` (stderr captured for correlation).
    # CREATE_NEW_PROCESS_GROUP: the SIGBREAK we later send targets this group
    # only (the agent's own supervisor path), never the parent console.
    token = resolve_agent_token(preferred_port)
    log_file = log_path.open("ab")
    proc = subprocess.Popen(
        [sys.executable, "-m", "agent", "--port", str(preferred_port)],
        cwd=str(REPO_ROOT), stdout=subprocess.DEVNULL, stderr=log_file,
        creationflags=getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0),
    )
    handle = AgentHandle("subprocess", preferred_port, token, log_path, proc=proc)
    for _ in range(60):
        if _snapshot_ok(preferred_port, token):
            return handle
        if proc.poll() is not None:
            break
        time.sleep(0.5)
    # In-process fallback (e.g. the single-instance lock is held live):
    log_file.close()
    handle.stop()
    return _start_inprocess_agent(preferred_port, token, log_path)

def _start_inprocess_agent(port: int, token: str, log_path: Path) -> AgentHandle:
    import logging as _logging

    from agent.config import load_config
    from agent.server import AgentCore, AgentServer, build_providers
    from agent.store import Store

    handler = _logging.FileHandler(str(log_path), encoding="utf-8")
    handler.setFormatter(_logging.Formatter(
        "%(asctime)s %(levelname)s %(name)s %(message)s"))
    _logging.getLogger().addHandler(handler)
    _logging.getLogger().setLevel(_logging.INFO)

    cfg = load_config()
    store = Store(cfg.store_path)
    core = AgentCore(cfg, store, build_providers(cfg))
    server = AgentServer(core, token=token, port=port, usb=False)
    server.start()
    return AgentHandle("inprocess", port, token, log_path,
                       server=server, store=store)

# ---------------------------------------------------------------------------
# log correlation + evidence
# ---------------------------------------------------------------------------

def correlate_log(log_path: Path, opaque_id: str) -> str:
    """The agent's safe end line (method/path/id/outcome only)."""
    candidates = [log_path]
    env = os.environ.get("XPX_AGENT_LOG")
    if env:
        candidates.append(Path(env))
    candidates.append(REPO_ROOT / "runtime" / "agent.log")
    candidates.append(REPO_ROOT / "runtime" / "agent.err.log")
    needle = f"end id={opaque_id}"
    for path in candidates:
        if not path.is_file():
            continue
        try:
            text = path.read_bytes()[-256_1024:].decode("utf-8", "replace")
        except OSError:
            continue
        hits = [ln.strip() for ln in text.splitlines() if needle in ln]
        if hits:
            return hits[-1]
    return ""

def append_evidence(entry: dict[str, Any]) -> None:
    out_dir = REPO_ROOT / "runtime" / "evidence"
    try:
        out_dir.mkdir(parents=True, exist_ok=True)
        with (out_dir / "end-on-pc.jsonl").open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(entry, ensure_ascii=False) + "\n")
    except OSError:
        pass

# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def run(dry_run: bool, agent_port: int) -> int:
    started = datetime.now(timezone.utc)
    stamp = started.strftime("%Y%m%d-%H%M%S")
    tmpdir = Path(os.environ.get("TEMP") or os.environ.get("TMP") or ".") \
        / f"dock-end-test-{stamp}"
    tmpdir.mkdir(parents=True, exist_ok=False)
    log_path = Path(os.environ.get("TEMP") or ".") / f"dock-end-test-{stamp}.log"

    claude_exe = find_claude_exe()
    if claude_exe is None:
        print("FAIL")
        print("reason=claude executable not found")
        return 2

    proc: subprocess.Popen | None = None
    agent: AgentHandle | None = None
    verdict = "FAIL"
    detail: dict[str, Any] = {}
    try:
        proc, session_id = spawn_throwaway(claude_exe, tmpdir)
        root_pid = int(proc.pid)
        send_prompt(proc, "Reply with the word ok.")

        transcript = None
        for _ in range(60):
            if proc.poll() is not None:
                break
            transcript = find_transcript(tmpdir, started.timestamp(), session_id)
            if transcript:
                break
            time.sleep(1.0)
        if proc.poll() is not None or not transcript:
            detail = {"reason": ("throwaway exited early"
                                 if proc.poll() is not None else
                                 "throwaway produced no transcript for the temp dir")}
            raise RuntimeError(detail["reason"])

        agent = start_agent(agent_port, log_path)
        from agent.providers.base import opaque_session_id
        opaque = opaque_session_id(session_id)

        # Wait for the agent to index the throwaway session.
        seen = False
        for _ in range(40):
            status, snap = _get(agent.port, agent.token, "/v1/snapshot")
            if status == 200 and isinstance(snap, dict):
                ids = [s.get("opaqueId") for p in snap.get("providers") or []
                       for s in p.get("sessions") or []]
                if opaque in ids:
                    seen = True
                    break
            time.sleep(1.5)
        if not seen:
            detail = {"reason": "agent never listed the throwaway session"}
            raise RuntimeError("session not indexed")

        before = sorted(p.pid for p in claude_processes())
        target, why = resolve_target(tmpdir, root_pid)
        if target is None:
            # HARD RULE: refuse to run the end call without the cwd check.
            detail = {"reason": f"target resolution refused: {why}"}
            raise RuntimeError("target refused")

        result: Any = None
        if dry_run:
            verdict = "DRY-RUN"
            result = {"skipped": True}
        else:
            status, body = _post(agent.port, agent.token,
                                 f"/v1/sessions/{opaque}/end", timeout=30.0)
            result = {"status": status, "body": body}
            time.sleep(1.0)
            after = sorted(p.pid for p in claude_processes())
            gone = target not in after
            others_intact = all(pid == target or pid in after for pid in before)
            ok = (status == 200 and isinstance(body, dict)
                  and body.get("ended") is True and gone and others_intact)
            verdict = "PASS" if ok else "FAIL"
            detail = {
                "pidBefore": target,
                "pidAfter": "gone" if gone else target,
                "othersIntact": others_intact,
                "httpStatus": status,
                "httpBody": body,
            }
        line = correlate_log(agent.log_path, opaque) if agent else ""
        detail["agentLog"] = line
        detail["opaqueId"] = opaque
        detail["agentKind"] = agent.kind if agent else "-"
        detail["dryRun"] = dry_run

        print(verdict)
        print(f"pid_before={target}")
        if dry_run:
            print("pid_after=alive (dry-run, cleanup closes stdin only)")
        else:
            print("pid_after=gone" if detail.get("pidAfter") == "gone"
                  else f"pid_after={detail.get('pidAfter')}")
        if line:
            print(f"agent_log={line}")
        if isinstance(result, dict) and not dry_run:
            print(f"http={result.get('status')} "
                  f"{json.dumps(result.get('body'), ensure_ascii=False)}")
        append_evidence({
            "tool": "Test-EndOnPC",
            "at": started.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "verdict": verdict,
            "detail": detail,
        })
        return 0 if verdict in ("PASS", "DRY-RUN") else 1
    except Exception as exc:  # noqa: BLE001 - evidence must not crash
        print(verdict)
        print(f"reason={detail.get('reason') or exc.__class__.__name__}")
        import traceback
        detail["trace"] = traceback.format_exc()[-1500:]
        append_evidence({
            "tool": "Test-EndOnPC",
            "at": started.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "verdict": "FAIL",
            "detail": detail,
        })
        return 1
    finally:
        if proc is not None:
            close_throwaway(proc)
            if proc.poll() is None:
                # Our own tree only: cleanup may terminate what we spawned.
                kill_spawn_tree(proc)
        if agent is not None:
            agent.stop()

def _get(port: int, token: str, path: str,
         timeout: float = 8.0) -> tuple[int, Any]:
    status, raw, _err_class = _open_first(port, path, token=token,
                                          timeout=timeout)
    if status == 0:
        return 0, None
    try:
        return status, json.loads(raw) if raw else None
    except json.JSONDecodeError:
        return status, None

def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="Test-EndOnPC",
        description="Evidence for POST /v1/sessions/{opaqueId}/end",
    )
    parser.add_argument("--dry-run", action="store_true",
                        help="run everything except the end call")
    parser.add_argument("--agent-port", type=int, default=DEFAULT_AGENT_PORT,
                        help="port for our own agent run (never the user's)")
    args = parser.parse_args(argv)
    return run(bool(args.dry_run), int(args.agent_port))

if __name__ == "__main__":
    raise SystemExit(main())
