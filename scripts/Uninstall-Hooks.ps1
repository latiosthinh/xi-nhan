<#
.SYNOPSIS
  Remove only the dock-owned hook entries from Claude Code settings.json.

.DESCRIPTION
  Deletes every hook entry under settings.hooks.<event> whose command
  contains the hook_adapter.py marker. Empty hook arrays, empty event keys
  and an empty hooks object are pruned. All foreign keys and foreign hook
  entries are preserved. Safe to rerun when hooks were never installed
  (missing file or no dock entries -> exit 0, no write).

  Before a write the current file is copied to
  settings.json.bak-yyyyMMdd-HHmmss. -WhatIf prints the plan and writes
  nothing.
#>
param(
    [string]$SettingsPath = '',
    [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'
if (-not $SettingsPath) {
    $SettingsPath = Join-Path $env:USERPROFILE '.claude\settings.json'
}

function Test-DockEntry($entry) {
    if ($null -eq $entry) { return $false }
    foreach ($h in @($entry.hooks)) {
        if ($null -ne $h -and $h.command -and $h.command -like '*hook_adapter.py*') {
            return $true
        }
    }
    return $false
}

if (-not (Test-Path -LiteralPath $SettingsPath)) {
    Write-Host "Uninstall-Hooks: nothing to uninstall (no $SettingsPath)"
    exit 0
}

$raw = [System.IO.File]::ReadAllText($SettingsPath)
if ([string]::IsNullOrWhiteSpace($raw)) {
    Write-Host "Uninstall-Hooks: nothing to uninstall (empty file)"
    exit 0
}
try {
    $obj = $raw | ConvertFrom-Json
} catch {
    Write-Error "invalid JSON in ${SettingsPath}: $($_.Exception.Message)"
    exit 1
}
if ($null -eq $obj -or -not $obj.PSObject.Properties['hooks']) {
    Write-Host "Uninstall-Hooks: no hooks key, nothing to uninstall"
    exit 0
}
$hooks = $obj.hooks
if ($hooks -isnot [System.Management.Automation.PSCustomObject]) {
    Write-Error "settings.json 'hooks' is not an object; refusing to modify ${SettingsPath}"
    exit 1
}

$beforeNorm = ConvertTo-Json -InputObject $obj -Depth 100
$removed = 0
foreach ($prop in @($hooks.PSObject.Properties)) {
    $list = @()
    if ($null -ne $prop.Value) { $list = @($prop.Value) }
    $kept = @($list | Where-Object { -not (Test-DockEntry $_) })
    $removed += $list.Count - $kept.Count
    if ($kept.Count -eq 0) {
        $hooks.PSObject.Properties.Remove($prop.Name)
    } elseif ($kept.Count -ne $list.Count) {
        $prop.Value = @($kept)
    }
}
if (@($hooks.PSObject.Properties).Count -eq 0) {
    $obj.PSObject.Properties.Remove('hooks')
}
$afterNorm = ConvertTo-Json -InputObject $obj -Depth 100

if ($beforeNorm -ceq $afterNorm) {
    Write-Host "Uninstall-Hooks: no dock entries found, nothing changed"
    exit 0
}

if ($WhatIf) {
    Write-Host "Uninstall-Hooks plan (no side effects):"
    Write-Host "  settings: $SettingsPath"
    Write-Host "  remove  : $removed dock hook entr$(if ($removed -eq 1) { 'y' } else { 'ies' })"
    Write-Host "  backup  : settings.json.bak-<timestamp> (would be created before write)"
    exit 0
}

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$bak = "$SettingsPath.bak-$stamp"
Copy-Item -LiteralPath $SettingsPath -Destination $bak
[System.IO.File]::WriteAllText($SettingsPath, $afterNorm, [System.Text.UTF8Encoding]::new($false))
Write-Host "Uninstall-Hooks: removed $removed dock hook entr$(if ($removed -eq 1) { 'y' } else { 'ies' }) from $SettingsPath"
Write-Host "backup: $bak"
exit 0
