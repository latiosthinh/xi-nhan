"""Claude plan-limits reader.

Reads the small JSON file the `dock-limits` Claude Code mod writes
(`%LOCALAPPDATA%\\xperia-dock\\claude-limits.json`). Local file only: no HTTP,
no account data of any kind.

File schema:
  {"schema":1,"observedAt":ISO,"plan":str?,
   "windows":[{"kind":"five_hour"|"seven_day"|...,"percentUsed":number,
               "resetsAt":ISO?,"model":str?}]}

`five_hour` -> 5h bar window, `seven_day` -> weekly. A per-model weekly window
is mapped only when its model is Fable (Fable has its own weekly pool): a kind
whose name contains "fable" (for example `seven_day_fable`), or a window whose
`model` / `modelName` field contains "fable", becomes wire kind
`model_weekly` with label "Fable". Every other per-model window (Opus, Sonnet,
...) and gateway spend limits are dropped, because Opus shares the main pool.
"""

from __future__ import annotations

import json
import logging
import time
from datetime import datetime, timezone

log = logging.getLogger("agent.claude_limits")
log.addHandler(logging.NullHandler())

NOT_INSTALLED_ERROR = "Install the dock-limits mod"
NO_TURN_ERROR = "No Claude turn yet - limits appear after the next reply"
ERROR_KIND = "unknown"  # contract kind for "no data" reasons (never a sign-in kind)

SCHEMA = 1
MAX_FILE_BYTES = 64 * 1024

# source kind -> (wire kind, label)
_KIND_MAP = {
    "five_hour": ("five_hour", "5h"),
    "seven_day": ("weekly", "7d"),
}
# Fable is the only per-model weekly pool the reader keeps.
_FABLE_WIRE = ("model_weekly", "Fable")
_FABLE = "fable"


def _is_fable(item: dict) -> bool:
    """True when a source window belongs to the Fable model."""
    kind = item.get("kind")
    if isinstance(kind, str) and _FABLE in kind.lower():
        return True
    for key in ("model", "modelName"):
        value = item.get(key)
        if isinstance(value, str) and _FABLE in value.lower():
            return True
    return False


def _clamp_percent(value: float) -> float:
    return max(0.0, min(100.0, value))


def _iso_utc(value) -> str | None:
    """ISO string (with zone) -> RFC 3339 UTC; None when absent or unparseable."""
    if not isinstance(value, str) or not value:
        return None
    text = value[:-1] + "+00:00" if value.endswith(("Z", "z")) else value
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return None
    if parsed.tzinfo is None:
        return None
    return parsed.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


def _epoch_iso(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, tz=timezone.utc).isoformat().replace("+00:00", "Z")


def _plan_label(value) -> str | None:
    if isinstance(value, str) and value.strip():
        text = value.strip()[:32]
        return text[:1].upper() + text[1:]
    return None


def parse_limits_file(raw: str) -> dict | None:
    """File text -> {windows, observedAt, planLabel}; None when corrupt/partial.

    A parseable file with no usable window returns windows == [].
    """
    try:
        data = json.loads(raw)
    except (json.JSONDecodeError, TypeError, ValueError):
        return None
    if not isinstance(data, dict) or data.get("schema") != SCHEMA:
        return None
    observed = _iso_utc(data.get("observedAt"))
    raw_windows = data.get("windows")
    if observed is None or not isinstance(raw_windows, list):
        return None
    windows: list[dict] = []
    seen: set[str] = set()
    for item in raw_windows:
        if not isinstance(item, dict):
            continue
        mapped = _FABLE_WIRE if _is_fable(item) else _KIND_MAP.get(item.get("kind"))
        percent = item.get("percentUsed")
        if mapped is None or mapped[0] in seen:
            continue
        if isinstance(percent, bool) or not isinstance(percent, (int, float)):
            continue
        seen.add(mapped[0])
        windows.append({
            "kind": mapped[0],
            "label": mapped[1],
            "usedPercent": _clamp_percent(float(percent)),
            "resetsAt": _iso_utc(item.get("resetsAt")),
        })
    return {
        "windows": windows,
        "observedAt": observed,
        "planLabel": _plan_label(data.get("plan")),
    }


def _default_reader(path: str) -> str:
    with open(path, "r", encoding="utf-8") as fh:
        return fh.read(MAX_FILE_BYTES + 1)


class ClaudeLimitsFetcher:
    """One `fetch()` = one read of the mod's file. Stateless apart from the path."""

    def __init__(self, path: str, *, clock=None, reader=None) -> None:
        self._path = path
        self._clock = clock or time.time
        self._reader = reader or _default_reader

    def fetch(self) -> dict:
        """Result dict: windows, observedAt, error, errorKind, planLabel, ...

        Corrupt/partial file -> `corrupt: True`, no error: the caller keeps its
        last-good values. Missing file / no windows -> a plain-words reason and
        `dropWindows: True` so no stale meters stay on screen.
        """
        now = float(self._clock())
        try:
            raw = self._reader(self._path)
        except FileNotFoundError:
            return self._failure(NOT_INSTALLED_ERROR, now)
        except OSError:
            # locked / mid-rename: transient, keep last-good
            return self._corrupt(now)
        if not isinstance(raw, str) or len(raw) > MAX_FILE_BYTES:
            return self._corrupt(now)
        parsed = parse_limits_file(raw)
        if parsed is None:
            log.info("claude limits file unreadable: keeping last-good values")
            return self._corrupt(now)
        if not parsed["windows"]:
            return self._failure(NO_TURN_ERROR, now, observed=parsed["observedAt"],
                                 plan=parsed["planLabel"])
        return {
            "windows": parsed["windows"],
            "observedAt": parsed["observedAt"],
            "error": None,
            "planLabel": parsed["planLabel"],
            "errorKind": None,
            "retryAfterSeconds": None,
        }

    @staticmethod
    def _failure(message: str, now: float, *, observed: str | None = None,
                 plan: str | None = None) -> dict:
        return {
            "windows": [],
            "observedAt": observed or _epoch_iso(now),
            "error": message,
            "planLabel": plan,
            "errorKind": ERROR_KIND,
            "retryAfterSeconds": None,
            "dropWindows": True,
        }

    @staticmethod
    def _corrupt(now: float) -> dict:
        return {
            "windows": [],
            "observedAt": _epoch_iso(now),
            "error": None,
            "planLabel": None,
            "errorKind": None,
            "retryAfterSeconds": None,
            "corrupt": True,
        }
