# Contributing to XiNhan

Thanks for helping make XiNhan better. This guide covers setup, tests,
commit/PR conventions, code style, and the two extension points (providers and
Clawd animations).

## Dev setup (Windows)

The project is developed on Windows. From any clone location:

1. Clone the repo.
2. **Python 3.11+** for the PC agent and its tests. Verify with `py --version`.
3. **JDK 21 + Android SDK** for the app (`app/`), plus `adb` (platform-tools)
   on PATH for device work.
4. Run the Python suite: `py -m unittest discover -s tests`.

Notes:

- The PowerShell scripts under `scripts/` run from any clone location — they
  resolve paths relative to the script itself, no `cd` gymnastics needed.
- When running Gradle from **git-bash**, unset the POSIX-style temp vars
  git-bash exports (the Gradle daemon cannot use `/tmp` on Windows):

  ```bash
  env -u TMP -u TEMP ./gradlew.bat :app:testDebugUnitTest
  ```

  From PowerShell/cmd, plain `./gradlew.bat ...` works.

What works elsewhere: the Python agent and its tests are cross-platform in
principle. The PowerShell install scripts (`scripts/*.ps1`) and the
window-focus (Open-on-PC) feature are **Windows-only**.

## Running the tests

| Suite | Command |
| --- | --- |
| Python (agent) | `py -m unittest discover -s tests` |
| JVM (Android unit tests) | `env -u TMP -u TEMP ./gradlew.bat :app:testDebugUnitTest` (git-bash) or `./gradlew :app:testDebugUnitTest` (PowerShell/cmd) |
| Mod (`tools/claude-mod/dock-limits`) | `claude plugin test tools/claude-mod/dock-limits` — needs the Claude Code CLI; **not run in CI** |
| Build the APK | `./gradlew :app:assembleDebug` |

## Testing on a real device vs demo mode

- **Real device** (project hard rule: real phone only, **no emulator**):
  preview the install first — `scripts/Install-Dock.ps1 -WhatIf` — then run it
  for real, then drive the end-to-end check with `scripts/Test-Dock.ps1`.
  Device tests never run in CI.
- **Demo mode**: run the PC agent as `py -m agent --demo`, and use the app's
  demo mode with no PC attached. Demo is for development and screenshots only.

## Commits

Conventional Commits with a plain prefix and **no scope**:

```
feat: add per-model weekly limit band
fix: keep elapsed resetsAt on expired limit windows
refactor: extract snapshot serialization
docs: document demo mode in contributing guide
chore: tidy gitignore
ci: add GitHub Actions for Python and Android tests
test: cover notification dedupe
build: bump gradle plugin
```

## Branch / PR / review flow

1. Branch off `main`, one concern per branch/PR.
2. Fill in the PR template checklist (tests, screenshots for UI changes, docs).
3. CI must be green before review/merge.

## Code style

- **Kotlin**: official Android style, 4-space indent.
- **Python**: PEP 8, stdlib only where possible.
- **PowerShell**: Verb-Noun script names; `-WhatIf` support for anything with
  side effects.
- **TypeScript** (the mod, `tools/claude-mod/`): strict, no new dependencies
  without discussion.

## Add an AI provider

Claude and Codex are the shipped providers. To add another (see the short
README section "Add an AI provider" for details):

1. Create `agent/providers/<name>.py` implementing the `Provider` interface —
   `ingest(store, now)` + `snapshot(store, now, price_table, cfg)`. Copy
   `agent/providers/claude.py` as the template.
2. Register it in `build_providers()` in `agent/server.py` behind
   `cfg.provider_enabled("<name>")`.
3. Add `providers.<name>.enabled` (plus any prices/context sizes) to
   `config.example.json`.
4. Drop a logo PNG in `app/src/main/assets/logos/`.

## Add a Clawd animation

1. Drop an SVG into `tools/clawd/`.
2. Run `node tools/render_clawd.mjs` (needs Node with built-in
   `fetch`/`WebSocket` and Edge or Chrome; output is deterministic).
3. Map the rendered stem in `SessionPresentation.animationFor`.

Sprite art is MIT [clawd-tank](https://github.com/marciogranzotto/clawd-tank)
(see `app/src/main/assets/clawd/LICENSE.txt`) — new art must be
license-compatible (MIT or more permissive).

## The wire contract (`contract/v1.md`)

The PC agent and the Android app speak HTTP + SSE per `contract/v1.md`
(`schemaVersion = 1`, bearer auth, RFC 3339 UTC timestamps). Its versioning
rule, in the contract's own words:

> Additive fields may appear without a schema bump; clients must ignore
> unknown fields. Breaking changes bump `schemaVersion`; old servers keep
> serving the old version at the same paths (or are upgraded in lockstep with
> the app).

Plus the standing semantic rule of the contract: **missing ≠ zero** — a
missing/`null` field means "not measured / unknown", never `0`. Keep both
rules when changing anything on the wire.
