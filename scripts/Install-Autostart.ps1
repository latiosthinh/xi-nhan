<#
.SYNOPSIS
  Autostart the XiNhan PC agent at logon via a Startup-folder entry.

.DESCRIPTION
  Writes %APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\XperiaDockAgent.vbs
  (override folder with -StartupDir or the XPX_STARTUP_DIR env var) that runs
  `python.exe -m agent` hidden with the repo as working directory. The
  interpreter is the real one at %LOCALAPPDATA%\Python\bin\python.exe - NOT
  the WindowsApps `py` alias, which cannot read %LOCALAPPDATA%\xperia-dock
  (the dock-limits mod file would be invisible to it). stdout/stderr are
  APPENDED to %LOCALAPPDATA%\xperia-dock\agent.out.log / agent.err.log (the
  log dir is created first):

      Set sh = CreateObject("WScript.Shell")
      Set fso = CreateObject("Scripting.FileSystemObject")
      sh.CurrentDirectory = "<repo>"
      logDir = sh.ExpandEnvironmentStrings("%LOCALAPPDATA%") & "\xperia-dock"
      If Not fso.FolderExists(logDir) Then fso.CreateFolder logDir
      sh.Run "cmd /c ""%LOCALAPPDATA%\Python\bin\python.exe"" -m agent >> ""...\agent.out.log"" 2>> ""...\agent.err.log""", 0, False

  Window style 0 = hidden. Idempotent: an existing identical entry is left
  alone; a stale entry (different repo path) is rewritten. -WhatIf prints the
  plan and writes nothing. Single-instance is guaranteed by the agent's own
  runtime lock (agent/__main__.py acquire_lock); the entry adds no lock. An
  already-installed entry without the redirects keeps working unchanged.

  Uninstall: scripts/Uninstall-Autostart.ps1.
#>
param(
    [string]$StartupDir = '',
    [string]$RepoRoot = '',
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
' XiNhan agent autostart - managed by scripts/Install-Autostart.ps1
Set sh = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
sh.CurrentDirectory = "$RepoRoot"
logDir = sh.ExpandEnvironmentStrings("%LOCALAPPDATA%") & "\xperia-dock"
If Not fso.FolderExists(logDir) Then fso.CreateFolder logDir
sh.Run "cmd /c ""%LOCALAPPDATA%\Python\bin\python.exe"" -m agent >> """ & logDir & "\agent.out.log"" 2>> """ & logDir & "\agent.err.log""", 0, False
"@

$exists = Test-Path -LiteralPath $EntryPath
$same = $false
if ($exists) {
    $current = [System.IO.File]::ReadAllText($EntryPath)
    $same = ($current -ceq $Content)
}

if ($same) {
    Write-Host "Install-Autostart: already installed ($EntryPath)"
    exit 0
}

if ($WhatIf) {
    Write-Host "Install-Autostart plan (no side effects):"
    Write-Host "  entry : $EntryPath"
    Write-Host "  run   : %LOCALAPPDATA%\Python\bin\python.exe -m agent (hidden, working dir: $RepoRoot)"
    Write-Host "  logs  : %LOCALAPPDATA%\xperia-dock\agent.out.log / agent.err.log (appended)"
    if ($exists) {
        Write-Host "  action: rewrite existing entry (stale content)"
    } else {
        Write-Host "  action: create new startup entry"
    }
    exit 0
}

if (-not (Test-Path -LiteralPath $StartupDir)) {
    New-Item -ItemType Directory -Path $StartupDir -Force | Out-Null
}
[System.IO.File]::WriteAllText($EntryPath, $Content, [System.Text.UTF8Encoding]::new($false))
if ($exists) {
    Write-Host "Install-Autostart: rewrote $EntryPath"
} else {
    Write-Host "Install-Autostart: created $EntryPath"
}
exit 0
