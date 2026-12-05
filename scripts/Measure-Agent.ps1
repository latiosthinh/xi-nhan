<#
.SYNOPSIS
  Measure idle CPU % and RSS MB of the XiNhan agent (assert <1% / <80 MB).

.DESCRIPTION
  Attaches to a running agent daemon (runtime/agent.lock) if present, otherwise
  starts the real server (`py -m agent`) in the background. Samples
  Get-Process CPU (TotalProcessorTime) + WorkingSet64 once per second for
  -Seconds, then prints average CPU % and peak/avg RSS MB.

  Pass criteria: avg CPU < 1 % and peak RSS < 80 MB.
  Exit code 0 = pass, 1 = fail, 2 = could not start/attach.

  Windows PowerShell 5.1 compatible.
#>
param(
    [int]$Seconds = 60,
    [string]$Python = 'py',
    [int]$WarmupSeconds = 3,
    # $Pid itself is a read-only automatic variable in PowerShell: -AgentPid
    # attaches to a given agent process (measure only; never start/stop it).
    [int]$AgentPid = 0
)

$ErrorActionPreference = 'Stop'
$RepoRoot = Split-Path -Parent $PSScriptRoot
$LockPath = Join-Path $RepoRoot 'runtime\agent.lock'

# ---- find or start the agent ---------------------------------------------
$targetPid = $null
$startedByUs = $false

if ($AgentPid -gt 0) {
    # Explicit attach (e.g. a separately started instance): measure only,
    # never start or stop anything.
    $targetPid = $AgentPid
    Write-Host "attached to explicit pid=$targetPid (no start/stop)"
} elseif (Test-Path $LockPath) {
    try {
        $lock = Get-Content $LockPath -Raw | ConvertFrom-Json
        $candidate = [int]$lock.pid
        $proc = Get-Process -Id $candidate -ErrorAction SilentlyContinue
        if ($proc) {
            $targetPid = $candidate
            Write-Host "attached to running agent pid=$targetPid port=$($lock.port)"
        }
    } catch {
        Write-Host "lock unreadable/stale; starting a fresh agent"
    }
}

if (-not $targetPid) {
    $p = Start-Process -FilePath $Python -ArgumentList @('-m', 'agent') `
        -WorkingDirectory $RepoRoot -PassThru -WindowStyle Hidden
    $startedByUs = $true
    Start-Sleep -Seconds $WarmupSeconds
    # `py.exe` is a launcher stub: the real agent is its python.exe child
    # (or the launcher itself if it exec'd). Prefer the child.
    $targetPid = $p.Id
    $child = Get-CimInstance Win32_Process -Filter "ParentProcessId=$($p.Id)" |
        Where-Object { $_.Name -match '^python' -and $_.CommandLine -match '-m\s+agent' } |
        Select-Object -First 1
    if ($child) { $targetPid = [int]$child.ProcessId }
    Write-Host "started agent pid=$targetPid (py -m agent, launcher pid=$($p.Id))"
}

try {
    $proc = Get-Process -Id $targetPid -ErrorAction Stop
} catch {
    Write-Host "FAIL: agent process $targetPid not found"
    exit 2
}

# ---- sampling loop --------------------------------------------------------
$cpuSamples = New-Object System.Collections.Generic.List[double]
$rssSamples = New-Object System.Collections.Generic.List[double]
$wallStart = Get-Date
$prevCpu = $proc.TotalProcessorTime.TotalSeconds
$first = $true
$avgCpu = 0.0
$elapsed = 0.0

for ($i = 0; $i -lt $Seconds; $i++) {
    Start-Sleep -Seconds 1
    try {
        $proc = Get-Process -Id $targetPid -ErrorAction Stop
    } catch {
        Write-Host "FAIL: agent pid $targetPid exited during sampling"
        if ($startedByUs) { }
        exit 2
    }
    $cpu = $proc.TotalProcessorTime.TotalSeconds
    $rssMb = [math]::Round($proc.WorkingSet64 / 1MB, 2)
    $rssSamples.Add($rssMb)
    if (-not $first) {
        $cpuSamples.Add($cpu - $prevCpu)   # CPU seconds burned in the last 1 s
    }
    $prevCpu = $cpu
    $first = $false
}
$elapsed = ((Get-Date) - $wallStart).TotalSeconds

# average CPU % = total CPU seconds consumed / wall seconds * 100 (per-core basis)
$cpuTotal = ($cpuSamples | Measure-Object -Sum).Sum
if ($null -eq $cpuTotal) { $cpuTotal = 0 }
$avgCpu = 100.0 * $cpuTotal / [math]::Max(1.0, ($Seconds - 1))

$peakRss = ($rssSamples | Measure-Object -Maximum).Maximum
$avgRss = ($rssSamples | Measure-Object -Average).Average

$cpuStr = [math]::Round($avgCpu, 3)
$peakStr = [math]::Round($peakRss, 1)
$avgRssStr = [math]::Round($avgRss, 1)

Write-Host ""
Write-Host "=== Measure-Agent: pid=$targetPid samples=$Seconds wall=$([math]::Round($elapsed,1))s ==="
Write-Host ("average CPU : {0} %  (threshold < 1 %)" -f $cpuStr)
Write-Host ("peak RSS    : {0} MB (threshold < 80 MB)" -f $peakStr)
Write-Host ("average RSS : {0} MB" -f $avgRssStr)

$cpuPass = $avgCpu -lt 1.0
$rssPass = $peakRss -lt 80.0

if ($cpuPass -and $rssPass) {
    Write-Host "RESULT: PASS"
    $code = 0
} else {
    Write-Host "RESULT: FAIL (cpuPass=$cpuPass rssPass=$rssPass)"
    $code = 1
}

# ---- cleanup: only if we started it --------------------------------------
if ($startedByUs) {
    $toStop = @($targetPid)
    if ($p -and $p.Id -ne $targetPid) { $toStop += $p.Id }
    foreach ($pidToStop in $toStop) {
        try {
            Stop-Process -Id $pidToStop -Force -ErrorAction SilentlyContinue
            Write-Host "stopped pid=$pidToStop (started by this script)"
        } catch { }
    }
    $lockFile = Join-Path $RepoRoot 'runtime\agent.lock'
    if (Test-Path $lockFile) {
        try { Remove-Item $lockFile -Force -ErrorAction SilentlyContinue } catch { }
    }
}

exit $code
