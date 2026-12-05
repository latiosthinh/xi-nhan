<#
.SYNOPSIS
  Remove the Startup-folder autostart entry created by Install-Autostart.ps1.

.DESCRIPTION
  Deletes %STARTUP%\XperiaDockAgent.vbs. Safe to rerun when never installed
  (missing entry -> exit 0, no error). -WhatIf prints the plan and deletes
  nothing. Startup folder override: -StartupDir or XPX_STARTUP_DIR env.
#>
param(
    [string]$StartupDir = '',
    [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'
if (-not $StartupDir) { $StartupDir = $env:XPX_STARTUP_DIR }
if (-not $StartupDir) {
    $StartupDir = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\Startup'
}
$EntryPath = Join-Path $StartupDir 'XperiaDockAgent.vbs'

if (-not (Test-Path -LiteralPath $EntryPath)) {
    Write-Host "Uninstall-Autostart: nothing to remove ($EntryPath)"
    exit 0
}

if ($WhatIf) {
    Write-Host "Uninstall-Autostart plan (no side effects):"
    Write-Host "  remove: $EntryPath"
    exit 0
}

Remove-Item -LiteralPath $EntryPath -Force
Write-Host "Uninstall-Autostart: removed $EntryPath"
exit 0
