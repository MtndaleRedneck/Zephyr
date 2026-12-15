# Zephyr VLC Remote helper runtime tests on a real Windows machine (CI runner).
# Exercises: the elevated firewall/URL-ACL setup, the BingeMote pairing migration,
# the pairing flow, token auth, every input endpoint, the volume endpoints, and UDP
# discovery identity. Ports are Zephyr's own (8491/8493); BingeMote's are never touched.
$ErrorActionPreference = 'Stop'
$exe = "windows/ZephyrVlcRemote/out/ZephyrVlcRemote.exe"
if (-not (Test-Path $exe)) { throw "helper exe missing at $exe" }

# Assertions are counted: a run that exercised nothing must FAIL, never pass.
$script:assertCount = 0
# Job logs are PUBLIC. Nothing that can carry a token, password, DPAPI blob or config content may reach them.
# Redact-Text: last-line defense for free text (helper.log lines, errors): masks DPAPI blobs, long hex/base64-ish runs
# and the value of any token/password-like JSON field (escaped quotes included).
function Redact-Text([string]$t) {
    if ($null -eq $t) { return '' }
    $t = $t -replace '"(?<k>[^"\\]*(?:token|password|secret)[^"\\]*)"\s*:\s*"(?:\\.|[^"\\])*"', '"${k}":"<redacted>"'
    $t = $t -replace 'dpapi:[A-Za-z0-9+/=_\\.-]+', 'dpapi:<redacted>'
    $t = $t -replace '\b[0-9A-Fa-f]{32,}\b', '<hex-redacted>'
    return $t
}
function Redact-Config([string]$t) { return (Redact-Text $t) }
# Safe-Body: public logs get status-level facts only: the key NAMES, booleans/numbers for a few flags, and the length of
# every string value. No response string value is ever printed.
function Safe-Body($body) {
    if ($null -eq $body) { return '<no body>' }
    try {
        $j = $body | ConvertFrom-Json -ErrorAction Stop
        if ($j -is [System.Array]) { return "<json array of $($j.Count)>" }
        $flags = @('ok','configured','vlcPending','atRoot')
        $nums = @('code','position','length')
        $parts = foreach ($pr in $j.PSObject.Properties) {
            if (($flags -contains $pr.Name) -and ($pr.Value -is [bool])) { "$($pr.Name)=$($pr.Value)" }
            elseif (($nums -contains $pr.Name) -and ($pr.Value -is [ValueType])) { "$($pr.Name)=$($pr.Value)" }
            else { "$($pr.Name):$((("$($pr.Value)").Length))ch" }
        }
        return '{' + ($parts -join ', ') + '}'
    } catch {
        return "<non-JSON body: $(([string]$body).Length) chars>"
    }
}
# Show-Log: helper.log text is never printed to the public log. Only counts of known literal message categories.
function Show-Log([string]$path, [int]$tail) {
    if (-not (Test-Path $path)) { return }
    $lines = @(if ($tail -gt 0) { Get-Content $path -Tail $tail } else { Get-Content $path })
    $cats = [ordered]@{ 'started' = 'Started\.'; 'wrong-code' = 'Wrong pairing code entered'; 'locked' = 'Pairing locked'; 'code-created' = 'Pairing code created for'; 'firewall-preflight' = 'needs its own firewall setup first'; 'listener-not-started' = 'secure listener not started'; 'listener-stopped' = 'secure listener stopped'; 'could-not-listen' = 'Could not start listening'; 'handshake-timeout' = 'handshake timeout'; 'connect-timeout' = 'connect timeout'; 'handshake-failed' = 'handshake failed'; 'different-key' = 'presented a different key'; 'marker-unusable' = 'identity marker not usable' }
    $out = foreach ($k in $cats.Keys) { "$k=$(@($lines | Where-Object { $_ -match $cats[$k] }).Count)" }
    Write-Host "helper.log: $($lines.Count) lines read; known-message counts: $($out -join ', '); line text withheld from the public log"
}
# Secure mode is HTTPS only (no plaintext fallback). Every request to the helper goes over HTTPS to 127.0.0.1:8493 and accepts ONLY the certificate whose
# thumbprint is the helper's own stored identity (CN=Zephyr VLC Remote, created by the elevated setup): a pin, not "skip validation". No answer at all
# (connect or TLS failure, including a pin mismatch) THROWS, like Invoke-WebRequest did, so it can never satisfy an assertion. Headers (token, Origin, Host)
# and the form-encoded string body are sent exactly as before; the helper's status and body are returned unchanged.
$pinSrc = @(
  'using System; using System.Collections.Generic; using System.Net.Http; using System.Text;',
  'public static class ZephyrVlcPin {',
  '  public static string Thumb = "";',
  '  public static string[] Send(string method, string url, string[] names, string[] values, string body, int timeoutSec) {',
  '    var h = new HttpClientHandler();',
  '    h.ServerCertificateCustomValidationCallback = (m, c, ch, e) => c != null && Thumb.Length > 0 && string.Equals(c.Thumbprint, Thumb, StringComparison.OrdinalIgnoreCase);',
  '    using (var cl = new HttpClient(h) { Timeout = TimeSpan.FromSeconds(timeoutSec) }) {',
  '      var req = new HttpRequestMessage(new HttpMethod(method), url);',
  '      if (body != null) req.Content = new StringContent(body, Encoding.UTF8, "application/x-www-form-urlencoded");',
  '      for (int i = 0; i < names.Length; i++) {',
  '        if (string.Equals(names[i], "Host", StringComparison.OrdinalIgnoreCase)) req.Headers.Host = values[i];',
  '        else req.Headers.TryAddWithoutValidation(names[i], values[i]);',
  '      }',
  '      using (var res = cl.SendAsync(req).GetAwaiter().GetResult()) {',
  '        return new[] { ((int)res.StatusCode).ToString(), res.Content.ReadAsStringAsync().GetAwaiter().GetResult() };',
  '      }',
  '    }',
  '  }',
  '}') -join "`n"
if (-not ('ZephyrVlcPin' -as [type])) { Add-Type -TypeDefinition $pinSrc }
function Invoke-HelperTls([string]$method, [string]$path, $headers, $body, [int]$timeoutSec = 10) {
    $ids = @(Get-ChildItem Cert:\LocalMachine\My | Where-Object { $_.Subject -eq 'CN=Zephyr VLC Remote' })
    if ($ids.Count -ne 1) { throw "expected exactly one Zephyr VLC Remote identity in the machine store, found $($ids.Count)" }
    [ZephyrVlcPin]::Thumb = $ids[0].Thumbprint
    $names = @(); $vals = @()
    foreach ($k in $headers.Keys) { $names += [string]$k; $vals += [string]$headers[$k] }
    $r = [ZephyrVlcPin]::Send($method, "https://127.0.0.1:8493$path", [string[]]$names, [string[]]$vals, $body, $timeoutSec)
    return @{ code = [int]$r[0]; body = $r[1] }
}
function Invoke-Helper($path, $body, $token, [int]$timeoutSec = 10) {
    $headers = @{}
    if ($token) { $headers['X-Zephyr-VLC-Remote-Token'] = $token }
    return (Invoke-HelperTls 'POST' $path $headers $body $timeoutSec)
}
function Assert($cond, $msg) { $script:assertCount++; if (-not $cond) { throw "ASSERT FAILED: $msg" } ; Write-Host "ok ($script:assertCount): $msg" }

# Reads the LIVE config.json past a transient lock: the helper saves atomically (temp file,
# then File.Replace) and the rotation pass it kicks after a pair/adopt can persist on its
# background thread the moment after a response, so a plain Get-Content (FileShare.Read) can
# land in the replace window. Bounded at ~5 s and requires COMPLETE parseable JSON - no
# shared-mode read, so a torn/partial read is never accepted. Preserves whatever assertion
# the caller runs on the returned text.
function Read-ConfigJson([string]$path) {
    for ($i = 0; ; $i++) {
        try {
            $text = Get-Content $path -Raw -ErrorAction Stop
            $null = $text | ConvertFrom-Json -ErrorAction Stop
            return $text
        } catch {
            if ($i -ge 24) { throw }
            Start-Sleep -Milliseconds 200
        }
    }
}

# CI-ONLY cleanup (never product behavior): kill every helper copy by NAME, then VERIFY
# none remains. A stale-PID kill would leave the old instance holding the single-instance
# mutex and answering on 8493 while the "restarted" copy silently exits.
function Stop-HelperVerified {
    Get-Process ZephyrVlcRemote -ErrorAction SilentlyContinue | Stop-Process -Force
    foreach ($i in 1..20) {
        if (-not (Get-Process ZephyrVlcRemote -ErrorAction SilentlyContinue)) { return }
        Start-Sleep -Milliseconds 250
    }
    Get-Process | Where-Object { $_.ProcessName -like '*Zephyr*' } | ForEach-Object { Write-Host "leftover: $($_.ProcessName) pid=$($_.Id)" }
    throw "a helper process survived the kill"
}

