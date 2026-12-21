# Releasing XiNhan

Pushing a tag `vX.Y.Z` runs the **Release** workflow
(`.github/workflows/release.yml`). It checks that the tag matches the app
version, runs the Android tests, builds a signed and shrunk (R8) APK, and
publishes it on the GitHub Releases page as `xinhan-X.Y.Z.apk` with a
`.sha256` file. The release notes are that version's section of
`CHANGELOG.md`.

## One-time setup: the signing key

Android only installs an update over an app signed with the **same key**.
The dock is usually the device owner, and a device-owner app can't be
uninstalled without a factory reset or clearing the owner, so pick the key
with care.

### Option A (keeps your current phone updating): your existing debug key

If the dock on your phone was installed from your PC (`Install-Dock.ps1`),
it is signed with your PC's debug key, `%USERPROFILE%\.android\debug.keystore`.
Using that same key for releases means release APKs install straight over
the dock you have, with no reinstall. Its values are the Android defaults:

| Secret | Value |
| --- | --- |
| `XINHAN_KEYSTORE_BASE64` | the keystore file, base64 (command below) |
| `XINHAN_KEYSTORE_PASSWORD` | `android` |
| `XINHAN_KEY_ALIAS` | `androiddebugkey` |
| `XINHAN_KEY_PASSWORD` | `android` |

### Option B: a new release key

```powershell
keytool -genkeypair -v -keystore xinhan-release.jks -alias xinhan `
  -keyalg RSA -keysize 4096 -validity 10000
```

Keep `xinhan-release.jks` and its passwords somewhere safe, outside the
repo (`*.jks` is never to be committed). A phone that has a debug-signed
dock needs the dock removed once (clear the device owner, or factory reset)
before it can take an APK signed with the new key.

### Add the secrets

Encode the keystore as one line of base64:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore")) | Set-Clipboard
```

Then on GitHub: **Settings → Secrets and variables → Actions → New
repository secret**, and add the four secrets from the table above. The
workflow stops with a clear error if any is missing.

## Each release

1. Bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts`.
2. Move the `[Unreleased]` notes in `CHANGELOG.md` under a new
   `## [X.Y.Z] - YYYY-MM-DD` heading.
3. Commit (`chore: release X.Y.Z`), then tag and push:

   ```powershell
   git tag vX.Y.Z
   git push origin main vX.Y.Z
   ```

4. Install the APK from the Releases page on the phone:
   `adb install -r xinhan-X.Y.Z.apk`.

## Notes

- Release builds stay debuggable on purpose: `Install-Dock.ps1` and
  `Push-DockSettings.ps1` write the dock's settings with `adb shell run-as`,
  which only works on a debuggable app.
- CI builds an unsigned release APK on every push, so a broken R8 rule shows
  up before a tag does.
