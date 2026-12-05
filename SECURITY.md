# Security Policy

## Reporting a vulnerability

Please report security issues via **GitHub private vulnerability reporting**:

https://github.com/latiosthinh/xi-nhan/security/advisories/new

Do not open a public issue for a vulnerability. Maintainers handle reports
privately and will coordinate a fix and disclosure with you.

## Supported versions

Only the latest `main` branch is supported with security fixes.

## What counts as security-relevant

In scope:

- **Pairing token / bearer auth** — anything that lets a caller bypass or
  obtain the pairing token (`pairingToken`, `lan.token`), the 401 handling, or
  token generation/transport.
- **TLS pinning and certificate handling** — the app's pinned certificate
  checks, cert generation/push by the installer, and any way to make the app
  accept an unpinned or plain-HTTP LAN connection.
- **Kiosk exit** — the PIN dialog and the hidden corner exit (long-press
  bottom-right, then PIN): anything that exits the kiosk without the PIN, or
  leaks/weakens the PIN.
- **Anything that lets a caller run commands or focus windows on the PC** —
  the Open-on-PC endpoints (`POST /v1/sessions/{opaqueId}/open` and
  `/end`): command execution, process termination beyond the documented
  single-session scope, arbitrary window control, or auth bypass on these
  endpoints.
- **Dependency vulnerabilities** in the Python agent or the Android app.

Out of scope (examples):

- The user's own transcripts / session data on their own PC — the agent reads
  local data the user already owns and shows it to that same user.
- Findings that require physical access to the device or the user's own PC
  account.
- Social-engineering of the user or maintainer.
- Issues in third-party services the user connects to (Claude, Codex, etc.).
- Denial of service against the local loopback agent.
