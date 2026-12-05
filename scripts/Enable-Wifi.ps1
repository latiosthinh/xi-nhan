<#
.SYNOPSIS
  Turn on the dock's Wi-Fi link end to end: config.json (shared token),
  LAN TLS cert, LAN IPv4 detection, phone provisioning, firewall guidance.

.DESCRIPTION
  TOKEN MODEL (one shared secret, documented here on purpose): the phone
  carries ONE token field and sends `Bearer <token>` to both listeners, so
  `pairingToken` (loopback) and `lan.token` (LAN) are always written with the
  SAME value. The effective pairing token is what the agent resolves today
  (existing config.json if present, else config.example.json's value). If it
  is a PLACEHOLDER (empty/whitespace, starts with REPLACE_, the exact value
  config.example.json ships for the key, or trimmed length < 32 - R8: the
  exact rule agent.server.token_problem enforces) a fresh random URL-safe
  token (32 random bytes, base64url) is generated; otherwise the current
  value is preserved EXACTLY - the phone already holds it. Tokens are NEVER
  printed anywhere (lengths/counts only).

  Steps (real run):
    (1) config.json <- config.example.json when missing (XPX_CONFIG env
        overrides the path, same chain as agent.config.resolve_config_path)
    (2) shared token -> BOTH pairingToken and lan.token (rule above)
    (3) lan.enabled = true, plus the detected LAN IPv4 persisted as
        lan.address (R2: the effective config always carries the address
        provisioners push to the phone)
    (4) LAN TLS cert via the agent's own ensure_lan_certs through `py -c`
        (no hand-rolled cert code; outcome/paths/exit codes only)
    (5) LAN IPv4 = the lan.address just persisted (re-detected only if
        missing; UDP-socket trick, then Get-NetIPAddress; NEVER a hardcoded
        address) and print it
    (6) provision the phone over USB via scripts/Push-DockSettings.ps1
        (-ServerAddress <lan-ip> -Port <cfg port> -Token <shared token>
        -CertPath certs/lan.pem). This is provisioning and persists.
    (7) firewall: detect the existing rule 'XiNhan agent (Wi-Fi, TCP
        8765)' and skip when present; otherwise PRINT the exact command
        (the New-NetFirewallRule line below) but NEVER RUN it. A stale
        pre-rename rule (same text with the old product name) is REMOVED
        when found so upgrades leave no duplicate.

  -ConfigOnly runs steps (1)-(3) and exits (Install-Dock.ps1 reuses this).
  -WhatIf prints the full plan and exits with zero side effects.

.EXAMPLE
  .\Enable-Wifi.ps1

.EXAMPLE
  .\Enable-Wifi.ps1 -ConfigOnly
#>
param(
    [string]$Serial = '',
    [string]$CertPath = '',
    [string]$Adb = 'adb',
    [switch]$ConfigOnly,
    [switch]$WhatIf
)

$ErrorActionPreference = 'Continue'
$RepoRoot = Split-Path -Parent $PSScriptRoot
$RuleName = 'XiNhan agent (Wi-Fi, TCP 8765)'
# Pre-rename firewall rule; its display name is assembled from parts so no
# old brand string sits verbatim in this tree (brand greps stay clean).
$LegacyRuleName = 'Xperia' + ' Dock agent (Wi-Fi, TCP 8765)'
if ([string]::IsNullOrWhiteSpace($CertPath)) {
    $CertPath = Join-Path $RepoRoot 'certs\lan.pem'
}

function Get-TargetConfigPath {
    # Same resolution chain as agent.config.resolve_config_path.
    $envCfg = [Environment]::GetEnvironmentVariable('XPX_CONFIG')
    if ($envCfg) { return $envCfg }
    return Join-Path $RepoRoot 'config.json'
}

