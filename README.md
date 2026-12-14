<p align="center">
  <img src="docs/assets/logo.png" alt="XiNhan logo" width="120">
</p>

<p align="center">
  <img src="docs/assets/banner.png" alt="XiNhan — a desk dock showing Claude Code and Codex sessions as pixel Clawd creatures" width="900">
</p>

<p align="center">
  <img src="docs/assets/demo.gif" alt="XiNhan dock overview with live session states" width="900">
</p>

<h1 align="center">XiNhan</h1>

<p align="center"><b>The dock blinks at you when an agent needs you.</b><br>
<sub>“đèn xi nhan” is Vietnamese for a vehicle’s turn-signal blinker.</sub></p>

<p align="center">
  <a href="https://github.com/latiosthinh/xi-nhan/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/latiosthinh/xi-nhan/ci.yml?branch=main&label=CI" alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/platform-Android%208%2B%20%7C%20Windows-lightgrey" alt="Platform: Android 8+ / Windows">
  <img src="https://img.shields.io/badge/python-3.11%2B-blue" alt="Python 3.11+">
  <a href="CONTRIBUTING.md"><img src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg" alt="PRs welcome"></a>
</p>

## What it is

XiNhan is an always-on desk dock for your AI coding agents: a small phone that
lives on your desk and shows what Claude Code and Codex are doing right now.
A Python agent on your PC reads the local session transcripts and serves a
snapshot; the Android kiosk app renders every session as a pixel **Clawd**
creature — working, waiting for you, running in the background, or asleep —
plus usage limits and background tasks. When an agent needs your approval, the
dock blinks at you.

<p align="center">
  <img src="docs/screens/demo-home.png" alt="Session grid with Clawd creatures, state icons and a project panel" width="860">
</p>

<p align="center">
  <img src="docs/screens/demo-rail.png" alt="Details panel for a selected session" width="420">
  <img src="docs/screens/demo-limits.png" alt="Usage limits: pace meters and 7-day spend chart, one slide per provider" width="420">
</p>

## See it in action

**Dock overview with live state changes**

https://github.com/user-attachments/assets/d6d1ae8f-da42-463d-866b-ff955185b7d7

**Project view: Agents and Tasks tabs**

https://github.com/user-attachments/assets/dc402f78-a358-442d-9abf-1bc97069bc42

**Usage limits: meters and 7-day spend**

https://github.com/user-attachments/assets/63609daa-de6b-46ce-bca0-9d0268572a76

**Needs-you banner and blinking tile**

https://github.com/user-attachments/assets/a24b83af-10a7-400e-adf1-6180a7f68ef3

## Features

- Live sessions grid with animated pixel Clawd creatures (working / background / waiting / idle)
- **Needs-you alerts** — a blinking banner and notification card when an agent waits for approval
- **Turn-signal flash** (optional) — the camera flash blinks like a car's indicator when an agent needs you
- **Room-light dim and face-down quiet** — dim with the room's light; lay the phone face down to silence alerts
- **English or Tiếng Việt** — the dock follows the phone's language, or pick one in Settings or with `Push-DockSettings.ps1 -Language`
- Background state for subagents and long-running tasks
- Details / Agents / Tasks panel per session (model, tokens, context, cost, current tool)
- Usage limits band and table for Claude and Codex (5-hour + weekly windows, reset times, outlook)
- Show on PC / End on PC — focus the session’s window on your PC, or end the session
- Sleeping projects and sessions fold into one "Sleeping" tile
- Keep screen on: a top-bar toggle (always / while charging), or never from the PC
- Multi-PC: pair a second PC in two commands (see "More than one PC")
- USB first (`adb reverse`), automatic Wi-Fi fallback over LAN
- Pinned TLS with a self-signed cert and a bearer token on every request
- Offline cache — the dock keeps the last snapshot when the PC is unreachable
- Kiosk mode — the app can run as the Android HOME launcher with lock-task support

## Using the dock

- **Tap a tile** to select it. A tap never shows anything on the PC.
- **Show on PC** (panel button, or long-press a row) wakes the PC screen,
  brings the session’s window to the front and, if Claude is closed there,
  offers a new session that says hi.
- **Sleeping**: projects and sessions idle for an hour or more fold behind one
  "Sleeping" tile. Tap it to list them. Pinned projects are never folded.
- **Connection state** is icons only in the top bar: the USB or Wi-Fi glyph when
  live, a sync glyph (amber) while connecting or reconnecting, and a broken-link
  glyph (red) when offline. The dot beside them gives the same state, and the
  icon's TalkBack description has the words ("Reconnecting, data from HH:mm").
