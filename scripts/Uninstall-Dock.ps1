<#
.SYNOPSIS
  Undo Install-Dock.ps1 on the phone: leave lock task, remove adb reverse,
  clear the dock's HOME role, uninstall the app.

.DESCRIPTION
  Steps (real run):
    (1) adb shell am force-stop dev.xperia.aidock   (leaves lock task)
    (2) adb reverse --remove tcp:<port>
    (3) adb shell cmd role remove-role-holder android.app.role.HOME
        dev.xperia.aidock/.ui.HomeActivity          (best effort; uninstall
        also drops the role / preferred activity)
    (4) adb uninstall dev.xperia.aidock             (result verbatim)

  If the app is still device owner, step (4) fails with
  DELETE_FAILED_DEVICE_POLICY_MANAGER -- reported verbatim; clearing the owner
  role needs factory reset or a dpm clear (no public adb uninstall path).

  -WhatIf prints the plan and exits with zero side effects.

  Device serial: -Serial, else $env:XINHAN_ADB_SERIAL, else the single adb
  device in state 'device'; with 0 or several devices and no serial given the
  script fails with a clear error BEFORE touching the phone.
#>
param(
    [string]$Serial = '',
    [int]$Port = 8765,
    [string]$Adb = 'adb',
    [switch]$WhatIf
)

$ErrorActionPreference = 'Continue'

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
    "[1/4] leave lock task : $Adb -s $SerialDisplay shell am force-stop dev.xperia.aidock",
    "[2/4] remove reverse   : $Adb -s $SerialDisplay reverse --remove tcp:$Port",
    "[3/4] clear HOME       : $Adb -s $SerialDisplay shell cmd role remove-role-holder android.app.role.HOME dev.xperia.aidock/.ui.HomeActivity",
    "[4/4] uninstall        : $Adb -s $SerialDisplay uninstall dev.xperia.aidock"
)

if ($WhatIf) {
    Write-Host "Uninstall-Dock plan (no side effects):"
    $Plan | ForEach-Object { Write-Host "  $_" }
    exit 0
}

$Serial = Resolve-DockSerial -Requested $Serial -AdbPath $Adb
if ([string]::IsNullOrWhiteSpace($Serial)) {
    Write-Error "device serial not resolved - the phone was not touched"
    exit 1
}

Write-Host "[1/4] Leaving lock task (force-stop)..."
& $Adb -s $Serial shell am force-stop dev.xperia.aidock
if ($LASTEXITCODE -ne 0) { Write-Warning "force-stop exited $LASTEXITCODE" }

Write-Host "[2/4] Removing adb reverse tcp:$Port..."
& $Adb -s $Serial reverse --remove tcp:$Port
if ($LASTEXITCODE -ne 0) { Write-Warning "reverse --remove exited $LASTEXITCODE" }

Write-Host "[3/4] Clearing dock HOME role (best effort)..."
$roleOut = & $Adb -s $Serial shell cmd role remove-role-holder android.app.role.HOME dev.xperia.aidock/.ui.HomeActivity 2>&1
if ($roleOut) { $roleOut | ForEach-Object { Write-Host "  $_" } }
if ($LASTEXITCODE -ne 0) {
    Write-Host "  role remove not applied (exit $LASTEXITCODE); uninstall drops the HOME role anyway."
}

Write-Host "[4/4] Uninstalling dev.xperia.aidock..."
$unOut = & $Adb -s $Serial uninstall dev.xperia.aidock 2>&1
$unCode = $LASTEXITCODE
if ($unOut) { $unOut | ForEach-Object { Write-Host "  $_" } }
if ($unCode -ne 0 -or (($unOut | ForEach-Object { "$_" }) -join "`n") -match 'DELETE_FAILED_DEVICE_POLICY_MANAGER') {
    Write-Host "  uninstall did not complete -- if the app is still device owner,"
    Write-Host "  clear the owner role (factory reset / dpm clear) and re-run."
} else {
    Write-Host "  uninstalled."
}

Write-Host "Uninstall-Dock done."
exit 0