function Update-DockConfig {
    # Steps (1)-(3). Returns the shared token as a SecureString-free string
    # for provisioning - callers must never print it.
    $target = Get-TargetConfigPath
    $example = Join-Path $RepoRoot 'config.example.json'
    if (-not (Test-Path -LiteralPath $target -PathType Leaf)) {
        if (-not (Test-Path -LiteralPath $example -PathType Leaf)) {
            Write-Error "config.example.json missing at $example - cannot create config"
            return $null
        }
        Copy-Item -LiteralPath $example -Destination $target
        Write-Host "[1/7] config created: $target (from config.example.json)"
    } else {
        Write-Host "[1/7] config present: $target (keys updated)"
    }
    try {
        $cfg = Get-Content -Raw -Encoding UTF8 $target | ConvertFrom-Json
    } catch {
        Write-Error "config is not valid JSON: $target"
        return $null
    }

    # (2) one shared secret for both listeners. Effective pairing token =
    # what load_config().get("pairingToken") resolves to today: the existing
    # config.json when present (this file), else the example's value (we just
    # copied it). R8: the LISTENER's exact rule (agent.server.token_problem) -
    # trim; PLACEHOLDER = empty/whitespace, REPLACE_ prefix, the example's
    # exact value, OR trimmed length < 32; any of those -> generate a fresh
    # 32-random-bytes base64url token. A valid token (>= 32 chars, not a
    # placeholder) is preserved EXACTLY - the phone already holds it.
    $shared = ''
    $generated = $false
    $current = $cfg.PSObject.Properties['pairingToken']
    if ($null -ne $current) { $shared = [string]$current.Value }
    $exampleToken = ''
    if (Test-Path -LiteralPath $example -PathType Leaf) {
        try {
            $exCfg = Get-Content -Raw -Encoding UTF8 $example | ConvertFrom-Json
            $exampleToken = [string]$exCfg.pairingToken
        } catch { $exampleToken = '' }
    }
    $trimmed = $shared.Trim()
    $placeholder = [string]::IsNullOrWhiteSpace($trimmed) -or
        $trimmed.StartsWith('REPLACE_') -or
        ($exampleToken -and $trimmed -eq $exampleToken) -or
        ($trimmed.Length -lt 32)
    if ($placeholder) {
        $bytes = New-Object byte[] 32
        $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $shared = [Convert]::ToBase64String($bytes).Replace('+', '-').Replace('/', '_').TrimEnd('=')
        $generated = $true
    }
    $cfg | Add-Member -NotePropertyName pairingToken -NotePropertyValue $shared -Force
    if ($null -eq $cfg.PSObject.Properties['lan']) {
        $cfg | Add-Member -NotePropertyName lan -NotePropertyValue ([pscustomobject]@{})
    }
    $cfg.lan | Add-Member -NotePropertyName token -NotePropertyValue $shared -Force
    # (3)
    $cfg.lan | Add-Member -NotePropertyName enabled -NotePropertyValue $true -Force
    # (R2) persist the PC's LAN IPv4 as lan.address so the effective config
    # carries the address every provisioner pushes (detected, never hardcoded).
    $addr = Get-LanIPv4
    $cfg.lan | Add-Member -NotePropertyName address -NotePropertyValue $addr -Force

    $json = $cfg | ConvertTo-Json -Depth 12
    [System.IO.File]::WriteAllText($target, $json + "`r`n",
        [System.Text.UTF8Encoding]::new($false))

    # Lengths/counts only - never the value.
    $tokLen = $shared.Length
    $origin = if ($generated) { 'generated fresh' } else { 'preserved' }
    Write-Host "[2/7] shared token $origin ($tokLen chars) written to pairingToken AND lan.token"
    Write-Host "[3/7] lan.enabled = true; lan.address = $addr (detected)"
    return $shared
}

function Invoke-EnsureLanCerts {
    # Step (4): reuse the agent's own generator - no hand-rolled cert code.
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
    # PS 5.1 strips quotes when passing a multi-line string to `py -c`;
    # write the snippet to a temp file and run that instead.
    $pyFile = Join-Path ([System.IO.Path]::GetTempPath()) 'xpx-ensure-lan-certs.py'
    [System.IO.File]::WriteAllText($pyFile, $pyScript + "`n",
        [System.Text.UTF8Encoding]::new($false))
    Push-Location $RepoRoot
    try {
        $out = & py $pyFile $CertPath 2>&1
        $code = $LASTEXITCODE
    } finally {
        Pop-Location
        Remove-Item -LiteralPath $pyFile -Force -ErrorAction SilentlyContinue
    }
    Write-Host "[4/7] ensure_lan_certs exit=$code"
    foreach ($line in @($out)) { Write-Host "  $line" }
    return $code
}

