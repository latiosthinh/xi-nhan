<#
.SYNOPSIS
  Merge XiNhan hook entries into Claude Code settings.json.

.DESCRIPTION
  For each event (Notification, Stop, UserPromptSubmit, PreToolUse) ensures
  exactly one dock-owned command entry (`py <repo>\scripts\hook_adapter.py`)
  exists under settings.hooks.<Event>. Dock-owned entries are identified by
  the hook_adapter.py marker; all foreign keys and foreign hook entries are
  preserved untouched.

  Before any write the current file is copied to
  settings.json.bak-yyyyMMdd-HHmmss. If the merged result is semantically
  identical to the current file, nothing is written and no backup is made
  (idempotent rerun).

  Settings path defaults to %USERPROFILE%\.claude\settings.json (override
  with -SettingsPath or the USERPROFILE env var). -WhatIf prints a per-event
  diff and performs zero writes.
#>
param(
    [string]$SettingsPath = '',
    [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'
if (-not $SettingsPath) {
    $SettingsPath = Join-Path $env:USERPROFILE '.claude\settings.json'
}
$Events = @('Notification', 'Stop', 'UserPromptSubmit', 'PreToolUse')
$Command = 'py "' + (Join-Path $PSScriptRoot 'hook_adapter.py') + '"'

function Test-DockEntry($entry) {
    if ($null -eq $entry) { return $false }
    foreach ($h in @($entry.hooks)) {
        if ($null -ne $h -and $h.command -and $h.command -like '*hook_adapter.py*') {
            return $true
        }
    }
    return $false
}

function Get-EntryCommand($entry) {
    foreach ($h in @($entry.hooks)) {
        if ($null -ne $h -and $h.command) { return [string]$h.command }
    }
    return ''
}

$exists = Test-Path -LiteralPath $SettingsPath
$raw = ''
if ($exists) { $raw = [System.IO.File]::ReadAllText($SettingsPath) }

if ($exists -and -not [string]::IsNullOrWhiteSpace($raw)) {
    try {
        $obj = $raw | ConvertFrom-Json
    } catch {
        Write-Error "invalid JSON in ${SettingsPath}: $($_.Exception.Message)"
        exit 1
    }
    if ($null -eq $obj) { $obj = [pscustomobject]@{} }
} else {
    $obj = [pscustomobject]@{}
}

$beforeNorm = ''
if ($exists -and -not [string]::IsNullOrWhiteSpace($raw)) {
    $beforeNorm = ConvertTo-Json -InputObject $obj -Depth 100
}

if (-not $obj.PSObject.Properties['hooks']) {
    $obj | Add-Member -NotePropertyName hooks -NotePropertyValue ([pscustomobject]@{})
}
$hooks = $obj.hooks
if ($hooks -isnot [System.Management.Automation.PSCustomObject]) {
    Write-Error "settings.json 'hooks' is not an object; refusing to modify ${SettingsPath}"
    exit 1
}

$report = @()
foreach ($ev in $Events) {
    $existing = @()
    $hadEvent = [bool]$hooks.PSObject.Properties[$ev]
    if ($hadEvent -and $null -ne $hooks.$ev) { $existing = @($hooks.$ev) }
    $evBefore = ''
    if ($hadEvent) { $evBefore = ConvertTo-Json -InputObject @($existing) -Depth 100 }

    $kept = @($existing | Where-Object { -not (Test-DockEntry $_) })
    $stale = $existing.Count - $kept.Count
    $entry = [pscustomobject]@{
        hooks = @([pscustomobject]@{ type = 'command'; command = $Command })
    }
    $final = @($kept) + @($entry)
    if ($hadEvent) {
        $hooks.$ev = @($final)
    } else {
        $hooks | Add-Member -NotePropertyName $ev -NotePropertyValue (@($final))
    }
    $evAfter = ConvertTo-Json -InputObject @($final) -Depth 100
    if ($evBefore -ceq $evAfter) {
        $report += "${ev}: unchanged"
    } elseif ($stale -gt 0) {
        $report += "${ev}: replaced $stale dock entr$(if ($stale -eq 1) { 'y' } else { 'ies' })"
    } else {
        $report += "${ev}: added dock hook"
    }
}

$afterNorm = ConvertTo-Json -InputObject $obj -Depth 100
$changed = ($beforeNorm -cne $afterNorm)

if (-not $changed) {
    Write-Host "Install-Hooks: already installed, no changes ($SettingsPath)"
    exit 0
}

if ($WhatIf) {
    Write-Host "Install-Hooks plan (no side effects):"
    Write-Host "  settings: $SettingsPath"
    $report | ForEach-Object { Write-Host "  $_" }
    if ($exists) {
        Write-Host "  backup  : settings.json.bak-<timestamp> (would be created before write)"
    } else {
        Write-Host "  create  : $SettingsPath (new file, no backup)"
    }
    exit 0
}

if ($exists) {
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $bak = "$SettingsPath.bak-$stamp"
    Copy-Item -LiteralPath $SettingsPath -Destination $bak
    Write-Host "backup: $bak"
}
$dir = Split-Path -Parent $SettingsPath
if ($dir -and -not (Test-Path -LiteralPath $dir)) {
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
}
[System.IO.File]::WriteAllText($SettingsPath, $afterNorm, [System.Text.UTF8Encoding]::new($false))
$report | ForEach-Object { Write-Host "  $_" }
Write-Host "Install-Hooks: wrote $SettingsPath"
exit 0
