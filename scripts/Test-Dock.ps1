<#
.SYNOPSIS
  Device evidence harness for XiNhan on a real phone.

.DESCRIPTION
  Phases (in order), then the normal paired connection is restored:
    demo      - `py -m agent --demo` + adb reverse: banner/sound event timing,
                PNG captures, a clean 30 s gfxinfo jank window (zero device
                traffic inside it), loopback and pinned-LAN auth probes.
    offline   - the harness's agent stopped and its reverse mapping removed;
                the app must survive on its offline cache (captured).
    empty     - agent with providers disabled / empty store: the empty
                dashboard is captured.
    real-agent - `py -m agent` (the USB maintainer is enabled here; HEAD
                disables it in --demo) + the reverse recovery drill.
    restore   - adb reverse re-applied so the phone is left in the normal
                paired state (settings were pushed via the helper).

  Event timing: the agent event id (snapshot notifications[]) is correlated
  with the app's logcat markers for the banner's first draw and the sound
  playback dispatch:
      banner first draw      : logcat line `banner draw event=<id>`
      sound playback dispatch: logcat line `sound dispatch event=<id>`
  Phone marker times are mapped onto the PC clock through a calibrated
  `adb shell date` round-trip offset, reported with its uncertainty (the
  agent and this harness share the PC clock). Only LIVE events count: the
  first poll's notification ids form a baseline (the demo scenario's seeded
  history is silent by design) and only ids appearing after it correlate -
  and only once the app is confirmed live (`GET /v1/events 200` in the
  agent log; 60 s allowance for its reconnect backoff, otherwise the run
  fails "app never connected live"). Two live events with banner markers
  are required; the sound marker is recorded as sound evidence and the
  sound is confirmed audibly with the operator.

  Auth probes run inside THIS process - the same process that resolves the
  pairing material (-Token > XPX_AGENT_TOKEN/XPX_HOOK_TOKEN > config.json >
  config.example.json) - and record HTTP status codes only. There is no
  token-printing Python subprocess and the bearer material is never echoed.

  Reverse recovery (real-agent phase only): serial-targeted `adb reconnect`,
  verify the mapping really disappears, then capture the REAL AGENT's
  reapplication log line and the restored mapping. Fast path: the agent's USB
  maintainer re-applies within 90 s. Fallback: `adb kill-server` /
  `adb start-server`, then a retried `adb reverse` + `adb reverse --list`
  verification. The path used is always reported. The server restart always
  runs DETACHED (CreateProcess without handle inheritance, stdio on NUL) and
  the server is pre-started the same way before the first adb call: a
  daemonised adb server keeps every inherited handle its client held, so an
  in-pipeline restart pins the wrapper's stdout open and a caller such as
  `powershell -File Test-Dock.ps1 | Tee-Object | Select-Object -Last 60` never
  sees EOF after the summary (gate G2). -SimulateKillServerFallback skips the
  fast path and forces that fallback for verification of the fix.

  Hard failure gates (the run exits 1 if any is hit):
    gate: missing capture       - an expected PNG capture is missing/invalid
    gate: no matching event     - fewer than two events correlated with the
                                  banner/sound markers
    gate: reverse recovery      - mapping not verified gone, then re-applied
    gate: nan jank              - gfxinfo reported a nan jank percentage
    gate: zero rendered frames  - gfxinfo rendered no frames

  The harness owns and stops only the processes it starts. Device commands
  used: adb install -r (with -Install), the run-as settings push (via
  Push-DockSettings.ps1), am start -W, input tap, screencap, dumpsys gfxinfo,
  logcat, plus adb reverse / adb -s <serial> reconnect transport control.
  Never run here: Install-Dock.ps1, dpm set-device-owner,
  cmd package set-home-activity, hook/autostart installers, any emulator.

  Settings restoration (G25.1, R3 hardened, V2/V3): the phone's current
  aidock_settings.xml is saved (-SavePrevious) before the harness settings
  push and restored in a finally block - even on failure or Ctrl+C. The
  backup must be VALID (a COMPLETE aidock_settings.xml document: <map> root
  + server_port): a failed or invalid backup means NO settings change and a
  hard FAIL. An outstanding backup left by a previous run is PRESERVED
  across runs (never deleted at startup, never overwritten by a new save)
  and serves as the restore source. The backup file is deleted ONLY after
  the final port and pairing check, and only when BOTH the restored
  settings are verified on the phone AND the relaunched app reconnected to
  the PRODUCTION agent (a fresh `GET /v1/snapshot` / `/v1/events ... 200`
  request line in the PRODUCTION agent logs after the relaunch -
  harness-owned agent traffic never counts). Any restore failure is a hard
  FAIL and the backup is RETAINED (path printed). The last check verifies
  the phone ends on port 8765 with a token whose SHA256 matches the config
  pairing token (the secondary XML check): only the port and the hash
  verdict are printed, never the token.

  Exit code 0 = all checks passed, 1 = at least one check failed,
  2 = hard preconditions missing (no device / no pairing material).

  Windows PowerShell 5.1 compatible. Screenshots stream raw `screencap -p`
  bytes via cmd redirection (no text re-encoding).
#>
param(
    [string]$Serial = '',
    [int]$Port = 8765,
    [string]$Adb = 'C:\platform-tools\adb.exe',
    [switch]$Install,
    [int]$RunSeconds = 45,
    [string]$ScreenDir = '',
    [string]$Token = '',
    [string]$Pin = '1234',
    [switch]$NonInteractive,
    [switch]$SimulateKillServerFallback
)

$ErrorActionPreference = 'Continue'
$RepoRoot = Split-Path -Parent $PSScriptRoot
if (-not $ScreenDir) { $ScreenDir = Join-Path $RepoRoot 'docs\screens' }
$Apk = Join-Path $RepoRoot 'app\build\outputs\apk\debug\app-debug.apk'
$LanCertPath = Join-Path $RepoRoot 'certs\lan.pem'
$checks = New-Object System.Collections.ArrayList
$ownedPids = New-Object System.Collections.ArrayList
$captures = New-Object System.Collections.ArrayList
$ExpectedCaptures = @('home-demo.png', 'notification-banner.png', 'detail.png',
    'offline.png', 'empty.png', 'real-agent.png')

function Check([string]$name, [bool]$ok, [string]$detail) {
    $status = if ($ok) { 'PASS' } else { 'FAIL' }
    [void]$checks.Add([pscustomobject]@{ Name = $name; Status = $status; Detail = $detail })
    Write-Host ("[{0}] {1} - {2}" -f $status, $name, $detail)
}

function AdbOut([string[]]$adbArgs) {
    (& $Adb @adbArgs 2>&1 | ForEach-Object { "$_" }) -join "`n"
}

