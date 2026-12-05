"""Regression: --once stdout is UTF-8 bytes; agent string literals are ASCII."""

from __future__ import annotations

import ast
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import agent.__main__ as cli
from agent.config import REPO_ROOT

from tests.test_cli import write_config

# U+2014 em-dash: cp1252 encodes it as a lone 0x97 byte that strict UTF-8
# readers (the Android app, json.load on bytes) reject.
EM_DASH_ERROR = "limits unavailable \u2014 retry later"


class _FakeProvider:
    """Provider whose usage_api source reports a non-ASCII freshness error."""

    id = "fake"
    display_name = "Fake"
    logo_key = "logo_fake"
    pet_key = "pet_fake"

    def ingest(self, store, now) -> None:
        pass

    def snapshot(self, store, now, price_table, cfg):
        zero = {"inputTokens": 0, "cacheReadTokens": 0, "cacheWriteTokens": 0,
                "outputTokens": 0, "costUsd": None}
        return {
            "id": self.id,
            "displayName": self.display_name,
            "logoKey": self.logo_key,
            "petKey": self.pet_key,
            "state": "ok",
            "petState": "idle",
            "sources": [{
                "id": "usage_api",
                "label": "Usage API",
                "freshness": {
                    "lastSuccessAt": None,
                    "lastAttemptAt": None,
                    "stale": True,
                    "error": EM_DASH_ERROR,
                },
            }],
            "limits": [],
            "totals": {"today": dict(zero), "sevenDay": dict(zero),
                       "todayByModel": []},
            "sessions": [],
            "counts": {"running": 0, "waiting": 0, "idle": 0},
        }


class TestOnceStdoutUtf8(unittest.TestCase):
    def test_once_stdout_bytes_are_utf8_json(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        config_path = write_config(Path(tmp.name))

        buf = io.BytesIO()
        # Simulate the Windows locale codec: without the CLI fix, cp1252
        # turns U+2014 into a lone 0x97 byte and strict readers fail.
        fake_stdout = io.TextIOWrapper(buf, encoding="cp1252", newline="")
        with mock.patch.object(cli, "build_providers",
                               return_value=[_FakeProvider()]), \
                mock.patch.object(cli, "daemon_running", return_value=None), \
                mock.patch.object(sys, "stdout", fake_stdout):
            code = cli.main(["--once", "--config", str(config_path)])
        fake_stdout.flush()
        raw = buf.getvalue()

        self.assertEqual(code, 0)
        text = raw.decode("utf-8")  # must not raise UnicodeDecodeError
        snap = json.loads(text)
        error = snap["providers"][0]["sources"][0]["freshness"]["error"]
        self.assertEqual(error, EM_DASH_ERROR)
        # non-ASCII travelled as UTF-8 bytes, not a locale-mangled escape
        self.assertIn(EM_DASH_ERROR.encode("utf-8"), raw)


class TestAgentStringLiteralsAscii(unittest.TestCase):
    def test_agent_string_literals_are_ascii(self) -> None:
        offenders: list[str] = []
        for path in sorted((REPO_ROOT / "agent").rglob("*.py")):
            tree = ast.parse(path.read_text(encoding="utf-8"))
            for node in ast.walk(tree):
                if (isinstance(node, ast.Constant)
                        and isinstance(node.value, str)
                        and not node.value.isascii()):
                    rel = path.relative_to(REPO_ROOT)
                    offenders.append(f"{rel}:{node.lineno}: {node.value!r}")
        self.assertEqual(offenders, [])


if __name__ == "__main__":
    unittest.main()
