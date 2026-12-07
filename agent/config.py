"""Typed JSON config loading with defaults, validation, and secret-safe repr."""

from __future__ import annotations

import copy
import json
import os
import re
import time
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

REPO_ROOT = Path(__file__).resolve().parent.parent

_LIMITS_FILE_PARTS = ("xperia-dock", "claude-limits.json")
_LIMITS_PACKAGE_GLOB = "Packages/Claude_*/LocalCache/Local/xperia-dock/claude-limits.json"
_LIMITS_GLOB_SECONDS = 60.0


def _newest_limits_file(local: Path) -> Path:
    """Newest existing dock-limits file under %LOCALAPPDATA%; plain path if none.

    The MSIX-packaged Claude app redirects its %LOCALAPPDATA% writes into
    its private package folder (Packages/Claude_<id>/LocalCache/Local).
    """
    candidates = [local.joinpath(*_LIMITS_FILE_PARTS)]
    try:
        candidates += list(local.glob(_LIMITS_PACKAGE_GLOB))
    except OSError:
        pass
    best: Path | None = None
    best_mtime = -1.0
    for path in candidates:
        try:
            mtime = path.stat().st_mtime
        except OSError:
            continue
        if mtime > best_mtime:
            best, best_mtime = path, mtime
    return best if best is not None else candidates[0]

_SECRET_KEY_HINTS = ("token", "pin", "password", "secret", "apikey", "api_key", "credential")

DEFAULTS: dict[str, Any] = {
    "port": 8765,
    "lan": {
        "enabled": False,
        "bindAddress": "0.0.0.0",
        "certPath": "certs/lan.pem",
        "token": "",
    },
    "pairingToken": "",
    # Optional hub peers (more than one PC): see README "More than one PC".
    # Empty/missing = single-PC behaviour, unchanged.
    "peers": [],
    "providers": {
        "claude": {"enabled": True},
        "codex": {"enabled": True},
    },
    "pollIntervals": {
        "claudeLimitsSeconds": 15,
        "ingestSeconds": 15,
        "liveTailSeconds": 2,
        "snapshotSeconds": 2,
    },
    "maxSessionsPerProvider": 20,
    "inactivitySleepMinutes": 10,
    "worryPercent": 90,
    "priceTable": {
        "claude-sonnet-4": {"input": 3.0, "output": 15.0, "cacheRead": 0.3, "cacheWrite": 3.75},
        "claude-opus-4": {"input": 15.0, "output": 75.0, "cacheRead": 1.5, "cacheWrite": 18.75},
        "claude-haiku-3.5": {"input": 0.8, "output": 4.0, "cacheRead": 0.08, "cacheWrite": 1.0},
        "claude-opus-5-5": {"input": 15.0, "output": 75.0, "cacheRead": 1.5, "cacheWrite": 18.75},
        "gpt-5": {"input": 1.25, "output": 10.0, "cacheRead": 0.125, "cacheWrite": 1.25},
        "gpt-6.2-astra": {"input": 1.25, "output": 10.0, "cacheRead": 0.125, "cacheWrite": 1.25},
        "codex-mini": {"input": 1.5, "output": 6.0, "cacheRead": 0.15, "cacheWrite": 1.5},
    },
    # Context window size in tokens per known model variant. Exact variant
    # match only: capacities differ inside a family (opus-4 = 200k vs
    # opus-5-5 = 1M), so an unknown variant is honestly unknown (null, never 0).
    "contextTable": {
        "claude-sonnet-4": 200_000,
        "claude-opus-4": 200_000,
        "claude-haiku-3.5": 200_000,
        "claude-opus-5-5": 1_000_000,
        "gpt-5": 400_000,
        "gpt-6.2-astra": 400_000,
        "codex-mini": 200_000,
    },
    "soundOnDefault": True,
    "nightDim": {
        "enabled": False,
        "start": "23:00",
        "end": "07:00",
        "level": 0.3,
    },
    "pin": "",
    "timeZone": "",
    "paths": {
        # None -> platform default (~/.claude/projects, ~/.codex/sessions).
        "claudeLogRoot": None,
        "codexSessionsRoot": None,
        "claudeLimits": None,
        "store": "runtime/state.db",
    },
    "timings": {
        "ambiguousActivityTimeoutSeconds": 300,
        "waitingReactionSeconds": 30,
        "doneReactionSeconds": 45,
        "doneHoldSeconds": 30,
        "workLeaseSeconds": 60,
        "freshnessBudgetSeconds": 900,
    },
    "ingest": {
        "maxFilesPerTick": 200,
        "maxBytesPerTick": 5 * 1024 * 1024,
    },
    "codex": {
        "maxPlausibleTokensPerEvent": 5_000_000,
    },
}

