# Changelog

All notable changes to XiNhan are documented here.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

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
