"""Two-command PC pairing: the pair code (peer side) and the hub's add-peer write.

The pair code is `xinhan-peer1.` + base64url(compact JSON
{"v": 1, "name", "url", "token", "fp"}). `fp` is the SHA-256 of the peer's
public certificate (DER), so the hub can pin the exact cert it was shown.

The code CONTAINS THE PEER'S LAN TOKEN. Nothing in this module logs it, and
every error message names a field, never a value.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import os
import re
import ssl
import subprocess
from http.client import HTTPSConnection
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

from agent.config import (
    Config,
    ConfigError,
    _PEER_NAME_RE,
    _validate_peer_url,
    validate_peers,
)
from agent.server import token_problem

PAIR_PREFIX = "xinhan-peer1."
PAIR_VERSION = 1
PEER_NAME_MAX = 32
PROBE_TIMEOUT_SECONDS = 5.0
FIREWALL_RULE_NAME = "XiNhan agent (Wi-Fi, TCP 8765)"  # as scripts/Enable-Wifi.ps1 names it
_FP_RE = re.compile(r"^[0-9a-f]{64}$")


class PairCodeError(ValueError):
    """A pair code cannot be used; the message names the field, never a value."""


def clean_peer_name(raw: str) -> str:
    """Hostname -> a peer name that passes the config peers rule."""
    s = re.sub(r"[^A-Za-z0-9_.-]", "-", str(raw or ""))
    s = re.sub(r"^[^A-Za-z0-9]+", "", s)[:PEER_NAME_MAX]
    return s or "pc"


def valid_peer_name(name: Any) -> bool:
    return isinstance(name, str) and _PEER_NAME_RE.match(name) is not None


def cert_fingerprint(pem: str) -> str:
    """Lowercase hex SHA-256 of the certificate's DER bytes."""
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem)).hexdigest()


def encode_pair_code(*, name: str, url: str, token: str, fp: str) -> str:
    payload = json.dumps({"v": PAIR_VERSION, "name": name, "url": url,
                          "token": token, "fp": fp},
                         separators=(",", ":"), sort_keys=True).encode("utf-8")
    return PAIR_PREFIX + base64.urlsafe_b64encode(payload).decode("ascii").rstrip("=")


def decode_pair_code(text: str) -> dict[str, str]:
    """Validated {name, url, token, fp}. Whitespace in the pasted text is ignored."""
    cleaned = "".join(str(text or "").split())
    if not cleaned.startswith(PAIR_PREFIX):
        raise PairCodeError("not a pair code (it starts with xinhan-peer1.)")
    body = cleaned[len(PAIR_PREFIX):]
    try:
        raw = base64.b64decode(body + "=" * (-len(body) % 4),
                               altchars=b"-_", validate=True)
        data = json.loads(raw.decode("utf-8"))
    except (binascii.Error, ValueError):
        raise PairCodeError("pair code is damaged (cannot decode it); copy the whole code again") from None
    if not isinstance(data, dict):
        raise PairCodeError("pair code is damaged (unexpected contents)")

    v = data.get("v")
    if type(v) is not int or v != PAIR_VERSION:
        raise PairCodeError(f"pair code field 'v' must be {PAIR_VERSION}")
    for key in ("name", "url", "token", "fp"):
        if key not in data:
            raise PairCodeError(f"pair code field '{key}' is missing")
        if not isinstance(data[key], str):
            raise PairCodeError(f"pair code field '{key}' must be text")

    name = data["name"]
    if not valid_peer_name(name):
        raise PairCodeError("pair code field 'name' is not a valid peer name")

    url = data["url"]
    try:
        _validate_peer_url(url, "pair code")
    except ConfigError:
        raise PairCodeError("pair code field 'url' must be https://<host>:<port>") from None

    token = data["token"].strip()
    if token_problem(token) is not None:
        raise PairCodeError("pair code field 'token' is a placeholder or too short")

    fp = data["fp"].strip().lower()
    if _FP_RE.match(fp) is None:
        raise PairCodeError("pair code field 'fp' must be a 64-character SHA-256 hex value")

    return {"name": name, "url": url, "token": token, "fp": fp}


def peer_cert_file_name(name: str) -> str:
    return f"peer-{name}.pem"


def cert_setting_path(path: Path, repo_root: Path) -> str:
    """certPath as written to config: relative to the repo when it lives there."""
    try:
        return path.resolve().relative_to(repo_root.resolve()).as_posix()
    except ValueError:
        return str(path)


def probe_peer_cert(host: str, port: int, timeout: float) -> bytes:
    """DER bytes of the certificate the peer presents. Verification is OFF on
    purpose: the caller pins the fingerprint from the pair code instead."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    conn = HTTPSConnection(host, port, timeout=timeout, context=ctx)
    try:
        conn.connect()
        der = conn.sock.getpeercert(binary_form=True) if conn.sock is not None else None
    finally:
        conn.close()
    if not der:
        raise OSError("peer presented no certificate")
    return der


def firewall_rule_present(name: str = FIREWALL_RULE_NAME) -> bool:
    """Read-only check (never creates a rule). False when it cannot be checked."""
    script = (f"if (Get-NetFirewallRule -DisplayName '{name}' "
              "-ErrorAction SilentlyContinue) { exit 0 }; exit 1")
    try:
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
            capture_output=True, timeout=20)
    except (OSError, subprocess.TimeoutExpired):
        return False
    return proc.returncode == 0


def hub_config_target(loaded: Path | None, repo_root: Path) -> tuple[Path, Path | None]:
    """(file to write, file to seed from). config.example.json is never written:
    it seeds config.json instead."""
    if loaded is None:
        return repo_root / "config.json", None
    if loaded.name == "config.example.json":
        return repo_root / "config.json", loaded
    return loaded, loaded


def add_peer_entry(*, target: Path, seed: Path | None, entry: dict[str, Any]) -> int:
    """Put `entry` into the config's `peers` (same name replaced, else appended).

    Every other key is kept as read. The result is validated before anything
    is written; the write is atomic (temp file + os.replace). Returns the
    number of peers now configured. Raises ConfigError or OSError.
    """
    if target.is_file():
        source = target
    elif seed is not None and seed.is_file():
        source = seed
    else:
        raise ConfigError(f"config file not found: {target}")
    try:
        data = json.loads(source.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        raise ConfigError(f"cannot read config file {source.name}") from None
    if not isinstance(data, dict):
        raise ConfigError("config root must be a JSON object")
    current = data.get("peers") or []
    if not isinstance(current, list):
        raise ConfigError("peers must be a list of peer objects")

    out: list[Any] = []
    replaced = False
    for existing in current:
        if isinstance(existing, dict) and existing.get("name") == entry["name"]:
            out.append(entry)
            replaced = True
        else:
            out.append(existing)
    if not replaced:
        out.append(entry)

    validate_peers(out)
    data["peers"] = out
    Config(data)  # whole-config validation, same as the agent's own load

    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(f"{target.name}.{os.getpid()}.tmp")
    try:
        tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n",
                       encoding="utf-8")
        os.replace(tmp, target)
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise
    return len(out)


def split_peer_url(url: str) -> tuple[str, int]:
    parts = urlsplit(url)
    return str(parts.hostname or ""), int(parts.port or 0)