_PRICE_FIELDS = ("input", "output", "cacheRead", "cacheWrite")

# Peer entries (hub config). Names double as the `p~<name>~<id>` id prefix, so
# they may not contain "~" or "/". Tokens are secrets (redacted like the others).
_PEER_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$")
_PEER_KEYS = frozenset({"name", "url", "token", "certPath"})
_PEER_MIN_TOKEN_LEN = 32


def resolve_price(price_table: dict[str, Any], model: str) -> dict[str, float] | None:
    """Exact model match first, then longest family match; None when unknown.

    Family of a table key = key minus its last segment (claude-opus-4 ->
    claude-opus, gpt-5 -> gpt). A model joins a family on exact/boundary
    prefix (claude-opus-5-5, gpt-7). Ambiguous tiers stay unpriced: bare
    unknown ids (claude-mystery) match no family -> None (contract-honest).
    """
    if not isinstance(model, str) or not model:
        return None
    table = {str(k): v for k, v in (price_table or {}).items()
             if not str(k).startswith("_") and isinstance(v, dict)}
    if not table:
        return None
    exact = table.get(model)
    if exact is not None:
        return dict(exact)
    families: dict[str, list[str]] = {}
    for key in table:
        fam = key.rsplit("-", 1)[0] if "-" in key else key
        families.setdefault(fam, []).append(key)
    best: str | None = None
    for fam in families:
        if model == fam or model.startswith(fam + "-"):
            if best is None or len(fam) > len(best):
                best = fam
    if best is None:
        return None
    keys = sorted(families[best], key=len, reverse=True)
    direct = [k for k in keys if model.startswith(k + "-")]
    # same family = same tier: prefer a direct key extension, else the most
    # specific/newest key (longest name).
    return dict(table[(direct or keys)[0]])


def resolve_context_size(context_table: dict[str, Any], model: str) -> int | None:
    """Context window tokens for one exact model variant; None when unknown.

    No family fallback here (unlike resolve_price): window size varies inside
    a family (claude-opus-4 = 200k, claude-opus-5-5 = 1M), so only a known
    variant has a known capacity. Unknown is null -- NEVER 0.
    """
    if not isinstance(model, str) or not model:
        return None
    table = {str(k): v for k, v in (context_table or {}).items()
             if not str(k).startswith("_")
             and isinstance(v, (int, float)) and not isinstance(v, bool)}
    value = table.get(model)
    if value is None or value <= 0:
        return None
    return int(value)


class ConfigError(ValueError):
    """Raised when config content is invalid; message says what and where."""


def _is_secret_key(key: str) -> bool:
    low = key.lower()
    return any(h in low for h in _SECRET_KEY_HINTS)


def _redact(obj: Any) -> Any:
    if isinstance(obj, dict):
        return {k: "***" if _is_secret_key(str(k)) else _redact(v) for k, v in obj.items()}
    if isinstance(obj, list):
        return [_redact(v) for v in obj]
    return obj


def _deep_merge(base: dict[str, Any], override: dict[str, Any]) -> dict[str, Any]:
    out = copy.deepcopy(base)
    for key, value in override.items():
        if key in out and isinstance(out[key], dict) and isinstance(value, dict):
            out[key] = _deep_merge(out[key], value)
        else:
            out[key] = copy.deepcopy(value)
    return out


def _require(cond: bool, message: str) -> None:
    if not cond:
        raise ConfigError(message)


