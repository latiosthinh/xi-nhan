#!/usr/bin/env python3
"""statusLine fallback for the dock-limits mod (G21).

The mod (tools/claude-mod/dock-limits) is the primary path. This script is the
documented fallback for terminal `claude` sessions if the host surface does not
load mods: it is a Claude Code `statusLine` command that receives the status
JSON on stdin (including `rate_limits`, the same SessionRateLimit[] shape the
mod sees) and writes the same file the mod writes:

    %LOCALAPPDATA%\\xperia-dock\\claude-limits.json

    {"schema":1,"observedAt":"<ISO now>",
     "windows":[{"kind":"five_hour","percentUsed":34,"resetsAt":"..."}, ...]}

Rules (same as the mod): writes only when at least one usable window exists
(an empty reading never wipes good values), atomically (temp + os.replace),
never reads any credential, never touches any other file. Output to stdout is
a single space so a status line stays present.

NOT INSTALLED. To install (needs the user's yes), the exact setting in
~/.claude/settings.json is (use the real path of your checkout):

    "statusLine": {"type": "command",
                   "command": "py C:\\src\\xi-nhan\\tools\\claude-mod\\statusline-limits.py"}

Usage: py statusline-limits.py [--out DIR]   (status JSON on stdin)
"""
import json
import os
import sys
import time


def build_doc(windows, now_ms):
    """The file's content, or None when there is nothing worth writing."""
    out = []
    for w in windows or []:
        if not isinstance(w, dict):
            continue
        kind = w.get("kind")
        pct = w.get("percentUsed")
        if not isinstance(kind, str) or not isinstance(pct, (int, float)):
            continue
        if isinstance(pct, bool) or not float(pct) == float(pct):  # NaN guard
            continue
        item = {"kind": kind, "percentUsed": pct}
        resets = w.get("resetsAt")
        if isinstance(resets, str) and resets:
            item["resetsAt"] = resets
        out.append(item)
    if not out:
        return None
    return json.dumps(
        {
            "schema": 1,
            "observedAt": time.strftime(
                "%Y-%m-%dT%H:%M:%S.000Z", time.gmtime(now_ms / 1000.0)
            ),
            "windows": out,
        },
        separators=(",", ":"),
    )


def write_doc(text, out_dir):
    """Atomic write: temp file in the same folder, then os.replace."""
    os.makedirs(out_dir, exist_ok=True)
    target = os.path.join(out_dir, "claude-limits.json")
    tmp = os.path.join(out_dir, "claude-limits.%d.%d.tmp" % (os.getpid(), time.time_ns()))
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, target)


def main():
    out_dir = os.path.join(os.environ.get("LOCALAPPDATA", ""), "xperia-dock")
    if "--out" in sys.argv:
        out_dir = sys.argv[sys.argv.index("--out") + 1]
    try:
        payload = json.load(sys.stdin)
    except Exception:
        payload = {}
    doc = build_doc(payload.get("rateLimits") or payload.get("rate_limits"),
                    int(time.time() * 1000))
    if doc is not None:
        try:
            write_doc(doc, out_dir)
        except Exception:
            pass  # never break the status line
    sys.stdout.write(" ")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
