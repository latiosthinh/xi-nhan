"""Shared test utilities: fake clock, temp stores, config/fixture builders."""

from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Iterable

from agent.config import Config
from agent.store import Store

FIXTURES = Path(__file__).resolve().parent / "fixtures"


def fixture_path(name: str) -> Path:
    return FIXTURES / name


def fixture_lines(name: str) -> list[str]:
    text = fixture_path(name).read_text(encoding="utf-8")
    return [ln for ln in text.splitlines() if ln.strip()]


def fixture_records(name: str) -> list[dict[str, Any]]:
    return [json.loads(ln) for ln in fixture_lines(name)]


def write_jsonl(path: Path, records: Iterable[Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        r if isinstance(r, str) else json.dumps(r, separators=(",", ":"))
        for r in records
    ]
    path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")


def append_jsonl(path: Path, records: Iterable[Any]) -> None:
    lines = [
        r if isinstance(r, str) else json.dumps(r, separators=(",", ":"))
        for r in records
    ]
    with path.open("a", encoding="utf-8") as f:
        for ln in lines:
            f.write(ln + "\n")


class FakeClock:
    """Injectable clock: fixed start, manual advance."""

    def __init__(self, start: datetime) -> None:
        if start.tzinfo is None:
            start = start.replace(tzinfo=timezone.utc)
        self._now = start

    def __call__(self) -> datetime:
        return self._now

    def advance(self, seconds: float) -> datetime:
        self._now = self._now + timedelta(seconds=seconds)
        return self._now

    def set(self, dt: datetime) -> datetime:
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        self._now = dt
        return self._now


def utc(*args: int) -> datetime:
    return datetime(*args, tzinfo=timezone.utc)  # type: ignore[arg-type]


def local_midnight(now: datetime) -> datetime:
    """Local midnight (aware) of the local calendar date containing `now`."""
    if now.tzinfo is None:
        now = now.replace(tzinfo=timezone.utc)
    return now.astimezone().replace(hour=0, minute=0, second=0, microsecond=0)


def make_config(**overrides: Any) -> Config:
    """Config from a plain dict of overrides (deep-merged over defaults)."""
    return Config.from_dict(overrides)


def make_store(path: Path) -> Store:
    return Store(path)


def seed_limits_attempt(store: Store, now: datetime) -> None:
    """Pre-seed so provider.ingest never tries ClaudeLimitsFetcher in unit tests."""
    from agent.store import rfc3339
    store.set_meta("claude:limits_last_attempt", rfc3339(now))

def stub_limits_fetcher(result: Any):
    """Patch agent.claude_limits with a fetcher returning `result` (no network).

    `result` is returned from fetch(); pass an Exception instance to raise.
    """
    import sys
    import types
    from unittest.mock import patch

    stub = types.ModuleType("agent.claude_limits")

    class _Fetcher:
        def __init__(self, cred_path: str, **kwargs: Any) -> None:
            pass

        def fetch(self) -> Any:
            if isinstance(result, Exception):
                raise result
            return result

    stub.ClaudeLimitsFetcher = _Fetcher
    return patch.dict(sys.modules, {"agent.claude_limits": stub})