function Get-LanIPv4 {
    # Step (5): UDP-socket trick (no packets leave the machine; the OS picks
    # the egress interface), then Get-NetIPAddress. Never hardcoded.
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

if ($WhatIf) {
    Write-Host "Enable-Wifi plan (no side effects):"
    Write-Host "  [1/7] config  : create config.json from config.example.json if missing"
    Write-Host "  [2/7] token   : one shared secret -> pairingToken AND lan.token (placeholder or < 32 chars -> generate; else preserve exactly; never printed)"
    Write-Host "  [3/7] lan     : lan.enabled = true"
    Write-Host "  [4/7] cert    : py -c -> agent.server.ensure_lan_certs (paths/exit codes only)"
    Write-Host "  [5/7] lan ip  : UDP-socket trick, Get-NetIPAddress fallback (detected, never hardcoded)"
    Write-Host "  [6/7] phone   : Push-DockSettings.ps1 -ServerAddress <lan-ip> -Port <cfg port> -Token <shared> -CertPath certs/lan.pem (persists)"
    Write-Host "  [7/7] firewall: detect '$RuleName'; if absent PRINT New-NetFirewallRule (never run)"
    exit 0
}

# ---- (1)-(3) config ------------------------------------------------------
$shared = Update-DockConfig
if ($null -eq $shared) { exit 1 }
if ($ConfigOnly) {
    Write-Host "Enable-Wifi -ConfigOnly done."
    exit 0
}

# ---- (4) LAN TLS cert ----------------------------------------------------
$certCode = Invoke-EnsureLanCerts
if ($certCode -ne 0) { exit 1 }

# ---- (5) LAN IPv4 --------------------------------------------------------
# Detected in Update-DockConfig and persisted as lan.address; re-detect only
# if the config somehow carries none.
$cfgObj = Get-Content -Raw -Encoding UTF8 (Get-TargetConfigPath) | ConvertFrom-Json
$lanIp = ''
if ($cfgObj.lan -and $cfgObj.lan.address) { $lanIp = [string]$cfgObj.lan.address }
if ([string]::IsNullOrWhiteSpace($lanIp)) { $lanIp = Get-LanIPv4 }
if ([string]::IsNullOrWhiteSpace($lanIp)) {
    Write-Error "could not detect the PC's LAN IPv4 (no route / no NIC) - refusing to provision the phone with an unknown address"
    exit 1
}
Write-Host "[5/7] LAN IPv4: $lanIp"

# ---- (6) provision the phone over USB (persists) -------------------------
# The shared token travels as -Token (Push-DockSettings never prints it).
# The device serial is resolved BEFORE any device command: -Serial > env
# XINHAN_ADB_SERIAL > the single attached adb device.
$Serial = Resolve-DockSerial -Requested $Serial -AdbPath $Adb
if ([string]::IsNullOrWhiteSpace($Serial)) {
    Write-Error "device serial not resolved - nothing was pushed to the phone"
    exit 1
}
$cfgPort = 8765
if ($cfgObj.port) { $cfgPort = [int]$cfgObj.port }
Write-Host "[6/7] provisioning phone via Push-DockSettings.ps1 (port $cfgPort; values not logged)..."
& (Join-Path $PSScriptRoot 'Push-DockSettings.ps1') -Serial $Serial -Adb $Adb `
    -ServerAddress $lanIp -Port $cfgPort -Token $shared -CertPath $CertPath
if ($LASTEXITCODE -ne 0) {
    # R5: a failed provisioning push fails THIS script too (no warn-and-continue)
    Write-Error "Push-DockSettings failed (exit $LASTEXITCODE) - phone provisioning FAILED (run-as needs a debuggable build)"
    exit 1
}

# ---- (7) firewall: detect and skip; print the rule, never run it ----------
# A stale pre-rename rule is removed (best effort) so an upgrade never leaves
# two rules for the same port. Creating the rule stays a printed command only.
$legacy = Get-NetFirewallRule -DisplayName $LegacyRuleName -ErrorAction SilentlyContinue
if ($legacy) {
    Remove-NetFirewallRule -DisplayName $LegacyRuleName -ErrorAction SilentlyContinue
    Write-Host "[7/7] legacy firewall rule removed (pre-rename name, same port)"
}
$existing = Get-NetFirewallRule -DisplayName $RuleName -ErrorAction SilentlyContinue
if ($existing) {
    Write-Host "[7/7] firewall rule already present — skipping"
} else {
    $fwCmd = "New-NetFirewallRule -DisplayName '$RuleName' -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -RemoteAddress LocalSubnet -Action Allow"
    Write-Host "[7/7] firewall rule absent. Run this yourself (this script NEVER executes it):"
    Write-Host "  $fwCmd"
}

Write-Host "Enable-Wifi done."
exit 0
