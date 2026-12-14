# Changelog

All notable changes to XiNhan are documented here.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Added

- Turn-signal flash: the phone's camera flash blinks like a car's indicator (about 8 seconds) when an agent needs you, even with the screen off. Off by default; turn it on in the dock's Settings. It stays off during the night-dim window, and any touch on the dock stops it.
- Room-light dim: with "Also dim when the room is dark" on, the light sensor dims the dock to the night-dim level while the room is dark, and brings it back when the light comes on. Off by default.
- Face down = quiet: lay the phone face down and needs-you alerts make no sound, no flash and don't wake the screen (the banner still shows). On by default.
- Vietnamese UI (Tiếng Việt): every screen, toast and dialog on the dock is translated. The dock follows the phone's language by default; pick English or Tiếng Việt in Settings > Language, or push it from the PC with `Push-DockSettings.ps1 -Language vi` (`auto`, `en`, `vi`).

### Changed

- Releases: pushing a `vX.Y.Z` tag builds a signed, R8-shrunk APK and publishes it on the Releases page with this changelog's notes (see RELEASING.md). CI also builds the release APK on every push.
- Code: the biggest Kotlin files are split (HomePresentation, RailModels, RailGlyphViews, EndDialogView, TileDrawables, LimitsModels, LimitsBarModels), and the agent's SSE hub and certificate helpers moved to `agent/events.py` and `agent/tls_certs.py`. No behaviour change.

### Fixed

- Night dim now starts and ends on time while the dock stays in front. Before, it only changed when the app came back to the front.

## [0.3.4] - 2026-12-14

### Changed

- The keep-screen-on icon sits in the center of the top bar, and its label lines up beside it.
- The keep-screen-on label sits inside the top bar. "Screen always on" shows beside the icon; switching back to charging shows nothing.
- The top bar shows connection state as icons (connecting, reconnecting, offline) instead of the words "Offline" and "reconnecting".

## [0.3.3] - 2026-12-14

### Fixed

- The keep-screen-on label is no longer cut off.
- Renamed sessions show their new name on the dock.

## [0.3.2] - 2026-12-13

### Added

- Keep screen on: a tap on the top-bar screen icon shows a short label beside it ("Screen always on" or "On while charging") for about 2.5 seconds, in place of the old toast. The label floats over the strip and does not move the counts.

### Fixed

- Pinned projects are never folded into Sleeping. Pins saved while one PC was in view are now matched to the `host/folder` keys of the groups as soon as the sessions carry their PC, not only when the hub lists several PCs.

## [0.3.1] - 2026-12-13

### Added

- Keep screen on: `charging` (default, as before), `always` (on whenever the dock is in front) or `never` (system timeout). A screen icon in the top bar, left of the counts, switches between `always` (lit) and `charging` (dim). Set `never` from the PC with `scripts\Push-DockSettings.ps1 -KeepScreenOn`.

### Changed

- The keep-screen-on setting moved from the limits page to a toggle icon in the top bar.

## [0.3.0] - 2026-12-13

### Added

- Pair a peer PC in two commands: run `py -m agent pair-code` on the peer, then `py -m agent add-peer` on the hub and enter the code at the prompt. The hub pins the peer's certificate from the code, checks the peer's snapshot, counts the peer's sessions per provider, and only then saves the peer to `config.json`. The code holds the peer's LAN token, so treat it like a password. The manual `peers` setup stays available under "Advanced / manual setup" in the README.
- Show on PC (panel button and long-press row) wakes the PC screen and brings the Claude window up. When Claude is closed, it offers to start a new session there that says hi.
- Sleeping projects (every session idle an hour or more) and sleeping sessions are each grouped behind one "Sleeping" tile; tap it to list them. Pinned projects are never folded.
- Usage limits are found for the packaged Claude app.

### Changed

- Tapping a tile only selects it.
- Spend figures never wrap.

### Fixed

- Autostart restarts the agent within about 15 s when it stops, instead of leaving the dock Offline until the next reboot. The old autostart never launched the agent because of command quoting. Run `scripts\Install-Autostart.ps1` again to upgrade an existing entry.

## [0.2.0] - 2026-12-07

### Added

- More than one PC: the PC the dock is paired with can act as a LAN hub and merge sessions from the agents on your other PCs (`peers` in config or `--peers <file>`). Tiles show which PC a session is on, the header shows "N of M PCs online", and Show/End route to the owning PC. `py -m agent peer-info` prints a PC's LAN address and certificate path for setup.
- USB trident icon for USB transport.

### Changed

- Limits page opens about 50 times faster after the first tap (about 250 ms down to about 5 ms).
- Lower idle CPU: one shared 12 fps animation clock, and no redraws while idle or off screen.
- Agent reads transcripts incrementally.
- Lighter, consistent typography across the dock.
- Usage meters are thicker. The pace tick is removed.
- The per-model limit row is now Fable (Opus shares the main pool).
- Detail rows are centred.
- CI builds and tests on Java 21. Dependencies upgraded: Android Gradle Plugin 9.5, Kotlin (now built in to the Android Gradle Plugin), Robolectric 4.18, Gradle 9.9, and GitHub Actions.

### Fixed

- The active slide dot uses the primary colour.
- The header clock keeps ticking and is visible.
- Tab pills show on first bind.
- The end dot no longer clips at the meter end.
- Meter glow fades without an edge.
- Peer ids with percent-encoding are decoded correctly.
- No top rule above the first detail row.

## [0.1.0] - 2026-12-05

### Added

First public release.

- Live Claude Code / Codex session grid with pixel Clawd creatures on an always-on Android desk dock.
- Needs-you alerts (sessions waiting on you), background state for running tasks/agents.
- Details / agents / tasks panel per session.
- Usage limits band (5-hour, weekly, per-model windows) with reset countdowns.
- Show / End on PC: focus a session's window or end its process from the dock.
- USB-first connectivity (`adb reverse`) with Wi-Fi fallback over pinned-TLS HTTPS.
- Pinned TLS certificate handling for LAN access; bearer-token auth everywhere.
- Offline cache: last snapshot shown with a reconnecting banner when the agent is unreachable.
- Kiosk mode (device-owner / HOME launcher) with PIN-protected exit via hidden corner.
- `dock-limits` Claude Code mod (tools/claude-mod/dock-limits) for usage-limit visibility.