- **Keep screen on** is the screen icon in the center of the top bar. It is lit when the screen stays on whenever the dock is in front
  (`always`) and dim when it stays on only while charging (`charging`, the
  default). Tap it to switch between the two. Switching on shows "Screen always on"
  inside the bar, beside the icon, for about 2.5 seconds; switching back to
  charging shows nothing. `never` (the system screen
  timeout) is set from the PC and shows dim. Night dim still applies in every
  mode. From the PC, use `scripts\Push-DockSettings.ps1 -KeepScreenOn always`.
  Pass only `-KeepScreenOn` to change the mode and leave the connection and
  cert alone.

- **Turn-signal flash, room-light dim and face down** are in the dock's
  Settings (hidden corner, then the PIN). The flash blinks for about 8 seconds
  when an agent needs you, even with the screen off; any touch stops it, and
  it stays off during the night-dim window. Room-light dim uses the night-dim
  level. Face down silences the sound, the flash and the screen wake.

- **Language:** the dock follows the phone's language (Vietnamese phones get
  Tiếng Việt). To pick one, use Settings > Language on the dock, or run
  `.\scripts\Push-DockSettings.ps1 -Language vi` (`auto`, `en` or `vi`) on
  the PC. Like `-KeepScreenOn`, passing only `-Language` leaves the
  connection and cert alone.

## How it works

```mermaid
flowchart LR
    T["Claude Code / Codex<br/>session transcripts"] --> A["XiNhan PC agent<br/>py -m agent"]
    A --> L["Pinned TLS<br/>bearer token"]
    L --> U["USB<br/>adb reverse tcp:8765"]
    L --> W["LAN<br/>HTTPS"]
    U --> D["Android dock app<br/>Clawd creatures"]
    W --> D
```

## Hardware and requirements

- Any Android 8+ phone, used in landscape. Designed on a small 640×360 dp
  phone (Sony Xperia XA2 class) — bigger screens just get roomier.
