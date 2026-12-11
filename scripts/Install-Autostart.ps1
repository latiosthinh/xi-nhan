<#
.SYNOPSIS
  Autostart the XiNhan PC agent at logon via a Startup-folder supervisor.

.DESCRIPTION
  Writes %APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\XperiaDockAgent.vbs
  (override folder with -StartupDir or the XPX_STARTUP_DIR env var). The vbs is a
  supervisor: it runs `python.exe -m agent` hidden with the repo as working
  directory, and if the agent exits it logs the exit code to
  %LOCALAPPDATA%\xperia-dock\supervisor.log and starts it again 15 s later. Only
  one supervisor runs at a time; a second copy quits at once. The interpreter is
  the real one at %LOCALAPPDATA%\Python\bin\python.exe - NOT the WindowsApps `py`
  alias, which cannot read %LOCALAPPDATA%\xperia-dock (the dock-limits mod file
  would be invisible to it). stdout/stderr are APPENDED to
  %LOCALAPPDATA%\xperia-dock\agent.out.log / agent.err.log (the log dir is
  created first).

  -Start launches the supervisor now (detached) through wscript.exe, so the agent
  starts without a reboot or re-logon.

  Idempotent: an existing identical entry is left alone; a stale entry (different
  repo path, or the older single-run script) is rewritten. -WhatIf prints the
  plan and writes nothing. Single-instance of the agent itself is guaranteed by
  the agent's own runtime lock (agent/__main__.py acquire_lock).

  Stop the supervisor and the agent: scripts/Uninstall-Autostart.ps1.
#>
param(
    [string]$StartupDir = '',
    [string]$RepoRoot = '',
    [switch]$Start,
    [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'
if (-not $StartupDir) { $StartupDir = $env:XPX_STARTUP_DIR }
if (-not $StartupDir) {
    $StartupDir = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\Startup'
}
if (-not $RepoRoot) { $RepoRoot = Split-Path -Parent $PSScriptRoot }

$EntryPath = Join-Path $StartupDir 'XperiaDockAgent.vbs'
$Content = @"
' XiNhan agent supervisor - managed by scripts/Install-Autostart.ps1
' Runs python -m agent hidden and starts it again 15 s after it exits, so the
' dock comes back by itself. Only one copy runs: a second copy quits at once.
' To stop the supervisor and the agent, run scripts/Uninstall-Autostart.ps1
' (or end the wscript.exe process that runs this file).
Set sh = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
Set wmi = GetObject("winmgmts:\\.\root\cimv2")
scriptName = fso.GetFileName(WScript.ScriptFullName)
If CopiesRunning() > 1 Then WScript.Quit 0
sh.CurrentDirectory = "$RepoRoot"
logDir = sh.ExpandEnvironmentStrings("%LOCALAPPDATA%") & "\xperia-dock"
If Not fso.FolderExists(logDir) Then fso.CreateFolder logDir

Do
    code = sh.Run("cmd /c """"%LOCALAPPDATA%\Python\bin\python.exe"" -m agent >> """ & logDir & "\agent.out.log"" 2>> """ & logDir & "\agent.err.log""""", 0, True)
    Set f = fso.OpenTextFile(logDir & "\supervisor.log", 8, True)
    f.WriteLine IsoNow() & " agent exited code=" & code & ", restarting in 15 s"
    f.Close
    WScript.Sleep 15000
Loop

Function CopiesRunning()
    Dim p, cl, n
    n = 0
    For Each p In wmi.ExecQuery("SELECT * FROM Win32_Process WHERE Name = 'wscript.exe' OR Name = 'cscript.exe'")
        cl = p.CommandLine
        If Not IsNull(cl) Then
            If InStr(1, cl, scriptName, vbTextCompare) > 0 Then n = n + 1
        End If
    Next
    CopiesRunning = n
End Function

Function TwoDigits(n)
    TwoDigits = Right("0" & n, 2)
End Function

Function IsoNow()
    Dim d
    d = Now
    IsoNow = Year(d) & "-" & TwoDigits(Month(d)) & "-" & TwoDigits(Day(d)) & "T" & TwoDigits(Hour(d)) & ":" & TwoDigits(Minute(d)) & ":" & TwoDigits(Second(d))
End Function
"@

$exists = Test-Path -LiteralPath $EntryPath
$same = $false
if ($exists) {
    $current = [System.IO.File]::ReadAllText($EntryPath)
    $same = ($current -ceq $Content)
}

if ($WhatIf) {
    Write-Host "Install-Autostart plan (no side effects):"
    Write-Host "  entry : $EntryPath"
    Write-Host "  run   : supervisor loop: %LOCALAPPDATA%\Python\bin\python.exe -m agent (hidden, working dir: $RepoRoot), restart 15 s after exit"
    Write-Host "  logs  : %LOCALAPPDATA%\xperia-dock\agent.out.log / agent.err.log (appended), supervisor.log (restarts)"
    if ($same) {
        Write-Host "  action: none (already installed)"
    } elseif ($exists) {
        Write-Host "  action: rewrite existing entry (stale content)"
    } else {
        Write-Host "  action: create new startup entry"
    }
    if ($Start) {
        Write-Host "  start : wscript.exe on the entry now (detached)"
    }
    exit 0
}

if ($same) {
    Write-Host "Install-Autostart: already installed ($EntryPath)"
} else {
    if (-not (Test-Path -LiteralPath $StartupDir)) {
        New-Item -ItemType Directory -Path $StartupDir -Force | Out-Null
    }
    [System.IO.File]::WriteAllText($EntryPath, $Content, [System.Text.UTF8Encoding]::new($false))
    if ($exists) {
        Write-Host "Install-Autostart: rewrote $EntryPath"
    } else {
        Write-Host "Install-Autostart: created $EntryPath"
    }
}

if ($Start) {
    # A copy already running quits by itself, so starting again is harmless.
    Start-Process -FilePath 'wscript.exe' -ArgumentList ('"' + $EntryPath + '"')
    Write-Host "Install-Autostart: started supervisor ($EntryPath)"
}
exit 0