# Wait until 8493 answers AND prove the serving process is the just-started copy:
# exactly one helper process exists and it is the expected PID. (http.sys listens in the
# kernel, so the TCP connection's OwningProcess is System - identity is proven by
# exclusivity + the started PID, not by the socket table.)
function Wait-HelperListening([int]$pidToServe, [string]$what) {
    foreach ($i in 1..40) {
        try { $c = New-Object Net.Sockets.TcpClient; $c.Connect('127.0.0.1', 8493); $c.Close()
            $procs = @(Get-Process ZephyrVlcRemote -ErrorAction SilentlyContinue)
            if ($procs.Count -eq 1 -and ($pidToServe -le 0 -or $procs[0].Id -eq $pidToServe)) { return }
        } catch { }
        Start-Sleep -Milliseconds 500
    }
    Get-Process | Where-Object { $_.ProcessName -like '*Zephyr*' } | ForEach-Object { Write-Host "process: $($_.ProcessName) pid=$($_.Id) path=$($_.Path)" }
    # Forensics: the shape gate compares the RUNNING copy's image path against the
    # rule's stored program string. Dump both so a mismatch is visible, not guessed.
    Write-Host "== firewall rule dump (Zephyr VLC Remote) =="
    netsh advfirewall firewall show rule name="Zephyr VLC Remote" verbose | Select-String -Pattern 'Rule Name|Enabled|Direction|Profiles|Action|Protocol|LocalPort|RemoteIP|Program'
    $logf = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\helper.log'
    if (Test-Path $logf) { Write-Host "== helper.log tail =="; Show-Log $logf 60 }
    throw $what
}

# Round-6 rule shape: TCP is program=System (http.sys owns the listener) + Private +
# LocalSubnet; UDP discovery is program-scoped to the exe + Private + LocalSubnet; the
# listen permission names the installing user's SID, not Everyone.
function Assert-HelperFirewallRules([string]$exePath) {
    # Rules are read back by their real unique Name/DisplayName (Get-NetFirewallRule), not netsh display text.
    . (Join-Path $PSScriptRoot 'zephyr_fw_assert.ps1')
    # The rule stores the exe's FULL path; a relative argument can never match.
    $exePath = (Resolve-Path $exePath).Path
    try {
        Assert-ZRule 'Zephyr VLC Remote 8493 TCP (Private)' 'Private' 'TCP' '8493' 'LocalSubnet' 'System' | Out-Null
        Assert-ZRule 'Zephyr VLC Remote 8493 TCP (Public)' 'Public' 'TCP' '8493' 'LocalSubnet4' 'System' | Out-Null
        Assert-ZRule 'Zephyr VLC Remote 8491 UDP (Private)' 'Private' 'UDP' '8491' 'LocalSubnet' $exePath | Out-Null
        Assert-ZRule 'Zephyr VLC Remote 8491 UDP (Public)' 'Public' 'UDP' '8491' 'LocalSubnet4' $exePath | Out-Null
        $ok = $true
    } catch { Write-Host "rule shape check failed: $($_.Exception.Message)"; $ok = $false }
    Assert $ok "the four journaled-shape rules (TCP System 8493, UDP exe 8491; Private+LocalSubnet and Public+LocalSubnet4) read back by unique Name"
    $acl = netsh http show urlacl | Out-String
    Assert ($acl -match 'https://\+:8493/') "the https listen permission exists on 8493"
    $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    # netsh stores well-known accounts as SDDL aliases (a RID-500 local admin comes
    # back as "LA", Everyone as "WD"), so compare PARSED security descriptors, not
    # the raw SID string.
    $block = ($acl -split "\r?\n\r?\n" | Where-Object { $_ -match 'https://\+:8493/' } | Select-Object -First 1)
    $sddlMatch = [regex]::Match($block, 'SDDL:\s*(\S+)')
    $actual = if ($sddlMatch.Success) { (New-Object System.Security.AccessControl.RawSecurityDescriptor($sddlMatch.Groups[1].Value)).GetSddlForm('All') } else { '' }
    $expected = (New-Object System.Security.AccessControl.RawSecurityDescriptor("D:(A;;GX;;;$sid)")).GetSddlForm('All')
    if ($actual -ne $expected) {
        Write-Host "8493 reservation block:"; Write-Host $block
        Write-Host "expected SDDL: $expected (user SID $sid)"
    }
    Assert ($actual -eq $expected) "the listen permission names the installing user's SID, not Everyone"
    Assert ($block -notmatch 'S-1-1-0|WD\)') "the 8493 listen permission is not Everyone"
}
function Invoke-HelperGet($path, $token, [int]$timeoutSec = 10) {
    $headers = @{}
    if ($token) { $headers['X-Zephyr-VLC-Remote-Token'] = $token }
    return (Invoke-HelperTls 'GET' $path $headers $null $timeoutSec)
}


# Real protocol, from the helper source: a freshly started helper holds the display as Unknown until Windows
# delivers a display-state notification, and /screen-state is READ-ONLY (it cannot wake anything). A discrete press
# while the display is not On (here: /movies/play) is consumed as a wake tap: the helper calls WakeDisplay and
# answers {"ok":true,"woke":true} BEFORE it parses the request, so no VLC is launched and a repeat cannot
# duplicate a launch. The phone's behavior is to tap again. Play-Movie does the same, bounded: it re-sends only
# when the answer is woke:true, between taps it watches /screen-state for dark:false for a bounded time, and it
# stops after 5 taps (the last one only after the final watch) or the 55 s watch deadline. If the last answer is still woke:true it THROWS that the display never reported On (no later VLC assert has to explain it). Worst case: the 55 s watch deadline plus one in-flight 20 s play request and one 3 s state read, about 80 s. The 20 s request budget leaves room for a cold launch
# inside the helper's bounded lane plus the launch/write exclusion a background password rotation can hold; the play answer itself stays the helper's own verdict.
function Play-Movie([string]$body, $token, [string]$what) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $r = $null; $dark = 'not read'
    foreach ($attempt in 1..5) {
        $r = Invoke-Helper '/movies/play' $body $token 20
        if ($r.body -notmatch '"woke"\s*:\s*true') { if ($attempt -gt 1) { Write-Host "play ($what) launched on tap $attempt after $([int]$sw.Elapsed.TotalSeconds)s" }; return $r }
        if ($attempt -eq 5) { break }
        $dark = 'unreadable'
        $wait = [Diagnostics.Stopwatch]::StartNew()
        while ($wait.Elapsed.TotalSeconds -lt 15 -and $sw.Elapsed.TotalSeconds -lt 55) {
            try { $g = Invoke-HelperGet '/screen-state' $token 3; if ($g.code -eq 200) { $dark = if ($g.body -match '"dark"\s*:\s*false') { 'false' } else { 'true' }; if ($dark -eq 'false') { break } } } catch { $dark = 'request failed' }
            Start-Sleep -Milliseconds 500
        }
        Write-Host "play ($what) tap $attempt consumed as a wake tap (woke:true); screen-state dark=$dark after $([int]$wait.Elapsed.TotalSeconds)s waiting; elapsed $([int]$sw.Elapsed.TotalSeconds)s"
        if ($sw.Elapsed.TotalSeconds -ge 55) { break }
    }
    if ($r.body -match '"woke"\s*:\s*true') { throw "ASSERT FAILED: play ($what) was still consumed as a wake tap after $([int]$sw.Elapsed.TotalSeconds)s; the helper never reported the display On (last screen-state dark=$dark)" }
    return $r
}

