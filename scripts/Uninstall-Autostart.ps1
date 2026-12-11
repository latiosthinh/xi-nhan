<#
.SYNOPSIS
  Stop the XiNhan agent supervisor and remove the Startup-folder autostart entry.

.DESCRIPTION
  Stops, in this order:
    1. the supervisor: wscript.exe / cscript.exe whose CommandLine contains the
       entry's full path (the XperiaDockAgent.vbs written by Install-Autostart.ps1);
    2. the agent: python.exe / pythonw.exe whose CommandLine contains "-m agent" and
       whose parent is a cmd.exe started by that supervisor (parent PID chain).
       Other python processes are never touched.
  The supervisor is stopped first so it cannot start the agent again. Then deletes
  %STARTUP%\XperiaDockAgent.vbs. Safe to rerun when never installed (nothing
  running and no entry -> exit 0, no error). -WhatIf prints the plan and changes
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

function Test-Contains([string]$Text, [string]$Needle) {
    return ($null -ne $Text) -and ($Text.IndexOf($Needle, [StringComparison]::OrdinalIgnoreCase) -ge 0)
}

# Collect first, kill later: the agent's parent links must still be readable.
$procs = @(Get-CimInstance -ClassName Win32_Process)
$supervisors = @($procs | Where-Object {
    ($_.Name -in @('wscript.exe', 'cscript.exe')) -and (Test-Contains $_.CommandLine $EntryPath)
})
$supIds = @($supervisors | ForEach-Object { [int]$_.ProcessId })
$shells = @($procs | Where-Object {
    ($_.Name -eq 'cmd.exe') -and ($supIds -contains [int]$_.ParentProcessId)
})
$shellIds = @($shells | ForEach-Object { [int]$_.ProcessId })
$agents = @($procs | Where-Object {
    ($_.Name -in @('python.exe', 'pythonw.exe')) -and
    (Test-Contains $_.CommandLine '-m agent') -and
    ($shellIds -contains [int]$_.ParentProcessId)
})
$entryExists = Test-Path -LiteralPath $EntryPath

if ($WhatIf) {
    Write-Host "Uninstall-Autostart plan (no side effects):"
    foreach ($p in $supervisors) { Write-Host "  stop supervisor : PID $($p.ProcessId) $($p.Name)" }
    foreach ($p in $agents) { Write-Host "  stop agent      : PID $($p.ProcessId) $($p.Name)" }
    if ($entryExists) {
        Write-Host "  remove: $EntryPath"
    } elseif ($supervisors.Count -eq 0 -and $agents.Count -eq 0) {
        Write-Host "  nothing to remove ($EntryPath)"
    }
    exit 0
}

if ($supervisors.Count -eq 0 -and $agents.Count -eq 0 -and -not $entryExists) {
    Write-Host "Uninstall-Autostart: nothing to remove ($EntryPath)"
    exit 0
}

foreach ($p in $supervisors) {
    Stop-Process -Id ([int]$p.ProcessId) -Force -ErrorAction SilentlyContinue
    Write-Host "Uninstall-Autostart: stopped supervisor PID $($p.ProcessId)"
}
foreach ($p in $agents) {
    Stop-Process -Id ([int]$p.ProcessId) -Force -ErrorAction SilentlyContinue
    Write-Host "Uninstall-Autostart: stopped agent PID $($p.ProcessId)"
}

if ($entryExists) {
    Remove-Item -LiteralPath $EntryPath -Force
    Write-Host "Uninstall-Autostart: removed $EntryPath"
}
exit 0
