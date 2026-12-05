"""G21 statusLine fallback writer tests (tools/claude-mod/statusline-limits.py)."""
import json
import os
import subprocess
import sys
import tempfile
import unittest

SCRIPT = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "tools", "claude-mod", "statusline-limits.py",
)


class StatuslineFallbackTest(unittest.TestCase):
    def _run(self, payload, out_dir):
        r = subprocess.run(
            [sys.executable, SCRIPT, "--out", out_dir],
            input=json.dumps(payload).encode("utf-8"),
            capture_output=True,
        )
        self.assertEqual(r.returncode, 0, r.stderr[:300])
        path = os.path.join(out_dir, "claude-limits.json")
        if os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                return json.load(f)
        return None

    def test_writes_mod_shaped_doc(self):
        with tempfile.TemporaryDirectory() as d:
            doc = self._run(
                {"rate_limits": [
                    {"kind": "five_hour", "percentUsed": 34,
                     "resetsAt": "2026-12-02T18:00:00.000Z"},
                    {"kind": "seven_day", "percentUsed": 12.5},
                ]},
                d,
            )
            self.assertEqual(doc["schema"], 1)
            self.assertIn("observedAt", doc)
            self.assertEqual(doc["windows"][0]["kind"], "five_hour")
            self.assertEqual(doc["windows"][0]["percentUsed"], 34)
            self.assertEqual(doc["windows"][0]["resetsAt"], "2026-12-02T18:00:00.000Z")
            self.assertNotIn("resetsAt", doc["windows"][1])

    def test_empty_reading_never_wipes_good_values(self):
        with tempfile.TemporaryDirectory() as d:
            first = self._run({"rate_limits": [{"kind": "five_hour", "percentUsed": 10}]}, d)
            self.assertIsNotNone(first)
            again = self._run({"rate_limits": []}, d)
            self.assertEqual(again, first)  # untouched

    def test_no_temp_files_left(self):
        with tempfile.TemporaryDirectory() as d:
            self._run({"rate_limits": [{"kind": "five_hour", "percentUsed": 1}]}, d)
            leftovers = [n for n in os.listdir(d) if n.endswith(".tmp")]
            self.assertEqual(leftovers, [])


if __name__ == "__main__":
    unittest.main()