def _is_number(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _check_hhmm(value: Any, where: str) -> None:
    _require(isinstance(value, str) and len(value) == 5 and value[2] == ":",
             f"{where} must be HH:MM (e.g. \"23:00\"), got {value!r}")
    hh, mm = value.split(":")
    _require(hh.isdigit() and mm.isdigit() and 0 <= int(hh) <= 23 and 0 <= int(mm) <= 59,
             f"{where} must be a valid time HH:MM, got {value!r}")


def _validate_peer_url(url: Any, where: str) -> None:
    _require(isinstance(url, str) and url, f"{where}.url must be a non-empty https URL")
    try:
        parts = urlsplit(url)
        port = parts.port  # raises ValueError on a bad port
    except ValueError:
        raise ConfigError(f"{where}.url is not a valid URL") from None
    _require(parts.scheme == "https" and bool(parts.hostname) and port is not None,
             f"{where}.url must look like https://<ip>:<port> (explicit port, https)")
    _require(parts.path in ("", "/") and not parts.query and not parts.fragment
             and not parts.username and not parts.password,
             f"{where}.url must be only https://<host>:<port>, no path or credentials")


def validate_peers(peers: Any) -> None:
    """Hub peer list. Messages name the field, never a token value."""
    _require(isinstance(peers, list), "peers must be a list of peer objects")
    seen: set[str] = set()
    for i, entry in enumerate(peers):
        where = f"peers[{i}]"
        _require(isinstance(entry, dict), f"{where} must be an object")
        unknown = sorted(str(k) for k in entry if k not in _PEER_KEYS)
        _require(not unknown, f"{where} has unknown keys {unknown}; allowed: {sorted(_PEER_KEYS)}")
        name = entry.get("name")
        _require(isinstance(name, str) and _PEER_NAME_RE.match(name) is not None,
                 f"{where}.name must be 1-32 letters, digits, '-', '_' or '.', starting with a letter or digit")
        _require(name not in seen, f"{where}.name {name!r} is listed more than once")
        seen.add(name)
        _validate_peer_url(entry.get("url"), where)
        token = entry.get("token")
        _require(isinstance(token, str) and token.strip() != "",
                 f"{where}.token must be the peer's LAN token (non-empty string)")
        t = token.strip()
        _require(not t.startswith("REPLACE_") and len(t) >= _PEER_MIN_TOKEN_LEN,
                 f"{where}.token is a placeholder or shorter than {_PEER_MIN_TOKEN_LEN} characters")
        cert = entry.get("certPath")
        _require(isinstance(cert, str) and cert.strip() != "",
                 f"{where}.certPath must be the path to the peer's public certificate file")


def _validate(data: dict[str, Any]) -> None:
    _require(isinstance(data, dict), f"config root must be a JSON object, got {type(data).__name__}")

    if "port" in data:
        p = data["port"]
        _require(isinstance(p, int) and not isinstance(p, bool) and 1 <= p <= 65535,
                 f"port must be an integer in 1..65535, got {p!r}")

    if "inactivitySleepMinutes" in data:
        v = data["inactivitySleepMinutes"]
        _require(_is_number(v) and v > 0,
                 f"inactivitySleepMinutes must be a positive number of minutes, got {v!r}")

    if "worryPercent" in data:
        v = data["worryPercent"]
        _require(_is_number(v) and 0 <= v <= 100,
                 f"worryPercent must be a number in 0..100, got {v!r}")

    if "pollIntervals" in data:
        pi = data["pollIntervals"]
        _require(isinstance(pi, dict), f"pollIntervals must be an object, got {pi!r}")
        for k, v in pi.items():
            _require(isinstance(v, int) and not isinstance(v, bool) and v >= 1,
                     f"pollIntervals.{k} must be a positive integer (seconds), got {v!r}")

    if "maxSessionsPerProvider" in data:
        v = data["maxSessionsPerProvider"]
        _require(isinstance(v, int) and not isinstance(v, bool) and v >= 1,
                 f"maxSessionsPerProvider must be a positive integer, got {v!r}")

    if "priceTable" in data:
        pt = data["priceTable"]
        _require(isinstance(pt, dict), f"priceTable must be an object, got {pt!r}")
        for model, entry in pt.items():
            if model.startswith("_"):
                continue
            _require(isinstance(entry, dict),
                     f"priceTable.{model} must be an object with fields {list(_PRICE_FIELDS)}, got {entry!r}")
            for field in _PRICE_FIELDS:
                _require(field in entry,
                         f"priceTable.{model} missing price field {field!r}")
                _require(_is_number(entry[field]) and entry[field] >= 0,
                         f"priceTable.{model}.{field} must be a non-negative number, got {entry[field]!r}")

    if "contextTable" in data:
        ct = data["contextTable"]
        _require(isinstance(ct, dict), f"contextTable must be an object, got {ct!r}")
        for model, value in ct.items():
            if model.startswith("_"):
                continue
            _require(_is_number(value) and value > 0,
                     f"contextTable.{model} must be a positive number of tokens, got {value!r}")

    if "nightDim" in data:
        nd = data["nightDim"]
        _require(isinstance(nd, dict), f"nightDim must be an object, got {nd!r}")
        for key in ("start", "end"):
            if key in nd:
                _check_hhmm(nd[key], f"nightDim.{key}")
        if "level" in nd:
            _require(_is_number(nd["level"]) and 0 <= nd["level"] <= 1,
                     f"nightDim.level must be a number in 0..1, got {nd['level']!r}")

    if "providers" in data:
        pr = data["providers"]
        _require(isinstance(pr, dict), f"providers must be an object, got {pr!r}")
        for name, entry in pr.items():
            _require(isinstance(entry, dict) and isinstance(entry.get("enabled", True), bool),
                     f"providers.{name}.enabled must be a boolean, got {entry!r}")

    if "timings" in data:
        tm = data["timings"]
        _require(isinstance(tm, dict), f"timings must be an object, got {tm!r}")
        for k, v in tm.items():
            _require(_is_number(v) and v >= 0, f"timings.{k} must be a non-negative number, got {v!r}")

    if "ingest" in data:
        ig = data["ingest"]
        _require(isinstance(ig, dict), f"ingest must be an object, got {ig!r}")
        for k in ("maxFilesPerTick", "maxBytesPerTick"):
            if k in ig:
                v = ig[k]
                _require(isinstance(v, int) and not isinstance(v, bool) and v >= 1,
                         f"ingest.{k} must be a positive integer, got {v!r}")

    if "codex" in data:
        cx = data["codex"]
        _require(isinstance(cx, dict), f"codex must be an object, got {cx!r}")
        if "maxPlausibleTokensPerEvent" in cx:
            v = cx["maxPlausibleTokensPerEvent"]
            _require(isinstance(v, int) and not isinstance(v, bool) and v >= 1,
                     f"codex.maxPlausibleTokensPerEvent must be a positive integer, got {v!r}")

    if "peers" in data:
        validate_peers(data["peers"])

    if "timeZone" in data:
        _require(isinstance(data["timeZone"], str), f"timeZone must be a string, got {data['timeZone']!r}")

    if "paths" in data:
        paths = data["paths"]
        _require(isinstance(paths, dict), f"paths must be an object, got {paths!r}")
        for k, v in paths.items():
            _require(v is None or isinstance(v, str),
                     f"paths.{k} must be a string path or null, got {v!r}")


class Config:
    """Validated config with typed accessors and defaults for every key."""

    def __init__(self, data: dict[str, Any], *, path: str | Path | None = None) -> None:
        _validate(data)
        self._data: dict[str, Any] = _deep_merge(DEFAULTS, data)
        self.path: Path | None = Path(path) if path is not None else None
        # (checked_at monotonic, %LOCALAPPDATA% root, chosen limits file)
        self._limits_pick: tuple[float, Path, Path] | None = None

    # -- construction -----------------------------------------------------
    @classmethod
    def from_dict(cls, data: dict[str, Any], *, path: str | Path | None = None) -> "Config":
        return cls(data, path=path)

    # -- raw access -------------------------------------------------------
    def get(self, dotted: str, default: Any = None) -> Any:
        node: Any = self._data
        for part in dotted.split("."):
            if not isinstance(node, dict) or part not in node:
                return default
            node = node[part]
        return node

    def to_dict(self) -> dict[str, Any]:
        return copy.deepcopy(self._data)

    # -- typed accessors --------------------------------------------------
    @property
    def port(self) -> int:
        return int(self._data["port"])

    @property
    def lan(self) -> dict[str, Any]:
        return dict(self._data["lan"])

    @property
    def providers(self) -> dict[str, Any]:
        return copy.deepcopy(self._data["providers"])

    def provider_enabled(self, name: str) -> bool:
        entry = self._data.get("providers", {}).get(name)
        if not isinstance(entry, dict):
            return True
        return bool(entry.get("enabled", True))

    @property
    def peers(self) -> list[dict[str, Any]]:
        """Validated hub peers (empty list = single PC)."""
        return copy.deepcopy(self._data.get("peers") or [])

    def with_peers(self, peers: list[dict[str, Any]]) -> "Config":
        """Same config with the peer list replaced (validated; `--peers` file)."""
        data = self.to_dict()
        data["peers"] = copy.deepcopy(peers)
        return Config(data, path=self.path)

    @property
    def poll_intervals(self) -> dict[str, int]:
        return dict(self._data["pollIntervals"])

    def poll_interval(self, name: str, default: int = 5) -> int:
        value = self._data.get("pollIntervals", {}).get(name, default)
        return int(value)

    @property
    def live_tail_seconds(self) -> int:
        """Cadence for fast re-reads of already-tracked session tails."""
        return self.poll_interval("liveTailSeconds", 2)

    @property
    def max_sessions_per_provider(self) -> int:
        """Bound of the wire sessions[] payload AFTER ranking."""
        return int(self._data.get("maxSessionsPerProvider", 20))

    @property
    def inactivity_sleep_minutes(self) -> float:
        return float(self._data["inactivitySleepMinutes"])

    @property
    def worry_percent(self) -> float:
        return float(self._data["worryPercent"])

    @property
    def price_table(self) -> dict[str, dict[str, float]]:
        out: dict[str, dict[str, float]] = {}
        for model, entry in self._data.get("priceTable", {}).items():
            if model.startswith("_"):
                continue
            out[model] = {k: float(entry[k]) for k in _PRICE_FIELDS}
        return out

    def price_for(self, model: str) -> dict[str, float] | None:
        entry = resolve_price(self._data.get("priceTable", {}), model)
        return dict(entry) if entry is not None else None

    @property
    def context_table(self) -> dict[str, int]:
        out: dict[str, int] = {}
        for model, value in self._data.get("contextTable", {}).items():
            if model.startswith("_"):
                continue
            out[model] = int(value)
        return out

    def context_size_for(self, model: str) -> int | None:
        return resolve_context_size(self._data.get("contextTable", {}), model)

    @property
    def sound_on_default(self) -> bool:
        return bool(self._data["soundOnDefault"])

    @property
    def night_dim(self) -> dict[str, Any]:
        return dict(self._data["nightDim"])

    @property
    def time_zone(self) -> str:
        return str(self._data.get("timeZone") or "")

    @property
    def timings(self) -> dict[str, float]:
        return {k: float(v) for k, v in self._data.get("timings", {}).items()}

    def timing(self, name: str, default: float) -> float:
        return float(self._data.get("timings", {}).get(name, default))

    @property
    def freshness_budget_seconds(self) -> float:
        return self.timing("freshnessBudgetSeconds", 900)

    @property
    def ambiguous_activity_timeout_seconds(self) -> float:
        return self.timing("ambiguousActivityTimeoutSeconds", 300)

    @property
    def waiting_reaction_seconds(self) -> float:
        return self.timing("waitingReactionSeconds", 30)

    @property
    def done_reaction_seconds(self) -> float:
        return self.timing("doneReactionSeconds", 45)

    @property
    def done_hold_seconds(self) -> float:
        return self.timing("doneHoldSeconds", 30)

    @property
    def work_lease_seconds(self) -> float:
        return self.timing("workLeaseSeconds", 60)

    @property
    def ingest_max_files(self) -> int:
        return int(self._data.get("ingest", {}).get("maxFilesPerTick", 200))

    @property
    def ingest_max_bytes(self) -> int:
        return int(self._data.get("ingest", {}).get("maxBytesPerTick", 5 * 1024 * 1024))

    @property
    def codex_max_plausible_tokens(self) -> int:
        return int(self._data.get("codex", {}).get("maxPlausibleTokensPerEvent", 5_000_000))

    # -- paths ------------------------------------------------------------
    @staticmethod
    def _expand(value: str) -> Path:
        return Path(os.path.expandvars(os.path.expanduser(value)))

    @property
    def claude_log_root(self) -> Path:
        raw = self._data.get("paths", {}).get("claudeLogRoot")
        if raw:
            return self._expand(str(raw))
        return Path.home() / ".claude" / "projects"

    @property
    def codex_sessions_root(self) -> Path:
        raw = self._data.get("paths", {}).get("codexSessionsRoot")
        if raw:
            return self._expand(str(raw))
        return Path.home() / ".codex" / "sessions"

    @property
    def claude_limits_path(self) -> Path:
        """File the dock-limits mod writes (no sign-in, no network).

        An explicit `paths.claudeLimits` wins. Otherwise the file is picked
        from the plain %LOCALAPPDATA% path and from the MSIX-packaged Claude
        app's private copy (`Packages\\Claude_*\\LocalCache\\Local\\...`); the
        newest one wins. The package folder is globbed at most once per
        `_LIMITS_GLOB_SECONDS`, so a reinstall or a new package id is picked up.
        """
        raw = self._data.get("paths", {}).get("claudeLimits")
        if raw:
            return self._expand(str(raw))
        base = os.environ.get("LOCALAPPDATA")
        root = Path(base) if base else Path.home() / "AppData" / "Local"
        now = time.monotonic()
        cached = self._limits_pick
        if cached is not None and cached[1] == root and now - cached[0] < _LIMITS_GLOB_SECONDS:
            return cached[2]
        chosen = _newest_limits_file(root)
        self._limits_pick = (now, root, chosen)
        return chosen

    @property
    def store_path(self) -> Path:
        raw = self._data.get("paths", {}).get("store") or "runtime/state.db"
        p = self._expand(str(raw))
        return p if p.is_absolute() else REPO_ROOT / p

    # -- repr: never leak secrets ----------------------------------------
    def _redacted_data(self) -> dict[str, Any]:
        return _redact(self._data)

    def __repr__(self) -> str:
        return f"Config({self._redacted_data()!r})"

    def __str__(self) -> str:
        return self.__repr__()


def resolve_config_path(path: str | Path | None = None) -> Path:
    """XPX_CONFIG env > explicit path > config.json next to repo > config.example.json."""
    if path is not None:
        return Path(path)
    env = os.environ.get("XPX_CONFIG")
    if env:
        return Path(env)
    candidate = REPO_ROOT / "config.json"
    if candidate.is_file():
        return candidate
    return REPO_ROOT / "config.example.json"


def load_config(path: str | Path | None = None) -> Config:
    cfg_path = resolve_config_path(path)
    try:
        text = cfg_path.read_text(encoding="utf-8-sig")
    except FileNotFoundError:
        raise ConfigError(f"config file not found: {cfg_path}") from None
    except OSError as exc:
        raise ConfigError(f"cannot read config file {cfg_path}: {exc}") from None
    try:
        data = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ConfigError(f"invalid JSON in {cfg_path}: {exc}") from None
    if not isinstance(data, dict):
        raise ConfigError(f"config root in {cfg_path} must be a JSON object, got {type(data).__name__}")
    return Config(data, path=cfg_path)


def load_peers_file(path: str | Path) -> list[dict[str, Any]]:
    """Peers from a JSON file (a list in the same shape as config `peers`).

    Validated like config peers; errors name the field, never a token.
    """
    p = Path(path)
    try:
        text = p.read_text(encoding="utf-8-sig")
    except OSError:
        raise ConfigError(f"cannot read peers file {p}") from None
    try:
        data = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ConfigError(f"invalid JSON in peers file {p}: {exc}") from None
    validate_peers(data)
    return copy.deepcopy(data)