# adb server lifecycle must never leak this pipeline's handles into the
# daemonised server (gate G2). `Start-Process ... -RedirectStandardOutput NUL`
# is NOT sufficient (PS 5.1: the daemon still inherits the wrapper pipe as an
# extra handle, and identical redirect targets are refused). Instead the
# command runs through CreateProcess with bInheritHandles=FALSE and cmd
# redirection to NUL, so the daemon can only ever hold NUL.
if (-not ('XperiaDockSpawn' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

public static class XperiaDockSpawn {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct STARTUPINFO {
        public int cb;
        public string lpReserved, lpDesktop, lpTitle;
        public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillColor, dwFlags;
        public short wShowWindow, cbReserved2;
        public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }
    [StructLayout(LayoutKind.Sequential)]
    public struct PROCESS_INFORMATION {
        public IntPtr hProcess, hThread;
        public int dwProcessId, dwThreadId;
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool CreateProcess(string appName, string commandLine,
        IntPtr processAttrs, IntPtr threadAttrs, bool inheritHandles,
        int creationFlags, IntPtr environment, string currentDirectory,
        ref STARTUPINFO startupInfo, out PROCESS_INFORMATION processInfo);
    [DllImport("kernel32.dll")]
    static extern uint WaitForSingleObject(IntPtr handle, uint milliseconds);
    [DllImport("kernel32.dll")]
    static extern bool GetExitCodeProcess(IntPtr handle, out uint exitCode);
    [DllImport("kernel32.dll")]
    static extern bool CloseHandle(IntPtr handle);

    public static int Run(string commandLine) {
        STARTUPINFO si = new STARTUPINFO();
        si.cb = Marshal.SizeOf(typeof(STARTUPINFO));
        PROCESS_INFORMATION pi;
        if (!CreateProcess(null, commandLine, IntPtr.Zero, IntPtr.Zero, false,
                0x08000000 /* CREATE_NO_WINDOW */, IntPtr.Zero, null,
                ref si, out pi)) {
            return -Marshal.GetLastWin32Error();
        }
        WaitForSingleObject(pi.hProcess, 60000);
        uint code;
        GetExitCodeProcess(pi.hProcess, out code);
        CloseHandle(pi.hProcess);
        CloseHandle(pi.hThread);
        return (int)code;
    }
}
'@
}

function Invoke-AdbServerControl([string[]]$Subcommands) {
    # One detached `cmd /c` chain, stdio on NUL, no inherited handles. cmd's
    # quote-squash (cmd /? rule 2) strips the outer quotes and leaves one
    # quoted adb invocation per segment.
    $chain = ($Subcommands | ForEach-Object { "`"$Adb`" $_ >NUL 2>&1" }) -join ' & '
    return [XperiaDockSpawn]::Run("cmd /c `"$chain`"")
}

function Write-JsonNoBom([string]$path, $obj) {
    # PS 5.1 Set-Content -Encoding UTF8 emits a BOM; agent/config.py rejects it
    $json = $obj | ConvertTo-Json -Depth 4
    [System.IO.File]::WriteAllText($path, $json, [System.Text.UTF8Encoding]::new($false))
}

function Screenshot([string]$file) {
    # cmd redirect keeps `screencap -p` bytes intact (a PowerShell pipe or >
    # would re-encode). PNG magic + size gate the capture.
    $dest = Join-Path $ScreenDir $file
    $null = New-Item -ItemType Directory -Force -Path $ScreenDir
    cmd /c "`"$Adb`" -s $Serial exec-out screencap -p > `"$dest`""
    $ok = $false
    if ((Test-Path $dest) -and ((Get-Item $dest).Length -gt 1000)) {
        $head = [System.IO.File]::ReadAllBytes($dest)[0..7]
        $magic = ($head | ForEach-Object { $_.ToString('X2') }) -join ''
        $ok = ($magic -eq '89504E470D0A1A0A')
    }
    Check "screenshot:$file" $ok ("$(if (Test-Path $dest) { (Get-Item $dest).Length } else { 0 }) bytes")
    if ($ok) { [void]$captures.Add($file) }
    return $(if ($ok) { $dest } else { $null })
}

function Get-PngWidth([string]$path) {
    if (-not (Test-Path $path)) { return 0 }
    $b = [System.IO.File]::ReadAllBytes($path)
    if ($b.Length -lt 24) { return 0 }
    return ([int]$b[16] -shl 24) -bor ([int]$b[17] -shl 16) -bor ([int]$b[18] -shl 8) -bor [int]$b[19]
}

# ---- pairing material + probes (this process; status codes only) ----------
function Get-PairingMaterial {
    # -Token > XPX_AGENT_TOKEN / XPX_HOOK_TOKEN > config.json >
    # config.example.json (same chain as scripts/hook_adapter.py, minus its
    # sqlite store fallback). Never echoed anywhere.
    if (-not [string]::IsNullOrWhiteSpace($Token)) { return $Token }
    foreach ($n in 'XPX_AGENT_TOKEN', 'XPX_HOOK_TOKEN') {
        $v = [Environment]::GetEnvironmentVariable($n)
        if (-not [string]::IsNullOrWhiteSpace($v)) { return $v }
    }
    $cfgPath = Join-Path $RepoRoot 'config.json'
    if (-not (Test-Path -LiteralPath $cfgPath -PathType Leaf)) {
        $cfgPath = Join-Path $RepoRoot 'config.example.json'
    }
    $envCfg = [Environment]::GetEnvironmentVariable('XPX_CONFIG')
    if ($envCfg) { $cfgPath = $envCfg }
    if (-not (Test-Path -LiteralPath $cfgPath -PathType Leaf)) { return '' }
    try {
        $cfg = Get-Content -Raw -Encoding UTF8 $cfgPath | ConvertFrom-Json
        return [string]$cfg.pairingToken
    } catch { return '' }
}

function Get-ConfigPath {
    $envCfg = [Environment]::GetEnvironmentVariable('XPX_CONFIG')
    if ($envCfg) { return $envCfg }
    $cfgPath = Join-Path $RepoRoot 'config.json'
    if (Test-Path -LiteralPath $cfgPath -PathType Leaf) { return $cfgPath }
    return Join-Path $RepoRoot 'config.example.json'
}

# HTTP(S) probes run through a COMPILED delegate, never a PowerShell
# scriptblock callback: when the TLS handshake completes on a connection IO
# thread, .NET invokes the validation callback there, where a scriptblock
# throws "There is no Runspace available to run scripts in this thread" and
# the handshake aborts client-side (root cause of the run 2/3 "HTTPS 0" LAN
# probe failures - the server never saw the request). The pin is leaf
# equality against the local certs/lan.pem (the exact cert the phone pins,
# files/lan_cert.pem <- certs/lan.pem). V5: a bearer-bearing probe is ALWAYS
# pinned HTTPS and fails closed - a plain-HTTP fallback with the bearer and
# unverified TLS are both forbidden. Only probes with NO bearer keep the
# loopback self-talk path (R4: the 127.0.0.1 listener serves TLS with the
# provisioned cert; an empty pin there sends nothing worth leaking). TLS is
# forced to 1.2 to avoid Schannel 1.3 negotiation quirks with .NET Framework.
# Status codes and error classes only on Run(): bodies and bearer material
# are never returned, logged or echoed (RunGet returns the body for
# Get-Snapshot only).
if (-not ('XperiaDockProbe' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Net;
using System.Net.Security;
using System.Security.Cryptography.X509Certificates;

public static class XperiaDockProbe {
    public static string Run(string uri, string auth, string pinB64) {
        try {
            string body;
            return Fetch(uri, auth, pinB64, out body);
        } catch (Exception e) {
            return "connection failed (" + e.GetType().Name + ")";
        }
    }

    public static string RunGet(string uri, string auth, string pinB64) {
        try {
            string body;
            string status = Fetch(uri, auth, pinB64, out body);
            return status + "\n" + (body ?? "");
        } catch (Exception e) {
            return "connection failed (" + e.GetType().Name + ")\n";
        }
    }

    private static string Fetch(string uri, string auth, string pinB64,
            out string body) {
        body = "";
        try {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        } catch (NotSupportedException) { }
        HttpWebRequest req = (HttpWebRequest)WebRequest.Create(uri);
        req.Method = "GET";
        req.Timeout = 5000;
        req.ReadWriteTimeout = 5000;
        req.AllowAutoRedirect = false;
        if (!string.IsNullOrEmpty(auth)) {
            req.Headers["Authorization"] = "Bearer " + auth;
        }
        req.ServerCertificateValidationCallback = delegate(
                object sender, X509Certificate cert, X509Chain chain,
                SslPolicyErrors errors) {
            if (cert == null) { return false; }
            if (string.IsNullOrEmpty(pinB64)) { return true; }
            return Convert.ToBase64String(cert.GetRawCertData()) == pinB64;
        };
        HttpWebResponse resp = null;
        try {
            resp = (HttpWebResponse)req.GetResponse();
        } catch (WebException wex) {
            if (wex.Response != null) {
                resp = (HttpWebResponse)wex.Response;
            } else {
                return Classify(wex);
            }
        }
        try {
            using (System.IO.Stream stream = resp.GetResponseStream()) {
                if (stream != null) {
                    using (System.IO.StreamReader reader =
                            new System.IO.StreamReader(stream)) {
                        body = reader.ReadToEnd();
                    }
                }
            }
            return "http " + (int)resp.StatusCode;
        } finally {
            resp.Close();
        }
    }

    private static string Classify(WebException wex) {
        string msg = Chain(wex);
        if (wex.Status == WebExceptionStatus.ConnectFailure ||
            wex.Status == WebExceptionStatus.NameResolutionFailure ||
            msg.IndexOf("refused") >= 0) {
            return "connection refused";
        }
        if (wex.Status == WebExceptionStatus.Timeout ||
            msg.IndexOf("timed out") >= 0) {
            return "connection timed out";
        }
        if (wex.Status == WebExceptionStatus.SecureChannelFailure ||
            wex.Status == WebExceptionStatus.TrustFailure ||
            msg.IndexOf("ssl") >= 0 || msg.IndexOf("tls") >= 0 ||
            msg.IndexOf("certificate") >= 0 || msg.IndexOf("closed") >= 0) {
            return "TLS handshake failed";
        }
        return "connection failed (" + wex.Status + ")";
    }

    private static string Chain(Exception e) {
        string s = "";
        for (Exception c = e; c != null; c = c.InnerException) {
            s = s + " " + c.GetType().Name + " " + c.Message;
        }
        return s.ToLowerInvariant();
    }
}
'@
}

$script:LanPinB64 = $null
function Load-LanPin([string]$pemPath) {
    # Pin value = base64(DER) of the one certificate in certs/lan.pem.
    try {
        $text = Get-Content -Raw -Encoding ASCII $pemPath
        if ($text -notmatch '(?s)-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----') { return $false }
        $bytes = [Convert]::FromBase64String(($Matches[1] -replace '\s', ''))
        $script:LanPinB64 = [Convert]::ToBase64String($bytes)
    } catch { return $false }
    return $true
}

function Invoke-Probe([string]$Uri, [string]$Auth) {
    # Returns @{ Status; Label } for ANY outcome. Label distinguishes:
    #   401 (unauthenticated, good) / 200 (authenticated) /
    #   connection refused / TLS handshake failed / connection timed out.
    # $Auth is bearer material resolved in-process; never echoed.
    # V5: a bearer-bearing probe authenticates the listener FIRST - pinned
    # HTTPS only (leaf equality against the provisioned cert), fail closed,
    # no plain-HTTP fallback and no unverified TLS. With no pin armed the
    # bearer is withheld entirely. Only bearer-less probes keep the R4
    # loopback self-talk path (https first, empty pin, http fallback) -
    # they carry nothing to leak.
    $raw = ''
    if (-not [string]::IsNullOrEmpty($Auth)) {
        if ([string]::IsNullOrEmpty($script:LanPinB64)) {
            return @{ Status = 0
                Label = 'no provisioned cert pin - bearer withheld (fail closed)' }
        }
        $raw = [XperiaDockProbe]::Run(($Uri -replace '^http://', 'https://'), $Auth, $script:LanPinB64)
    } elseif ($Uri -match '^http://127\.0\.0\.1') {
        $raw = [XperiaDockProbe]::Run(($Uri -replace '^http://', 'https://'), '', '')
        if ($raw -notmatch '^http (\d+)$') {
            $raw = [XperiaDockProbe]::Run($Uri, '', '')
        }
    } else {
        $raw = [XperiaDockProbe]::Run($Uri, '', $script:LanPinB64)
    }
    $status = 0
    if ($raw -match '^http (\d+)$') { $status = [int]$Matches[1] }
    $label = switch ($raw) {
        'http 401' { '401 (unauthenticated, good)' }
        'http 200' { '200 (authenticated)' }
        default {
            if ($status -gt 0) { "HTTP $status (unexpected status)" } else { $raw }
        }
    }
    return @{ Status = $status; Label = $label }
}

function Wait-ForLanCert([string]$pemPath) {
    # the LAN-enabled agent generates certs/lan.pem (openssl) at startup;
    # reading it any earlier races the generator
    for ($i = 0; $i -lt 40; $i++) {
        if ((Test-Path -LiteralPath $pemPath -PathType Leaf) -and
            ((Get-Item -LiteralPath $pemPath).Length -gt 0)) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

function Get-LanProbeHosts {
    # Candidate PC addresses the phone could dial, default-route first. More
    # than one: a VPN/TUN default route must not make the probe fail while
    # the pinned listener is up (probe tries each until one answers HTTP).
    # Only real IPv4 literals: dual-stack sockets report mapped ::ffff:x.x.x.x
    # addresses that cannot go into a URI.
    $out = New-Object System.Collections.ArrayList
    try {
        $s = New-Object System.Net.Sockets.Socket(
            [System.Net.Sockets.SocketType]::Dgram, [System.Net.Sockets.ProtocolType]::Udp)
        $s.Connect('8.8.8.8', 53)
        $addr = $s.LocalEndPoint.Address
        $s.Close()
        if ($addr.IsIPv4MappedToIPv6) { $addr = $addr.MapToIPv4() }
        $ip = $addr.ToString()
        if ($ip -and $ip -notlike '127.*') { [void]$out.Add($ip) }
    } catch { }
    foreach ($i in (Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue)) {
        $parsed = $null
        if (-not [System.Net.IPAddress]::TryParse([string]$i.IPAddress, [ref]$parsed)) { continue }
        if ($parsed.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { continue }
        $ip = $parsed.ToString()
        if ($ip -and $ip -notlike '127.*' -and $ip -notlike '169.254.*' -and ($out -notcontains $ip)) {
            [void]$out.Add($ip)
        }
    }
    if ($out.Count -eq 0) { [void]$out.Add('127.0.0.1') }
    return @($out)
}

# ---- clock calibration (PC <-> phone, with uncertainty) --------------------
function Get-PhoneClockOffset {
    # `adb shell date +%s` round trips; offset = phone - PC at the round-trip
    # midpoint; uncertainty = half the worst round trip + 1 s (the phone clock
    # is reported in whole seconds).
    $offsets = @()
    $worstRtt = 0.0
    1..5 | ForEach-Object {
        $t0 = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() / 1000.0
        $raw = (AdbOut @('-s', $Serial, 'shell', 'date', '+%s')).Trim()
        $t1 = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() / 1000.0
        if ($raw -match '^\d+$') {
            $offsets += ([double]$raw - (($t0 + $t1) / 2.0))
            $rtt = $t1 - $t0
            if ($rtt -gt $worstRtt) { $worstRtt = $rtt }
        }
    }
    if ($offsets.Count -eq 0) {
        return @{ Offset = 0.0; Uncertainty = 60.0; Samples = 0 }
    }
    $sorted = @($offsets | Sort-Object)
    $mid = $sorted[[int][math]::Floor(($sorted.Count - 1) / 2)]
    return @{ Offset = [double]$mid; Uncertainty = ($worstRtt / 2.0) + 1.0; Samples = $offsets.Count }
}

# ---- logcat event markers --------------------------------------------------
function Get-LogcatMarkers {
    # Marker contract (unchanged): `banner draw event=<id>` /
    # `sound dispatch event=<id>`. Returns every marker line currently in
    # logcat as @{ Ts; Kind; Id }. The demo scenario's seeded history is
    # silent by design (no markers ever), so callers drop baseline ids and
    # treat the rest as live.
    $log = AdbOut @('-s', $Serial, 'logcat', '-v', 'epoch', '-d')
    $out = @()
    foreach ($line in ($log -split "`n")) {
        if ($line -notmatch '^\s*(\d+\.\d+)') { continue }
        $ts = [double]$Matches[1]
        if ($line -match '(banner draw|sound dispatch)\s+event=(\S+)') {
            $out += @{ Ts = $ts; Kind = $Matches[1]; Id = $Matches[2] }
        }
    }
    return $out
}

function Get-EventMarkers([string[]]$Ids) {
    # Marker contract (app side, one logcat line per event):
    #   `banner draw event=<id>`    banner first draw
    #   `sound dispatch event=<id>` sound playback dispatch
    $log = AdbOut @('-s', $Serial, 'logcat', '-v', 'epoch', '-d')
    $out = @{}
    foreach ($id in $Ids) {
        $esc = [regex]::Escape($id)
        $bTs = $null
        $sTs = $null
        foreach ($line in ($log -split "`n")) {
            if ($line -notmatch $esc) { continue }
            if ($line -notmatch '^\s*(\d+\.\d+)') { continue }
            $ts = [double]$Matches[1]
            if (($null -eq $bTs) -and ($line -match '(?i)banner draw')) { $bTs = $ts }
            if (($null -eq $sTs) -and ($line -match '(?i)sound dispatch')) { $sTs = $ts }
        }
        $out[$id] = @{ BannerTs = $bTs; SoundTs = $sTs }
    }
    return $out
}

# ---- owned agent processes -------------------------------------------------
function Start-OwnAgent([string[]]$agentArgs, [string]$tag) {
    # py.exe is a launcher stub; the python.exe child carries the work. Both
    # are recorded so exactly the started processes get stopped later.
    $outLog = Join-Path $env:TEMP "xpx-agent-$tag.out.log"
    $errLog = Join-Path $env:TEMP "xpx-agent-$tag.err.log"
    $p = Start-Process -FilePath 'py' -ArgumentList $agentArgs `
        -WorkingDirectory $RepoRoot -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput $outLog -RedirectStandardError $errLog
    [void]$ownedPids.Add($p.Id)
    Start-Sleep -Seconds 3
    $child = Get-CimInstance Win32_Process -Filter "ParentProcessId=$($p.Id)" |
        Where-Object { $_.Name -match '^python' } | Select-Object -First 1
    $agentPid = $p.Id
    if ($child) {
        [void]$ownedPids.Add([int]$child.ProcessId)
        $agentPid = [int]$child.ProcessId
    }
    return @{ Pid = $agentPid; OutLog = $outLog; ErrLog = $errLog }
}

function Stop-OwnAgents {
    # Only processes this harness started are stopped.
    foreach ($procId in $ownedPids) {
        Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
    }
    $ownedPids.Clear()
    Start-Sleep -Seconds 1
}

function Wait-Listener([int]$port) {
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Milliseconds 500
        # R4: https first (loopback self-talk, no verification), http fallback.
        foreach ($scheme in @('https', 'http')) {
            $raw = [XperiaDockProbe]::Run(
                "${scheme}://127.0.0.1:$port/v1/snapshot", '', '')
            if ($raw -match '^http (\d+)$') { return $true }
        }
    }
    return $false
}

function Get-Snapshot {
    # Snapshot metadata only (event ids / occurredAt / counts). The payload
    # contains no secrets; bearer material never leaves this process.
    # V5: this fetch carries the production pairing token, so it is pinned
    # HTTPS only (leaf equality against the provisioned cert) and fails
    # closed - no plain-HTTP fallback with the bearer, no unverified TLS.
    if ([string]::IsNullOrEmpty($script:LanPinB64)) { return $null }
    $raw = [XperiaDockProbe]::RunGet(
        "https://127.0.0.1:$Port/v1/snapshot", $script:Pairing, $script:LanPinB64)
    if ($raw -notmatch '^http (\d+)\r?\n') { return $null }
    if ($Matches[1] -ne '200') { return $null }
    $body = $raw.Substring($raw.IndexOf("`n") + 1)
    try { return ($body | ConvertFrom-Json) } catch { return $null }
}

function Confirm-AppReloadAndReconnect {
    # R3.3/V3: make the RUNNING app reload its settings after a restore -
    # `am force-stop dev.xperia.aidock` then relaunch (the harness launch
    # idiom), then VERIFY the app reconnected to the PRODUCTION agent. Do NOT
    # rely on the XML on disk (that stays a secondary check below): the
    # deterministic proof is a FRESH request line (GET /v1/snapshot or
    # /v1/events ... 200) appended to the PRODUCTION agent's request logs
    # (%LOCALAPPDATA%\xperia-dock\agent.err.log / agent.out.log) AFTER the
    # relaunch. V3: ONLY the production logs count - a 200 observed by a
    # harness-owned agent is test traffic and must never classify as a
    # production reconnect. The production agent is never restarted here.
    $logPaths = New-Object System.Collections.ArrayList
    $prodDir = Join-Path $env:LOCALAPPDATA 'xperia-dock'
    foreach ($n in @('agent.err.log', 'agent.out.log')) {
        $p = Join-Path $prodDir $n
        if (Test-Path -LiteralPath $p -PathType Leaf) { [void]$logPaths.Add($p) }
    }
    # length marks BEFORE the relaunch: only lines appended afterwards count.
    $marks = @{}
    foreach ($p in $logPaths) {
        $marks[$p] = (Get-Item -LiteralPath $p).Length
    }
    $null = AdbOut @('-s', $Serial, 'shell', 'am', 'force-stop', 'dev.xperia.aidock')
    $launchOut = AdbOut @('-s', $Serial, 'shell', 'am', 'start', '-W', '-c', 'HOME',
        '-n', 'dev.xperia.aidock/.ui.HomeActivity')
    if ($launchOut -notmatch 'Status:\s*ok|Complete') {
        Write-Host "  app relaunch after restore did not report Status: ok"
        return $false
    }
    $deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $deadline) {
        foreach ($p in $logPaths) {
            $len = (Get-Item -LiteralPath $p).Length
            if ($len -le $marks[$p]) { continue }
            $tail = ''
            $fs = [System.IO.File]::Open($p, [System.IO.FileMode]::Open,
                [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
            try {
                [void]$fs.Seek($marks[$p], [System.IO.SeekOrigin]::Begin)
                $reader = New-Object System.IO.StreamReader($fs)
                $tail = $reader.ReadToEnd()
            } finally { $fs.Close() }
            if ($tail -match '/v1/(snapshot|events)[^\r\n]*" 200 ') {
                Write-Host "  app reconnected to the PRODUCTION agent (fresh request line in $(Split-Path -Leaf $p))"
                return $true
            }
        }
        Start-Sleep -Seconds 2
    }
    Write-Host "  no fresh PRODUCTION agent request line after the relaunch (waited 60 s)"
    return $false
}

function Test-RestorableSettingsXml([string]$Text) {
    # V2: a restorable backup is a COMPLETE aidock_settings.xml document -
    # parse the whole XML and require the <map> root + a server_port entry.
    # A truncated file that merely contains the substrings '<map' and
    # 'server_port' is NOT restorable: a partial adb pull must never
    # authorize a restore.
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

# ---- (1) preconditions -----------------------------------------------------
# Device serial: -Serial > $env:XINHAN_ADB_SERIAL > the single adb device in
# state 'device'. Resolved BEFORE any device command; 0 or several devices
# with no serial named fails with a clear error and touches nothing.
function Resolve-DockSerial {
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
$Serial = Resolve-DockSerial -Requested $Serial -AdbPath $Adb
if ([string]::IsNullOrWhiteSpace($Serial)) {
    Check 'adb device serial resolved' $false '0 or several devices and no -Serial / XINHAN_ADB_SERIAL'
    exit 2
}
Check 'adb device serial resolved' $true 'explicit or single attached device'

# Pre-start the adb server detached (gate G2): if no server is up, the first
# adb call below would auto-spawn one that inherits this pipeline's handles.
$null = Invoke-AdbServerControl @('start-server')
$devList = AdbOut @('devices')
if ($devList -notmatch [regex]::Escape($Serial)) {
    Check 'adb device present' $false ("serial $Serial not in adb devices")
    exit 2
}
$state = ''
foreach ($line in ($devList -split "`n")) {
    if ($line -match "^$Serial\s+(\S+)") { $state = $Matches[1] }
}
Check 'adb device present' ($state -eq 'device') ("state=$state")
if ($state -ne 'device') { exit 2 }

$lockFile = Join-Path $RepoRoot 'runtime\agent.lock'
if (Test-Path -LiteralPath $lockFile) {
    $lockInfo = $null
    try { $lockInfo = Get-Content -Raw -Encoding UTF8 $lockFile | ConvertFrom-Json } catch { }
    if ($lockInfo -and $lockInfo.pid) {
        $holder = Get-Process -Id ([int]$lockInfo.pid) -ErrorAction SilentlyContinue
        if ($holder) {
            Check 'no foreign agent process (harness owns only its own)' $false `
                ("pid $($lockInfo.pid) holds runtime\agent.lock")
            exit 2
        }
    }
}

$script:Pairing = Get-PairingMaterial
if (-not $script:Pairing) {
    Check 'pairing material available' $false 'no -Token / XPX_* env / config pairingToken'
    exit 2
}
Check 'pairing material available' $true 'resolved in-process (value withheld)'

$lanCfg = @{ enabled = $false; token = $script:Pairing; cert = $LanCertPath }
try {
    $cfg = Get-Content -Raw -Encoding UTF8 (Get-ConfigPath) | ConvertFrom-Json
    if ($cfg.lan) {
        $lanCfg.enabled = [bool]$cfg.lan.enabled
        if ($cfg.lan.token) { $lanCfg.token = [string]$cfg.lan.token }
        if ($cfg.lan.certPath) {
            $cand = Join-Path $RepoRoot ([string]$cfg.lan.certPath)
            if (Test-Path -LiteralPath $cand -PathType Leaf) { $lanCfg.cert = $cand }
        }
    }
} catch { }

# ---- (2) optional build + install -----------------------------------------
if ($Install) {
    $oldTmp = $env:TMP; $oldTemp = $env:TEMP
    Remove-Item Env:TMP -ErrorAction SilentlyContinue
    Remove-Item Env:TEMP -ErrorAction SilentlyContinue
    $buildOut = (& (Join-Path $RepoRoot 'gradlew.bat') ':app:assembleDebug' `
        --console=plain 2>&1 | ForEach-Object { "$_" })
    $buildCode = $LASTEXITCODE
    $env:TMP = $oldTmp; $env:TEMP = $oldTemp
    Check 'gradlew assembleDebug' ($buildCode -eq 0) ("exit=$buildCode")
    if ($buildCode -ne 0) { $buildOut | Select-Object -Last 15 | Write-Host; exit 2 }
    if (-not (Test-Path $Apk)) { Check 'apk exists' $false $Apk; exit 2 }
    Check 'apk size < 5 MB' ((Get-Item $Apk).Length -lt 5MB) ("$((Get-Item $Apk).Length) bytes")
    $instOut = AdbOut @('-s', $Serial, 'install', '-r', $Apk)
    Check 'adb install -r' ($instOut -match 'Success') (($instOut -split "`n")[-1])
    if ($instOut -notmatch 'Success') { exit 2 }
}

# ---- (3) exercise the shared private-file helper (G25.1: save-then-write) --
# The phone's own settings are saved first; ALL settings-changing work below
# runs inside try/finally so the restore happens even on failure or Ctrl+C.
# V3: the fixed backup path is NEVER deleted at startup. An outstanding
# backup left by a previous run is PRESERVED across runs - it is the only
# production settings copy and a retry must not erase it. When one is
# outstanding the new save is skipped (it would overwrite the production
# copy with the phone's current - possibly test - settings) and the
# outstanding file is this run's restore source.
$settingsBackup = Join-Path $env:TEMP 'xpx-aidock-prev-settings.xml'
$backupPath = $settingsBackup
$outstandingBackup = $false
if (Test-Path -LiteralPath $settingsBackup) {
    $existingText = ''
    try { $existingText = Get-Content -Raw -Encoding UTF8 $settingsBackup } catch {}
    if (Test-RestorableSettingsXml $existingText) {
        $outstandingBackup = $true
        Write-Host "outstanding settings backup preserved across runs: $settingsBackup"
    }
}
try {
Write-Host "pushing settings via Push-DockSettings.ps1 (save-then-write; values not logged)..."
$pushArgs = @('-Serial', $Serial, '-Adb', $Adb, '-ServerAddress', '', '-Port', "$Port",
    '-Token', $script:Pairing, '-Pin', $Pin, '-CertPath', $lanCfg.cert)
if (-not $outstandingBackup) { $pushArgs += @('-SavePrevious', $settingsBackup) }
& (Join-Path $PSScriptRoot 'Push-DockSettings.ps1') @pushArgs
if ($LASTEXITCODE -ne 0) {
    # R3.1: the helper refused (failed/INVALID backup or refused push) - NO
    # test settings were written and the phone is untouched. Fail loudly.
    Check 'settings pushed via helper' $false `
        "exit=$LASTEXITCODE - backup failed/invalid, no test settings written"
    exit 2
}
Check 'settings pushed via helper' $true `
    $(if ($outstandingBackup) { 'exit=0 (push; outstanding backup kept)' } else { 'exit=0 (save-then-write)' })

# ---- (4) clock calibration -------------------------------------------------
$clock = Get-PhoneClockOffset
Write-Host ("pc/phone clock offset: {0:N2}s +/- {1:N2}s ({2} samples)" -f `
    $clock.Offset, $clock.Uncertainty, $clock.Samples)

# ---- (5) launch the app (am start -W) --------------------------------------
$launchOut = AdbOut @('-s', $Serial, 'shell', 'am', 'start', '-W', '-c', 'HOME',
    '-n', 'dev.xperia.aidock/.ui.HomeActivity')
Check 'HomeActivity launched (am start -W)' ($launchOut -match 'Status:\s*ok|Complete') `
    (($launchOut -split "`n")[0])
Start-Sleep -Seconds 3

# ---- (6) demo phase --------------------------------------------------------
Write-Host "=== demo phase ==="
$null = AdbOut @('-s', $Serial, 'logcat', '-c')

$demoCfgPath = Join-Path $RepoRoot 'runtime\evidence\test-dock-demo.json'
$emptyCfgPath = Join-Path $RepoRoot 'runtime\evidence\test-dock-empty.json'
$emptyStore = Join-Path $RepoRoot 'runtime\evidence\test-dock-empty.db'
$null = New-Item -ItemType Directory -Force -Path (Split-Path -Parent $demoCfgPath)
Write-JsonNoBom $demoCfgPath @{
    port = $Port; pairingToken = $script:Pairing
    lan = @{ enabled = $true; certPath = 'certs/lan.pem'; token = $lanCfg.token }
}

$demoAgent = Start-OwnAgent @('-m', 'agent', '--demo', '--config', $demoCfgPath, '--port', "$Port") 'demo'
Check 'demo agent started (owned process)' ($null -ne (Get-Process -Id $demoAgent.Pid -ErrorAction SilentlyContinue)) `
    ("pid=$($demoAgent.Pid) port=$Port")
Check 'agent listening' (Wait-Listener $Port) ("http://127.0.0.1:$Port")

# V5: arm the cert pin BEFORE any bearer-bearing probe (the loopback and LAN
# listeners serve the same provisioned pair; the agent generates it at
# startup - reading it any earlier races the generator).
$certReady = Wait-ForLanCert $lanCfg.cert
$pinned = if ($certReady) { Load-LanPin $lanCfg.cert } else { $false }
Check 'LAN cert pinning armed' $pinned `
    $(if ($certReady) { $lanCfg.cert } else { "$($lanCfg.cert) never appeared (waited 20 s)" })

$null = AdbOut @('-s', $Serial, 'reverse', "tcp:$Port", "tcp:$Port")
$listOut = AdbOut @('-s', $Serial, 'reverse', '--list')
Check 'adb reverse applied' ($listOut -match "tcp:$Port tcp:$Port") (($listOut -replace "`n", ' ').Trim())

# loopback 401/200 (the phone's path via adb reverse)
$r = Invoke-Probe "http://127.0.0.1:$Port/v1/snapshot" ''
Check 'loopback snapshot 401 without credential' ($r.Status -eq 401) $r.Label
$r = Invoke-Probe "http://127.0.0.1:$Port/v1/snapshot" $script:Pairing
Check 'loopback snapshot 200 with credential' ($r.Status -eq 200) $r.Label

# LAN over the pinned HTTPS listener (loopback alone is not sufficient).
# Each candidate PC address is tried until one yields a real HTTP outcome,
# so the pinned-HTTPS 401/200 assertions measure auth, not routing.
$lanHost = $null
$lanNoAuth = $null
if ($pinned) {
    foreach ($h in (Get-LanProbeHosts)) {
        $try = Invoke-Probe "https://${h}:$Port/v1/snapshot" ''
        if ($try.Status -gt 0) { $lanHost = $h; $lanNoAuth = $try; break }
        if ($null -eq $lanNoAuth) { $lanNoAuth = $try }
    }
}
if ($lanHost) {
    Check 'LAN pinned HTTPS 401 without credential' ($lanNoAuth.Status -eq 401) `
        ("$($lanNoAuth.Label) via https://${lanHost}:$Port")
    $r = Invoke-Probe "https://${lanHost}:$Port/v1/snapshot" $lanCfg.token
    Check 'LAN pinned HTTPS 200 with credential' ($r.Status -eq 200) `
        ("$($r.Label) via https://${lanHost}:$Port")
} else {
    Check 'LAN pinned HTTPS 401 without credential' $false `
        $(if ($lanNoAuth) { $lanNoAuth.Label } else { 'skipped: LAN cert pinning not armed' })
    Check 'LAN pinned HTTPS 200 with credential' $false `
        $(if ($lanNoAuth) { $lanNoAuth.Label } else { 'skipped: LAN cert pinning not armed' })
}

$null = Screenshot 'home-demo.png'

# app liveness BEFORE the event window: the phone app's SSE attach lands in
# the agent log as `GET /v1/events ... 200`. The app's reconnect backoff is
# up to 30 s; allow up to 60 s. With no live app no banner markers can
# exist, so that failure is reported as connectivity, never as a
# correlation miss.
$appLive = $false
$liveDeadline = (Get-Date).AddSeconds(60)
while ((Get-Date) -lt $liveDeadline -and -not $appLive) {
    foreach ($f in @($demoAgent.ErrLog, $demoAgent.OutLog)) {
        if ((Test-Path -LiteralPath $f) -and
            ((Get-Content -Raw -Encoding UTF8 $f) -match '/v1/events[^\r\n]*" 200 ')) {
            $appLive = $true
            break
        }
    }
    if (-not $appLive) { Start-Sleep -Milliseconds 500 }
}
Check 'app connected live (SSE)' $appLive `
    $(if ($appLive) { 'GET /v1/events 200 in agent log' } else { 'app never connected live' })

# live events only: the demo scenario SEEDS historical notifications at
# startup and those never produce banner/sound markers (historical =
# silent). Everything in the first poll is that seeded history (baseline)
# and is ignored; only ids appearing after it are live. Collecting keeps
# going until the deadline (never stops at 2): the live cycle emits waiting
# then finished with distinct ids, one marker pair each.
$events = @()
$baseline = @{}
$bannerShot = $false
if ($appLive) {
    $firstSnap = Get-Snapshot
    if ($firstSnap -and $firstSnap.notifications) {
        foreach ($n in $firstSnap.notifications) { $baseline[[string]$n.id] = $true }
    }
    $deadline = (Get-Date).AddSeconds($RunSeconds)
    while ((Get-Date) -lt $deadline) {
        $snap = Get-Snapshot
        if ($snap -and ($null -ne $snap.PSObject.Properties['notifications']) -and $snap.notifications) {
            foreach ($n in $snap.notifications) {
                $id = [string]$n.id
                if ((-not $id) -or $baseline.ContainsKey($id)) { continue }
                if ($events | Where-Object { $_.Id -eq $id }) { continue }
                $occ = $null
                try { $occ = [DateTimeOffset]::Parse([string]$n.occurredAt).ToUnixTimeMilliseconds() / 1000.0 } catch { }
                $events += @{
                    Id = $id
                    OccurredPc = $occ
                    SeenPc = ([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() / 1000.0)
                }
            }
        }
        # marker poll every ~500 ms: seeded ids are silent, so the first
        # marker outside the baseline is a live banner -> capture the PNG
        # on that hit, inside the banner's ~8 s visibility
        if (-not $bannerShot) {
            foreach ($mk in (Get-LogcatMarkers)) {
                if ($baseline.ContainsKey([string]$mk.Id)) { continue }
                $null = Screenshot 'notification-banner.png'
                $bannerShot = $true
                break
            }
        }
        Start-Sleep -Milliseconds 500
    }
}

$markers = Get-EventMarkers (@($events | ForEach-Object { $_.Id }))
$correlated = 0
foreach ($ev in $events) {
    $m = $markers[$ev.Id]
    if ((-not $m) -or ($null -eq $m.BannerTs)) { continue }
    $correlated++
    $base = if ($null -ne $ev.OccurredPc) { $ev.OccurredPc } else { $ev.SeenPc }
    $bannerDelta = ($m.BannerTs - $clock.Offset) - $base
    Write-Host ("event {0}: banner {1:N2}s after agent event (offset {2:N2}s +/- {3:N2}s)" -f `
        $ev.Id, $bannerDelta, $clock.Offset, $clock.Uncertainty)
    Check ("event {0} banner within 3 s" -f $ev.Id) `
        (($bannerDelta -ge -$clock.Uncertainty) -and ($bannerDelta -le 3.0)) ("delta={0:N2}s" -f $bannerDelta)
    if ($null -ne $m.SoundTs) {
        $soundDelta = ($m.SoundTs - $clock.Offset) - $base
        Check ("event {0} sound within 3 s" -f $ev.Id) `
            (($soundDelta -ge -$clock.Uncertainty) -and ($soundDelta -le 3.0)) ("delta={0:N2}s" -f $soundDelta)
    } else {
        # sound marker recorded as sound evidence only; audibility is the
        # operator's call below
        Write-Host ("event {0}: no sound dispatch marker (sound evidence absent)" -f $ev.Id)
    }
}
if ($appLive) {
    Check 'gate: no matching event' ($correlated -ge 2) `
        ("$correlated of " + [math]::Max($events.Count, 0) + " events correlated with banner/sound markers")
}

# banner capture fallback (the live-marker capture already fired inside the
# event window; with no marker it falls back to the end of the window)
if (-not $bannerShot) { $null = Screenshot 'notification-banner.png' }

# clean 30 s jank window (gate finding 11): NOT one screencap / input / adb
# shell call during the window. Screenshot churn inflates gfxinfo jank
# (run 3: 8.94% under churn vs 1.59-4.42% in clean runs), so the captures sit
# before (home-demo, banner) and after (detail) the window while the tiles
# stay on screen and animated throughout.
Write-Host "clean jank window: 30 s without device traffic (captures are outside it)..."
$null = AdbOut @('-s', $Serial, 'shell', 'dumpsys', 'gfxinfo', 'dev.xperia.aidock', 'reset')
Start-Sleep -Seconds 30
$gfx = AdbOut @('-s', $Serial, 'shell', 'dumpsys', 'gfxinfo', 'dev.xperia.aidock')
$frames = -1
$jankyPct = [double]::NaN
if ($gfx -match 'Total frames rendered:\s*(\d+)') { $frames = [int]$Matches[1] }
if ($gfx -match 'Janky frames:\s*\d+\s*\(([\d.]+)%\)') { $jankyPct = [double]$Matches[1] }
$jankNan = ($gfx -match '(?i)\bnan\b') -or [double]::IsNaN($jankyPct)
Check 'gfxinfo janky frames < 5%' ((-not $jankNan) -and ($jankyPct -ge 0) -and ($jankyPct -lt 5.0)) `
    ("$jankyPct% of $frames frames")
Check 'gate: nan jank' (-not $jankNan) ("jank percent: $jankyPct")
Check 'gate: zero rendered frames' ($frames -gt 0) ("total frames rendered: $frames")

# banner tap -> detail (kept after the jank window: input + screencap stay
# out of the measurement)
$bannerPng = Join-Path $ScreenDir 'notification-banner.png'
$w = Get-PngWidth $bannerPng
if ($w -gt 0) {
    $null = AdbOut @('-s', $Serial, 'shell', 'input', 'tap', "$([int]($w / 2))", '48')
    Start-Sleep -Seconds 2
}
$null = Screenshot 'detail.png'

# sound confirmed audibly (the dispatch marker is only one end of the proof)
if ($NonInteractive) {
    Check 'sound audible (operator)' $false 'unconfirmed (non-interactive; re-run interactively)'
} else {
    $answer = Read-Host 'Did the phone emit the notification sound? [y/n]'
    Check 'sound audible (operator)' ($answer -match '^(y|yes)$') "operator answer recorded (value withheld)"
}

Stop-OwnAgents

# ---- (7) offline phase -----------------------------------------------------
Write-Host "=== offline phase ==="
$null = AdbOut @('-s', $Serial, 'reverse', '--remove', "tcp:$Port")
$goneList = AdbOut @('-s', $Serial, 'reverse', '--list')
Check 'reverse removed for offline phase' ($goneList -notmatch [regex]::Escape("tcp:$Port tcp:$Port")) ''
Start-Sleep -Seconds 3
$null = Screenshot 'offline.png'

# ---- (8) empty phase -------------------------------------------------------
Write-Host "=== empty phase ==="
if (Test-Path -LiteralPath $emptyStore) { Remove-Item -LiteralPath $emptyStore -Force -ErrorAction SilentlyContinue }
Write-JsonNoBom $emptyCfgPath @{
    port = $Port; pairingToken = $script:Pairing
    providers = @{ claude = @{ enabled = $false }; codex = @{ enabled = $false } }
    paths = @{ store = 'runtime/evidence/test-dock-empty.db' }
    lan = @{ enabled = $true; certPath = 'certs/lan.pem'; token = $lanCfg.token }
}

$emptyAgent = Start-OwnAgent @('-m', 'agent', '--config', $emptyCfgPath, '--port', "$Port") 'empty'
Check 'empty agent started (owned process)' ($null -ne (Get-Process -Id $emptyAgent.Pid -ErrorAction SilentlyContinue)) `
    ("pid=$($emptyAgent.Pid)")
Check 'empty agent listening' (Wait-Listener $Port) ("http://127.0.0.1:$Port")
$null = AdbOut @('-s', $Serial, 'reverse', "tcp:$Port", "tcp:$Port")
Start-Sleep -Seconds 3
$null = Screenshot 'empty.png'
$emptySnap = Get-Snapshot
# shape (verified against the agent): the snapshot ALWAYS carries
# `notifications`, empty scene included. PS treats an empty array as
# falsy, so the property must be counted, never tested for truth.
$emptyCount = -1
if ($emptySnap -and ($null -ne $emptySnap.PSObject.Properties['notifications'])) {
    $emptyCount = if ($null -eq $emptySnap.notifications) { 0 } else { @($emptySnap.notifications).Count }
}
Check 'empty phase snapshot has no notifications' ($emptyCount -eq 0) ("notifications=$emptyCount")
Stop-OwnAgents

# ---- (9) real-agent phase + reverse recovery drill -------------------------
Write-Host "=== real-agent phase ==="
$realAgent = Start-OwnAgent @('-m', 'agent', '--port', "$Port") 'real'
Check 'real agent started (owned process)' ($null -ne (Get-Process -Id $realAgent.Pid -ErrorAction SilentlyContinue)) `
    ("pid=$($realAgent.Pid)")
Check 'real agent listening' (Wait-Listener $Port) ("http://127.0.0.1:$Port")
$null = AdbOut @('-s', $Serial, 'reverse', "tcp:$Port", "tcp:$Port")
$r = Invoke-Probe "http://127.0.0.1:$Port/v1/snapshot" $script:Pairing
Check 'real agent loopback snapshot 200 with credential' ($r.Status -eq 200) $r.Label
if ($lanCfg.enabled) {
    if ($lanHost) {
        $r = Invoke-Probe "https://${lanHost}:$Port/v1/snapshot" ''
        Check 'real agent LAN pinned HTTPS 401 without credential' ($r.Status -eq 401) `
            ("$($r.Label) via https://${lanHost}:$Port")
        $r = Invoke-Probe "https://${lanHost}:$Port/v1/snapshot" $lanCfg.token
        Check 'real agent LAN pinned HTTPS 200 with credential' ($r.Status -eq 200) `
            ("$($r.Label) via https://${lanHost}:$Port")
    } else {
        Check 'real agent LAN pinned HTTPS 401 without credential' $false `
            $(if ($lanNoAuth) { $lanNoAuth.Label } else { 'skipped: LAN cert pinning not armed' })
        Check 'real agent LAN pinned HTTPS 200 with credential' $false `
            $(if ($lanNoAuth) { $lanNoAuth.Label } else { 'skipped: LAN cert pinning not armed' })
    }
}
$null = Screenshot 'real-agent.png'

# reverse recovery: serial-targeted reconnect, mapping must really drop, then
# be re-applied. Fast path: the REAL AGENT's USB maintainer re-applies (HEAD
# disables that maintainer in --demo, which is why this drill lives in the
# real phase). Fallback: this device's transport can wedge >90 s after
# reconnect, so if the recovery is not complete within 90 s the harness runs
# adb kill-server / adb start-server and retries the reverse + verify. The
# path used (fast path vs kill-server fallback) is always reported.
Write-Host "reverse recovery drill: adb -s $Serial reconnect..."
$null = AdbOut @('-s', $Serial, 'reconnect')
$recoveryPath = 'fast path'
$deviceBack = $false
$goneAfterReconnect = $false
$reapplied = $false
$reapplyLine = ''
# -SimulateKillServerFallback (test-only): zero the fast-path window so the
# kill-server fallback below is exercised deterministically.
$deadline = if ($SimulateKillServerFallback) { Get-Date } else { (Get-Date).AddSeconds(90) }
while ((Get-Date) -lt $deadline -and -not $reapplied) {
    Start-Sleep -Seconds 3
    if (-not $deviceBack) {
        # the transport re-enumerates seconds later; probing earlier yields
        # `error: device '<serial>' not found` and bogus gone/reapply results
        if ((AdbOut @('-s', $Serial, 'get-state')).Trim() -eq 'device') { $deviceBack = $true } else { continue }
    }
    if (-not $goneAfterReconnect) {
        $goneAfterReconnect = ((AdbOut @('-s', $Serial, 'reverse', '--list')) -notmatch [regex]::Escape("tcp:$Port tcp:$Port"))
    }
    $listNow = AdbOut @('-s', $Serial, 'reverse', '--list')
    $agentLog = ''
    if (Test-Path -LiteralPath $realAgent.ErrLog) { $agentLog = Get-Content -Raw -Encoding UTF8 $realAgent.ErrLog }
    $line = (($agentLog -split "`n") |
        Where-Object { $_ -match "adb reverse tcp:$Port state=\S+ -> (applied|present)" } |
        Select-Object -Last 1)
    if ($goneAfterReconnect -and ($listNow -match [regex]::Escape("tcp:$Port tcp:$Port")) -and $line) {
        $reapplied = $true
        $reapplyLine = "$line".Trim()
    }
}
if (-not $reapplied) {
    $recoveryPath = 'kill-server fallback'
    if ($SimulateKillServerFallback) {
        $recoveryPath = 'kill-server fallback (forced by -SimulateKillServerFallback)'
        Write-Host "reverse recovery: kill-server fallback forced by -SimulateKillServerFallback..."
    } else {
        Write-Host "reverse recovery: not complete within 90 s - adb kill-server / start-server fallback..."
    }
    # Detached kill+start chain (gate G2): stdio on NUL, no inherited handles,
    # so the restarted server can never pin a pipe of this harness. Back-to-
    # back (the tiny gap keeps the USB maintainer's auto-spawn window closed)
    # with a second start-server against the rebind race.
    $null = Invoke-AdbServerControl @('kill-server', 'start-server', 'start-server')
    $deviceBack = $false
    for ($i = 0; $i -lt 60 -and -not $deviceBack; $i++) {
        Start-Sleep -Seconds 1
        if ((AdbOut @('-s', $Serial, 'get-state')).Trim() -eq 'device') { $deviceBack = $true }
    }
    # a restarted server holds no reverse mappings: verify they are gone
    $goneAfterReconnect = ((AdbOut @('-s', $Serial, 'reverse', '--list')) -notmatch [regex]::Escape("tcp:$Port tcp:$Port"))
    if ($deviceBack) {
        $null = AdbOut @('-s', $Serial, 'reverse', "tcp:$Port", "tcp:$Port")
        Start-Sleep -Seconds 2
        $listNow = AdbOut @('-s', $Serial, 'reverse', '--list')
        if ($listNow -match [regex]::Escape("tcp:$Port tcp:$Port")) {
            $reapplied = $true
            $reapplyLine = "adb reverse tcp:$Port re-applied by the harness after kill-server (verified via reverse --list)"
        }
    }
}
Write-Host "reverse recovery path used: $recoveryPath"
Check 'reverse recovery: mapping gone after reconnect' $goneAfterReconnect "path=$recoveryPath"
$restoredList = AdbOut @('-s', $Serial, 'reverse', '--list')
Check 'gate: reverse recovery' ($goneAfterReconnect -and $reapplied) `
    ("path=$recoveryPath ; reapply log: $reapplyLine ; restored mapping: " + (($restoredList -replace "`n", ' ').Trim()))

# ---- (10) restore the normal paired connection -----------------------------
Write-Host "=== restore paired connection ==="
$null = AdbOut @('-s', $Serial, 'reverse', "tcp:$Port", "tcp:$Port")
$finalList = AdbOut @('-s', $Serial, 'reverse', '--list')
Check 'paired connection restored (adb reverse present)' ($finalList -match [regex]::Escape("tcp:$Port tcp:$Port")) `
    (($finalList -replace "`n", ' ').Trim())

# ---- (11) scrub harness configs (owned agents stop in the finally) --------
# The owned agents are stopped at the START of the finally block: while a
# harness agent owns the port, any 200 it sees is test traffic and the
# production listener cannot accept the relaunched phone (V3).
foreach ($f in @($demoCfgPath, $emptyCfgPath)) {
    if (Test-Path -LiteralPath $f) { Remove-Item -LiteralPath $f -Force -ErrorAction SilentlyContinue }
}
Write-Host "cleanup: harness configs removed (owned processes stop after the restore check)"

} finally {
    # G25.1/R3/V2/V3: the phone's own settings come back even on failure or
    # Ctrl+C. The restore path is entered only after the BACKUP OPERATION
    # succeeded (V2: the helper places a backup on disk only after a complete
    # parse + expected settings, so a partial pull never looks restorable).
    # Any restore failure is a hard FAIL and the backup is RETAINED (its path
    # printed). V3: the backup file is NOT deleted here - deletion happens
    # only after the final port and pairing check, and only when BOTH the
    # restored settings and the relaunched phone's production-listener
    # reconnect are verified.
    # V3: stop the owned agents FIRST - while a harness agent owns the port
    # any 200 it logs is test traffic and must never count as a production
    # reconnect; the production listener needs the port free.
    Stop-OwnAgents
    $backupPath = $settingsBackup
    $hasBackup = Test-Path -LiteralPath $backupPath
    $backupPlausible = $false
    if ($hasBackup) {
        $backupText = ''
        try { $backupText = Get-Content -Raw -Encoding UTF8 $backupPath } catch {}
        # V2: complete XML parse + expected settings - a truncated file that
        # merely contains '<map' and 'server_port' is never restorable.
        $backupPlausible = Test-RestorableSettingsXml $backupText
    }
    $restoreVerified = $false
    $prodReconnected = $false
    if ($hasBackup -and -not $backupPlausible) {
        # R3.1/V2: an invalid/partial backup can never be restored - nothing
        # from a successful backup operation is at the path.
        Check 'phone settings restored' $true 'no settings change (invalid backup refused; phone untouched)'
        Write-Host "  invalid backup probe kept at $backupPath"
    } elseif ($hasBackup) {
        & (Join-Path $PSScriptRoot 'Push-DockSettings.ps1') -Serial $Serial -Adb $Adb `
            -Restore $backupPath
        if ($LASTEXITCODE -ne 0) {
            Check 'phone settings restored' $false "restore FAILED - backup RETAINED at $backupPath"
        } else {
            # (a) restored settings verified ON THE PHONE: the bytes read
            # back must match the backup.
            $phoneRead = (AdbOut @('-s', $Serial, 'shell',
                "run-as dev.xperia.aidock sh -c 'cat shared_prefs/aidock_settings.xml'")) -join "`n"
            $wantRead = ''
            try { $wantRead = Get-Content -Raw -Encoding UTF8 $backupPath } catch {}
            $phoneNorm = (($phoneRead -replace "`r", '').Trim())
            $wantNorm = (($wantRead -replace "`r", '').Trim())
            $restoreVerified = ($phoneNorm -ne '') -and ($phoneNorm -eq $wantNorm)
            # (b) the relaunched phone must reconnect to the PRODUCTION
            # listener - Confirm-AppReloadAndReconnect watches ONLY the
            # production agent logs (harness-owned agent traffic ignored).
            $prodReconnected = Confirm-AppReloadAndReconnect
            if ($restoreVerified -and $prodReconnected) {
                Check 'phone settings restored' $true `
                    'restore verified: settings match the backup and the app reconnected to the production agent'
            } elseif (-not $restoreVerified) {
                Check 'phone settings restored' $false `
                    "restore written but the phone settings do not match the backup - backup RETAINED at $backupPath"
            } else {
                Check 'phone settings restored' $false `
                    "restore written but the app did not reconnect - backup RETAINED at $backupPath"
            }
        }
    } else {
        Check 'phone settings restored' $true 'nothing saved to restore (fresh phone state kept)'
    }
}

# ---- (11b) cleanup: own processes only ------------------------------------
Stop-OwnAgents
Write-Host "cleanup: stopped only harness-owned processes"

# ---- (12) phone end state: port + token hash only (token never printed) ----
$finalXml = (AdbOut @('-s', $Serial, 'shell',
    "run-as dev.xperia.aidock sh -c 'cat shared_prefs/aidock_settings.xml'")) -join "`n"
$phonePort = 0
if ($finalXml -match 'name="server_port"\s+value="(\d+)"') { $phonePort = [int]$Matches[1] }
$phoneTok = ''
if ($finalXml -match '<string name="token">([^<]*)</string>') { $phoneTok = $Matches[1] }
$sha256 = [System.Security.Cryptography.SHA256]::Create()
$phoneHash = (($sha256.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($phoneTok)) |
    ForEach-Object { $_.ToString('x2') }) -join '')
$cfgHash = (($sha256.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($script:Pairing)) |
    ForEach-Object { $_.ToString('x2') }) -join '')
$sha256.Dispose()
$portOk = ($phonePort -eq 8765)
$tokenOk = ($phoneTok -ne '') -and ($phoneHash -eq $cfgHash)
$endMsg = if ($portOk -and $tokenOk) {
    "phone ends on port 8765, token matches config (sha256 ok)"
} else {
    "phone ends on port $phonePort (want 8765), token sha256 match=$tokenOk"
}
Check 'phone end state (G25)' ($portOk -and $tokenOk) $endMsg

# ---- (12b) V3: retire the backup ONLY in the verified branch ---------------
# Deletion happens AFTER the final port and pairing check above, never
# before, and only when BOTH the restored settings and the relaunched
# phone's connection to the PRODUCTION listener were verified. Anything
# less keeps the outstanding backup - it survives into the next run.
if ((Test-Path -LiteralPath $backupPath) -and
    $restoreVerified -and $prodReconnected -and $portOk -and $tokenOk) {
    Remove-Item -LiteralPath $backupPath -Force -ErrorAction SilentlyContinue
    Check 'settings backup retired' $true `
        'restore + production reconnect verified after the port/pairing check'
} elseif (Test-Path -LiteralPath $backupPath) {
    Write-Host "  settings backup RETAINED at $backupPath (not fully verified; it survives into the next run)"
}

# ---- (13) gates + summary --------------------------------------------------
$missing = @($ExpectedCaptures | Where-Object { $captures -notcontains $_ })
Check 'gate: missing capture' ($missing.Count -eq 0) ("missing: " + ($(if ($missing.Count) { $missing -join ', ' } else { 'none' })))

$failed = @($checks | Where-Object { $_.Status -eq 'FAIL' })
Write-Host ''
Write-Host ("Test-Dock: {0}/{1} checks passed" -f ($checks.Count - $failed.Count), $checks.Count)
if ($failed) { $failed | ForEach-Object { Write-Host ("  FAIL {0}: {1}" -f $_.Name, $_.Detail) } }
if ($failed.Count -eq 0) { exit 0 }
exit 1
