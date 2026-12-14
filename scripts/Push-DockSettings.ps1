<#
.SYNOPSIS
  Push the app-private files (settings XML + PUBLIC LAN cert) into
  dev.xperia.aidock via `run-as`. One correctly quoted remote command per
  file; content is fed through stdin, never on the command line.

.DESCRIPTION
  The two private-file writes extracted from Install-Dock.ps1 so the
  installer and the device harness (Test-Dock.ps1) exercise the exact same
  helper. Owner/HOME provisioning (dpm set-device-owner, cmd package
  set-home-activity) stays behind the Install-Dock.ps1 entry point and is
  never executed here.

  Each write is ONE remote command passed as a single `adb shell` argument:

      run-as dev.xperia.aidock sh -c 'mkdir -p <dir> && cat > <path>'

  The single quotes survive adb's join-with-spaces and hand the device shell
  exactly one `sh -c` argument containing `mkdir ... && cat > ...` (the old
  inline quoting split the command at `&&`, so the write silently failed).
  The file bytes travel on stdin (cmd input redirection = raw bytes, no
  PowerShell text re-encoding -- binary-safe for the certificate).

  The write's exit status is checked and private-file existence is verified
  with `test -s` (a marker word comes back, never file contents). Tokens,
  PINs and certificate contents are never echoed.

  R5 settings merge (V4 hardened): the normal push MERGES instead of
  overwriting. The phone's current aidock_settings.xml is read first and
  ONLY the connection fields (server_address, server_port, token) are
  replaced, plus the cert file. exit_pin is written ONLY when -Pin is
  explicitly passed - otherwise the phone's existing pin survives (a fresh
  file with no existing settings uses '1234', as before). Everything else -
  pinned_projects <set>, sound_on, night_dim_* and any unknown element -
  is preserved byte-for-byte. -KeepScreenOn charging|always|never sets
  keep_screen_on ONLY when passed (same merge rule; default charging on the
  phone when the key is absent). -Language auto|en|vi sets the dock's UI
  language the same way (auto = follow the phone). The read STATUS is checked: only a CONFIRMED
  absence of the file (the probe says the file does not exist) may fall
  back to fresh defaults - a FAILED read (adb error / empty output /
  unparseable map) aborts the push with NO write, so the phone's pins and
  project pins survive. A valid <map> without connection fields is still
  MERGED (they are exactly what this push adds).

  G25.1 phone restoration (R3 hardened, V2):
      -SavePrevious <path>  saves the phone's CURRENT aidock_settings.xml
                            raw bytes to <path> BEFORE any write (save-then-
                            write when combined with the normal push). Only
                            byte counts and exit codes are reported, never
                            the contents. The backup must be VALID (adb
                            exit 0, COMPLETE well-formed XML parse, <map>
                            root + server_port) - a failed or invalid backup
                            means NO settings change at all and this script
                            exits non-zero. The bytes land at <path> only
                            after full validation (a partial adb pull is
                            discarded and never looks restorable).
      -Restore <path>       pushes the saved raw bytes back (same stdin
                            write + non-empty probe) and exits; no normal
                            write runs in this mode. An invalid/empty/trunc-
                            ated backup is REFUSED (exit non-zero, no write).
                            The backup file itself is never deleted here -
                            the harness deletes it only after a VERIFIED
                            restore.

.EXAMPLE
  .\Push-DockSettings.ps1 -KeepScreenOn always

  Keep-only push: changes just the "Keep screen on" mode. Connection fields,
  pin and the LAN cert are left as they are on the phone.

.EXAMPLE
  .\Push-DockSettings.ps1 -Language vi

  Language-only push: switches the dock to Vietnamese. Like -KeepScreenOn
  alone, connection fields, pin and the LAN cert are left as they are.

.EXAMPLE
  .\Push-DockSettings.ps1 -ServerAddress 192.168.1.50 -Token <pairing> -Pin 1234

.EXAMPLE
  .\Push-DockSettings.ps1 -Restore "$env:TEMP\prev-settings.xml"
#>
param(
    [string]$Serial = '',
    [string]$ServerAddress = '',
    [int]$Port = 8765,
    [string]$Token = '',
    [string]$Pin = '1234',
    [string]$CertPath = '',
    [string]$Adb = 'adb',
    [string]$SavePrevious = '',
    [string]$Restore = '',
    [ValidateSet('', 'charging', 'always', 'never')]
    [string]$KeepScreenOn = '',
    [ValidateSet('', 'auto', 'en', 'vi')]
    [string]$Language = '',
    [switch]$WhatIf
)