- Windows 10/11 PC with Python 3.11+, [adb](https://developer.android.com/tools/adb)
  (platform-tools), and JDK 21 to build the app.

## Quick start

All commands are PowerShell from the repo root.

To skip the build, download the latest signed APK from the [GitHub Releases page](https://github.com/latiosthinh/xi-nhan/releases/latest) and install it with `adb install -r xinhan-X.Y.Z.apk`.

**1. Clone**

```powershell
git clone https://github.com/latiosthinh/xi-nhan
cd xi-nhan
```

**2. Create your config**

```powershell
Copy-Item config.example.json config.json
# edit config.json: replace the REPLACE_WITH_* token placeholders
```

**3. Start the agent**

```powershell
py -m agent
```

**4. Build and install the dock app**

```powershell
.\gradlew.bat :app:assembleDebug
scripts\Install-Dock.ps1 -WhatIf     # preview the plan (no side effects)
scripts\Install-Dock.ps1             # real run: build, install, pair, HOME, adb reverse
```

`Install-Dock.ps1` picks the device automatically when exactly one is
attached. With several devices (or none), it fails with a clear message —
pass `-Serial <id>` or set `$env:XINHAN_ADB_SERIAL`. Useful flags:
`-SkipBuild`, `-Port`, `-ServerAddress`, `-Token`, `-Pin`, `-CertPath`.

**5. Pair the phone** (also done by Install-Dock; useful standalone)

```powershell
scripts\Push-DockSettings.ps1 -ServerAddress <pc-lan-ip> -Port 8765 -Token <pairing token>
```

**6. Optional: Wi-Fi and autostart**

```powershell
scripts\Enable-Wifi.ps1              # LAN config + certs + phone provisioning + firewall hint
scripts\Install-Autostart.ps1        # start the agent at logon
```

Autostart uses a small supervisor, `XperiaDockAgent.vbs` in the Startup folder. If the agent stops, it restarts within about 15 s. After an upgrade, run `scripts\Install-Autostart.ps1` again to refresh the entry. To stop the agent and remove autostart, run `scripts\Uninstall-Autostart.ps1` (add `-WhatIf` to preview). `scripts\Install-Autostart.ps1 -Start` also starts it now.

To remove everything from the phone: `scripts\Uninstall-Dock.ps1 -WhatIf`
then the same without `-WhatIf`.

## Configuration

`config.json` (gitignored — never commit it). Token values in
`config.example.json` are placeholders you replace; don’t print or commit
real tokens.

| Key | Meaning |
| --- | --- |
| `port` | Loopback/USB listener port (also the `adb reverse` port, default `8765`) |
| `lan.enabled` | Turn on the LAN (Wi-Fi) listener |
| `lan.bindAddress` | LAN bind address (default `0.0.0.0`) |
| `lan.certPath` | Pinned self-signed cert for the listeners (`certs/lan.pem`; generated on first LAN start) |
| `lan.token` | Bearer token the phone sends over LAN (replace the placeholder) |
| `pairingToken` | Bearer token for the USB/loopback listener (replace the placeholder) |
| `peers` | Other PCs this agent shows on the dock (optional, see "More than one PC"). Empty = one PC |
| `providers.claude.enabled` | Read Claude Code sessions |
| `providers.codex.enabled` | Read Codex sessions |
| `pollIntervals.claudeLimitsSeconds` | How often to refresh Claude rate limits |
| `pollIntervals.liveTailSeconds` | Transcript live-tail tick |
| `maxSessionsPerProvider` | Max sessions in a snapshot after ranking (default 20) |
| `inactivitySleepMinutes` | Inactivity after which a session’s creature goes to sleep |
| `worryPercent` | Usage % at which a creature starts to worry (default 90) |
| `timings.workLeaseSeconds` | Inferred working sessions go idle after this with no newer activity (60) |
| `timings.doneHoldSeconds` | How long a finished session holds before going idle (30) |
| `priceTable` | Per-model USD-per-MTok rates for the cost estimates |
| `contextTable` | Per-model context window sizes in tokens |
| `soundOnDefault` | Notification sound on by default |
| `nightDim.enabled` / `.start` / `.end` / `.level` | Dim the dock screen between the start and end times at the given brightness level |
| `pin` | Maintenance PIN for the hidden corner gesture (exit kiosk) |

## Demo mode

See the whole dock with no real sessions and no real config:

```powershell
py -m agent --demo
py -m agent --demo --demo-scene ten       # exactly ten tiles
py -m agent --demo --demo-scene overflow  # more tiles than fit
py -m agent --demo --demo-scene empty     # nothing running
```

Demo mode reports a neutral host (`MY-PC`) and demo data only — all the
screenshots on this page were captured in demo mode. It never touches real
windows or transcripts.

## More than one PC

The phone pairs with one PC, the **hub**. Each other PC runs the same agent and
is a **peer**. The hub pulls every peer's sessions over the LAN and shows them
on the same dock, grouped by PC. Each peer keeps its own `~/.claude` and
`~/.codex`; nothing is copied between PCs.

### Pair a PC in two commands

1. **Install the agent on each PC** (same install steps as above, with LAN turned on:
   `lan.enabled: true` and a LAN token). On each peer, run `scripts\Enable-Wifi.ps1`
   once so the firewall rule for the LAN port exists.
2. **On the peer PC**, run:

   ```
   py -m agent pair-code
   ```

   It prints one pair code. Add `--name LAPTOP` to choose the name the hub shows
   for this PC; by default it uses the PC's hostname, cleaned to letters, digits,
   `-`, `_` and `.`.
3. **On the hub PC**, run:

   ```
   py -m agent add-peer
   ```

   and paste the code at the prompt. The hub checks the code's fingerprint against
   the peer's certificate, asks the peer for its sessions, and only then saves the
   peer to `config.json`. If a check fails, nothing is saved.
4. **Restart the hub agent.** The dock shows one project tile per PC for a
   repo that exists on two PCs, a `on <PC>` caption on each session, and a
   `2 PCs` label in the panel header. A peer that stops answering for 30 s
   is dimmed as `1 of 2 PCs online`, and its sessions leave the dock.

Notes on the pair code:

- **The code holds the peer's LAN token. Treat it like a password.** Paste it
  only into `add-peer` on your hub PC, then clear it from the screen. Anyone who
  has the code can use that PC's LAN token.
- `add-peer` prompts for the code so it stays out of shell history. You can also
  pass it as an argument (`py -m agent add-peer <code>`).
- If the peer's LAN token or certificate changes, run `pair-code` on the peer again
  and `add-peer` on the hub again. Adding a peer with an existing name replaces it.
- The hub reaches a peer only at the URL in the code, and trusts only that peer's
  certificate (the pin). Peers never reach each other.

### Advanced / manual setup

Use this when you cannot paste a code, for example when the two PCs cannot
run the commands together. It does the same thing by hand.

1. On each peer, run `py -m agent peer-info`. It prints the PC's LAN URL
   (`https://<LAN IP>:<port>`) and the path of its public certificate. It never
   prints the token.
2. Copy the peer's public certificate file to the hub's `certs/` folder under a
   name you choose, for example `certs/peer-laptop.pem`. Copy only the `.pem`
   certificate. Never copy a `.key` file.
3. On the hub, add a `peers` entry to `config.json`:

   ```json
   "peers": [
     {
       "name": "LAPTOP",
       "url": "https://<peer LAN IP>:8765",
       "token": "<the peer's LAN token>",
       "certPath": "certs/peer-laptop.pem"
     }
   ]
   ```

   `name` is a short label (letters, digits, `-`, `_`, `.`; no `~`). `token` is
   the peer's LAN token, copied from that PC's config (`lan.token`, or
   `pairingToken` if `lan.token` is empty). Keep it secret: the agent redacts it
   in logs and config dumps.
4. Restart the hub agent.

You can keep the peer list in its own file instead of `config.json`:
`py -m agent --peers <path-to-peers.json>` (run it as the hub; the file holds a
JSON list in the same shape as the `peers` value above). It is validated and
its tokens are redacted the same way, and it replaces the config's `peers` when
given. Keep that file out of git, since it holds the peer tokens.

Notes:

- A peer's open and end actions go through the hub, and reach the owning PC only.
- A hub's view is never sent back to a peer as the peer's data.
- Without `peers`, the agent behaves exactly as a single PC.

## Security model

- A **bearer token** authenticates every request on both listeners.
- LAN and loopback speak **TLS with a pinned self-signed certificate** —
  the phone compares the served leaf cert to the pinned one, byte for byte,
  before sending the token. No token ever crosses plain HTTP.
- **Nothing leaves your PC**: transcripts, tokens, and window titles stay
  local. “Show on PC” only focuses a window — it never runs commands or
  types keystrokes.

## Project layout

| Path | What lives there |
| --- | --- |
| `agent/` | Python PC agent (config, transcript readers, snapshot server, adb reverse keep-alive) |
| `app/` | Android kiosk app (Clawd creatures, session grid, details rail, limits) |
| `scripts/` | PowerShell provisioning and ops (install, pair, Wi-Fi, autostart, device harness) |
| `tests/` | Python test suites (hermetic — no device or real config needed) |
| `tools/` | Claude Code mod that feeds limit readings to the agent |
| `contract/` | The JSON wire contract between agent and app ([contract/v1.md](contract/v1.md)) |
| `docs/` | Screenshots and this documentation |

**Internal names** (kept unchanged on purpose so existing installs keep
working): the Android applicationId/package `dev.xperia.aidock`, the Python
package `agent`, the config dir `%LOCALAPPDATA%\xperia-dock`, and the mod id
`dock-limits`. Renaming them is a known follow-up.

## Development

```powershell
py -m unittest discover -s tests                  # Python suite (778 tests)
./gradlew :app:testDebugUnitTest                  # Android/JVM suite (531 tests)
claude plugin test tools/claude-mod/dock-limits   # mod suite (13 tests; needs the Claude Code CLI, not in CI)
./gradlew :app:assembleDebug                      # build the APK
```

Releases are built by GitHub Actions from a `vX.Y.Z` tag: see
[RELEASING.md](RELEASING.md) for the one-time signing-key setup.

Git-bash gotcha: Gradle’s daemon needs the normal Windows temp dir, so run
the gradle wrapper as `env -u TMP -u TEMP ./gradlew.bat …` from git-bash.

## Roadmap

- More Clawd creatures and animations (per-tool and per-model variants)
- More session providers (Gemini CLI, custom JSONL feeds)
- More languages for the UI (Vietnamese first)
- Per-project tiles and filters on the dock

Good first issues are labelled `good first issue` — the creature art pipeline
(`app/src/main/assets/clawd/`) and the demo scenarios are friendly places to
start.

## Contributing

Contributions welcome — see [CONTRIBUTING.md](CONTRIBUTING.md) and the
[Code of Conduct](CODE_OF_CONDUCT.md). Security reports: [SECURITY.md](SECURITY.md).
Release notes: [CHANGELOG.md](CHANGELOG.md).

## Credits

Clawd pixel art is adapted from
[clawd-tank](https://github.com/marciogranzotto/clawd-tank) by
Marcio Granzotto Rodrigues, MIT License, © 2026 (see
[app/src/main/assets/clawd/LICENSE.txt](app/src/main/assets/clawd/LICENSE.txt)).
Thanks to the Claude Code and Codex CLIs for doing the real work.

## Disclaimer

XiNhan is an independent project, not affiliated with or endorsed by
Anthropic, OpenAI or Sony. Claude, Clawd, Codex and Xperia are trademarks of
their respective owners.

## License

MIT — see [LICENSE](LICENSE). Copyright (c) 2026 Thinh Nguyen and XiNhan
contributors.
