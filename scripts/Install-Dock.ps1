<#
.SYNOPSIS
  Provision XiNhan on the kiosk phone (build, install, push
  settings, device-owner, HOME, adb reverse).

.DESCRIPTION
  Steps (real run):
    (0) config.json via scripts/Enable-Wifi.ps1 -ConfigOnly: create from the
        example if missing, one shared pairingToken/lan.token (never
        printed), lan.enabled=true, lan.address = detected PC LAN IPv4.
        The DEFAULT install then provisions the phone from that generated
        config (R2): effective token (lan.token else pairingToken, the
        agent's resolve_lan_token order), port, address (lan.address) and
        cert path all come from config.json; explicit non-empty -Token /
        -Port / -ServerAddress / -CertPath override it, empty parameters
        fall back to config - empty values are never pushed. Unknown
        address or empty token fails BEFORE the phone is touched.
    (a) gradlew :app:assembleDebug   (skip with -SkipBuild)
    (b) adb -s <serial> install -r <debug apk>
    (c) on a CLEAN install the effective cert+key are generated first via
        the agent's ensure_lan_certs (same mechanism as Enable-Wifi.ps1);
        generation failure fails the run (non-zero) before any phone write.
        Then push server address/port/token/exit PIN and the agent's PUBLIC
        LAN certificate (PEM) into app-private storage via the shared helper
        scripts/Push-DockSettings.ps1 (the same run-as writes the device
        harness exercises; debug builds only -- run-as refuses
        release/non-debuggable apps). The private key never leaves the PC.
        A FAILED push aborts the run (non-zero) BEFORE owner/HOME/reverse.
    (d) adb shell dpm set-device-owner dev.xperia.aidock/.kiosk.DeviceAdminReceiver
        (result reported verbatim; on failure prints the launcher-mode fallback)
    (e) adb shell cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity
    (f) adb reverse tcp:<port> tcp:<port>

  The bearer token is never printed. Exit PIN defaults to 1234 (-Pin to
  change); the same PIN is read by the hidden corner gesture in the app.

  Cert source: -CertPath, else config lan.certPath (relative paths resolve
  against the repo root like the agent), defaulting to <repo>\certs\lan.pem.
  Missing cert+key are GENERATED (openssl via ensure_lan_certs) before the
  push and the generated public cert is pushed; the key stays on the PC.

  -WhatIf prints the full plan (including the exact adb commands) and exits
  with zero side effects.

  Device serial: -Serial, else $env:XINHAN_ADB_SERIAL, else the single adb
  device in state 'device'; with 0 or several devices and no serial given the
  script fails with a clear error BEFORE touching the phone.
#>
param(
    [string]$Serial = '',
    [int]$Port = 8765,
    [string]$ServerAddress = '',
    [string]$Token = '',
    [string]$Pin = '1234',
    [string]$CertPath = '',
    [switch]$SkipBuild,
    [string]$Adb = 'adb',
    [switch]$WhatIf
)

$ErrorActionPreference = 'Continue'
$RepoRoot = Split-Path -Parent $PSScriptRoot
$Apk = Join-Path $RepoRoot 'app\build\outputs\apk\debug\app-debug.apk'
$CertExplicit = -not [string]::IsNullOrWhiteSpace($CertPath)
if (-not $CertExplicit) {
    $CertPath = Join-Path $RepoRoot 'certs\lan.pem'
}
$CertExists = Test-Path -LiteralPath $CertPath -PathType Leaf
$CertNote = if ($CertExists) {
    "lan_cert.pem <- $CertPath"
} else {
    "lan_cert.pem GENERATED on clean install (missing: $CertPath) then pushed"
}

function Resolve-DockSerial {
    # -Serial > $env:XINHAN_ADB_SERIAL > the single adb device in state
    # 'device'. Empty result = nothing named a device: 0 or several attached.
    param([string]$Requested, [string]$AdbPath)
    if (-not [string]::IsNullOrWhiteSpace($Requested)) { return $Requested }
    $envSerial = [Environment]::GetEnvironmentVariable('XINHAN_ADB_SERIAL')
    if (-not [string]::IsNullOrWhiteSpace($envSerial)) { return $envSerial }
    $listing = ''
    try {
        $listing = (& $AdbPath devices 2>&1 | ForEach-Object { "$_" }) -join "`n"
    } catch {
        $listing = ''
    }
    $found = New-Object System.Collections.ArrayList
    foreach ($line in ($listing -split "`r?`n")) {
        $parts = ($line.Trim() -split '\s+')
        if ($parts.Count -ge 2 -and $parts[1] -eq 'device') {
            if (-not $found.Contains($parts[0])) { [void]$found.Add($parts[0]) }
        }
    }
    if ($found.Count -eq 1) { return [string]$found[0] }
    if ($found.Count -eq 0) {
        Write-Error "no adb device in state 'device' - connect exactly one device, or pass -Serial or set XINHAN_ADB_SERIAL"
    } else {
        Write-Error "several adb devices attached ($($found.Count)) - pass -Serial or set XINHAN_ADB_SERIAL to pick one"
    }
    return ''
}

$SerialDisplay = if ([string]::IsNullOrWhiteSpace($Serial)) { '<auto>' } else { $Serial }
$Plan = @(
    "[1/7] config  : scripts/Enable-Wifi.ps1 -ConfigOnly (config.json from the example if missing; one shared pairingToken/lan.token; lan.enabled=true; lan.address=detected LAN IPv4)",
    "[2/7] build   : gradlew.bat :app:assembleDebug$(if ($SkipBuild) { ' (skipped: -SkipBuild)' })",
    "[3/7] install : $Adb -s $SerialDisplay install -r $Apk",
    "[4/7] push    : $Adb -s $SerialDisplay shell run-as dev.xperia.aidock (server_address/server_port/token/exit_pin from the effective config, explicit params override; token redacted; $CertNote); a failed push aborts before owner/HOME",
    "[5/7] owner   : $Adb -s $SerialDisplay shell dpm set-device-owner dev.xperia.aidock/.kiosk.DeviceAdminReceiver",
    "[6/7] home    : $Adb -s $SerialDisplay shell cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity",
    "[7/7] reverse : $Adb -s $SerialDisplay reverse tcp:$Port tcp:$Port"
)

if ($WhatIf) {
    Write-Host "Install-Dock plan (no side effects):"
    $Plan | ForEach-Object { Write-Host "  $_" }
    & (Join-Path $PSScriptRoot 'Push-DockSettings.ps1') -Serial $Serial -Adb $Adb `
        -ServerAddress $ServerAddress -Port $Port -Token $Token -Pin $Pin `
        -CertPath $CertPath -WhatIf
    exit 0
}

# The device serial is resolved BEFORE any device command: -Serial > env
# XINHAN_ADB_SERIAL > the single attached adb device.
$Serial = Resolve-DockSerial -Requested $Serial -AdbPath $Adb
if ([string]::IsNullOrWhiteSpace($Serial)) {
    Write-Error "device serial not resolved - the phone was not touched"
    exit 1
}

# ---- (0) config.json (G24: shared pairing/lan token, lan.enabled=true) ----
# Reuses Enable-Wifi.ps1's -ConfigOnly (create from the example if missing,
# one shared secret for both listeners, never printed; lan.address set).
Write-Host "[1/7] Ensuring config.json via Enable-Wifi.ps1 -ConfigOnly..."
& (Join-Path $PSScriptRoot 'Enable-Wifi.ps1') -ConfigOnly
if ($LASTEXITCODE -ne 0) {
    Write-Error "Enable-Wifi.ps1 -ConfigOnly exited $LASTEXITCODE - no config to provision from; refusing to touch the phone"
    exit 1
}

# ---- effective provisioning material (R2: defaults come from config) ------
# Explicit non-empty script parameters override config; empty ones fall back
# to it. Nothing empty is ever pushed. Values are never printed.
function Get-TargetConfigPath {
    $envCfg = [Environment]::GetEnvironmentVariable('XPX_CONFIG')
    if ($envCfg) { return $envCfg }
    return Join-Path $RepoRoot 'config.json'
}

function Get-LanIPv4 {
    # Same UDP-socket detection as Enable-Wifi.ps1 (never hardcoded).
    $s = $null
    try {
        $s = New-Object System.Net.Sockets.Socket(
            [System.Net.Sockets.AddressFamily]::InterNetwork,
            [System.Net.Sockets.SocketType]::Dgram,
            [System.Net.Sockets.ProtocolType]::Udp)
        $s.Connect('8.8.8.8', 53)
        return ([System.Net.IPEndPoint]$s.LocalEndPoint).Address.IPAddressToString
    } catch {
        try {
            $ip = Get-NetIPAddress -AddressFamily IPv4 -AddressState Preferred -ErrorAction Stop |
                Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
                Select-Object -First 1 -ExpandProperty IPAddress
            if ($ip) { return [string]$ip }
        } catch {}
        return ''
    } finally {
        if ($s) { $s.Close() }
    }
}

function Invoke-EnsureLanCerts([string]$OutCert) {
    # Same mechanism as Enable-Wifi.ps1: the agent's own generator (openssl)
    # via a temp py file - PS 5.1 strips quotes from multi-line `py -c`.
    $pyScript = @'
import os, sys
sys.path.insert(0, os.getcwd())  # the repo root (Push-Location below)
from agent.server import ensure_lan_certs
r = ensure_lan_certs(sys.argv[1])
if isinstance(r, str):
    print("outcome=FAIL " + r)
    sys.exit(1)
print("outcome=OK cert=" + str(r[0]) + " key=" + str(r[1]))
'@
    $pyFile = Join-Path ([System.IO.Path]::GetTempPath()) 'xpx-install-ensure-lan-certs.py'
    [System.IO.File]::WriteAllText($pyFile, $pyScript + "`n",
        [System.Text.UTF8Encoding]::new($false))
    Push-Location $RepoRoot
    try {
        $out = & py $pyFile $OutCert 2>&1
        $code = $LASTEXITCODE
    } finally {
        Pop-Location
        Remove-Item -LiteralPath $pyFile -Force -ErrorAction SilentlyContinue
    }
    Write-Host "  ensure_lan_certs exit=$code"
    foreach ($line in @($out)) { Write-Host "  $line" }
    return $code
}

$cfgPath = Get-TargetConfigPath
if (-not (Test-Path -LiteralPath $cfgPath -PathType Leaf)) {
    Write-Error "config missing at $cfgPath after -ConfigOnly - refusing to provision empty material"
    exit 1
}
try {
    $cfg = Get-Content -Raw -Encoding UTF8 $cfgPath | ConvertFrom-Json
} catch {
    Write-Error "config is not valid JSON: $cfgPath"
    exit 1
}

# token: -Token else lan.token else pairingToken (agent resolve_lan_token).
$effToken = ''
if (-not [string]::IsNullOrWhiteSpace($Token)) {
    $effToken = $Token
} elseif ($cfg.lan -and $cfg.lan.token) {
    $effToken = [string]$cfg.lan.token
}
if ([string]::IsNullOrWhiteSpace($effToken) -and $cfg.pairingToken) {
    $effToken = [string]$cfg.pairingToken
}
if ([string]::IsNullOrWhiteSpace($effToken)) {
    Write-Error "no pairing token in $cfgPath and no -Token given - refusing to push empty credentials"
    exit 1
}

# port: -Port else config port else 8765.
$effPort = 8765
if ($PSBoundParameters.ContainsKey('Port')) {
    $effPort = [int]$Port
} elseif ($cfg.port) {
    $effPort = [int]$cfg.port
}

# address: -ServerAddress else lan.address (persisted by -ConfigOnly), else
# detect with the same helper; still empty = fail BEFORE touching the phone.
$effAddress = ''
if (-not [string]::IsNullOrWhiteSpace($ServerAddress)) {
    $effAddress = $ServerAddress
} elseif ($cfg.lan -and $cfg.lan.address) {
    $effAddress = [string]$cfg.lan.address
}
if ([string]::IsNullOrWhiteSpace($effAddress)) { $effAddress = Get-LanIPv4 }
if ([string]::IsNullOrWhiteSpace($effAddress)) {
    Write-Error "no lan.address in $cfgPath and LAN IPv4 detection failed - refusing to touch the phone with an unknown server address"
    exit 1
}

# cert: -CertPath else config lan.certPath (relative to the repo root like the
# agent's resolve_cert_paths) else the repo default.
$effCert = ''
if ($CertExplicit) {
    $effCert = $CertPath
} elseif ($cfg.lan -and $cfg.lan.certPath) {
    $effCert = [string]$cfg.lan.certPath
    if (-not [System.IO.Path]::IsPathRooted($effCert)) {
        $effCert = Join-Path $RepoRoot $effCert
    }
}
if ([string]::IsNullOrWhiteSpace($effCert)) {
    $effCert = Join-Path $RepoRoot 'certs\lan.pem'
}
$effKey = [System.IO.Path]::ChangeExtension($effCert, '.key')
Write-Host ("[1/7] effective config material: port=$effPort address=$effAddress " +
    "token=$($effToken.Length) chars cert=$effCert (values not logged)")

# ---- clean install: generate the cert pair BEFORE any phone write --------
if (-not (Test-Path -LiteralPath $effCert -PathType Leaf) -or
    -not (Test-Path -LiteralPath $effKey -PathType Leaf)) {
    Write-Host "[1/7] cert/key missing at $effCert - generating via the agent's ensure_lan_certs..."
    $certCode = Invoke-EnsureLanCerts $effCert
    if ($certCode -ne 0) {
        Write-Error "LAN cert generation failed (exit $certCode) - failing BEFORE any phone write"
        exit 1
    }
}

# ---- (a) build ------------------------------------------------------------
if (-not $SkipBuild) {
    Write-Host "[2/7] Building debug APK..."
    Push-Location $RepoRoot
    try {
        & .\gradlew.bat :app:assembleDebug
        if ($LASTEXITCODE -ne 0) {
            Write-Error "gradle failed (exit $LASTEXITCODE)"
            exit 1
        }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "[2/7] Build skipped (-SkipBuild)."
}

# ---- (b) install ----------------------------------------------------------
Write-Host "[3/7] Installing APK to $Serial..."
& $Adb -s $Serial install -r $Apk
if ($LASTEXITCODE -ne 0) {
    Write-Error "adb install failed (exit $LASTEXITCODE)"
    exit 1
}

# ---- (c) push settings + PUBLIC LAN cert via the shared helper -------------
# Both private-file writes live in Push-DockSettings.ps1 (one correctly
# quoted run-as command per file, content via stdin; token never printed).
# Owner/HOME provisioning below stays in this entry point only and runs ONLY
# after a successful push (R2: a failed push aborts before owner/HOME).
Write-Host "[4/7] Pushing settings via run-as (server_address/server_port/token/exit_pin; values not logged)..."
# R5: -Pin travels only when this script's -Pin was explicitly passed -
# the default install must not reset a custom exit_pin already on the phone
# (Push-DockSettings merges and keeps it otherwise).
$pushArgs = @{
    Serial = $Serial; Adb = $Adb; ServerAddress = $effAddress
    Port = $effPort; Token = $effToken; CertPath = $effCert
}
if ($PSBoundParameters.ContainsKey('Pin') -and -not [string]::IsNullOrWhiteSpace($Pin)) {
    $pushArgs.Pin = $Pin
}
& (Join-Path $PSScriptRoot 'Push-DockSettings.ps1') @pushArgs
if ($LASTEXITCODE -ne 0 -or -not $?) {
    Write-Error "Push-DockSettings failed (exit $LASTEXITCODE) - aborting BEFORE device-owner / HOME / reverse (run-as needs a debuggable build)"
    exit 1
}

# ---- (d) device owner (verbatim result) -----------------------------------
Write-Host "[5/7] Attempting device-owner enrollment..."
$dpmOut = & $Adb -s $Serial shell dpm set-device-owner dev.xperia.aidock/.kiosk.DeviceAdminReceiver 2>&1
$dpmCode = $LASTEXITCODE
$dpmText = ($dpmOut | ForEach-Object { "$_" }) -join "`n"
if ($dpmOut) { $dpmOut | ForEach-Object { Write-Host "  $_" } }
if ($dpmCode -ne 0 -or $dpmText -match 'Exception|Error:') {
    Write-Host "  Device owner NOT set (exit $dpmCode). Fallback: launcher mode --"
    Write-Host "  the dock still becomes HOME via set-home-activity and runs immersive"
    Write-Host "  fullscreen; lock task and persistent-HOME owner APIs stay inactive."
} else {
    Write-Host "  device owner set."
}

# ---- (e) HOME -------------------------------------------------------------
Write-Host "[6/7] Setting HOME activity..."
$homeOut = & $Adb -s $Serial shell cmd package set-home-activity dev.xperia.aidock/.ui.HomeActivity 2>&1
$homeCode = $LASTEXITCODE
if ($homeOut) { $homeOut | ForEach-Object { Write-Host "  $_" } }
if ($homeCode -ne 0) {
    Write-Warning "set-home-activity exited $homeCode"
} else {
    Write-Host "  HOME set to dev.xperia.aidock/.ui.HomeActivity."
}

# ---- (f) adb reverse ------------------------------------------------------
# V6: the mapping uses $effPort - the SAME port the phone was told to dial
# above ($Port is the parameter default and the config may override it).
Write-Host "[7/7] adb reverse tcp:$effPort tcp:$effPort..."
& $Adb -s $Serial reverse tcp:$effPort tcp:$effPort
if ($LASTEXITCODE -ne 0) {
    Write-Warning "adb reverse exited $LASTEXITCODE"
} else {
    Write-Host "  reverse mapping active."
}

Write-Host "Install-Dock done."
exit 0