$ErrorActionPreference = 'Continue'
$RepoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($CertPath)) {
    $CertPath = Join-Path $RepoRoot 'certs\lan.pem'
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

function Escape-Xml([string]$s) {
    if ($null -eq $s) { return '' }
    return [System.Security.SecurityElement]::Escape($s)
}

function Update-StringEntry([string]$Xml, [string]$Name, [string]$Value) {
    # R5 merge: replace ONLY this <string name="..."> entry (or insert it
    # before </map>); every other byte of the XML stays untouched.
    $elem = "<string name=`"$Name`">$(Escape-Xml $Value)</string>"
    $pattern = '<string name="' + [regex]::Escape($Name) + '">[\s\S]*?</string>'
    if ([regex]::IsMatch($Xml, $pattern)) {
        return [regex]::Replace($Xml, $pattern, $elem.Replace('$', '$$'), 1)
    }
    return Add-MapEntry $Xml $elem
}

function Update-IntEntry([string]$Xml, [string]$Name, [int]$Value) {
    $elem = "<int name=`"$Name`" value=`"$Value`" />"
    $pattern = '<int name="' + [regex]::Escape($Name) + '"[^>]*/>'
    if ([regex]::IsMatch($Xml, $pattern)) {
        return [regex]::Replace($Xml, $pattern, $elem.Replace('$', '$$'), 1)
    }
    return Add-MapEntry $Xml $elem
}

function Add-MapEntry([string]$Xml, [string]$Element) {
    $idx = $Xml.LastIndexOf('</map>')
    if ($idx -lt 0) { return $Xml }
    return $Xml.Substring(0, $idx) + $Element + "`n" + $Xml.Substring($idx)
}

function New-SettingsXml([string]$BaseXml, [bool]$HaveBase) {
    # R5 MERGE: the phone's current XML is the base; only the connection
    # fields (server_address, server_port, token) are replaced. exit_pin is
    # written ONLY when -Pin was explicitly passed (otherwise the phone's
    # existing pin survives; a fresh file defaults to '1234'). Everything
    # else - pinned_projects <set>, sound_on, night_dim_* and any unknown
    # element - is preserved verbatim.
    $pinExplicit = $script:PinExplicit
    if (-not $HaveBase) {
        $freshPin = if ($pinExplicit) { $Pin } else { '1234' }
        $BaseXml = @"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="server_address">$(Escape-Xml $ServerAddress)</string>
    <int name="server_port" value="$Port" />
    <string name="token">$(Escape-Xml $Token)</string>
    <string name="exit_pin">$(Escape-Xml $freshPin)</string>
</map>
"@
        if ($script:KeepExplicit) {
            $BaseXml = Update-StringEntry $BaseXml 'keep_screen_on' $KeepScreenOn
        }
        if ($script:LangExplicit) {
            $BaseXml = Update-StringEntry $BaseXml 'language' $Language
        }
        return $BaseXml
    }
    $xml = $BaseXml
    if (-not $script:KeepOnly) {
        $xml = Update-StringEntry $xml 'server_address' $ServerAddress
        $xml = Update-IntEntry $xml 'server_port' $Port
        $xml = Update-StringEntry $xml 'token' $Token
    }
    if ($pinExplicit) {
        $xml = Update-StringEntry $xml 'exit_pin' $Pin
    }
    if ($script:KeepExplicit) {
        $xml = Update-StringEntry $xml 'keep_screen_on' $KeepScreenOn
    }
    if ($script:LangExplicit) {
        $xml = Update-StringEntry $xml 'language' $Language
    }
    return $xml
}

function New-RunAsWriteCommand([string]$RemoteDir, [string]$RemoteName) {
    # ONE `sh -c` argument. The single-quoted body keeps `mkdir ... && cat > ...`
    # together through adb's argument joining and the device shell parse.
    "run-as dev.xperia.aidock sh -c 'mkdir -p $RemoteDir && cat > $RemoteDir/$RemoteName'"
}

function Invoke-PrivateFileWrite([string]$RemoteDir, [string]$RemoteName, [string]$SourceFile) {
    $remote = New-RunAsWriteCommand $RemoteDir $RemoteName
    # cmd input redirection feeds the file bytes verbatim (a PowerShell pipe
    # would re-encode); the remote command stays one quoted argument. stdout
    # is discarded: ANY stray line would pollute this function's return value
    # (an array with one string is truthy) and fake a successful write.
    $null = cmd /c "`"$Adb`" -s $Serial shell `"$remote`" < `"$SourceFile`""
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "write $RemoteDir/$RemoteName exited $LASTEXITCODE (run-as needs a debuggable build)"
        return $false
    }
    # Existence check: same single-command quoting; a marker word is echoed,
    # never the file contents.
    $probe = "run-as dev.xperia.aidock sh -c 'test -s $RemoteDir/$RemoteName && echo PUSHED'"
    $res = (& cmd /c "`"$Adb`" -s $Serial shell `"$probe`"" 2>&1 | ForEach-Object { "$_" }) -join "`n"
    if ($res -notmatch 'PUSHED') {
        Write-Warning "private file missing after write: $RemoteDir/$RemoteName"
        return $false
    }
    return $true
}

function Test-RestorableSettingsXml([string]$Text) {
    # V2: a restorable backup is a COMPLETE aidock_settings.xml document -
    # parse the whole XML and require the <map> root + a server_port entry.
    # A truncated file that merely contains the substrings '<map' and
    # 'server_port' is NOT restorable and must never authorize a change.
    if ([string]::IsNullOrWhiteSpace($Text)) { return $false }
    $doc = $null
    try { $doc = [xml]$Text } catch { return $false }
    if ($null -eq $doc -or $null -eq $doc.DocumentElement) { return $false }
    if ($doc.DocumentElement.LocalName -ne 'map') { return $false }
    foreach ($child in $doc.DocumentElement.ChildNodes) {
        if ($child.NodeType -ne [System.Xml.XmlNodeType]::Element) { continue }
        if ($child.GetAttribute('name') -eq 'server_port') { return $true }
    }
    return $false
}

function Test-PlausibleSettingsXml([string]$Path) {
    # R3/V2: a usable backup must be a real, COMPLETE aidock_settings.xml -
    # non-empty, a <map> root and a server_port entry. Anything else (adb
    # garbage, empty output, a half-written file) is INVALID and must never
    # authorize a settings change. Contents are never printed.
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
    if ((Get-Item -LiteralPath $Path).Length -eq 0) { return $false }
    $text = Get-Content -Raw -Encoding UTF8 $Path
    return Test-RestorableSettingsXml $text
}

function Test-ValidPreferencesMap([string]$Text) {
    # V4 merge-base bar: a COMPLETE <map> document - connection fields
    # optional (they are exactly what this push fills in), but the parse
    # must succeed and the root must be <map>.
    if ([string]::IsNullOrWhiteSpace($Text)) { return $false }
    $doc = $null
    try { $doc = [xml]$Text } catch { return $false }
    return (($null -ne $doc) -and ($null -ne $doc.DocumentElement) -and
        ($doc.DocumentElement.LocalName -eq 'map'))
}

function Save-PreviousSettings([string]$Path) {
    # G25.1/R3/V2: pull the phone's current settings XML raw bytes verbatim.
    # NEVER prints contents - byte counts and exit codes only. Returns
    # $false on adb failure, empty output or implausible content: the caller
    # must then change NOTHING on the phone. The bytes land at $Path only
    # after the operation fully succeeded (written to $Path.part first):
    # a partial pull (adb wrote some bytes, then failed) must never leave a
    # restorable-looking file behind.
    $part = "$Path.part"
    $remote = "run-as dev.xperia.aidock sh -c 'cat shared_prefs/aidock_settings.xml'"
    $null = cmd /c "`"$Adb`" -s $Serial shell `"$remote`" > `"$part`""
    $code = $LASTEXITCODE
    $bytes = 0
    if (Test-Path -LiteralPath $part) { $bytes = (Get-Item -LiteralPath $part).Length }
    Write-Host "  previous settings saved: $bytes bytes (exit=$code)"
    if ($code -ne 0) {
        Remove-Item -LiteralPath $part -Force -ErrorAction SilentlyContinue
        Write-Warning "save previous settings exited $code - backup INVALID (adb failure); no settings change will be made"
        return $false
    }
    if (-not (Test-PlausibleSettingsXml $part)) {
        Remove-Item -LiteralPath $part -Force -ErrorAction SilentlyContinue
        Write-Warning "backup INVALID: not a COMPLETE plausible aidock_settings.xml (parse failed / no <map> root / no server_port); no settings change will be made"
        return $false
    }
    Move-Item -LiteralPath $part -Destination $Path -Force
    return $true
}

function Invoke-RestoreSettings([string]$Source) {
    # G25.1/R3/V2: push the saved raw bytes back via stdin, then probe non-empty.
    # The backup must exist, be non-empty AND be a COMPLETE plausible
    # aidock_settings.xml (V2: full XML parse + map + server_port - refuse
    # restore from a truncated/invalid backup, never overwrite the phone
    # with garbage). The backup file is never deleted here; that only
    # happens after a VERIFIED restore (the harness owns the deletion).
    if (-not (Test-Path -LiteralPath $Source -PathType Leaf)) {
        Write-Warning "restore: no saved settings at $Source"
        return $false
    }
    if ((Get-Item -LiteralPath $Source).Length -eq 0) {
        Write-Warning "restore: saved settings file is empty - refusing to overwrite phone settings"
        return $false
    }
    if (-not (Test-PlausibleSettingsXml $Source)) {
        Write-Warning "restore REFUSED: $Source is not a COMPLETE plausible aidock_settings.xml (parse failed / no <map> root / no server_port) - phone settings untouched"
        return $false
    }
    return Invoke-PrivateFileWrite 'shared_prefs' 'aidock_settings.xml' $Source
}

if ($WhatIf) {
    Write-Host "Push-DockSettings plan (no side effects):"
    $SerialDisplay = if ([string]::IsNullOrWhiteSpace($Serial)) { '<auto>' } else { $Serial }
    if ($SavePrevious) {
        Write-Host "  would save   : current settings XML bytes -> $SavePrevious (byte counts only, contents never shown)"
    }
    if ($Restore) {
        Write-Host "  would restore: $Restore -> settings XML (stdin write + non-empty probe)"
        exit 0
    }
    Write-Host "  would run : $Adb -s $SerialDisplay shell `"$(New-RunAsWriteCommand 'shared_prefs' 'aidock_settings.xml')`" < <settings-xml-bytes> (stdin)"
    $keepOnlyPlan = ((-not [string]::IsNullOrWhiteSpace($KeepScreenOn)) -or
        (-not [string]::IsNullOrWhiteSpace($Language))) -and
        -not ($PSBoundParameters.ContainsKey('ServerAddress') -or
            $PSBoundParameters.ContainsKey('Token') -or
            $PSBoundParameters.ContainsKey('Port') -or
            $PSBoundParameters.ContainsKey('Pin'))
    if ($keepOnlyPlan) {
        Write-Host "  keep-only    : connection fields and cert unchanged"
    }
    if (-not [string]::IsNullOrWhiteSpace($KeepScreenOn)) {
        Write-Host "  keep_screen_on: $KeepScreenOn"
    }
    if (-not [string]::IsNullOrWhiteSpace($Language)) {
        Write-Host "  language     : $Language"
    }
    if ((-not $keepOnlyPlan) -and (Test-Path -LiteralPath $CertPath -PathType Leaf)) {
        Write-Host "  would run : $Adb -s $SerialDisplay shell `"$(New-RunAsWriteCommand 'files' 'lan_cert.pem')`" < `"$CertPath`" (stdin)"
    } else {
        Write-Host "  cert      : skipped (not found: $CertPath)"
    }
    exit 0
}

# The device serial is resolved BEFORE any device command: -Serial > env
# XINHAN_ADB_SERIAL > the single attached adb device.
$Serial = Resolve-DockSerial -Requested $Serial -AdbPath $Adb
if ([string]::IsNullOrWhiteSpace($Serial)) {
    Write-Error "device serial not resolved - the phone was not touched"
    exit 1
}

Write-Host "Push-DockSettings: writing private files via run-as (values not logged)..."

# ---- G25.1/R3: save the phone's current settings first (save-then-write) --
# A failed or INVALID backup means NO settings change at all: the test
# settings are not pushed and the run fails loudly (exit 1).
if ($SavePrevious) {
    if (-not (Save-PreviousSettings $SavePrevious)) {
        Write-Warning "settings NOT changed: backup failed or invalid - aborting (probe: $SavePrevious)"
        exit 1
    }
}

# ---- G25.1: restore mode - put the saved bytes back, nothing else --------
if ($Restore) {
    if (Invoke-RestoreSettings $Restore) {
        Write-Host "  settings restored."
        exit 0
    }
    exit 1
}

# ---- R5: the merge base is the phone's current settings -------------------
# -SavePrevious mode: the validated backup IS the base (strict, above).
# Plain push (V4): the phone's existing preferences are READ first and the
# read STATUS is checked. Only a CONFIRMED absence of the file falls back
# to fresh defaults; a FAILED read (adb error / empty output / unparseable
# map) aborts the push with NO write, so the phone's maintenance PIN and
# project pins survive. A valid <map> without connection fields is still
# merged (pins, pinned_projects and unknown keys preserved).
$baseXml = ''
if ($SavePrevious) {
    $baseXml = Get-Content -Raw -Encoding UTF8 $SavePrevious
} else {
    $probeCmd = "run-as dev.xperia.aidock sh -c 'test -f shared_prefs/aidock_settings.xml && echo PRESENT || echo ABSENT'"
    $probeOut = (& cmd /c "`"$Adb`" -s $Serial shell `"$probeCmd`"" 2>&1 | ForEach-Object { "$_" }) -join "`n"
    if ($probeOut -match 'PRESENT') {
        $probeTmp = [System.IO.Path]::GetTempFileName()
        try {
            $null = cmd /c "`"$Adb`" -s $Serial shell `"run-as dev.xperia.aidock sh -c 'cat shared_prefs/aidock_settings.xml'`" > `"$probeTmp`""
            $readCode = $LASTEXITCODE
            $readText = ''
            if (Test-Path -LiteralPath $probeTmp) {
                $readText = Get-Content -Raw -Encoding UTF8 $probeTmp
            }
            if (($readCode -ne 0) -or -not (Test-ValidPreferencesMap $readText)) {
                Write-Warning "existing settings read FAILED (exit=$readCode) - aborting with NO write (phone preferences survive)"
                exit 1
            }
            $baseXml = $readText
        } finally {
            Remove-Item -LiteralPath $probeTmp -Force -ErrorAction SilentlyContinue
        }
    } elseif ($probeOut -match 'ABSENT') {
        # confirmed absence -> fresh defaults below
    } else {
        Write-Warning "existing settings probe FAILED - absence NOT confirmed; aborting with NO write (phone preferences survive)"
        exit 1
    }
}
$script:PinExplicit = $PSBoundParameters.ContainsKey('Pin') -and
    -not [string]::IsNullOrWhiteSpace($Pin)
$script:KeepExplicit = -not [string]::IsNullOrWhiteSpace($KeepScreenOn)
$script:LangExplicit = -not [string]::IsNullOrWhiteSpace($Language)
# Keep-only push: -KeepScreenOn and/or -Language with no connection/pin args
# changes just those keys. It never blanks the connection fields and never
# pushes the cert.
$script:KeepOnly = ($script:KeepExplicit -or $script:LangExplicit) -and
    -not ($PSBoundParameters.ContainsKey('ServerAddress') -or
        $PSBoundParameters.ContainsKey('Token') -or
        $PSBoundParameters.ContainsKey('Port')) -and
    -not $script:PinExplicit
if ($script:KeepOnly -and [string]::IsNullOrWhiteSpace($baseXml)) {
    Write-Warning "keep-only push needs the phone's existing settings (none found) - nothing changed"
    exit 1
}

# ---- settings XML -> shared_prefs/aidock_settings.xml (R5 MERGE) ---------
# Only the connection fields are replaced; exit_pin only with an explicit
# -Pin; pinned_projects, sound_on, night_dim_* and unknown entries survive
# byte-for-byte.
if ($baseXml) {
    Write-Host "  merging connection fields into the phone's current settings (everything else preserved)"
} else {
    Write-Host "  no existing settings on the phone (absence confirmed) - writing fresh defaults (exit_pin '1234' unless -Pin is passed)"
}
$xml = New-SettingsXml $baseXml ([bool]$baseXml)
$tmpXml = [System.IO.Path]::GetTempFileName()
[System.IO.File]::WriteAllText($tmpXml, $xml, [System.Text.UTF8Encoding]::new($false))
$failed = $false
try {
    if (Invoke-PrivateFileWrite 'shared_prefs' 'aidock_settings.xml' $tmpXml) {
        Write-Host "  settings pushed."
    } else {
        $failed = $true
    }
} finally {
    Remove-Item -LiteralPath $tmpXml -Force -ErrorAction SilentlyContinue
}

# ---- PUBLIC LAN cert -> files/lan_cert.pem (the key stays on the PC) ------
if ($script:KeepOnly) {
    Write-Host "  keep-only push: LAN cert left unchanged on the phone"
} elseif (Test-Path -LiteralPath $CertPath -PathType Leaf) {
    Write-Host "  pushing LAN public cert to files/lan_cert.pem (from $CertPath; public cert only, key stays on PC)..."
    if (Invoke-PrivateFileWrite 'files' 'lan_cert.pem' $CertPath) {
        Write-Host "  LAN cert pushed -> files/lan_cert.pem."
    } else {
        $failed = $true
    }
} else {
    Write-Warning "LAN cert not found at $CertPath - skipping cert push. LAN HTTPS stays unavailable on the phone until it is pushed (the agent generates certs/lan.pem via openssl when lan.enabled=true)."
}

if ($failed) { exit 1 }
exit 0
