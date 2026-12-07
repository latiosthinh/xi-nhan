# dock-limits

A Claude Code mod for XiNhan. It gives the dock agent your Claude
5-hour and weekly limit readings with no sign-in, no token and no network.

Claude Code already receives those readings with every model response and
hands them to mods on the `session.measure` event. When the `rateLimits` unit
changes, this mod writes them to one small file, stamped with the time the
reading arrived (not when the queued write runs). It always passes the event on
(`next(e)`), catches every error, shows no UI, and uses no network. It reads no
credential and writes no other file.

## File it writes

```
%LOCALAPPDATA%\xperia-dock\claude-limits.json
```

```json
{"schema":1,"observedAt":"2026-12-02T14:59:00.000Z",
 "windows":[{"kind":"five_hour","percentUsed":34,"resetsAt":"2026-12-02T18:00:00.000Z"},
            {"kind":"seven_day","percentUsed":12.5,"resetsAt":"2026-12-08T00:00:00.000Z"}]}
```

It writes `claude-limits.<time>.<pid|np>.<random>.<n>.tmp` in the same folder
(created if missing), then renames it over the target with `cmd /c move /Y`, so
the agent never reads a half-written file. An empty reading is never written,
so it cannot wipe good values.

With several sessions open, each write takes a cross-process lock first (an
atomic `cmd /c mkdir` lock directory in the same folder, created together with
the writer's own owner marker inside it and retried for about 6 s before one
stale-lock takeover) and compares the `observedAt` already on disk with its
own: an equal or newer sample means the write is skipped, so the file never
regresses to older data. Every step after that comparison — the rename, the
temp cleanup and the lock release — runs only while the writer's own owner
marker is still inside the lock directory, in a single `cmd` step: a writer
paused long enough to lose its lock to a takeover can neither overwrite the
successor's newer sample nor remove the successor's lock. The temp name
carries the process id when the environment exposes one (`np` otherwise — mods
get no `process`) plus a random part and a counter, so two sessions in the same
millisecond cannot pick the same name.

The agent reads that path (`paths.claudeLimits` in its config overrides it).

The Claude desktop app is MSIX-packaged, so the mod's writes can be redirected
into the app's private package folder instead:

```
%LOCALAPPDATA%\Packages\Claude_<publisherId>\LocalCache\Local\xperia-dock\claude-limits.json
```

When `paths.claudeLimits` is not set, the agent looks at both locations and uses
the file with the newest modification time. The package folder is searched at
most once a minute, so a reinstall that changes the publisher id is picked up.
Do not hard-code the id.

## Install (user scope)

Nothing installs it for you. Run these yourself, from any folder:

```
claude plugin marketplace add C:\src\xi-nhan\tools\claude-mod --scope user
claude plugin install dock-limits@xperia-dock-mods --scope user
```

Use the real path of your checkout. Restart Claude Code sessions (or run
`/reload-plugins`), then send one message. The file appears within about 2 s.

To try it for one session without installing:
`claude --plugin-dir C:\src\xi-nhan\tools\claude-mod\dock-limits`

## Uninstall

```
claude plugin uninstall dock-limits@xperia-dock-mods --scope user
claude plugin marketplace remove xperia-dock-mods
```

Optionally delete `%LOCALAPPDATA%\xperia-dock\claude-limits.json`. The dock
then shows "Install the dock-limits mod".

## Test

```
claude plugin validate tools\claude-mod\dock-limits
claude plugin test tools\claude-mod\dock-limits
```