# --- Part 0: per-user install of the CLEAN build; firewall is the app's explained
# first-run elevation; the shipped exe must ignore the CI pairing hook. ---
Write-Host "== per-user install + clean-build hook proof =="
$setup = Get-ChildItem "windows/ZephyrVlcRemote/Output/ZephyrVLCRemote-PC-*.exe" | Select-Object -First 1
if (-not $setup) { throw "installer exe missing in helper/Output" }
& (Join-Path $PSScriptRoot 'assert_installer_sha.ps1') -Path $setup.FullName -Label 'helper-e2e-install' -Kind helper
& $setup.FullName /VERYSILENT /SUPPRESSMSGBOXES /NORESTART | Out-Null
if ($LASTEXITCODE -ne 0) { throw "silent install failed with exit $LASTEXITCODE" }
$installed = Join-Path $env:LOCALAPPDATA 'Programs\Zephyr VLC Remote\ZephyrVlcRemote.exe'
Assert (Test-Path $installed) "per-user silent install lands in the installing user's profile"
# The installer reopens the app after a silent install (for updates). On headless CI
# that copy sits on the explained first-run elevation prompt holding the single-instance
# mutex, so nothing else can bind 8493. Close it; the --install-firewall run below is
# exactly what a real user reaches by clicking through that prompt.
Start-Sleep -Seconds 2
Get-Process ZephyrVlcRemote -ErrorAction SilentlyContinue | Stop-Process -Force
# The installer no longer touches the firewall (it runs unelevated by design): the
# app's explained first-run elevation owns the rules.
Assert (@(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote*' -ErrorAction SilentlyContinue).Count -eq 0) "unelevated installer adds no firewall rule (the app's explained elevation owns it)"
# The elevated setup, run from the installed exe (CI runners are already admin).
# Pass the user's SID + data dir exactly as the unelevated parent does in production,
# so the listen permission is scoped to the user even if the prompt's identity differs.
# NOTE: array ArgumentList does NOT quote elements containing spaces - build one
# pre-quoted string or "Zephyr VLC Remote" arrives as three arguments.
$sid0 = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$data0 = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote'
$fw0 = Start-Process $installed -ArgumentList "--install-firewall `"$sid0`" `"$data0`"" -Wait -PassThru
if ($fw0.ExitCode -ne 0) {
    Write-Host "install-firewall exit: $($fw0.ExitCode)"
    $log0 = Join-Path $data0 'helper.log'
    if (Test-Path $log0) { Write-Host "== helper.log tail =="; Show-Log $log0 20 }
    $acl0 = netsh http show urlacl | Out-String
    $block0 = ($acl0 -split "\r?\n\r?\n" | Where-Object { $_ -match 'https://\+:8493/' } | Select-Object -First 1)
    Write-Host "8493 reservation after setup:"; Write-Host $block0
}
Assert ($fw0.ExitCode -eq 0) "installed exe's elevated firewall setup succeeds"
Assert-HelperFirewallRules $installed
# Negative hook proof on the SHIPPED build: it was published without PAIR_CODE_HOOK,
# so ZEPHYR_VLC_REMOTE_PAIR_CODE must NOT produce a working pairing.
$env:ZEPHYR_VLC_REMOTE_PAIR_CODE = '4242'
Remove-Item (Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote') -Recurse -Force -ErrorAction SilentlyContinue
Get-Process ZephyrVlcRemote -ErrorAction SilentlyContinue | Stop-Process -Force
$pClean = Start-Process $installed -PassThru
Wait-HelperListening $pClean.Id "installed clean helper did not start listening"
$rClean = Invoke-Helper '/pair' '{"code":"4242"}' $null
Assert ($rClean.code -eq 403) "the shipped build ignores the CI pairing hook (got $($rClean.code))"
Stop-HelperVerified
# Silent uninstall: app files go away, and the uninstaller's elevated cleanup removes
# our rules + the listen permission (CI is already elevated, so no prompt appears).
$unins = Join-Path $env:LOCALAPPDATA 'Programs\Zephyr VLC Remote\unins000.exe'
& $unins /VERYSILENT /NORESTART | Out-Null
Start-Sleep -Seconds 5
Assert (-not (Test-Path $installed)) "uninstaller removes the installed exe"
$leftRules = @(Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { $_.Name -like 'Zephyr-*' -and $_.DisplayName -like 'Zephyr VLC Remote*' })
Assert ($leftRules.Count -eq 0) "uninstall removes every journaled rule (read back absent; $($leftRules.Count) left)"
$aclAfter = netsh http show urlacl | Out-String
Assert ($aclAfter -notmatch 'https://\+:8493/') "uninstall removes our journaled 8493 listen permission (read back absent)"
Assert ($null -eq (Get-ScheduledTask -TaskName 'Zephyr VLC Remote Watchdog (installed)' -ErrorAction SilentlyContinue)) "uninstall leaves no journaled watchdog task"
# Harness cleanup: only the earlier-build fixtures this script planted, by exact name (never a product Zephyr-<hex> rule).
. (Join-Path $PSScriptRoot 'zephyr_fw_assert.ps1')
Remove-ZPlantedLegacyRules @('Zephyr VLC Remote','Zephyr VLC Remote Helper','Zephyr VLC Remote VLC')
netsh http delete urlacl url=http://+:8492/ | Out-Null
Write-Host "ok: per-user install, clean-build hook proof, uninstall"

# A silent install now reopens the app on purpose (an update must come back up for him),
# and the silent uninstall can miss that brand-new process. Nothing from the
# install/uninstall phase may still be running once the runtime tests start their own exe.
Stop-HelperVerified
Start-Sleep -Seconds 1

# --- Part 1: the one-time elevated setup, run as-is (CI runners are already admin) ---
Write-Host "== install-firewall =="
# The helper is a WinExe, so `&` returns immediately and $LASTEXITCODE stays empty.
$fw = Start-Process $exe -ArgumentList "--install-firewall `"$sid0`" `"$data0`"" -Wait -PassThru
$fwExit = $fw.ExitCode
Write-Host "install-firewall exit code: $fwExit"
Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote*' -ErrorAction SilentlyContinue | Format-Table Name,DisplayName,Enabled,Profile -AutoSize | Out-String | Write-Host
$aclOut = netsh http show urlacl
$aclOut | Select-String '8493'
if ($fwExit -ne 0) { throw "install-firewall failed with exit $fwExit" }
if (-not ($aclOut | Select-String 'https://\+:8493/')) { throw "URL ACL for port 8493 missing after setup" }
$jv = Get-Content (Join-Path $env:ProgramData 'ZephyrVlcRemote\lifecycle.json') -Raw | ConvertFrom-Json
Assert (@($jv.Rules).Count -ge 4) "the protected lifecycle journal lists the created rules ($(@($jv.Rules).Count))"
Assert ($jv.UrlAcl -and $jv.UrlAcl.Url -eq 'https://+:8493/') "the lifecycle journal lists the https 8493 listen permission"
# Watchdog task read-back (product COM create-only). The step can legitimately be skipped (exit 5) or fail (6) on a runner, so assert CONSISTENCY, and say which happened.
$wdTask = Get-ScheduledTask -TaskName 'Zephyr VLC Remote Watchdog (installed)' -ErrorAction SilentlyContinue
if ($jv.Watchdog) {
    Assert ($null -ne $wdTask) "the journal lists the watchdog task and it reads back from Task Scheduler"
    Assert ($jv.Watchdog.Verified -eq $true) "the journaled watchdog entry is marked verified"
    Write-Host "WATCHDOG: created and journaled (task read back)"
} else {
    Assert ($null -eq $wdTask) "no watchdog journal entry and no task (nothing unjournaled was created)"
    Write-Host "WATCHDOG: NOT created on this runner (skipped/failed by product); COM create path is NOT proven by this run"
}
Assert-HelperFirewallRules $exe

# --- Part 1b: an old install's rules + ACL + marker are MIGRATED, not trusted ---------
# Round-7 blocker 1: a name-only check (or a marker an older build wrote) kept the
# round-6 exe-scoped TCP rule and a broad Everyone ACL forever. Plant exactly that old
# state, rerun the elevated setup (what the explained first-run elevation launches),
# and require the current shape plus the 1.x helper rule gone. The stale-marker half of
# the gate (a bare-timestamp firewall.ok must not count) is reviewed in source: the
# app side is FirewallMarkerCurrent + the shape check, and the dialog cannot be driven
# headless here.
Write-Host "== earlier-build rules are left as found and reported, never rewritten =="
# Plant what 1.x builds left (harness fixtures, not product output): an exe-scoped TCP rule without LocalSubnet, a 1.x helper rule, and the broad plain-http Everyone grant on the OLD port.
$exeFull = (Resolve-Path $exe).Path   # netsh stores/validates the program path as given; the fixture uses the full path like the product does (hypothesis for the earlier RED, not an established cause)
# Planted-fixture output is shown (not swallowed) so a missing fixture is visible in the log, and read back by exact DisplayName BEFORE setup runs.
netsh advfirewall firewall add rule name="Zephyr VLC Remote" dir=in action=allow protocol=TCP localport=8492 program="$exeFull" profile=private
Write-Host "fixture add rule 'Zephyr VLC Remote' exit $LASTEXITCODE"
netsh advfirewall firewall add rule name="Zephyr VLC Remote Helper" dir=in action=allow protocol=TCP localport=8492 profile=private
Write-Host "fixture add rule 'Zephyr VLC Remote Helper' exit $LASTEXITCODE"
netsh http delete urlacl url=http://+:8492/ | Out-Null
netsh http add urlacl url=http://+:8492/ sddl="D:(A;;GX;;;WD)" | Out-Null
Assert (@(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote' -ErrorAction SilentlyContinue).Count -ge 1) "fixture precondition: the planted exe rule exists BEFORE setup runs"
Assert (@(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote Helper' -ErrorAction SilentlyContinue).Count -ge 1) "fixture precondition: the planted 1.x helper rule exists BEFORE setup runs"
$fwm = Start-Process $exe -ArgumentList "--install-firewall `"$sid0`" `"$data0`"" -Wait -PassThru
Assert ($fwm.ExitCode -eq 0) "elevated setup succeeds with earlier-build rules present (exit $($fwm.ExitCode))"
$shapeAfter = Start-Process $exe -ArgumentList "--firewall-shape-ok" -Wait -PassThru
Assert ($shapeAfter.ExitCode -eq 0) "the unelevated shape check accepts the current rules (exit $($shapeAfter.ExitCode))"
Assert-HelperFirewallRules $exe
if (@(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote' -ErrorAction SilentlyContinue).Count -lt 1) { Write-Host "rules whose DisplayName starts 'Zephyr VLC Remote' after setup:"; Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -like 'Zephyr VLC Remote*' } | Select-Object Name,DisplayName,Enabled,Profile | Format-Table -AutoSize | Out-String | Write-Host; Write-Host (Get-Content (Join-Path $data0 'helper.log') -Raw -ErrorAction SilentlyContinue) }
Assert (@(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote' -ErrorAction SilentlyContinue).Count -ge 1) "the earlier-build exe rule is left as found (not deleted by setup)"
Assert (@(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote Helper' -ErrorAction SilentlyContinue).Count -ge 1) "the 1.x helper rule is left as found (not deleted by setup)"
Assert ((netsh http show urlacl | Out-String) -match 'http://\+:8492/') "the old plain-http 8492 reservation is left as found"
$logTxt = Get-Content (Join-Path $data0 'helper.log') -Raw -ErrorAction SilentlyContinue
Assert ($logTxt -match 'firewall inventory: existing rule left as found[^\r\n]*Zephyr VLC Remote') "the helper log names the planted earlier rules as left as found"

# --- Part 1c: a FOREIGN port reservation is a conflict, never an overwrite -------------
# Another app or another Windows user's reservation on 8493 is not ours: setup must stop
# with the conflict exit and leave it in place (round-7 N4 + multi-user rule).
Write-Host "== foreign URL ACL conflict =="
# The product classifies the https reservation (plain http is retired): plant the foreign one there, after removing only the reservations this run's own setup created.
netsh http delete urlacl url=https://+:8493/ | Out-Null
netsh http add urlacl url=https://+:8493/ sddl="D:(A;;GX;;;SY)" | Out-Null
$plantedBlock = (netsh http show urlacl | Out-String) -split "\r?\n\r?\n" | Where-Object { $_ -match 'https://\+:8493/' } | Select-Object -First 1
Assert ($plantedBlock -match 'S-1-5-18|\(A;;GX;;;SY\)') "the foreign https reservation is planted before the conflict run"
$fwf = Start-Process $exe -ArgumentList "--install-firewall `"$sid0`" `"$data0`"" -Wait -PassThru
Assert ($fwf.ExitCode -eq 4) "a foreign reservation stops setup with the conflict exit (got $($fwf.ExitCode))"
$foreignBlock = (netsh http show urlacl | Out-String) -split "\r?\n\r?\n" | Where-Object { $_ -match 'https://\+:8493/' } | Select-Object -First 1
Assert ($foreignBlock -match 'S-1-5-18|\(A;;GX;;;SY\)') "the foreign reservation is left untouched"
netsh http delete urlacl url=https://+:8493/ | Out-Null
netsh http delete urlacl url=http://+:8492/ | Out-Null
# Restore the good state for the rest of the suite.
$fw2 = Start-Process $exe -ArgumentList "--install-firewall `"$sid0`" `"$data0`"" -Wait -PassThru
Assert ($fw2.ExitCode -eq 0) "setup succeeds again once the foreign reservation is gone (exit $($fw2.ExitCode))"
Assert-HelperFirewallRules $exe

# --- Part 2: run the helper and drive its HTTP API over loopback ---
Write-Host "== helper runtime =="
$env:ZEPHYR_VLC_REMOTE_PAIR_CODE = '4242'
$p = Start-Process $exe -PassThru
try {
    Wait-HelperListening $p.Id "helper did not start listening on 8493"
    Write-Host "helper is listening"

    # --- Part 2a: BingeMote migration on a real old config (settled: no forced re-pair) ---
    Write-Host "== BingeMote pairing is NOT imported (a fresh Zephyr pairs explicitly) =="
    Stop-HelperVerified
    $legacyDir = Join-Path $env:LOCALAPPDATA 'BingeMote'
    $ownDir = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote'
    New-Item -ItemType Directory -Force $legacyDir | Out-Null
    $legacyCfg = Join-Path $legacyDir 'config.json'
    $legacyText = '{"phones":[{"token":"' + ('a1' * 32) + '","name":"CI legacy phone"}],"moviesFolder":null,"declinedNetworks":["CI-CafeWiFi"],"homeNetworks":["CI-HomeLAN"]}'
    Set-Content $legacyCfg $legacyText -NoNewline
    Remove-Item $ownDir -Recurse -Force -ErrorAction SilentlyContinue
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not start on the no-import run"
    $r = Invoke-Helper '/ping' '{}' ('a1' * 32)
    Assert ($r.code -eq 401) "a BingeMote pairing token is never accepted (no cross-product import)"
    Assert ((Get-Content $legacyCfg -Raw) -eq $legacyText) "the BingeMote config is untouched"
    $ownCfg = Join-Path $ownDir 'config.json'
    Assert ((-not (Test-Path $ownCfg)) -or ((Read-ConfigJson $ownCfg) -notmatch 'CI legacy phone|CI-HomeLAN')) "nothing from BingeMote was copied into the Zephyr config"
    # The sections below run against a helper that already has its own config on disk (the shape every later launch has).
    Stop-HelperVerified
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart after the no-import check"
    Remove-Item $legacyDir -Recurse -Force -ErrorAction SilentlyContinue


    $r = Invoke-Helper '/ping' '{}' $null
    Assert ($r.code -eq 401) "ping without token is 401"

    $r = Invoke-Helper '/pair' '{"code":"000000"}' $null
    Assert ($r.code -eq 403) "pair with wrong code is 403"
    Assert ($r.body -match 'detail') "wrong code answers with a written-for-him detail"

    # CSRF / DNS-rebinding guards (round-5): browsers send Origin; rebound names fail Host.
    $rOrigin = Invoke-HelperTls 'POST' '/pair' @{ Origin = 'http://evil.example' } '{"code":"4242"}'
    Assert ([int]$rOrigin.code -eq 403) "a browser-style Origin header is refused"
    $rHost = Invoke-HelperTls 'GET' '/ping' @{ Host = 'evil.example.com'; 'X-Zephyr-VLC-Remote-Token' = ('a1' * 32) } $null
    Assert ([int]$rHost.code -eq 403) "a rebound DNS name in Host is refused"

    $r = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Write-Host "right-code pair -> $($r.code): $(Safe-Body $r.body)"
    if ($r.code -ne 200) {
        Get-Process | Where-Object { $_.ProcessName -like '*ZephyrVlcRemote*' } | ForEach-Object { Write-Host "process: $($_.ProcessName) pid=$($_.Id) path=$($_.Path)" }
        $logf = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\helper.log'
        if (Test-Path $logf) { Write-Host "== helper.log =="; Show-Log $logf 0 }
        $cfgf = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\config.json'
        if (Test-Path $cfgf) { Write-Host "== config.json =="; Write-Host (Redact-Config (Read-ConfigJson $cfgf)) }
    }
    Assert ($r.code -eq 200) "pair with right code is 200"
    $paired = $r.body | ConvertFrom-Json
    $token = $paired.token
    Assert ($token.Length -eq 64) "token is 64 hex chars"
    Assert ((Read-ConfigJson (Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\config.json')) -match 'dpapi:') "the persisted token is DPAPI-wrapped on disk"

    # Automatic-first VLC setup: the code-gated pair response hands over the PC's
    # generated VLC password, and the one-shot adopt fetch behaves exactly once.
    Assert ($paired.vlcPassword.Length -ge 16) "pair response carries the generated VLC password"
    Assert ($paired.vlcPassword -notmatch '\s') "generated password is a clean token"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-1"}' $token
    Assert ($r.code -eq 200) "adopt serves the password once"
    $adopted = ($r.body | ConvertFrom-Json).password
    Assert ($adopted -eq $paired.vlcPassword) "adopted password matches the pair password"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-1"}' $token
    Assert ($r.code -eq 200) "adopt replays for the same request id (lost response)"
    Assert ((($r.body | ConvertFrom-Json).password) -eq $adopted) "replay returns the same password"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-2"}' $token
    Assert ($r.code -eq 409) "a different request id in the retry window conflicts"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-1","ack":true}' $token
    Assert ($r.code -eq 200) "the consumed-ack spends the grant"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-3"}' $token
    Assert ($r.code -eq 410) "after the ack the grant is spent (410)"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-1","ack":true}' $token
    Assert ($r.code -eq 200) "a retried ack is an idempotent no-op"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":""}' $token
    Assert ($r.code -eq 400) "an empty request id is rejected"
    Write-Host "paired (machine name of $("$($paired.name)".Length) chars withheld)"
    # Paired phones get stored with a name; a code made outside the window pairs as "Phone N".
    # Nothing was imported from BingeMote, so this first pairing is phone #1.
    $cfg = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote/config.json'
    $cfgText = Read-ConfigJson $cfg
    Assert ($cfgText -match '"name":"Phone 1"') "the first pairing on a fresh Zephyr is named Phone 1 (config redacted: $(Redact-Config $cfgText))"

    $r = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($r.code -eq 403) "pairing code is single-use"

    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "ping with token is 200"

    $r = Invoke-Helper '/ping' '{}' 'deadbeef'
    Assert ($r.code -eq 401) "ping with wrong token is 401"

    $r = Invoke-Helper '/mouse/move' '{"dx":10,"dy":-5}' $token
    Assert ($r.code -eq 200) "mouse/move"
    $r = Invoke-Helper '/mouse/button' '{"button":"left","down":true}' $token
    Assert ($r.code -eq 200) "mouse/button down"
    $r = Invoke-Helper '/mouse/button' '{"button":"left","down":false}' $token
    Assert ($r.code -eq 200) "mouse/button up"
    $r = Invoke-Helper '/mouse/scroll' '{"dy":-120}' $token
    Assert ($r.code -eq 200) "mouse/scroll"
    $r = Invoke-Helper '/mouse/zoom' '{"delta":0.2}' $token
    Assert ($r.code -eq 200) "mouse/zoom"
    $r = Invoke-Helper '/key' '{"key":"enter"}' $token
    Assert ($r.code -eq 200) "key"
    $r = Invoke-Helper '/type' '{"text":"hi"}' $token
    Assert ($r.code -eq 200) "type"
    $r = Invoke-Helper '/nope' '{}' $token
    Assert ($r.code -eq 404) "unknown path is 404"

    $r = Invoke-Helper '/volume/get' '{}' $token
    if ($r.code -eq 200) {
        $v = $r.body | ConvertFrom-Json
        Write-Host "volume/get: volume=$($v.volume) mute=$($v.mute)"
        $r = Invoke-Helper '/volume/set' '{"volume":50}' $token
        Assert ($r.code -eq 200) "volume/set"
        $r = Invoke-Helper '/volume/mute' '{"mute":true}' $token
        Assert ($r.code -eq 200) "volume/mute on"
        $r = Invoke-Helper '/volume/mute' '{"mute":false}' $token
        Assert ($r.code -eq 200) "volume/mute off"
    } else {
        # Headless runners have no audio device; the helper must say so clearly, not crash.
        Assert ($r.code -eq 503) "volume/get without an audio device is 503, got $($r.code)"
        Assert ($r.body -match 'no audio device') "503 body names the reason: $(Safe-Body $r.body)"
        Write-Host "no audio device on this machine; 503 path verified"
    }

    # A second copy must exit quietly instead of failing to bind the port.
    Write-Host "== single instance =="
    $second = Start-Process $exe -Wait -PassThru
    Assert ($second.ExitCode -eq 0) "second instance exits quietly (code $($second.ExitCode))"
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "first instance still serving"

    # After pairing, a fresh launch shows no live code: re-pairing must fail.
    Write-Host "== no silent re-pair =="
    Stop-HelperVerified
    Remove-Item Env:ZEPHYR_VLC_REMOTE_PAIR_CODE -ErrorAction SilentlyContinue
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart"
    $r = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($r.code -eq 403) "no live pair code after pairing (got $($r.code))"
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "saved token still works after restart"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-after-restart"}' $token
    Assert ($r.code -eq 410) "the spent adopt grant stays spent across a helper restart"
    $pObj = Get-Process -Id $p.Id
    Assert ($pObj.MainWindowHandle -eq 0) "the listener stays bound with no visible window (tray-hidden/headless), handle=$($pObj.MainWindowHandle)"

    # A second phone pairs with a fresh code and both phones stay connected.
    Write-Host "== multi-phone pairing =="
    Stop-HelperVerified
    $env:ZEPHYR_VLC_REMOTE_PAIR_CODE = '1234'
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart for second pairing"
    $r = Invoke-Helper '/pair' '{"code":"1234"}' $null
    Assert ($r.code -eq 200) "second phone pairs with a fresh code"
    $token2 = ($r.body | ConvertFrom-Json).token
    Assert ($token2 -ne $token) "second phone gets its own token"
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "first phone still works after second pairs"
    $r = Invoke-Helper '/ping' '{}' $token2
    Assert ($r.code -eq 200) "second phone works"
    $r = Invoke-Helper '/ping' '{}' ('0' * 64)
    Assert ($r.code -eq 401) "unknown token is still 401 with two phones paired"

    # An unacked adopt grant must survive a helper restart from its PERSISTED marker:
    # same request id replays, a different one conflicts, and the ack still spends it.
    Write-Host "== pre-ack adopt survives a restart =="
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-pre-restart"}' $token2
    Assert ($r.code -eq 200) "second phone fetches its VLC password"
    $preRestart = ($r.body | ConvertFrom-Json).password
    $cfgText = Read-ConfigJson $cfg
    Assert ($cfgText -match '"adoptRequestId":"req-pre-restart"') "the served marker is persisted at serve time"
    Assert (-not ($cfgText -match [regex]::Escape($preRestart))) "the password value is never written to config.json"
    Stop-HelperVerified
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart with an unacked adopt"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-pre-restart"}' $token2
    Assert ($r.code -eq 200) "same request id replays after the restart (no re-arm)"
    Assert ((($r.body | ConvertFrom-Json).password) -eq $preRestart) "replay returns the same password after restart"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-different"}' $token2
    Assert ($r.code -eq 409) "a different request id still conflicts after the restart"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-pre-restart","ack":true}' $token2
    Assert ($r.code -eq 200) "the ack still spends the persisted grant"
    $r = Invoke-Helper '/vlc/adopt' '{"requestId":"req-after-ack"}' $token2
    Assert ($r.code -eq 410) "the spent grant stays spent"

    # A 1.0/1.1 config stored one token; that phone must stay paired after upgrading.
    Write-Host "== old config migration =="
    Stop-HelperVerified
    Remove-Item Env:ZEPHYR_VLC_REMOTE_PAIR_CODE -ErrorAction SilentlyContinue
    $cfg = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote/config.json'
    Set-Content $cfg ('{"token":"' + $token + '","moviesFolder":null}')
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart on old config"
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "old single-token config keeps the phone paired"
    $r = Invoke-Helper '/ping' '{}' $token2
    Assert ($r.code -eq 401) "old config no longer carries the second phone (fresh format rewrites on next save)"

    # A vlcrc write deferred because VLC was open must survive a helper restart:
    # the pending value is persisted, and a restarted helper completes it once VLC is gone.
    Write-Host "== pending vlcrc write survives a restart =="
    # Clear vlcrc so the completed write is proof, not a leftover of the first pair's write.
    Remove-Item (Join-Path $env:APPDATA 'vlc\vlcrc') -Force -ErrorAction SilentlyContinue
    Copy-Item "$env:WINDIR\System32\WindowsPowerShell\v1.0\powershell.exe" (Join-Path $env:TEMP 'vlc.exe') -Force
    $fakeVlc = Start-Process (Join-Path $env:TEMP 'vlc.exe') -ArgumentList '-NoProfile','-Command','Start-Sleep -Seconds 600' -PassThru
    Start-Sleep -Seconds 2
    Assert (-not $fakeVlc.HasExited) "the simulated VLC process is running"
    try {
        Stop-HelperVerified
        $env:ZEPHYR_VLC_REMOTE_PAIR_CODE = '5555'
        $p = Start-Process $exe -PassThru
        Wait-HelperListening $p.Id "helper did not restart for the pending-write test"
        $r = Invoke-HelperGet '/vlc/setup-status' $token
        $ss = $r.body | ConvertFrom-Json
        Assert ($ss.configured -eq $false -and $ss.pending -eq $false) "with vlcrc deleted, setup-status attests neither configured nor pending"
        $r = Invoke-Helper '/pair' '{"code":"5555"}' $null
        Assert ($r.code -eq 200) "third phone pairs while VLC is running"
        $paired3 = $r.body | ConvertFrom-Json
        Assert ($paired3.vlcPending -eq $true) "pair reports the vlcrc write is pending while VLC runs"
        $pendingPw = $paired3.vlcPassword
        Assert ($pendingPw.Length -ge 16) "pair hands over the pending password"
        $cfgText = Read-ConfigJson $cfg
        # The rotation redesign persists the pending write as vlcTarget (DPAPI-wrapped) with vlcLanded=false, not as pendingVlcPassword.
        Assert (($cfgText -match '"vlcTarget"\s*:\s*"') -and ($cfgText -match '"vlcLanded"\s*:\s*false')) "the pending write is persisted in config.json (vlcTarget set, vlcLanded=false)"
        Stop-HelperVerified
        Stop-Process -Id $fakeVlc.Id -Force
        Start-Sleep -Seconds 1
        Remove-Item Env:ZEPHYR_VLC_REMOTE_PAIR_CODE -ErrorAction SilentlyContinue
        $p = Start-Process $exe -PassThru
        Wait-HelperListening $p.Id "helper did not restart after VLC closed"
        $vlcrc = Join-Path $env:APPDATA 'vlc\vlcrc'
        Assert (Test-Path $vlcrc) "the restarted helper completed the deferred vlcrc write"
        $vlcrcText = Get-Content $vlcrc -Raw
        Assert ($vlcrcText -match ("http-password=" + [regex]::Escape($pendingPw))) "vlcrc has the pending password"
        Assert ($vlcrcText -match 'extraintf=http') "vlcrc enables the web interface"
        Assert ($vlcrcText -match 'http-host=127\.0\.0\.1') "vlcrc listens on loopback only"
        Start-Sleep -Seconds 1
        $cfgText = Read-ConfigJson $cfg
        # Two valid post-landing states (a quiet verify pass clears the target on a ~15 s timer): landed with the target still set, or
        # the target cleared with landed=false. The vlcrc content (password, extraintf, host) was already asserted healthy above.
        $landedSet = ($cfgText -match '"vlcTarget"\s*:\s*"') -and ($cfgText -match '"vlcLanded"\s*:\s*true')
        $landedCleared = ($cfgText -match '"vlcTarget"\s*:\s*null') -and ($cfgText -match '"vlcLanded"\s*:\s*false')
        Assert ($landedSet -or $landedCleared) "the completed pending write is recorded in config.json (target set + landed, or target cleared after the quiet verify)"
        $r = Invoke-HelperGet '/vlc/setup-status' $token
        Assert (($r.body | ConvertFrom-Json).configured -eq $true) "setup-status attests configured after the completed write"

        # Re-pairing while VLC runs with those exact settings must NOT defer: the running
        # VLC read this vlcrc at startup, so control works now - a pending write here would
        # falsely tell the user a reopen is required.
        $fakeVlc2 = Start-Process (Join-Path $env:TEMP 'vlc.exe') -ArgumentList '-NoProfile','-Command','Start-Sleep -Seconds 600' -PassThru
        Start-Sleep -Seconds 2
        Assert (-not $fakeVlc2.HasExited) "the simulated VLC is running for the re-pair test"
        Stop-HelperVerified
        $env:ZEPHYR_VLC_REMOTE_PAIR_CODE = '7777'
        $p = Start-Process $exe -PassThru
        Wait-HelperListening $p.Id "helper did not restart for the re-pair test"
        $r = Invoke-Helper '/pair' '{"code":"7777"}' $null
        Assert ($r.code -eq 200) "fourth phone pairs while VLC runs with the settings already written"
        Assert ((($r.body | ConvertFrom-Json).vlcPending) -ne $true) "no false pending when vlcrc already has the settings"
        $r = Invoke-HelperGet '/vlc/setup-status' $token
        $ss = $r.body | ConvertFrom-Json
        Assert ($ss.configured -eq $true -and $ss.pending -eq $false) "setup-status attests configured, not pending, while VLC runs with the settings"
        Stop-Process -Id $fakeVlc2.Id -Force -ErrorAction SilentlyContinue
    } finally {
        Get-Process vlc -ErrorAction SilentlyContinue | Stop-Process -Force
    }

    # Movies: the folder is jailed, listed, and a real launch starts VLC.
    Write-Host "== movies =="
    Assert ((Test-Path 'C:\Program Files\VideoLAN\VLC\vlc.exe') -or (Get-Command vlc.exe -ErrorAction SilentlyContinue)) "VLC installed by the workflow step"
    $movies = Join-Path $env:TEMP 'zvr-e2e-movies'
    New-Item -ItemType Directory -Force $movies | Out-Null
    New-Item -ItemType Directory -Force (Join-Path $movies 'Sub') | Out-Null
    Set-Content (Join-Path $movies 'clip.mkv') 'fake'
    Set-Content (Join-Path $movies 'Sub/inner.mkv') 'fake'
    Set-Content (Join-Path $movies 'notes.txt') 'not a video'
    $folderJson = '{"moviesFolder":"' + ($movies -replace '\\','/') + '"}'
    $r = Invoke-Helper '/config' $folderJson $token
    Assert ($r.code -eq 200) "movies folder set from the phone"
    $r = Invoke-HelperGet '/movies/list?path=' $token
    Assert ($r.code -eq 200) "list the movies folder root"
    $list = $r.body | ConvertFrom-Json
    Assert ($list.atRoot -eq $true) "root reports atRoot"
    Assert ($list.entries[0].name -eq 'Sub' -and $list.entries[0].dir -eq $true) "folders list first"
    Assert (($list.entries | Where-Object { $_.name -eq 'clip.mkv' }).Count -eq 1) "video file listed"
    Assert (($list.entries | Where-Object { $_.name -eq 'notes.txt' }).Count -eq 0) "non-video files hidden"
    $r = Invoke-HelperGet '/movies/list?path=Sub' $token
    Assert (($r.body | ConvertFrom-Json).entries[0].name -eq 'inner.mkv') "subfolder lists"
    $r = Invoke-HelperGet '/movies/list?path=..' $token
    Assert ($r.code -eq 404) "list outside the folder is refused (got $($r.code))"
    # A dark/unknown display answers 200 {"woke":true} BEFORE the path is parsed (a wake tap, no denial yet). Play-Movie
    # re-taps bounded until a real answer arrives (or throws), so the denial asserted below is the helper's own Jail
    # answer, never a wake-swallow. The 200 is NOT accepted as a pass: code, body and the absence of any launch are asserted.
    $r = Play-Movie '{"path":"../Windows/win.ini"}' $token 'play outside the folder'
    Assert ($r.code -eq 400) "play outside the folder is refused (got $($r.code); body: $(Safe-Body $r.body))"
    Assert ($r.body -match '"error"\s*:\s*"not found"') "the outside-folder play is denied by the path jail (body: $(Safe-Body $r.body))"
    Assert (-not (Get-Process vlc -ErrorAction SilentlyContinue)) "the outside-folder play launched nothing"
    # The play route only answers 200 after VLC itself reports the item playing (verified
    # playback, never a bare dispatch), so the launch test needs a REAL playable file; the
    # 5-byte 'fake' clip.mkv stays for the list/jail/ask cases, which never need playback.
    & ffmpeg -hide_banner -loglevel error -f lavfi -i testsrc=duration=30:size=320x240:rate=5 -c:v mpeg4 -y (Join-Path $movies 'real.mkv')
    if ($LASTEXITCODE -ne 0) { throw "ffmpeg could not make the real clip" }
    # Cold-start proof: no VLC process AND no listener on VLC's web port immediately before the
    # POST, so a 200 can only come from a launch this request caused.
    Assert (-not (Get-Process vlc -ErrorAction SilentlyContinue)) "first play starts cold: no VLC process"
    $vlcListening = $false
    try { $probe = New-Object Net.Sockets.TcpClient; $probe.Connect('127.0.0.1', 8080); $vlcListening = $true; $probe.Close() } catch { }
    Assert (-not $vlcListening) "first play starts cold: nothing answers on VLC's web port"
    $r = Play-Movie '{"path":"real.mkv"}' $token 'first play'
    Assert ($r.code -eq 200) "play starts VLC: $(Safe-Body $r.body)"
    Assert ($r.body -match '"ok"\s*:\s*true' -and $r.body -notmatch '"ask"') "the first play's 200 is a playback answer, not a resume prompt"
    $vlcUp = $false
    foreach ($i in 1..20) {
        if (Get-Process vlc -ErrorAction SilentlyContinue) { $vlcUp = $true; break }
        Start-Sleep -Milliseconds 500
    }
    Assert $vlcUp "VLC is running after play"
    # The playing item is exactly the clip this test made: VLC's own web interface says so.
    # The password comes from vlcrc - what the RUNNING VLC actually read at launch.
    $vlcrcPlay = Join-Path $env:APPDATA 'vlc\vlcrc'
    $vlcPwPlay = (Select-String -Path $vlcrcPlay -Pattern '^http-password=(.+)$').Matches[0].Groups[1].Value.Trim()
    $vlcAuthPlay = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes(':' + $vlcPwPlay))
    $nowPlaying = $false
    foreach ($i in 1..30) {
        try {
            $st = Invoke-RestMethod -Uri 'http://127.0.0.1:8080/requests/status.json' -Headers @{ Authorization = "Basic $vlcAuthPlay" }
            if ($st.state -eq 'playing' -and $st.information.category.meta.filename -like '*real.mkv') { $nowPlaying = $true; break }
        } catch { }
        Start-Sleep -Seconds 1
    }
    Assert $nowPlaying "VLC is playing the test clip (real.mkv) after the cold-start play"
    Get-Process vlc -ErrorAction SilentlyContinue | Stop-Process -Force

    # B4: a saved place must SURVIVE a helper restart - the /movies/play answer asks
    # Resume / Start over instead of wiping older places.
    $clipFull = [IO.Path]::GetFullPath((Join-Path $movies 'clip.mkv'))
    $resumeDir = Join-Path $env:APPDATA 'Zephyr VLC Remote'
    New-Item -ItemType Directory -Force $resumeDir | Out-Null
    # Seed AFTER killing the old instance: its poller saves the in-memory places
    # whenever VLC is down, which would clobber a seed written before the kill.
    Stop-HelperVerified
    $resumeJson = '{"' + ($clipFull -replace '\\','\\') + '":{"Position":120.0,"Length":600.0}}'
    Set-Content (Join-Path $resumeDir 'resume-places.json') $resumeJson -NoNewline
    $env:ZEPHYR_VLC_REMOTE_PAIR_CODE = '4242'
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart for the resume check"
    $rResume = Play-Movie '{"path":"clip.mkv"}' $token 'resume ask after restart'
    Write-Host "resume play answer: $($rResume.code) $(Safe-Body $rResume.body)"
    Assert ($rResume.body -match '"ask"') "a saved place survives a restart - play asks Resume / Start over"
    Assert ($rResume.body -match '"position":120') "the saved place's position comes back"

    # B4 end-to-end: NOT a seeded fixture - the helper itself records the place from
    # VLC's live status and persists it, then a restart still asks Resume / Start
    # over. This covers the write path; the seeded case above covers the load path.
    & ffmpeg -hide_banner -loglevel error -f lavfi -i testsrc=duration=400:size=320x240:rate=5 -c:v mpeg4 -y (Join-Path $movies 'long.mkv')
    if ($LASTEXITCODE -ne 0) { throw "ffmpeg could not make the long clip" }
    Stop-HelperVerified
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart for the end-to-end resume check"
    $rLong = Play-Movie '{"path":"long.mkv","resume":false}' $token 'long clip after restart'
    Assert ($rLong.code -eq 200) "end-to-end resume: the long clip starts (start-over arm)"
    $vlcUp = $false
    foreach ($i in 1..40) {
        if (Get-Process vlc -ErrorAction SilentlyContinue) { $vlcUp = $true; break }
        Start-Sleep -Milliseconds 500
    }
    if (-not $vlcUp) {
        # Forensics before failing (no config content; the helper log carries no tokens): who is alive,
        # what the helper logged, and whether Windows recorded a VLC crash.
        Write-Host "== forensics: VLC did not appear after the long-clip play =="
        Write-Host "play answer: $($rLong.code) $(Safe-Body $rLong.body)"
        Get-Process | Where-Object { $_.ProcessName -match 'vlc|Zephyr' } | ForEach-Object { Write-Host "process: $($_.ProcessName) pid=$($_.Id) exited=$($_.HasExited)" }
        $hl = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\helper.log'
        if (Test-Path $hl) { Write-Host "== helper.log tail =="; Show-Log $hl 60 }
        try { $ev = @(Get-WinEvent -FilterHashtable @{ LogName = 'Application'; StartTime = (Get-Date).AddMinutes(-3) } -MaxEvents 40 -ErrorAction Stop | Where-Object { $_.Message -match 'vlc' })
              Write-Host "Application events mentioning vlc in the last 3 min: $($ev.Count); providers/ids: $((($ev | ForEach-Object { "$($_.ProviderName)#$($_.Id)" }) | Select-Object -Unique) -join ', '); message text withheld" } catch { Write-Host "event log read failed ($($_.Exception.GetType().Name))" }
        Write-Host "long clip present: $(Test-Path (Join-Path $movies 'long.mkv')) size=$((Get-Item (Join-Path $movies 'long.mkv') -ErrorAction SilentlyContinue).Length)"
    }
    Assert $vlcUp "end-to-end resume: VLC is running the long clip"
    # Seek past the 60s ask floor through VLC's own web interface. The password comes
    # from vlcrc - what the RUNNING VLC actually read at launch - not a saved pair
    # variable: earlier cases re-pair and complete pending writes, so $paired's
    # password is stale by now.
    $vlcrcNow = Join-Path $env:APPDATA 'vlc\vlcrc'
    $vlcPw = (Select-String -Path $vlcrcNow -Pattern '^http-password=(.+)$').Matches[0].Groups[1].Value.Trim()
    Assert ($vlcPw.Length -ge 16) "vlcrc carries the current VLC password for the seek"
    $vlcAuth = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes(':' + $vlcPw))
    $seeked = $false
    foreach ($i in 1..30) {
        try {
            $st = Invoke-RestMethod -Uri 'http://127.0.0.1:8080/requests/status.json?command=seek&val=120' -Headers @{ Authorization = "Basic $vlcAuth" }
            if ($st.time -ge 100) { $seeked = $true; break }
        } catch { }
        Start-Sleep -Seconds 1
    }
    Assert $seeked "end-to-end resume: VLC seeks past the ask floor"
    Start-Sleep -Seconds 7   # one 5s poller tick records the place in memory
    Get-Process vlc -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep -Seconds 7   # the VLC-is-down tick persists the places to disk
    Stop-HelperVerified
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart after the app's own save"
    $rResume2 = Play-Movie '{"path":"long.mkv"}' $token 'saved-place ask after restart'
    Write-Host "end-to-end resume play answer: $($rResume2.code) $(Safe-Body $rResume2.body)"
    Assert ($rResume2.body -match '"ask"') "end-to-end resume: the helper's own saved place survives a restart"
    Assert ($rResume2.body -match '"position":1[0-4][0-9]') "end-to-end resume: the saved position is the one VLC reported"
    Get-Process vlc -ErrorAction SilentlyContinue | Stop-Process -Force
    Remove-Item (Join-Path $resumeDir 'resume-places.json') -Force -ErrorAction SilentlyContinue

    # UDP discovery answers the app's broadcast.
    Write-Host "== UDP discovery =="
    $udp = New-Object Net.Sockets.UdpClient
    $udp.Client.ReceiveTimeout = 5000
    $magic = [Text.Encoding]::UTF8.GetBytes('BINGEMOTE_DISCOVER_V1')
    $udp.Send($magic, $magic.Length, '127.0.0.1', 8491) | Out-Null
    $ep = New-Object Net.IPEndPoint([Net.IPAddress]::Any, 0)
    $reply = [Text.Encoding]::UTF8.GetString($udp.Receive([ref]$ep))
    $udp.Close()
    Assert ($reply -like 'ZEPHYR_VLC_REMOTE_HERE_V1|*') "discovery reply carries the Zephyr VLC Remote identity: $reply"
    Assert ($reply -like '*|8493') "discovery reply advertises HTTP port 8493: $reply"

    # A copy launched from a different folder (an "installed" copy vs a Downloads copy)
    # takes over: the running copy quits, the new one serves the same token.
    Write-Host "== update takeover across paths =="
    # Round-5 pairing guards: lockout after 5 wrong codes, and a guess while no code
    # is showing must NOT count. Fresh restart resets the in-memory counter.
    Write-Host "== pairing lockout =="
    Stop-HelperVerified
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart for the lockout check"
    foreach ($n in 1..5) {
        $rWrong = Invoke-Helper '/pair' '{"code":"999999"}' $null
        Assert ($rWrong.code -eq 403) "wrong code $n of 5 is 403"
    }
    $rLocked = Invoke-Helper '/pair' '{"code":"999999"}' $null
    Assert ($rLocked.code -eq 429) "the 6th wrong code is 429 (locked)"
    $rLockedRight = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rLockedRight.code -eq 429) "even the right code is 429 while locked"
    Assert ($rLocked.body -match 'Pair again') "the lockout text says press Pair again, not restart"

    # Round-5 B3: a corrupt config fails CLOSED - file preserved, no code minted,
    # pairing refused, nothing overwritten.
    Write-Host "== corrupt config fails closed =="
    Stop-HelperVerified
    $ownDir2 = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote'
    New-Item -ItemType Directory -Force $ownDir2 | Out-Null
    $corruptPath = Join-Path $ownDir2 'config.json'
    Set-Content $corruptPath '{"phones":[{"token":"incomplete' -NoNewline
    $before = Get-Content $corruptPath -Raw
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not start on the corrupt-config run"
    $rCorrupt = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rCorrupt.code -eq 503) "a broken store refuses pairing with 503 (got $($rCorrupt.code))"
    Assert ($rCorrupt.body -match 'detail') "the broken store answers with a written-for-him detail"
    Assert ((Get-Content $corruptPath -Raw) -eq $before) "the unreadable config is preserved byte-for-byte"
    Stop-HelperVerified
    Remove-Item $ownDir2 -Recurse -Force -ErrorAction SilentlyContinue

    # Round-6: a MIXED config - one fine plain-format record plus one undecryptable
    # record - also fails the whole store closed; nothing is skipped or overwritten.
    Write-Host "== mixed config fails closed =="
    $ownDir3 = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote'
    New-Item -ItemType Directory -Force $ownDir3 | Out-Null
    $mixPath = Join-Path $ownDir3 'config.json'
    $mixText = '{"phones":[{"token":"' + ('c3' * 32) + '","name":"plain legacy"},{"token":"dpapi:!!!!not-base64!!!!","name":"broken record"}]}'
    Set-Content $mixPath $mixText -NoNewline
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not start on the mixed-record run"
    $rMix = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rMix.code -eq 503) "one unreadable record fails the whole store closed (got $($rMix.code))"
    Assert ($rMix.body -match 'detail') "the mixed broken store answers with a written-for-him detail"
    Assert ((Get-Content $mixPath -Raw) -eq $mixText) "the mixed config is preserved byte-for-byte"
    Stop-HelperVerified
    Remove-Item $ownDir3 -Recurse -Force -ErrorAction SilentlyContinue
    # Restore a good paired state for the takeover phase.
    $p = Start-Process $exe -PassThru
    Wait-HelperListening $p.Id "helper did not restart for the takeover phase"
    $rPair2 = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rPair2.code -eq 200) "re-pair after the corrupt-config phase"
    $token = ($rPair2.body | ConvertFrom-Json).token

    # RUNNER_TEMP, not TEMP: the runner's $env:TEMP is the 8.3 short form
    # (C:\Users\RUNNER~1\...) and netsh SILENTLY refused to add a rule whose
    # program path used it (diag/takeover-probe forensics: the swap's delete
    # landed, the add produced no rule, and the gate then failed the temp copy).
    $dir2 = Join-Path $env:RUNNER_TEMP "zvr-e2e-takeover"
    New-Item -ItemType Directory -Force $dir2 | Out-Null
    Copy-Item $exe $dir2 -Force
    $exe2 = Join-Path $dir2 "ZephyrVlcRemote.exe"
    # Why this rule swap exists: the startup firewall shape gate requires the UDP
    # discovery rule to name the RUNNING exe path (round-5/7/8 design: the discovery
    # socket lives in the process, and the product deliberately prompts instead of
    # silently widening a rule). A real update never hits this: the self-updater runs
    # the downloaded INSTALLER, which reinstalls over the SAME path, so the existing
    # rule stays valid. Across-paths is only the hand-run copy case, where the explain
    # prompt is the intended behavior - and it cannot be silent, it needs admin.
    # What this leg still proves: the actual mutex/update takeover (the running copy
    # quits, asserted below) and the taking-over copy serving the saved pairings.
    # What it does NOT prove: the across-paths first-launch firewall prompt - that
    # behavior is untested (the dialog renders prove appearance only).
    function Set-TakeoverUdpRule([string]$program) {
        # Product-faithful fixture: the elevated setup from THAT copy creates its own journaled, unique-Name rules (a by-name netsh rule is no longer a valid witness).
        $prog = (Resolve-Path $program).Path
        # Product limitation, labeled: setup is create-only by display name, so a second copy at another path cannot add its own UDP rule while the first copy's journaled rule exists (it exits 2, never rewrites). The supported relocation is uninstall-old (journal removes its rules) then install-new; this fixture models that step by removing ONLY the other path's journaled UDP discovery rules by their unique journal keys.
        $jp = Join-Path $env:ProgramData 'ZephyrVlcRemote\lifecycle.json'
        if (Test-Path $jp) {
            $jo = Get-Content $jp -Raw | ConvertFrom-Json
            foreach ($r in @($jo.Rules)) {
                if ($r.DisplayName -like 'Zephyr VLC Remote 8491 UDP*' -and $r.Key -match '^Zephyr-[0-9a-f]{32}$') {
                    $ap = (Get-NetFirewallRule -Name $r.Key -ErrorAction SilentlyContinue | Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue).Program
                    if ($ap -and $ap -ne $prog) { Remove-NetFirewallRule -Name $r.Key }
                }
            }
        }
        $t = Start-Process $prog -ArgumentList "--install-firewall `"$sid0`" `"$data0`"" -Wait -PassThru
        if ($t.ExitCode -ne 0) { throw "takeover fixture: elevated setup from $prog exited $($t.ExitCode)" }
        $m = @(Get-NetFirewallRule -DisplayName 'Zephyr VLC Remote 8491 UDP*' -ErrorAction SilentlyContinue | Where-Object { ($_ | Get-NetFirewallApplicationFilter).Program -eq $prog })
        if ($m.Count -lt 1) { throw "takeover fixture: no UDP discovery rule for $prog after its setup" }
    }
    # Continuity first (round-11 R11-1): with the rules still naming the RUNNING
    # copy's path, the other-folder copy must NOT kill the working helper - it waits
    # on its own setup prompt. CI cannot click the modal, so the un-answered prompt is
    # the decline path: kill the waiting copy and the running one must still serve.
    $pPre = Start-Process $exe2 -PassThru
    # Positive proof, not a timing guess (round-12): the waiting copy must LOG the
    # preflight branch, and the running copy's PID must still be alive.
    $helperLog = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\helper.log'
    $preflightLogged = $false
    foreach ($i in 1..20) {
        if ((Test-Path $helperLog) -and (Select-String -Path $helperLog -Pattern 'needs its own firewall setup first' -Quiet)) { $preflightLogged = $true; break }
        Start-Sleep -Milliseconds 250
    }
    Assert $preflightLogged "the other-folder copy logged the setup-first preflight branch"
    Assert (-not $p.HasExited) "the running copy is still alive while the other-folder copy waits"
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "running copy keeps serving while the other-folder copy waits on setup"
    if ($pPre.HasExited) { throw "the other-folder copy vanished instead of waiting on its setup prompt" }
    Stop-Process -Id $pPre.Id -Force
    $pPre.WaitForExit(10000) | Out-Null
    Start-Sleep -Milliseconds 500
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "running copy still serves after the other-folder copy's prompt went unanswered"
    Write-Host "ok: working helper survived the un-answered across-paths launch (R11-1)"
    Set-TakeoverUdpRule $exe2
    Write-Host "takeover rule planted for: $exe2"
    $p2 = Start-Process $exe2 -PassThru
    $oldExited = $p.WaitForExit(25000)
    Assert $oldExited "running copy quits when a copy from another folder launches"
    Wait-HelperListening $p2.Id "taking-over copy did not start listening on 8493"
    $r = Invoke-Helper '/ping' '{}' $token
    Assert ($r.code -eq 200) "taking-over copy serves the saved token"
    $p = $p2
    # Later phases restart from the original path: point the discovery rule back.
    # $exe is a relative forward-slash path - netsh rejects it ("invalid characters"),
    # so resolve it to the absolute on-disk form the app's ProcessPath check expects.
    Set-TakeoverUdpRule (Resolve-Path $exe).Path

    # Round-6: a failed config SAVE refuses the pair with 503 and does NOT spend the
    # code; once the file is writable again the SAME code pairs (real write/read proof).
    Write-Host "== failed save keeps the code =="
    $cfgRo = Join-Path $env:LOCALAPPDATA 'Zephyr VLC Remote\config.json'
    Set-ItemProperty $cfgRo -Name IsReadOnly -Value $true
    $rFs1 = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rFs1.code -eq 503) "a failed save refuses the pair with 503 (got $($rFs1.code))"
    Assert ($rFs1.body -match 'detail') "the failed save answers with a written-for-him detail"
    $rFs2 = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rFs2.code -eq 503) "the failed save did not spend the code (got $($rFs2.code))"
    Set-ItemProperty $cfgRo -Name IsReadOnly -Value $false
    $rFs3 = Invoke-Helper '/pair' '{"code":"4242"}' $null
    Assert ($rFs3.code -eq 200) "the same code pairs once the file is writable again"
    Assert ((($rFs3.body | ConvertFrom-Json).token).Length -eq 64) "the retried pair returns a real token"

    # The old "expired code answers 410" section was removed: the helper (BingeMote PC 1.9 baseline, 5ef5b68) has
    # no pairing-code expiry (HelperWindow.TickStatus: "codes never expire"), no ZEPHYR_VLC_REMOTE_PAIR_CODE_EXPIRES_PAST
    # handler exists anywhere under windows/, and no earlier CI run reached this section (the harness stopped
    # at the long-clip assert first). Wrong-code lockout (5 tries, 429) and the pair-spent paths stay covered above.

    if ($script:assertCount -lt 80) { throw "only $script:assertCount assertions ran - the harness did not exercise the full flow" }
    Write-Host "HELPER E2E PASSED ($script:assertCount assertions)"
} finally {
    if ($p -and -not $p.HasExited) { Stop-HelperVerified }
    . (Join-Path $PSScriptRoot 'zephyr_fw_assert.ps1'); Remove-ZJournaledRules 'ZephyrVlcRemote'; Remove-ZPlantedLegacyRules @('Zephyr VLC Remote','Zephyr VLC Remote Helper','Zephyr VLC Remote VLC')
}
