param([switch]$HomeOnly, [switch]$Narrow)
# Real-desktop capture of the actual ZephyrPlayer.exe on the Windows runner.
# Framing rules (review grade): the app window is resized to fit the
# runner's 1024x768 virtual screen so NO part is clipped, and every capture is
# cropped to the app's own window rect - runner terminals/logs/taskbar never
# appear in UI evidence. Captures: home, settings top + scrolled bottom,
# player with a REAL video fixture + real mouse event (controls shown) in
# windowed and fullscreen modes. The note file reports pixel verdicts honestly.
# Any incomplete capture fails this step: silent success with no images is
# not evidence.
$ErrorActionPreference = 'Continue'
$note = "$env:RUNNER_TEMP/pc-desktop-note.txt"
# Secure mode is HTTPS only: every request to the Player goes over HTTPS pinned to its own identity (same helper the installed-exe smokes use).
. "$PSScriptRoot/zephyr_tls_pin.ps1"
# Fresh forensics for this run: the app writes ZephyrPlayer-crash.log on any
# unhandled failure; printed below whenever a window never appears.
$crashLog = Join-Path $env:TEMP 'ZephyrPlayer-crash.log'
Remove-Item $crashLog -ErrorAction SilentlyContinue
function DumpCrashLog($why) {
    if (Test-Path $crashLog) {
        Write-Host "::error::app crash log after: $why"
        Write-Host "app crash log: $((Get-Item $crashLog).Length) bytes, $(@(Get-Content $crashLog | Where-Object { $_ -match '^\[[^\]]+\] (dispatcher|unhandled|task|tray):' }).Count) entries; text withheld from the public log"
    }
}

# Firewall + listen permission via the app's own setup step (round-6 N-8 shape:
# TCP program=System/47824 and UDP exe/8490, each Private+LocalSubnet and Public+LocalSubnet4,
# URL ACL scoped to this user). The runner is elevated, so the same code the
# explained first-run elevation takes runs headless. (The old inline rules used
# the wrong discovery port and a program-less TCP rule that http.sys ignores.)
$sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$fw = Start-Process "windows/capture-out/ZephyrPlayer.exe" -ArgumentList '--install-firewall',$sid -PassThru -Wait -WindowStyle Hidden
if ($fw.ExitCode -ne 0) {
    Write-Host "passed SID: $sid"
    $aclAll = netsh http show urlacl | Out-String
    $block = ($aclAll -split "\r?\n\r?\n" | Where-Object { $_ -match ':47824/' } | Select-Object -First 1)
    Write-Host "47824 reservation after setup:"; Write-Host $block
    throw "capture firewall setup exit $($fw.ExitCode)"
}

Add-Type -AssemblyName System.Drawing, System.Windows.Forms
# Top-level types (a struct declared inside -MemberDefinition becomes nested
# and cannot be referenced as [W.RECT]; that bug silently zeroed captures).
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public struct ZRECT { public int Left, Top, Right, Bottom; }
public static class ZWU32 {
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int X, int Y);
    [DllImport("user32.dll")] public static extern int GetSystemMetrics(int n);
    [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hWnd, IntPtr after, int X, int Y, int cx, int cy, uint flags);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out ZRECT r);
    [DllImport("user32.dll")] public static extern bool SystemParametersInfo(int uAction, int uParam, ref ZRECT lpvParam, int fuWinIni);
    [DllImport("user32.dll")] public static extern void mouse_event(uint f, uint dx, uint dy, int data, UIntPtr extra);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hWnd, uint msg, System.IntPtr w, System.IntPtr l);
    [DllImport("dwmapi.dll")] public static extern int DwmGetWindowAttribute(IntPtr hWnd, int attr, out ZRECT r, int size);
    [DllImport("dwmapi.dll", EntryPoint="DwmGetWindowAttribute")] static extern int DwmGetWindowAttributeInt(IntPtr hWnd, int attr, out int v, int size);
    public static bool HwndVisible(IntPtr h) { return IsWindowVisible(h); }
    // DWMWA_CLOAKED (14): 0 = rendering; 1/2/4 = cloaked (app/shell/inherited).
    // A cloaked window keeps sane frame/window rects but renders NOTHING, so a
    // screen grab of its rect shows whatever is behind it (run 40989952680 mode).
    public static int DwmCloaked(IntPtr h) { int v = -1; DwmGetWindowAttributeInt(h, 14, out v, 4); return v; }
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc cb, IntPtr l);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int GetWindowTextW(IntPtr h, System.Text.StringBuilder sb, int max);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] static extern IntPtr GetWindow(IntPtr h, uint cmd);
    public static IntPtr OwnerOf(IntPtr h) { return GetWindow(h, 4 /* GW_OWNER */); }
    delegate bool EnumProc(IntPtr h, IntPtr l);
    public static IntPtr FindByTitle(uint pid, string title) {
        IntPtr found = IntPtr.Zero;
        EnumWindows((h, l) => {
            GetWindowThreadProcessId(h, out uint wp);
            if (wp != pid || !IsWindowVisible(h)) return true;
            var sb = new System.Text.StringBuilder(256);
            GetWindowTextW(h, sb, 256);
            if (sb.ToString() == title) { found = h; return false; }
            return true;
        }, IntPtr.Zero);
        return found;
    }
    public static System.Collections.Generic.List<string> AllTitles(uint pid) {
        var list = new System.Collections.Generic.List<string>();
        EnumWindows((h, l) => {
            GetWindowThreadProcessId(h, out uint wp);
            if (wp != pid) return true;
            var sb = new System.Text.StringBuilder(256);
            GetWindowTextW(h, sb, 256);
            list.Add((IsWindowVisible(h) ? "[visible] " : "[hidden] ") + sb.ToString());
            return true;
        }, IntPtr.Zero);
        return list;
    }
    public static System.Collections.Generic.List<IntPtr> FindAllByTitle(uint pid, string title) {
        var list = new System.Collections.Generic.List<IntPtr>();
        EnumWindows((h, l) => {
            GetWindowThreadProcessId(h, out uint wp);
            if (wp != pid || !IsWindowVisible(h)) return true;
            var sb = new System.Text.StringBuilder(256);
            GetWindowTextW(h, sb, 256);
            if (sb.ToString() == title) list.Add(h);
            return true;
        }, IntPtr.Zero);
        return list;
    }
    public static System.Collections.Generic.List<IntPtr> FindAllVisible(uint pid) {
        var list = new System.Collections.Generic.List<IntPtr>();
        EnumWindows((h, l) => {
            GetWindowThreadProcessId(h, out uint wp);
            if (wp != pid || !IsWindowVisible(h)) return true;
            var sb = new System.Text.StringBuilder(256);
            GetWindowTextW(h, sb, 256);
            if (sb.Length > 0) list.Add(h);
            return true;
        }, IntPtr.Zero);
        return list;
    }
}
'@
$vs = [System.Windows.Forms.SystemInformation]::VirtualScreen
$SWP_NOZORDER = 0x4; $MOUSEEVENTF_WHEEL = 0x0800

function CaptureWindow($hWnd, $path) {
    # Crop to the app's own window rect: no runner chrome in UI evidence.
    # Names are reused (cycle files, paused2): remove any earlier file so a failed capture can never leave a stale image for the measurers.
    Remove-Item -LiteralPath $path -Force -ErrorAction SilentlyContinue
    if ($hWnd -eq [System.IntPtr]::Zero) { Write-Host "::error::no window handle for $path - capture skipped"; return "0 x 0" }
    # Rendering guards: a hidden or DWM-cloaked window keeps SANE frame/window
    # rects but paints nothing - CopyFromScreen then grabs desktop + whatever
    # window is behind it, which is exactly the 40989952680 evidence-corruption
    # mode (offset player, clipped chrome/bar, desktop in frame). Fail closed.
    if (-not [ZWU32]::HwndVisible($hWnd)) {
        # Evidence for the failure: which Player processes and windows exist right now.
        foreach ($zp in @(Get-Process ZephyrPlayer -ErrorAction SilentlyContinue)) { Write-Host "diag: ZephyrPlayer pid=$($zp.Id) exited=$($zp.HasExited) mainTitle='$($zp.MainWindowTitle)'"; foreach ($t in [ZWU32]::AllTitles([uint32]$zp.Id)) { Write-Host "diag:   window $t" } }
        if (-not (Get-Process ZephyrPlayer -ErrorAction SilentlyContinue)) { Write-Host "diag: no ZephyrPlayer process is running" }
        DumpCrashLog "hwnd $hWnd not visible for $path"
        throw "CaptureWindow: hwnd $hWnd is not visible for $path - capture would grab other on-screen content" }
    $cloakState = [ZWU32]::DwmCloaked($hWnd)
    if ($cloakState -gt 0) { throw "CaptureWindow: hwnd $hWnd is DWM-cloaked ($cloakState) for $path - its rects are stale and the grab would show other content" }
    # CopyFromScreen grabs whatever is ON SCREEN in the rect: re-assert topmost
    # immediately before the grab, or the runner console / taskbar (also topmost)
    # lands in the evidence and covers the bar (67b6ee4 controls capture).
    [ZWU32]::SetWindowPos($hWnd, [System.IntPtr]::new(-1), 0, 0, 0, 0, 0x13) | Out-Null  # TOPMOST|NOMOVE|NOSIZE|NOACTIVATE
    Start-Sleep -Milliseconds 250
    # DWMWA_EXTENDED_FRAME_BOUNDS (9): the window's REAL visible bounds.
    # GetWindowRect includes the invisible drop-shadow ring; through that ring
    # the runner's console/taskbar pixels bleed into UI evidence.
    $r = [ZRECT]::new()
    $dwmOk = ([ZWU32]::DwmGetWindowAttribute($hWnd, 9, [ref]$r, 16) -eq 0)
    if (-not $dwmOk) {
        if (-not [ZWU32]::GetWindowRect($hWnd, [ref]$r)) { Write-Host "::error::GetWindowRect failed for hwnd $hWnd"; return "0 x 0" }
    }
    # Geometry agreement: the frame bounds must sit inside GetWindowRect's
    # invisible-border envelope (any edge may carry the ~7px border; the
    # --fullscreen window showed 7px on all four in run 40996037753). If they
    # disagree, the DWM rect is stale (or the
    # handle is not the rendered window) and CopyFromScreen would grab desktop +
    # a shifted player - the run 40989952680 false-fail mode. One bounded
    # re-assert + re-read, then throw WITH the rects: a capture whose crop does
    # not match its window is decisive-logging-worthy, never silent evidence.
    $wr = [ZRECT]::new(); [void][ZWU32]::GetWindowRect($hWnd, [ref]$wr)
    if ($dwmOk) {
        $dL = $r.Left - $wr.Left; $dT = $r.Top - $wr.Top; $dR = $wr.Right - $r.Right; $dB = $wr.Bottom - $r.Bottom
        if ($dL -lt -2 -or $dL -gt 14 -or $dT -lt -2 -or $dT -gt 14 -or $dR -lt -2 -or $dR -gt 14 -or $dB -lt -2 -or $dB -gt 14) {
            [ZWU32]::SetWindowPos($hWnd, [System.IntPtr]::new(-1), 0, 0, 0, 0, 0x13) | Out-Null  # TOPMOST|NOMOVE|NOSIZE|NOACTIVATE
            Start-Sleep -Milliseconds 400
            $r = [ZRECT]::new()
            [void][ZWU32]::DwmGetWindowAttribute($hWnd, 9, [ref]$r, 16)
            $wr = [ZRECT]::new(); [void][ZWU32]::GetWindowRect($hWnd, [ref]$wr)
            $dL = $r.Left - $wr.Left; $dT = $r.Top - $wr.Top; $dR = $wr.Right - $r.Right; $dB = $wr.Bottom - $r.Bottom
            if ($dL -lt -2 -or $dL -gt 14 -or $dT -lt -2 -or $dT -gt 14 -or $dR -lt -2 -or $dR -gt 14 -or $dB -lt -2 -or $dB -gt 14) {
                throw "CaptureWindow: frame/window bounds disagree for hwnd ${hWnd} ($path): frame=($($r.Left),$($r.Top),$($r.Right),$($r.Bottom)) window=($($wr.Left),$($wr.Top),$($wr.Right),$($wr.Bottom)) delta=($dL,$dT,$dR,$dB)"
            }
        }
    }
    $r.Left += 2; $r.Top += 2; $r.Right -= 2; $r.Bottom -= 2
    $w = $r.Right - $r.Left; $h = $r.Bottom - $r.Top
    if ($w -le 0 -or $h -le 0) { Write-Host "::error::zero-size window rect for hwnd $hWnd ($w x $h) - capture skipped"; return "0 x 0" }
    $bmp = New-Object System.Drawing.Bitmap $w, $h
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.CopyFromScreen($r.Left, $r.Top, 0, 0, $bmp.Size)
    $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose()
    "$(Split-Path $path -Leaf): frame=($($r.Left),$($r.Top),$($r.Right),$($r.Bottom)) window=($($wr.Left),$($wr.Top),$($wr.Right),$($wr.Bottom)) size=${w}x${h}" | Add-Content "$env:RUNNER_TEMP/pc-capture-bounds.txt"
    return "$w x $h"
}
function CountColored($path, $y0frac, $y1frac) {
    if (-not (Test-Path $path)) { return 0 }
    $bmp = [System.Drawing.Image]::FromFile($path)
    $w = $bmp.Width; $h = $bmp.Height; $nb = 0
    for ($x = 0; $x -lt $w; $x += 5) {
        for ($y = [int]($h * $y0frac); $y -lt [int]($h * $y1frac); $y += 5) {
            $c = $bmp.GetPixel($x, $y)
            if ($c.R -gt 60 -or $c.G -gt 60 -or $c.B -gt 60) { $nb++ }
        }
    }
    $bmp.Dispose()
    return $nb
}
function CountDiff($pathA, $pathB, $x0f, $x1f, $y0f, $y1f) {
    # Sampled pixel diff between two captures of the same window region:
    # the functional-smoke verdict primitive (state change => pixels change).
    if (-not (Test-Path $pathA) -or -not (Test-Path $pathB)) { return -1 }
    $a = [System.Drawing.Image]::FromFile($pathA); $b = [System.Drawing.Image]::FromFile($pathB)
    $n = 0
    for ($x = [int]($a.Width * $x0f); $x -lt [int]($a.Width * $x1f); $x += 3) {
        for ($y = [int]($a.Height * $y0f); $y -lt [int]($a.Height * $y1f); $y += 3) {
            $ca = $a.GetPixel($x, $y); $cb = $b.GetPixel($x, $y)
            if ([math]::Abs($ca.R - $cb.R) -gt 24 -or [math]::Abs($ca.G - $cb.G) -gt 24 -or [math]::Abs($ca.B - $cb.B) -gt 24) { $n++ }
        }
    }
    $a.Dispose(); $b.Dispose()
    return $n
}
# Pixel metrics via LockBits (fast byte-array scans - GetPixel loops are minutes-slow).
# These judge ACTUAL content, not brightness (the 67b6ee4 brightness count mistook the
# test pattern's own rainbow strip for the bar):
#  - Measure-Bar: the bar's orange Play disc / seek fill (#F97C02 ombre) anywhere in
#    the band, and the seek track: a long run of the track's flat gray (#4A4A52).
#    Video gradients are saturated, not that exact gray; orange video content alone
#    never comes with the track run, so the AND rejects painted frames.
#  - Measure-Video: SATURATED pixels (max-min channel > 60, max > 100). Black, white
#    and gray transients (unrendered window) are not saturated.
function Load-Band($path, $y0frac, $y1frac) {
    $bmp = [System.Drawing.Image]::FromFile($path)
    $w = $bmp.Width; $h = $bmp.Height
    $y0 = [int]($h * $y0frac); $hh = [int]($h * $y1frac) - $y0
    $rect = New-Object System.Drawing.Rectangle(0, $y0, $w, $hh)
    $data = $bmp.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $len = [math]::Abs($data.Stride) * $hh
    $bytes = [byte[]]::new($len)
    [System.Runtime.InteropServices.Marshal]::Copy($data.Scan0, $bytes, 0, $len)
    $stride = [math]::Abs($data.Stride)
    $bmp.UnlockBits($data)
    $bmp.Dispose()
    return @{ B = $bytes; S = $stride; W = $w; H = $hh }
}
function Measure-Video($path) {
    if (-not (Test-Path $path)) { return 0 }
    $band = Load-Band $path 0.10 0.70
    $sat = 0
    for ($y = 0; $y -lt $band.H; $y += 3) {
        for ($x = 0; $x -lt $band.W; $x += 3) {
            $o = $y * $band.S + $x * 4
            $b = $band.B[$o]; $g = $band.B[$o + 1]; $r = $band.B[$o + 2]
            $mx = [math]::Max($r, [math]::Max($g, $b)); $mn = [math]::Min($r, [math]::Min($g, $b))
            if ($mx - $mn -gt 60 -and $mx -gt 100) { $sat++ }
        }
    }
    return $sat
}
function Measure-Bar($path) {
    if (-not (Test-Path $path)) { return @(0, 0) }
    # Signature recalibrated for the Design Language bar (the 3.3.3 redesign dropped
    # the golden ElapsedText: labels are now TextBrush #F5F5F7, the accent lives on
    # the filled Play disc, the seek fill and the thumb stroke; the track is the
    # flat #4A4A52 TrackBrush). orange = brand-orange pixels anywhere in the band
    # (the filled disc scores in the hundreds at capture scale). trackRun = longest
    # per-row run of track gray as % of width; edge-touching runs count here because
    # window chrome is #0C0C0E/#26262D, never #4A4A52 - the old bright near-gray
    # rule had to reject edge runs because the taskbar separator matched it.
    # The bar gate is orange>=30 + trackRun>=12; a post-autohide frame scores 0/0.
    # The control gate matches (>=30 / >=12). The redesigned bar is a ~280px card whose
    # seek track is ~160px, about 20% of an 800px frame (measured on the CI control
    # render, run 48246596305), so the old 30% could never pass. 12% sits well under the
    # real 20% and far above a hidden bar (0%); the exact #4A4A52 colour still rejects
    # everything that is not the track.
    # The bar body occupies roughly the bottom third (about y 0.64-0.95 in an 800x500
    # capture; the time labels ~0.67, the seek track ~0.72-0.82). A 0.75+ band
    # missed BOTH signatures (round-7 review C). 0.55 keeps full margin while the
    # track-run's exact-gray requirement still rejects the test pattern's own content.
    # The band stops at 0.93: below that sits window chrome / the taskbar top
    # separator - a full-width RGB(190,190,190) line there satisfies the near-gray
    # rule and scored seekRun=100% over a genuinely hidden bar (run 40960360181).
    $band = Load-Band $path 0.55 0.93
    $orange = 0; $bestRun = 0
    for ($y = 0; $y -lt $band.H; $y++) {
        $run = 0
        for ($x = 0; $x -lt $band.W; $x++) {
            $o = $y * $band.S + $x * 4
            $b = $band.B[$o]; $g = $band.B[$o + 1]; $r = $band.B[$o + 2]
            # Brand orange: #F97C02 (seek fill, thumb stroke) and the lighter top of
            # the Play-disc ombre (#FA9635). b<70 keeps both ends of the ombre.
            if ($r -gt 225 -and $g -gt 115 -and $g -lt 185 -and $b -lt 70) { $orange++ }
            # Track gray #4A4A52, tight tolerance: nothing else in the window or the
            # chrome is this exact flat gray (card #26262D, outline #3A3A43 both miss).
            if ([math]::Abs($r - 74) -lt 16 -and [math]::Abs($g - 74) -lt 16 -and [math]::Abs($b - 82) -lt 16) { $run++ } else {
                if ($run -gt $bestRun) { $bestRun = $run }
                $run = 0
            }
        }
        # Edge-touching runs count for the track color (see the calibration note).
        if ($run -gt $bestRun) { $bestRun = $run }
    }
    return @($orange, [int](100.0 * $bestRun / $band.W))
}
function ClickAt($xf, $yf) {
    # Real mouse click at a window-relative fraction (real functional input,
    # no test hooks): move, press, release.
    [ZWU32]::SetCursorPos([int]($vs.Width * $xf), [int]($vs.Height * $yf)) | Out-Null
    Start-Sleep -Milliseconds 250
    [ZWU32]::mouse_event(0x0002, 0, 0, 0, [System.UIntPtr]::Zero)  # LEFTDOWN
    Start-Sleep -Milliseconds 60
    [ZWU32]::mouse_event(0x0004, 0, 0, 0, [System.UIntPtr]::Zero)  # LEFTUP
    Start-Sleep -Milliseconds 700
}
function StopZephyr { Get-Process ZephyrPlayer -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep -Seconds 2 }
function Get-Http($method, $path, $token, $body) {
    # Status code only; an unreachable server is -1, never "fine".
    try {
        $r = Invoke-ZephyrTls $method $path $token $body
        if ($r.Status -eq 0) { return -1 }
        return [int]$r.Status
    } catch { return -1 }
}
# Like Invoke-RestMethod: a non-2xx or unreachable answer is an error, never a silent pass.
function Send-ZephyrOk($method, $path, $body) {
    $r = Invoke-ZephyrTls $method $path 'ci-capture-token' $body
    if ($r.Status -lt 200 -or $r.Status -gt 299) { throw "$method $path answered $($r.Status) over HTTPS" }
    return $r
}
function Close-PairingWindow($proc) {
    # A fresh profile auto-shows the pairing screen over Home; close it so the
    # captures show the grid itself. WM_CLOSE keeps this a real UI close.
    # The first-run Settings window can appear AFTER this runs (it is created on
    # the dispatcher, not necessarily before the player HWND exists), so a single
    # find-and-close can miss it and leave it covering the player for the whole
    # leg. Poll: wait for it to appear if it is going to, close every surface
    # that shows, and return only once none remains - or when none ever came.
    $seen = $false
    for ($i = 0; $i -lt 16; $i++) {
        $settings = [ZWU32]::FindByTitle($proc.Id, 'Zephyr Settings')
        $pw = [ZWU32]::FindByTitle($proc.Id, 'Zephyr Player - Pair your phone')
        if ($settings -eq [System.IntPtr]::Zero -and $pw -eq [System.IntPtr]::Zero) {
            if ($seen) { return }          # was open, now closed and stayed closed
            if ($i -ge 7) { return }       # never appeared within ~3.5s: nothing to close
            Start-Sleep -Milliseconds 500
            continue
        }
        $seen = $true
        if ($settings -ne [System.IntPtr]::Zero) { [ZWU32]::PostMessage($settings, 0x0010, [System.IntPtr]::Zero, [System.IntPtr]::Zero) | Out-Null }
        if ($pw -ne [System.IntPtr]::Zero) { [ZWU32]::PostMessage($pw, 0x0010, [System.IntPtr]::Zero, [System.IntPtr]::Zero) | Out-Null }
        Start-Sleep -Milliseconds 500
    }
}
function FitWindow($hWnd) {
    # Whole window inside the WORK AREA (screen minus taskbar), top-left aligned:
    # no part of the player - including the bottom control row - sits under the
    # taskbar, and no taskbar pixels (its top separator is a full-width light-gray
    # line) land in the evidence. 10px bottom margin keeps the window's invisible
    # DWM border off the taskbar edge; window-height variance previously decided
    # whether that separator fell inside the measured band (runs 40893158780 vs
    # 40960360181). HWND_TOPMOST (-1) kept so nothing else overlaps either.
    $wa = [ZRECT]::new()
    [ZWU32]::SystemParametersInfo(0x0030 <# SPI_GETWORKAREA #>, 0, [ref]$wa, 0) | Out-Null
    $wantW = $wa.Right - $wa.Left
    $wantH = $wa.Bottom - $wa.Top - 10
    # VERIFY the fitted geometry landed. An externally positioned WPF window can
    # be re-placed by a late dispatcher/layout pass (startup/cascade position)
    # after SetWindowPos returns; every later capture then crops the rect the
    # window USED to occupy and grabs desktop + a down-right-shifted player with
    # clipped chrome and a clipped control bar (run 40989952680, offset ~20,25px,
    # windowed mouse-recovery 20/20 false fail). Bounded re-fit, then fail
    # loudly with every rect logged instead of producing misleading evidence.
    for ($try = 0; $try -lt 4; $try++) {
        [ZWU32]::SetWindowPos($hWnd, [System.IntPtr]::new(-1), $wa.Left, $wa.Top, $wantW, $wantH, 0) | Out-Null
        Start-Sleep -Milliseconds 700
        # SetWindowPos positions the WINDOW rect; the DWM frame sits ~7px inside
        # it (run 40993947776 calibration: requested (0,0) 1024x710 settled at
        # window=(0,0,1024,710) exactly, frame=(7,0,1017,703)). Verify against
        # GetWindowRect - the rect SetWindowPos actually controls.
        $wr = [ZRECT]::new(); [void][ZWU32]::GetWindowRect($hWnd, [ref]$wr)
        if ([Math]::Abs($wr.Left - $wa.Left) -le 4 -and [Math]::Abs($wr.Top - $wa.Top) -le 4 -and
            [Math]::Abs(($wr.Right - $wr.Left) - $wantW) -le 4 -and [Math]::Abs(($wr.Bottom - $wr.Top) - $wantH) -le 4) {
            return
        }
    }
    $fr = [ZRECT]::new()
    [void][ZWU32]::DwmGetWindowAttribute($hWnd, 9, [ref]$fr, 16)
    throw "FitWindow: window did not settle at ($($wa.Left),$($wa.Top)) ${wantW}x${wantH}; window=($($wr.Left),$($wr.Top),$($wr.Right),$($wr.Bottom)) frame=($($fr.Left),$($fr.Top),$($fr.Right),$($fr.Bottom)) workarea=($($wa.Left),$($wa.Top),$($wa.Right),$($wa.Bottom))"
}
function Wait-MainWindow($proc, $seconds) {
    # WPF can take a while to create its HWND on a cold runner; poll instead
    # of assuming the window exists after a fixed sleep.
    for ($i = 0; $i -lt ($seconds * 2); $i++) {
        $proc.Refresh()
        # First-run Settings can be the process main HWND. Select the actual
        # Player/Home title, never whatever window last gained focus.
        $candidate = [ZWU32]::FindByTitle($proc.Id, 'Zephyr Player')
        if ($candidate -ne [System.IntPtr]::Zero) { return $candidate }
        Start-Sleep -Milliseconds 500
    }
    Write-Host "::error::process $($proc.Id) had no main window after $seconds s (HasExited=$($proc.HasExited))"
    DumpCrashLog "process $($proc.Id) no main window"
    return [System.IntPtr]::Zero
}
function Wait-PlaybackWindow($proc, $seconds) {
    # --play starts on Home and then swaps to the player window; both are titled
    # "Zephyr Player" (product behavior: Home hides when playback shows). Wait for
    # the swap: the video host window is visible AND exactly one visible
    # "Zephyr Player" window remains, stable across two polls. Never mask a product
    # state: if the swap does not happen, report both windows and return zero.
    $last = [System.IntPtr]::Zero; $stable = 0
    for ($i = 0; $i -lt ($seconds * 4); $i++) {
        $proc.Refresh()
        $host_ = [ZWU32]::FindByTitle($proc.Id, 'LibVLCSharp.WPF')
        $all = @([ZWU32]::FindAllByTitle($proc.Id, 'Zephyr Player'))
        # Only the player window (MainWindow) hosts the VideoView; Home has none. When the
        # video host is owned by a window, that owner must be the chosen one (never Home).
        $owner = if ($host_ -ne [System.IntPtr]::Zero) { [ZWU32]::OwnerOf($host_) } else { [System.IntPtr]::Zero }
        # LibVLCSharp.WPF 3.x ForegroundWindow is a top-level Window titled "LibVLCSharp.WPF" with
        # Owner = the window containing the VideoView (MainWindow), so GW_OWNER must equal the player. No owner-0 fallback.
        $ownerOk = ($owner -ne [System.IntPtr]::Zero) -and ($all.Count -eq 1 -and $owner -eq $all[0])
        if ($host_ -ne [System.IntPtr]::Zero -and $all.Count -eq 1 -and $ownerOk) {
            if ($all[0] -eq $last) { $stable++ } else { $last = $all[0]; $stable = 1 }
            if ($stable -ge 2) { Write-Host "playback window: hwnd=$($all[0]) videoHostOwner=$owner"; return $all[0] }
        } else { $stable = 0 }
        Start-Sleep -Milliseconds 250
    }
    Write-Host "diag: videoHost=$host_ owner=$owner"
    Write-Host "::error::playback window swap did not settle after $seconds s: videoHost=$([ZWU32]::FindByTitle($proc.Id, 'LibVLCSharp.WPF')) visibleZephyrPlayerWindows=$(@([ZWU32]::FindAllByTitle($proc.Id, 'Zephyr Player')).Count)"
    foreach ($t in [ZWU32]::AllTitles($proc.Id)) { Write-Host "diag:   window $t" }
    DumpCrashLog "process $($proc.Id) playback window did not settle"
    return [System.IntPtr]::Zero
}
function WakeControls() {
    # Real mouse event over the video area: WPF OnMouseMove reveals the bar.
    [ZWU32]::SetCursorPos([int]($vs.Width / 2), [int]($vs.Height / 2)) | Out-Null
    Start-Sleep -Milliseconds 300
    [ZWU32]::SetCursorPos([int]($vs.Width / 2 + 12), [int]($vs.Height / 2)) | Out-Null
    Start-Sleep -Milliseconds 800
}

# Tiny known video fixture: moving test pattern, provable on-screen pixels.
choco install ffmpeg --no-progress -y | Out-Null
# Resolve ffmpeg honestly: the choco shim path is not guaranteed (transient
# shim/install failures previously hard-failed here). PATH first, then the
# shim, then the package tree; a real miss throws instead of a wrong-path error.
$ffmpeg = (Get-Command ffmpeg.exe -ErrorAction SilentlyContinue).Source
if (-not $ffmpeg -and (Test-Path 'C:\ProgramData\chocolatey\bin\ffmpeg.exe')) { $ffmpeg = 'C:\ProgramData\chocolatey\bin\ffmpeg.exe' }
if (-not $ffmpeg) {
    $ffhit = Get-ChildItem 'C:\ProgramData\chocolatey\lib' -Recurse -Filter ffmpeg.exe -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($ffhit) { $ffmpeg = $ffhit.FullName }
}
if (-not $ffmpeg) { throw 'ffmpeg unavailable after choco install' }
$mp4 = "$env:RUNNER_TEMP/clip.mp4"
$streamFixture = Join-Path $env:RUNNER_TEMP "s/tok"
New-Item -ItemType Directory -Path $streamFixture -Force | Out-Null
# Long enough for every leg of the bar proof (a 30s clip ENDED mid-proof: the last
# phonestart poll frame already showed the counter at 29s - round-7 review C).
& $ffmpeg -y -f lavfi -i "testsrc=duration=600:size=320x240:rate=10" -pix_fmt yuv420p $mp4 2>$null

Copy-Item $mp4 (Join-Path $streamFixture "1") -Force

# Populated-grid evidence: distinct REAL bitmaps per tile, fed through the app's
# ZEPHYR_THUMB_FIXTURE_DIR evidence seam. Whether THIS runner's shell can produce
# real video thumbnails is OPEN: the earlier probe passed a forward-slash path and
# a zero size (E_INVALIDARG), so its "factory-unavailable" said nothing about
# handler support. The fixed probe below reports each stage's own HRESULT.
# Filenames match the library entries below: "<entry name>.png".
$thumbDir = Join-Path $env:RUNNER_TEMP 'thumb-fixture'
New-Item -ItemType Directory -Force $thumbDir | Out-Null
& $ffmpeg -y -f lavfi -i "testsrc=duration=1:size=256x256:rate=1" -frames:v 1 (Join-Path $thumbDir 'Kids.png') 2>$null
& $ffmpeg -y -f lavfi -i "smptebars=duration=1:size=256x256:rate=1" -frames:v 1 (Join-Path $thumbDir 'Big Buck Bunny (clip).mp4.png') 2>$null
& $ffmpeg -y -f lavfi -i "mandelbrot=size=256x256" -frames:v 1 (Join-Path $thumbDir 'Zephyr Demo Reel.mp4.png') 2>$null

# Honest probe: does THIS runner's shell produce a real video thumbnail? Same
# COM API the app uses (IShellItemImageFactory, THUMBNAILONLY). The result is
# recorded in the capture notes so the seam's reason is verifiable, not asserted.
$probe = Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class ThumbProbe {
    [ComImport, Guid("bcc18b79-ba16-442f-80c4-8a59c393c463"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellItemImageFactory { void GetImage(SIZE size, int flags, out IntPtr phbm); }
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, PreserveSig = true)]
    private static extern int SHCreateItemFromParsingName([MarshalAs(UnmanagedType.LPWStr)] string path, IntPtr pbc, [MarshalAs(UnmanagedType.LPStruct)] Guid riid, out IShellItemImageFactory f);
    [StructLayout(LayoutKind.Sequential)] private struct SIZE { public int cx; public int cy; public SIZE(int x, int y) { cx = x; cy = y; } }
    public static string Probe(string path) {
        // Diagnosis after hr=-2147024809 (E_INVALIDARG): the probe used to pass a
        // FORWARD-SLASH path and a ZERO size - both are argument errors, not proof
        // of a missing shell handler. Report each stage's own HRESULT.
        try {
            IShellItemImageFactory f;
            var hr = SHCreateItemFromParsingName(path, IntPtr.Zero, new Guid("bcc18b79-ba16-442f-80c4-8a59c393c463"), out f);
            if (hr != 0 || f == null) return "factory-unavailable hr=" + hr + " path=" + path;
            IntPtr h = IntPtr.Zero;
            try { f.GetImage(new SIZE(256, 256), 0x08, out h); } // THUMBNAILONLY
            catch (Exception ex) { return "getimage-error: " + ex.GetType().Name; }
            return h == IntPtr.Zero ? "null (no thumbnail handler on this runner)" : "bitmap-produced";
        } catch (Exception ex) { return "error: " + ex.GetType().Name; }
    }
}
"@ -PassThru
$probeResult = [ThumbProbe]::Probe((Join-Path $env:RUNNER_TEMP 'clip.mp4'))
Write-Output "SHELL_THUMB_PROBE: $probeResult"

$srv = Start-Process python -ArgumentList "scripts/range_server.py","$env:RUNNER_TEMP","8901" -PassThru -WindowStyle Hidden
Start-Sleep -Seconds 2

# 1) Home, full window fitted to the screen (no clipping, no terminal).
$p = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -PassThru
$hw = Wait-MainWindow $p 15
$alive = ($hw -ne [System.IntPtr]::Zero)
Close-PairingWindow $p
FitWindow $hw
$sz1 = CaptureWindow $hw "$env:RUNNER_TEMP/pc-desktop.png"
# The app is single-instance (mutex "ZephyrPlayer"): the settings launch below
# can only open its window after this first instance exits.
StopZephyr

# 1b) Home with the designated movies folder set: the populated library view.
$libDir = Join-Path $env:RUNNER_TEMP 'zephyr-library'
New-Item -ItemType Directory -Force $libDir | Out-Null
New-Item -ItemType Directory -Force (Join-Path $libDir 'Kids') | Out-Null
Copy-Item "$env:RUNNER_TEMP/clip.mp4" (Join-Path $libDir 'Big Buck Bunny (clip).mp4')
Copy-Item "$env:RUNNER_TEMP/clip.mp4" (Join-Path $libDir 'Zephyr Demo Reel.mp4')
$cfgDir = Join-Path $env:APPDATA 'ZephyrPlayer'
New-Item -ItemType Directory -Force $cfgDir | Out-Null
$libJson = $libDir -replace '\\','\\'
[IO.File]::WriteAllText((Join-Path $cfgDir 'settings.json'), "{`"LibraryFolder`":`"$libJson`"}")
[Environment]::SetEnvironmentVariable('ZEPHYR_CI_CAPTURE', '1', 'Process')
$prevFx = [Environment]::GetEnvironmentVariable('ZEPHYR_THUMB_FIXTURE_DIR','Process')
[Environment]::SetEnvironmentVariable('ZEPHYR_THUMB_FIXTURE_DIR', $thumbDir, 'Process')
# Test-only paired fixture avoids the intentional first-run Settings overlay, so the capture shows Home (both paths).
# The full path removes it again right after the Home capture (below): the later settings and pairing captures start unpaired, as before.
'[{"token":"home-visual-fixture","name":"CI phone"}]' | Set-Content (Join-Path $cfgDir 'paired.json')
if ($HomeOnly) {
    $history = @{}
    foreach ($file in Get-ChildItem $libDir -Filter '*.mp4') {
        $history[$file.FullName.ToUpperInvariant()] = @{ PositionMs=120000; DurationMs=600000; FileSize=$file.Length; ModifiedUtc=$file.LastWriteTimeUtc }
    }
    $history | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $cfgDir 'playback-history.json')
}
$pH = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -PassThru
[Environment]::SetEnvironmentVariable('ZEPHYR_THUMB_FIXTURE_DIR', $prevFx, 'Process')
$hwH = Wait-MainWindow $pH 15
Close-PairingWindow $pH
if ($hwH -ne [System.IntPtr]::Zero) {
    [ZWU32]::SetWindowPos($hwH, [System.IntPtr]::Zero, 30, 4, 940, 700, $SWP_NOZORDER) | Out-Null
    Start-Sleep -Milliseconds 900
}
[ZWU32]::SetForegroundWindow($hwH) | Out-Null
Start-Sleep -Seconds 2
Close-PairingWindow $pH
$sz1b = CaptureWindow $hwH "$env:RUNNER_TEMP/pc-home-library.png"
StopZephyr
if ($Narrow) {
    # Narrow-window renders for design review: Home with the library populated
    # and a playing window with the bar revealed, both at 480 px wide. Runs
    # while the paired fixture is still in place so no first-run overlay shows.
    $nx = [int](($vs.Width - 480) / 2)
    $pN = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -PassThru
    $hwN = Wait-MainWindow $pN 15
    Close-PairingWindow $pN
    if ($hwN -ne [System.IntPtr]::Zero) {
        [ZWU32]::SetWindowPos($hwN, [System.IntPtr]::Zero, $nx, 4, 480, 760, $SWP_NOZORDER) | Out-Null
        Start-Sleep -Seconds 2
    }
    [ZWU32]::SetForegroundWindow($hwN) | Out-Null
    Start-Sleep -Seconds 1
    $null = CaptureWindow $hwN "$env:RUNNER_TEMP/pc-home-narrow.png"
    StopZephyr
    $pN2 = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--play=http://127.0.0.1:8901/s/tok/1" -PassThru
    $hwN2 = Wait-PlaybackWindow $pN2 20
    Close-PairingWindow $pN2
    if ($hwN2 -ne [System.IntPtr]::Zero) {
        [ZWU32]::SetWindowPos($hwN2, [System.IntPtr]::new(-1), $nx, 4, 480, 760, 0) | Out-Null
        Start-Sleep -Seconds 3
    }
    WakeControls
    Start-Sleep -Milliseconds 700
    $null = CaptureWindow $hwN2 "$env:RUNNER_TEMP/pc-bar-narrow.png"
    StopZephyr
    Stop-Process -Id $srv.Id -Force -ErrorAction SilentlyContinue
    return
}
if (-not $HomeOnly) { Remove-Item (Join-Path $cfgDir 'paired.json') -Force -ErrorAction SilentlyContinue }
if ($HomeOnly) {
    if ($sz1b -eq '0 x 0') { throw 'Home visual capture missing' }
    Stop-Process -Id $srv.Id -Force -ErrorAction SilentlyContinue
    return
}
# Back to a clean first-run state for the sections below.
Remove-Item (Join-Path $cfgDir 'settings.json') -Force -ErrorAction SilentlyContinue

# 2) Settings over the app's own dark window (neutral backdrop), top + scrolled bottom.
$p2 = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--open-settings" -PassThru
# Player 3.3.3: Settings is an inline overlay inside the Home window, not a second
# window, so capture the Home window itself (title "Zephyr Player") with Settings open.
$sw = Wait-MainWindow $p2 15
if ($sw -eq [System.IntPtr]::Zero) { Write-Host "::error::settings (inline in Home) window handle never appeared" }
[ZWU32]::SetForegroundWindow($sw) | Out-Null
[ZWU32]::SetWindowPos($sw, [System.IntPtr]::new(-1), 4, 4, 1000, 720, 0) | Out-Null
Start-Sleep -Milliseconds 700
$sz3 = CaptureWindow $sw "$env:RUNNER_TEMP/pc-desktop-settings.png"
# The pinned bottom of the nav (Feedback & Updates, with the version) is a
# section SWITCH now, not a scroll: invoke the real "Updates" nav button
# through UI Automation and capture that section as the bottom evidence.
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$settingsRoot = [System.Windows.Automation.AutomationElement]::FromHandle($sw)
$updCond = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::AutomationIdProperty, 'NavUpdates')
$upd = $settingsRoot.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $updCond)
if ($upd -ne $null) {
    $upd.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
    Start-Sleep -Milliseconds 700
} else { Write-Host "::error::NavUpdates button not found via UIA" }
$sz4 = CaptureWindow $sw "$env:RUNNER_TEMP/pc-desktop-settings-updates.png"
StopZephyr

# 2b) Pairing screen (1.2.0: the dedicated pairing window replaced the banner).
$p2b = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--open-pairing" -PassThru
$null = Wait-MainWindow $p2b 15
$pw = [System.IntPtr]::Zero
for ($i = 0; $i -lt 20 -and $pw -eq [System.IntPtr]::Zero; $i++) {
    $pw = [ZWU32]::FindByTitle($p2b.Id, 'Zephyr Player - Pair your phone')
    if ($pw -eq [System.IntPtr]::Zero) { Start-Sleep -Milliseconds 500 }
}
if ($pw -eq [System.IntPtr]::Zero) { Write-Host "::error::pairing window handle never appeared" }
[ZWU32]::SetForegroundWindow($pw) | Out-Null
[ZWU32]::SetWindowPos($pw, [System.IntPtr]::new(-1), 40, 4, 560, 600, 0) | Out-Null
Start-Sleep -Milliseconds 900
$sz4b = CaptureWindow $pw "$env:RUNNER_TEMP/pc-desktop-pairing.png"
StopZephyr

# 2b-state) Player pairing STATE proofs (evidence repair c). The state is asserted through UI Automation and
# the paired.json file, not by the existence of a picture. Fixture tokens are labelled CI fixtures.
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
function Find-UiaById($rootEl, $id) {
    $cond = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::AutomationIdProperty, $id)
    return $rootEl.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $cond)
}
function Read-PairedEntries($path) {
    try { return @(Get-Content $path -Raw | ConvertFrom-Json) } catch { return $null }
}
function Open-PairingForState() {
    $p = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--open-pairing" -PassThru
    $script:PairingProc = $p
    $null = Wait-MainWindow $p 15
    $w = [System.IntPtr]::Zero
    for ($i = 0; $i -lt 20 -and $w -eq [System.IntPtr]::Zero; $i++) {
        $w = [ZWU32]::FindByTitle($p.Id, 'Zephyr Player - Pair your phone')
        if ($w -eq [System.IntPtr]::Zero) { Start-Sleep -Milliseconds 500 }
    }
    if ($w -eq [System.IntPtr]::Zero) { throw 'pairing window never appeared' }
    [ZWU32]::SetForegroundWindow($w) | Out-Null
    [ZWU32]::SetWindowPos($w, [System.IntPtr]::new(-1), 40, 4, 560, 600, 0) | Out-Null
    Start-Sleep -Milliseconds 1200
    return $w
}
$pairedStatePath = Join-Path $cfgDir 'paired.json'
$pairedStateBackup = if (Test-Path $pairedStatePath) { [IO.File]::ReadAllBytes($pairedStatePath) } else { $null }
$fgVerdict = 'NOT PROVEN'; $brVerdict = 'NOT PROVEN'
$fgDetail = ''; $brDetail = ''
try {
    # Remove: two fixture phones, remove one through the real button (and its confirm dialog), assert UI and file.
    '[{"token":"ci-forget-token-a","name":"CI phone A"},{"token":"ci-forget-token-b","name":"CI phone B"}]' | Set-Content $pairedStatePath
    $wF = Open-PairingForState
    $rootF = [System.Windows.Automation.AutomationElement]::FromHandle($wF)
    $fa = Find-UiaById $rootF 'Remove:CI phone A'; $fb = Find-UiaById $rootF 'Remove:CI phone B'
    if (-not $fa -or -not $fb) { throw "remove buttons before: A=$([bool]$fa) B=$([bool]$fb)" }
    $authA1 = Get-Http 'Get' '/control/status' 'ci-forget-token-a' $null
    $authB1 = Get-Http 'Get' '/control/status' 'ci-forget-token-b' $null
    $nBefore = (Read-PairedEntries $pairedStatePath).Count
    $null = CaptureWindow $wF "$env:RUNNER_TEMP/pc-pairing-two-phones.png"
    $fa.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
    # The production confirm dialog ("Remove <name>? ...") is modal; Enter presses its default Remove button.
    $dlg = [System.IntPtr]::Zero
    for ($i = 0; $i -lt 20 -and $dlg -eq [System.IntPtr]::Zero; $i++) {
        $dlg = [ZWU32]::FindByTitle($script:PairingProc.Id, 'Remove')
        if ($dlg -eq [System.IntPtr]::Zero) { Start-Sleep -Milliseconds 250 }
    }
    if ($dlg -eq [System.IntPtr]::Zero) { throw 'remove confirm dialog never appeared' }
    [ZWU32]::SetForegroundWindow($dlg) | Out-Null
    Start-Sleep -Milliseconds 300
    [System.Windows.Forms.SendKeys]::SendWait('{ENTER}')
    Start-Sleep -Milliseconds 1500
    $fa2 = Find-UiaById $rootF 'Remove:CI phone A'; $fb2 = Find-UiaById $rootF 'Remove:CI phone B'
    $authA2 = Get-Http 'Get' '/control/status' 'ci-forget-token-a' $null
    $authB2 = Get-Http 'Get' '/control/status' 'ci-forget-token-b' $null
    $after = Read-PairedEntries $pairedStatePath
    $null = CaptureWindow $wF "$env:RUNNER_TEMP/pc-pairing-after-forget.png"
    $remainName = if ($after -and $after.Count -ge 1) { "$($after[0].name)" } else { '' }
    if ($nBefore -eq 2 -and $after -and $after.Count -eq 1 -and -not $fa2 -and $fb2 -and $remainName -eq 'CI phone B' -and $authA1 -eq 200 -and $authB1 -eq 200 -and $authA2 -eq 401 -and $authB2 -eq 200) {
        $fgVerdict = 'PROVEN'
    }
    $fgDetail = "file entries $nBefore -> $(if ($after) { $after.Count } else { 'unreadable' }); A button after=$([bool]$fa2); B button after=$([bool]$fb2); remaining name matches B=$($remainName -eq 'CI phone B'); token A status $authA1 -> $authA2 (want 200 -> 401); token B status $authB1 -> $authB2 (want 200 -> 200)"
} catch { $fgDetail = "error: $($_.Exception.GetType().Name)" }
StopZephyr
try {
    # Broken store: an unreadable paired.json. Pair is off, the file is untouched, the screen is captured.
    [IO.File]::WriteAllText($pairedStatePath, '{ not valid json at all')
    $brBefore = [IO.File]::ReadAllBytes($pairedStatePath)
    $wB = Open-PairingForState
    $rootB = [System.Windows.Automation.AutomationElement]::FromHandle($wB)
    $pairBtn = Find-UiaById $rootB 'PairButton'; $resetBtn = Find-UiaById $rootB 'ResetPairingsButton'
    $pairEnabled = if ($pairBtn) { "$($pairBtn.Current.IsEnabled)" } else { 'missing' }
    $resetVisible = [bool]($resetBtn -and -not $resetBtn.Current.IsOffscreen)
    $codeEl = Find-UiaById $rootB 'PairCodeText'
    $codeShown = [bool]($codeEl -and $codeEl.Current.Name -match '\d' -and -not $codeEl.Current.IsOffscreen)
    $pairHttp = Get-Http 'Post' '/pair' $null '{"code":"000000"}'
    $null = CaptureWindow $wB "$env:RUNNER_TEMP/pc-pairing-broken-store.png"
    $brUnchanged = (Compare-Object $brBefore ([IO.File]::ReadAllBytes($pairedStatePath)) -SyncWindow 0) -eq $null
    if ($pairBtn -and $pairEnabled -eq 'False' -and $brUnchanged -and $resetVisible -and -not $codeShown -and $pairHttp -ne 200 -and $pairHttp -ne -1) { $brVerdict = 'PROVEN' }
    $brDetail = "Pair button enabled=$pairEnabled; reset button visible=$resetVisible; damaged file unchanged while the app ran=$brUnchanged; a pairing code showing=$codeShown; POST /pair status $pairHttp (must refuse)"
} catch { $brDetail = "error: $($_.Exception.GetType().Name)" }
StopZephyr
if ($pairedStateBackup) { [IO.File]::WriteAllBytes($pairedStatePath, $pairedStateBackup) } else { Remove-Item $pairedStatePath -Force -ErrorAction SilentlyContinue }

# 2b+) Tray ICON proof (round-3 P1): the icon must really exist in the
# notification area, not only its menu. Crop the bottom-right corner of the
# primary screen (the notification area) while the app runs.
$env:ZEPHYR_TRAY_DIAG = "$env:RUNNER_TEMP\pc-tray-diag.txt"
Remove-Item $env:ZEPHYR_TRAY_DIAG -Force -ErrorAction SilentlyContinue
$pIcon = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -PassThru
Start-Sleep -Seconds 5
# NEW-C2: the pixel crop alone cannot prove the icon - assert the app's own
# IsCreated report too (hidden overflow looks identical to missing).
$diagText = if (Test-Path $env:ZEPHYR_TRAY_DIAG) { (Get-Content $env:ZEPHYR_TRAY_DIAG -Raw).Trim() } else { "diag file missing" }
Write-Host "tray diag: $diagText"
if ($diagText -ne 'IsCreated=True') { Write-Host "::error::tray icon IsCreated proof failed: $diagText" }
$sw = [ZWU32]::GetSystemMetrics(0) # SM_CXSCREEN
$sh = [ZWU32]::GetSystemMetrics(1) # SM_CYSCREEN
if ($sw -le 0) { $sw = 1920 }; if ($sh -le 0) { $sh = 1080 }
$ibmp = New-Object System.Drawing.Bitmap 460, 64
$ig = [System.Drawing.Graphics]::FromImage($ibmp)
$ig.CopyFromScreen(($sw - 460), ($sh - 64), 0, 0, $ibmp.Size)
$ibmp.Save("$env:RUNNER_TEMP/pc-tray-icon.png")
$ig.Dispose(); $ibmp.Dispose()

# 2c) Tray menu, actual pixels: the CI-only --tray-menu arg pops the strip at a
# fixed screen point; this grabs the region (dark-renderer proof).
# NEW-C1: the single-instance mutex makes a second process signal Restore and
# exit before it builds a tray - stop the icon-proof process FIRST.
Stop-Process -Id $pIcon.Id -Force -ErrorAction SilentlyContinue
Start-Sleep -Seconds 2
Remove-Item Env:ZEPHYR_TRAY_DIAG -ErrorAction SilentlyContinue
$p2c = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--tray-menu" -PassThru
Start-Sleep -Seconds 4
$tbmp = New-Object System.Drawing.Bitmap 360, 170
$tg = [System.Drawing.Graphics]::FromImage($tbmp)
$tg.CopyFromScreen(40, 40, 0, 0, $tbmp.Size)
$tbmp.Save("$env:RUNNER_TEMP/pc-tray-menu.png")
$tg.Dispose(); $tbmp.Dispose()
StopZephyr

# 2d) PHONE-START BAR PROOF: playback is started and paused over
# real HTTP with the CI token - NO mouse events at all. The bar must show on start,
# hide on its own ~3s timer while playing, and stay while paused.
# C-1: the cursor must NOT sit over the window - a stray mouse-move from the
# window appearing under it would reveal the bar by itself. The window is sized
# smaller than the screen and the cursor parked at (5,5), provably outside it.
[ZWU32]::SetCursorPos(5, 5) | Out-Null
$pBar = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -PassThru
$hwHome = Wait-MainWindow $pBar 15
# /play opens a SEPARATE player window (App.xaml.cs ShowPlayerAndPlay); the home
# window is the process's MainWindowHandle and must NOT be topmost - put it at the
# BOTTOM of the z-order so the player window paints above it in the captures.
[ZWU32]::SetWindowPos($hwHome, [System.IntPtr]::new(1), 100, 100, 800, 500, 0) | Out-Null
# The first-run pairing window covers the video: close it like a user would.
# Close whichever first-run surface shows (Settings or the pairing window), same helper the other legs use.
Close-PairingWindow $pBar
$hdr = @{ Authorization = "Bearer ci-capture-token" }
# The control server comes up after the window exists: wait for a real answer
# instead of POSTing into a closed port and silently capturing the home window.
$ctrlUp = $false
foreach ($i in 1..40) {
    try { $c = New-Object Net.Sockets.TcpClient; $c.Connect('127.0.0.1', 47824); $c.Close(); $ctrlUp = $true; break }
    catch { Start-Sleep -Milliseconds 500 }
}
if (-not $ctrlUp) { throw "control server did not come up for the phone-start bar proof" }
# /play is the route the real phone uses to START playback (ZephyrClient.play): it
# hides Home and SHOWS the player window. /control/play only drives the current
# session (no Show) - using it here proved nothing about the phone-start flow.
$playResp = Invoke-ZephyrTls 'POST' '/play' 'ci-capture-token' '{"url":"http://127.0.0.1:8901/s/tok/1"}'
if ($playResp.Status -ne 200) { throw "phone-start play POST answered $($playResp.Status) over HTTPS (body of $("$($playResp.Body)".Length) chars withheld from the public log)" }
# Find the player window BY TITLE: Home and MainWindow are both titled "Zephyr
# Player", the pairing window has its own title, and any transient dialog (which
# once masqueraded as the player, then died mid-poll and left a stale handle) is
# excluded by the title match. The player window is the "Zephyr Player" window
# that is NOT the home window.
function Find-PlayerWindow($procId, $homeHwnd) {
    foreach ($h in [ZWU32]::FindAllByTitle($procId, 'Zephyr Player')) {
        if ($h -ne $homeHwnd) { return $h }
    }
    return [System.IntPtr]::Zero
}
$hwBar = [System.IntPtr]::Zero
foreach ($i in 1..40) {
    $hwBar = Find-PlayerWindow $pBar.Id $hwHome
    if ($hwBar -ne [System.IntPtr]::Zero) { break }
    Start-Sleep -Milliseconds 500
}
if ($hwBar -eq [System.IntPtr]::Zero) {
    # Diagnose, don't just fail: list every visible window this process owns,
    # grab the whole desktop, and dump the crash forensics.
    Write-Host "play POST answered $($playResp.StatusCode) (body withheld from the public log)"
    Write-Host "process alive: $(-not $pBar.HasExited)"
    foreach ($h in [ZWU32]::FindAllVisible($pBar.Id)) { Write-Host "visible window hwnd=$h" }
    $titles = [ZWU32]::AllTitles($pBar.Id)
    foreach ($t in $titles) { Write-Host "window title: [$t]" }
    $fs = New-Object System.Drawing.Bitmap $vs.Width, $vs.Height
    $fg = [System.Drawing.Graphics]::FromImage($fs)
    $fg.CopyFromScreen($vs.Left, $vs.Top, 0, 0, $fs.Size)
    $fs.Save("$env:RUNNER_TEMP/pc-bar-nowindow-fullscreen.png")
    $fg.Dispose(); $fs.Dispose()
    DumpCrashLog "no player window after /control/play"
    throw "phone-start bar proof: no player window opened after /control/play"
}
# C-1 invariant: the player window opens at its default 1920x1080, which COVERS the
# parked cursor at (5,5). Fit it to 100,100 800x500, so (5,5) is provably outside
# it, and keep re-fitting inside the poll: playback start can recreate the window.
[ZWU32]::SetWindowPos($hwBar, [System.IntPtr]::new(-1), 100, 100, 800, 500, 0) | Out-Null
[ZWU32]::SetCursorPos(5, 5) | Out-Null
# A 200 POST means the request was accepted, not that frames flow: poll for REAL
# SATURATED video pixels AND the bar's actual signature together (a brightness
# gate previously passed on an unrendered window). The window is RE-RESOLVED every
# poll: starting playback can recreate the OS window (a stale handle previously
# zeroed every capture). A failed capture is skipped, never counted from a stale
# file.
# Positive control first: Measure-Bar must detect a KNOWN bar. CI's own control-bar
# render (from the Player test suite, 1920 wide at 96 DPI) is composited at the bar's
# real position over a black frame the size of the player capture; a metric that
# cannot see a certain bar would otherwise report "no bar" for any reason (round-7 C).
$ctrlRender = "$env:RUNNER_TEMP/pc-controlbar-render.png"
if (Test-Path $ctrlRender) {
    $base = [System.Drawing.Bitmap]::new(782, 489)
    $gBase = [System.Drawing.Graphics]::FromImage($base)
    $gBase.Clear([System.Drawing.Color]::FromArgb(27, 27, 30))
    # NearestNeighbor: the control render is 800 wide, the control frame 782, and the
    # default bilinear scale blends the exact #4A4A52 track into the card around it -
    # 31% raw track run degraded to 19% and the positive control failed blind (run 48238540827).
    $gBase.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::NearestNeighbor
    $gBase.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::Half
    $render = [System.Drawing.Image]::FromFile($ctrlRender)
    $scale = 782.0 / $render.Width
    $dh = [int]($render.Height * $scale)
    $gBase.DrawImage($render, -[int](($render.Width - 782) / 2), 489 - $render.Height - 10, $render.Width, $render.Height)  # 1:1 pixels, explicit size (DPI-independent), no resampling
    $gBase.Dispose(); $render.Dispose()
    $base.Save("$env:RUNNER_TEMP/pc-bar-positivecontrol.png", [System.Drawing.Imaging.ImageFormat]::Png)
    $base.Dispose()
    $mCtrl = Measure-Bar "$env:RUNNER_TEMP/pc-bar-positivecontrol.png"
    Write-Host "bar metric positive control: orange=$($mCtrl[0]) trackRun=$($mCtrl[1])%"
    if (-not ($mCtrl[0] -ge 30 -and $mCtrl[1] -ge 12)) { throw "bar metric positive control FAILED: a known bar render scored orange=$($mCtrl[0]) trackRun=$($mCtrl[1])% - the metric is blind, no bar verdict is meaningful" }
    # The default-style render must score too: a metric that only sees gold would
    # pass this control and still be blind to what users actually get.
    $ctrlOrange = "$env:RUNNER_TEMP/pc-controlbar-render-orange.png"
    if (Test-Path $ctrlOrange) {
        $baseO = [System.Drawing.Bitmap]::new(782, 489)
        $gO = [System.Drawing.Graphics]::FromImage($baseO)
        $gO.Clear([System.Drawing.Color]::FromArgb(27, 27, 30))
        $gO.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::NearestNeighbor
        $renderO = [System.Drawing.Image]::FromFile($ctrlOrange)
        $dhO = [int]($renderO.Height * $scale)
        $gO.DrawImage($renderO, -[int](($renderO.Width - 782) / 2), 489 - $renderO.Height - 10, $renderO.Width, $renderO.Height)
        $gO.Dispose(); $renderO.Dispose()
        $baseO.Save("$env:RUNNER_TEMP/pc-bar-positivecontrol-orange.png", [System.Drawing.Imaging.ImageFormat]::Png)
        $baseO.Dispose()
        $mCtrlO = Measure-Bar "$env:RUNNER_TEMP/pc-bar-positivecontrol-orange.png"
        Write-Host "bar metric orange positive control: orange=$($mCtrlO[0]) trackRun=$($mCtrlO[1])%"
        if (-not ($mCtrlO[0] -ge 30 -and $mCtrlO[1] -ge 12)) { throw "bar metric ORANGE positive control FAILED: the default-style render scored orange=$($mCtrlO[0]) trackRun=$($mCtrlO[1])% - the metric is blind to the default style" }
    } else { Write-Host "::warning::orange control-bar render missing - orange positive control skipped" }
} else { Write-Host "::warning::control-bar render missing - positive control skipped" }
Remove-Item "$env:RUNNER_TEMP/pc-bar-phonestart.png" -ErrorAction SilentlyContinue
Remove-Item "$env:RUNNER_TEMP/pc-bar-poll.png" -ErrorAction SilentlyContinue
$vidStart = 0; $barStartGolden = 0; $barStartSeek = 0; $gotStart = $false
$swStart = [System.Diagnostics.Stopwatch]::StartNew()
foreach ($i in 1..40) {
    $hwBar = Find-PlayerWindow $pBar.Id $hwHome
    if ($hwBar -ne [System.IntPtr]::Zero) {
        [ZWU32]::SetWindowPos($hwBar, [System.IntPtr]::new(-1), 100, 100, 800, 500, 0) | Out-Null
        $sz = CaptureWindow $hwBar "$env:RUNNER_TEMP/pc-bar-poll.png"
        if ($sz -ne "0 x 0") {
            $vidStart = Measure-Video "$env:RUNNER_TEMP/pc-bar-poll.png"
            $m = Measure-Bar "$env:RUNNER_TEMP/pc-bar-poll.png"
            $barStartGolden = $m[0]; $barStartSeek = $m[1]
            Write-Host "phone-start poll ${i}: video=$vidStart orange=$barStartGolden trackRun=$barStartSeek%"
            if ($vidStart -ge 3000 -and $barStartGolden -ge 30 -and $barStartSeek -ge 12) {
                # The FIRST frame that has real video AND the bar is the proof; later
                # polls must not overwrite it with a post-autohide frame (round-7 C).
                Copy-Item "$env:RUNNER_TEMP/pc-bar-poll.png" "$env:RUNNER_TEMP/pc-bar-phonestart.png" -Force
                $gotStart = $true; break
            }
        }
    }
    Start-Sleep -Milliseconds 500
}
if (-not $gotStart) {
    # Keep the last frame for inspection - honestly the LAST poll, not a mislabeled proof.
    if (Test-Path "$env:RUNNER_TEMP/pc-bar-poll.png") { Copy-Item "$env:RUNNER_TEMP/pc-bar-poll.png" "$env:RUNNER_TEMP/pc-bar-phonestart.png" -Force }
    throw "phone-start bar proof never captured video AND bar together (video=$vidStart orange=$barStartGolden trackRun=$barStartSeek% after $([int]$swStart.Elapsed.TotalSeconds)s of polling)"
}
Start-Sleep -Seconds 5   # past the 3s idle timer, still playing
$szBar2 = CaptureWindow $hwBar "$env:RUNNER_TEMP/pc-bar-autohide.png"
$null = Send-ZephyrOk 'POST' '/control/pause' '{}'
# Paused keeps the bar: the phone's pause must reveal/hold controls without a mouse.
$null = Send-ZephyrOk 'POST' '/control/resume' '{}'
Start-Sleep -Milliseconds 700
$null = Send-ZephyrOk 'POST' '/control/pause' '{}'
Start-Sleep -Seconds 5   # well past the idle timer: a paused movie never loses the bar
$szBar3 = CaptureWindow $hwBar "$env:RUNNER_TEMP/pc-bar-paused.png"
# Parked-cursor case: a cursor SITTING OVER the playing video must not pin the bar
# (only real movement reveals it). Move onto the video, wait past the idle timer.
$null = Send-ZephyrOk 'POST' '/control/resume' '{}'
[ZWU32]::SetCursorPos(500, 350) | Out-Null   # window center: inside, over the video
Start-Sleep -Seconds 5
$szBar4 = CaptureWindow $hwBar "$env:RUNNER_TEMP/pc-bar-parked.png"
# Close the real player to return Home, then start again through the phone route.
# X now quits the whole app while a movie plays, so Home is reached through the real Back to Movies button.
$barRoot = [System.Windows.Automation.AutomationElement]::FromHandle($hwBar)
$homeCond = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::AutomationIdProperty, 'HomeButton')
$homeBtn = $null
for ($hb = 0; $hb -lt 20 -and -not $homeBtn; $hb++) { $homeBtn = $barRoot.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $homeCond); if (-not $homeBtn) { Start-Sleep -Milliseconds 250 } }
if (-not $homeBtn) { throw "Back to Movies button not found in the player window" }
$homeBtn.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
Start-Sleep -Milliseconds 800
$null = Send-ZephyrOk 'POST' '/play' '{"url":"http://127.0.0.1:8901/s/tok/1"}'
Start-Sleep -Seconds 2
$hwRestart = Find-PlayerWindow $pBar.Id $hwHome
if ($hwRestart -eq [System.IntPtr]::Zero) { throw "Home/replay did not restore player" }
[ZWU32]::SetWindowPos($hwRestart, [System.IntPtr]::new(-1), 0, 0, $vs.Width, $vs.Height, 0) | Out-Null
[ZWU32]::SetCursorPos(2, 2) | Out-Null
Start-Sleep -Seconds 4
$null = CaptureWindow $hwRestart "$env:RUNNER_TEMP/pc-replay-hidden.png"
$restartHidden = Measure-Bar "$env:RUNNER_TEMP/pc-replay-hidden.png"
WakeControls
$null = CaptureWindow $hwRestart "$env:RUNNER_TEMP/pc-replay-shown.png"
$restartShown = Measure-Bar "$env:RUNNER_TEMP/pc-replay-shown.png"
if ($restartHidden[1] -ge 12 -or $restartShown[0] -lt 30 -or $restartShown[1] -lt 12) { throw "Mouse recovery failed after Home/replay" }
"Home/replay mouse-only recovery passed" | Add-Content "$env:RUNNER_TEMP/pc-mouse-recovery.txt"
[ZWU32]::SetCursorPos(5, 5) | Out-Null
StopZephyr
Write-Host "phone-start bar captures: $sz / $szBar2 / $szBar3 / $szBar4"
# C-1 verdict from ACTUAL bar signatures, not brightness: the orange Play
# disc/seek fill plus the full-width seek track mark the bar; saturated pixels mark real video.
$vidStartPx   = Measure-Video "$env:RUNNER_TEMP/pc-bar-phonestart.png"
$mStart       = Measure-Bar "$env:RUNNER_TEMP/pc-bar-phonestart.png"
$vidAutoPx    = Measure-Video "$env:RUNNER_TEMP/pc-bar-autohide.png"
$mAuto        = Measure-Bar "$env:RUNNER_TEMP/pc-bar-autohide.png"
$mPaused      = Measure-Bar "$env:RUNNER_TEMP/pc-bar-paused.png"
$vidParkedPx  = Measure-Video "$env:RUNNER_TEMP/pc-bar-parked.png"
$mParked      = Measure-Bar "$env:RUNNER_TEMP/pc-bar-parked.png"
$barOnStart  = ($mStart[0]  -ge 30 -and $mStart[1]  -ge 12)
$barOnAuto   = ($mAuto[0]   -ge 30 -and $mAuto[1]   -ge 12)
$barOnPaused = ($mPaused[0] -ge 30 -and $mPaused[1] -ge 12)
$barOnParked = ($mParked[0] -ge 30 -and $mParked[1] -ge 12)
$vidOkAuto   = ($vidAutoPx   -ge 3000)
$vidOkParked = ($vidParkedPx -ge 3000)

# 3) Real video, real mouse event, controls shown - WINDOWED.
$p3 = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--play=http://127.0.0.1:8901/s/tok/1" -PassThru
$hw3 = Wait-PlaybackWindow $p3 20
Close-PairingWindow $p3
FitWindow $hw3
WakeControls
$sz5 = CaptureWindow $hw3 "$env:RUNNER_TEMP/pc-playing-controls-window.png"
# Mouse-only recovery, twenty independent hides/reveals; no phone commands to rescue it.
function Prove-MouseRecovery($handle, $mode) {
    $failures = 0
    for ($cycle = 1; $cycle -le 20; $cycle++) {
        [ZWU32]::SetCursorPos(2, 2) | Out-Null
        Start-Sleep -Milliseconds 3500
        $null = CaptureWindow $handle "$env:RUNNER_TEMP/pc-cycle-hidden.png"
        $hidden = Measure-Bar "$env:RUNNER_TEMP/pc-cycle-hidden.png"
        WakeControls
        $null = CaptureWindow $handle "$env:RUNNER_TEMP/pc-cycle-shown.png"
        $shown = Measure-Bar "$env:RUNNER_TEMP/pc-cycle-shown.png"
        $ok = ($hidden[1] -lt 12 -and $shown[0] -ge 30 -and $shown[1] -ge 12)
        "$mode cycle=$cycle hidden=$($hidden[1]) shown=$($shown[0])/$($shown[1]) ok=$ok" | Add-Content "$env:RUNNER_TEMP/pc-mouse-recovery.txt"
        if (-not $ok) { $failures++ }
    }
    if ($failures -gt 0) { throw "$mode mouse recovery failed $failures of20cycles" }
}
Prove-MouseRecovery $hw3 'windowed'


# Functional desktop control smoke (real mouse input through the actual UI,
# verdicts from pixel diffs - route tests alone do not close these):
#  1) pause toggle: click the play/pause ring center; the ring glyph flips
#     (pause bars -> play triangle) and the time label stops advancing.
#  2) seek: click the seek track at ~60%; the time label region changes.
#  3) fullscreen toggle: click the brackets glyph; the window's DWM bounds
#     become the full virtual screen. (Distinct from the --fullscreen arg.)
# Volume response: the thumb drag is pixel-provable, but the headless runner
# has NO audio device - the audio apply tail stays explicitly UNVERIFIED here
# (same headless-audio limit as the skipped Audio_Volume_Mute test).
# Fractions below were measured on the 1024x768 captures (ring 0.497,0.90;
# seek 0.60,0.807; brackets 0.94,0.90); a missed click shows up as a
# NOT PROVEN verdict, never a silent pass.
$fnPauseGlyph = -1; $fnPauseClock = -1; $fnSeek = -1; $fnFs = 0
# Evidence repair (d): the pause click is aimed at the REAL PlayPauseButton found through UI Automation.
# The measured-fraction click is only a fallback and does NOT count as a verified click. State is read
# from the app's own /control/status (state + time), not only from pixels.
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
function Get-PlayerStatus {
    try { $r = Invoke-ZephyrTls 'GET' '/control/status' 'ci-capture-token' $null; if ($r.Status -ne 200) { return $null }; return ($r.Body | ConvertFrom-Json) } catch { return $null }
}
WakeControls
$ppTarget = $null
try {
    $ppCond = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::AutomationIdProperty, 'PlayPauseButton')
    $ppEl = [System.Windows.Automation.AutomationElement]::FromHandle($hw3).FindFirst([System.Windows.Automation.TreeScope]::Descendants, $ppCond)
    if ($ppEl -and -not $ppEl.Current.IsOffscreen) {
        $r = $ppEl.Current.BoundingRectangle
        $ppTarget = @((($r.X + $r.Width / 2) / $vs.Width), (($r.Y + $r.Height / 2) / $vs.Height))
    }
} catch { }
$ppUia = [bool]$ppTarget
$null = CaptureWindow $hw3 "$env:RUNNER_TEMP/pc-smoke-prepause.png"
$stBeforeObj = Get-PlayerStatus
$stBefore = if ($stBeforeObj) { "$($stBeforeObj.state)" } else { 'unreachable' }
if ($ppUia) { ClickAt $ppTarget[0] $ppTarget[1] } else { ClickAt 0.497 0.90 }
$stAfterObj = Get-PlayerStatus
$stAfterClick = if ($stAfterObj) { "$($stAfterObj.state)" } else { 'unreachable' }
$pauseT1 = if ($stAfterObj) { [int]$stAfterObj.time } else { -1 }
$szPause = CaptureWindow $hw3 "$env:RUNNER_TEMP/pc-smoke-paused.png"
# Keep the bar from auto-hiding between frames (mouse nudge, not a click).
Start-Sleep -Milliseconds 800
[ZWU32]::SetCursorPos([int]($vs.Width * 0.497), [int]($vs.Height * 0.88)) | Out-Null
Start-Sleep -Milliseconds 2200
$null = CaptureWindow $hw3 "$env:RUNNER_TEMP/pc-smoke-paused2.png"
$stLaterObj = Get-PlayerStatus
$pauseT2 = if ($stLaterObj) { [int]$stLaterObj.time } else { -2 }
$pauseStalled = ($pauseT1 -ge 0 -and $pauseT2 -eq $pauseT1)
$fnPauseGlyph = CountDiff "$env:RUNNER_TEMP/pc-smoke-prepause.png" "$env:RUNNER_TEMP/pc-smoke-paused.png" 0.47 0.53 0.88 0.93
$fnPauseClock = CountDiff "$env:RUNNER_TEMP/pc-smoke-paused.png" "$env:RUNNER_TEMP/pc-smoke-paused2.png" 0.02 0.10 0.82 0.87
$pauseStatusTwice = ($stAfterClick -eq 'Paused' -and $stLaterObj -and "$($stLaterObj.state)" -eq 'Paused')
$pauseGateOk = ($ppUia -and $stBefore -eq 'Playing' -and $pauseStatusTwice -and $pauseStalled -and $fnPauseGlyph -gt 20 -and $fnPauseClock -le 2)
$fnPauseVerdict = if ($pauseGateOk) { "PROVEN (UIA target; status $stBefore -> $stAfterClick -> $($stLaterObj.state); time $pauseT1 -> $pauseT2 s; glyph diff=$fnPauseGlyph, paused-clock diff=$fnPauseClock)" }
    elseif (-not $ppUia) { 'NOT PROVEN (no UI Automation target for PlayPauseButton; the fraction fallback click does not count as verified)' }
    else { "NOT PROVEN (UIA target used; status $stBefore -> $stAfterClick -> $(if ($stLaterObj) { $stLaterObj.state } else { 'unreachable' }); time $pauseT1 -> $pauseT2 s; glyph diff=$fnPauseGlyph, paused-clock diff=$fnPauseClock)" }
if ($ppUia) { ClickAt $ppTarget[0] $ppTarget[1] } else { ClickAt 0.497 0.90 }   # resume
Start-Sleep -Milliseconds 1200
$stResumeObj = Get-PlayerStatus
$stResume = if ($stResumeObj) { "$($stResumeObj.state)" } else { 'unreachable' }
# Seek by DRAGGING the real thumb. Fraction-guessed coordinates miss the
# thumb (a track press only steps LargeChange ~1%, invisible at second
# granularity), so locate the controls through UI Automation: x:Name becomes
# AutomationId in WPF.
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
function Find-ByAutoId($rootEl, $id) {
    $cond = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::AutomationIdProperty, $id)
    return $rootEl.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $cond)
}
function DragPixels($x0, $y0, $x1, $y1) {
    [ZWU32]::SetCursorPos([int]$x0, [int]$y0) | Out-Null
    Start-Sleep -Milliseconds 250
    [ZWU32]::mouse_event(0x0002, 0, 0, 0, [System.UIntPtr]::Zero)  # LEFTDOWN
    for ($i = 1; $i -le 8; $i++) {
        [ZWU32]::SetCursorPos([int]($x0 + ($x1 - $x0) * $i / 8), [int]$y0) | Out-Null
        Start-Sleep -Milliseconds 90
    }
    [ZWU32]::mouse_event(0x0004, 0, 0, 0, [System.UIntPtr]::Zero)  # LEFTUP
    Start-Sleep -Milliseconds 700
}
$rootEl = [System.Windows.Automation.AutomationElement]::FromHandle($hw3)
# Reveal and hold the floating overlay before finding physical thumb bounds.
WakeControls
$sliderEl = Find-ByAutoId $rootEl 'SeekBar' 
if ($sliderEl -ne $null) {
    $thumbCond = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Thumb)
    $thumbEl = $sliderEl.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $thumbCond)
    if ($thumbEl -ne $null) {
        $tr = $thumbEl.Current.BoundingRectangle
        $sr = $sliderEl.Current.BoundingRectangle
        Write-Host "SEEK before: thumb=$tr slider=$sr value=$($sliderEl.GetCurrentPattern([System.Windows.Automation.RangeValuePattern]::Pattern).Current.Value)"
        DragPixels ($tr.X + $tr.Width / 2) ($tr.Y + $tr.Height / 2) ($sr.X + $sr.Width * 0.6) ($tr.Y + $tr.Height / 2)
        Write-Host "SEEK after: value=$($sliderEl.GetCurrentPattern([System.Windows.Automation.RangeValuePattern]::Pattern).Current.Value)"
    } else { Write-Host "::warning::SeekBar thumb not found via UIA" }
} else { Write-Host "::warning::SeekBar not found via UIA" }
$null = CaptureWindow $hw3 "$env:RUNNER_TEMP/pc-smoke-seeked.png"
$fnSeek = CountDiff "$env:RUNNER_TEMP/pc-smoke-paused.png" "$env:RUNNER_TEMP/pc-smoke-seeked.png" 0.02 0.10 0.82 0.87
# Fullscreen toggle: invoke the real button through UIA (a blind click can
# land while controls are fading), verdict = bounds GROW to the virtual
# screen (the fitted window is already near-full-size).
$rBefore = [ZRECT]::new()
[ZWU32]::DwmGetWindowAttribute($hw3, 9, [ref]$rBefore, 16) | Out-Null
$fsEl = Find-ByAutoId $rootEl 'FullscreenButton'
if ($fsEl -ne $null) {
    $fsEl.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
} else {
    Write-Host "::warning::FullscreenButton not found via UIA; falling back to click"
    ClickAt 0.94 0.90
}
Start-Sleep -Milliseconds 800
$r = [ZRECT]::new()
if ([ZWU32]::DwmGetWindowAttribute($hw3, 9, [ref]$r, 16) -eq 0) {
    $grewW = ($r.Right - $r.Left) - ($rBefore.Right - $rBefore.Left)
    if (($r.Right - $r.Left) -ge $vs.Width -and ($r.Bottom - $r.Top) -ge $vs.Height -and $grewW -gt 5) { $fnFs = 1 }
}
StopZephyr

# 4) Real video, real mouse event, controls shown - FULLSCREEN.
$p4 = Start-Process -FilePath "windows/capture-out/ZephyrPlayer.exe" -ArgumentList "--play=http://127.0.0.1:8901/s/tok/1","--fullscreen" -PassThru
$hw4 = Wait-PlaybackWindow $p4 20
Close-PairingWindow $p4
# Fullscreen transition and floating VideoView overlay can lag HWND creation.
# Position the already-fullscreen window on the captured monitor and wait for
# both host and overlay layout to settle. Do not crop an offscreen rectangle.
[ZWU32]::SetWindowPos($hw4, [System.IntPtr]::new(-1), $vs.Left, $vs.Top, $vs.Width, $vs.Height, 0) | Out-Null
Start-Sleep -Seconds 2
WakeControls
$sz6 = CaptureWindow $hw4 "$env:RUNNER_TEMP/pc-playing-controls-fullscreen.png"
Prove-MouseRecovery $hw4 'fullscreen'
StopZephyr
Stop-Process -Id $srv.Id -Force -ErrorAction SilentlyContinue

. "$PSScriptRoot/zephyr_fw_assert.ps1"; Remove-ZJournaledRules 'ZephyrPlayer'   # this script's own setup run created them; removed by the product journal's unique keys
Write-Host "capture end: last native exit code = $global:LASTEXITCODE (not reset; the removed by-name rule deletes were the only natives after ffmpeg)"

# Verdicts: video area must be alive (moving pattern => many lit pixels in the
# center band), and the bottom bar band must show lit control pixels.
$vidWin = CountColored "$env:RUNNER_TEMP/pc-playing-controls-window.png" 0.2 0.7
$barWin = CountColored "$env:RUNNER_TEMP/pc-playing-controls-window.png" 0.82 1.0
$vidFs  = CountColored "$env:RUNNER_TEMP/pc-playing-controls-fullscreen.png" 0.2 0.7
$barFs  = CountColored "$env:RUNNER_TEMP/pc-playing-controls-fullscreen.png" 0.82 1.0

$incomplete = ($sz1 -eq '0 x 0') -or ($sz1b -eq '0 x 0') -or ($sz3 -eq '0 x 0') -or ($sz4 -eq '0 x 0') -or ($sz5 -eq '0 x 0') -or ($sz6 -eq '0 x 0')

@"
exe_started_alive_after_10s: $alive
virtual_screen: $($vs.Width)x$($vs.Height)
shell_thumbnail_probe: $probeResult
home_library_thumbnails: fixture bitmaps via ZEPHYR_THUMB_FIXTURE_DIR evidence seam (real PNG pixels through the same Peek/Thumb pipeline); the production path is the Windows shell thumbnail API, which the probe above reports for this runner
window_sizes: home_empty=$sz1 home_library=$sz1b settings=$sz3 settings_bottom=$sz4 player_windowed=$sz5 player_fullscreen=$sz6
framing: app-window crops only; no runner terminal/taskbar pixels
video_pixels_windowed: $vidWin
bar_pixels_windowed: $barWin
video_pixels_fullscreen: $vidFs
bar_pixels_fullscreen: $barFs
controls_over_video_windowed: $(if ($vidWin -gt 500 -and $barWin -gt 60) { 'PROVEN' } else { 'NOT PROVEN - inspect images' })
functional_pause_toggle: $fnPauseVerdict
functional_resume_status: $stResume
player_forget_state: $fgVerdict ($fgDetail)
player_broken_store_state: $brVerdict ($brDetail)
functional_seek: $(if ($fnSeek -gt 10) { "PROVEN (time-label diff=$fnSeek)" } else { "NOT PROVEN (time-label diff=$fnSeek)" })
functional_fullscreen_click: $(if ($fnFs -eq 1) { 'PROVEN (DWM bounds = virtual screen)' } else { 'NOT PROVEN' })
volume_audio_apply: UNVERIFIED (headless runner has no audio device; UI drag path only)
controls_over_video_fullscreen: $(if ($vidFs -gt 500 -and $barFs -gt 60) { 'PROVEN' } else { 'NOT PROVEN - inspect images' })
bar_phonestart: video=$vidStartPx orange=$($mStart[0]) trackRun=$($mStart[1])% bar=$barOnStart
bar_autohide: video=$vidAutoPx orange=$($mAuto[0]) trackRun=$($mAuto[1])% bar=$barOnAuto
bar_paused: orange=$($mPaused[0]) trackRun=$($mPaused[1])% bar=$barOnPaused
bar_parked_cursor_over_video: video=$vidParkedPx orange=$($mParked[0]) trackRun=$($mParked[1])% bar=$barOnParked
phone_start_bar: $(if ($barOnStart -and $vidOkAuto -and -not $barOnAuto -and $barOnPaused) { 'PROVEN (bar signature present on phone-start over real video, gone after the idle timer while video kept playing, back while paused; judged on the orange Play-disc/seek-fill + seek-track signature, cursor parked outside the 100,100 800x500 window)' } else { 'NOT PROVEN - inspect pc-bar-*.png' })
parked_cursor_autohide: $(if ($vidOkParked -and -not $barOnParked) { 'PROVEN (cursor moved onto the playing video, then left still: bar hid on the idle timer - only real movement reveals it)' } else { 'NOT PROVEN - inspect pc-bar-parked.png' })
verdict: $(if ($incomplete) { 'CAPTURE INCOMPLETE - one or more windows never produced pixels; this step fails' } else { 'real desktop captured, app fitted to screen' })
"@ | Set-Content $note

# C-1 legs are GATES, not notes: a failed autohide/paused/parked leg fails the step
# (round-7 review C: NOT-PROVEN silently passed before).
$barGateFailed = $false
if (-not ($vidOkAuto -and -not $barOnAuto)) { Write-Host "::error::autohide leg failed (video=$vidAutoPx orange=$($mAuto[0]) trackRun=$($mAuto[1])%) - the bar must hide on the idle timer while video keeps playing"; $barGateFailed = $true }
if (-not $barOnPaused) { Write-Host "::error::paused leg failed (orange=$($mPaused[0]) trackRun=$($mPaused[1])%) - a paused movie must keep the bar"; $barGateFailed = $true }
if (-not ($vidOkParked -and -not $barOnParked)) { Write-Host "::error::parked-cursor leg failed (video=$vidParkedPx orange=$($mParked[0]) trackRun=$($mParked[1])%) - a still cursor over the video must not pin the bar"; $barGateFailed = $true }
if (-not $pauseGateOk) { Write-Host "::error::functional pause proof failed: $fnPauseVerdict"; $barGateFailed = $true }
if ($stResume -ne 'Playing') { Write-Host "::error::the second click did not resume playback (status $stResume)"; $barGateFailed = $true }
if ($fgVerdict -ne 'PROVEN') { Write-Host "::error::Player forget state proof failed ($fgDetail)"; $barGateFailed = $true }
if ($brVerdict -ne 'PROVEN') { Write-Host "::error::Player broken-store state proof failed ($brDetail)"; $barGateFailed = $true }
if ($incomplete) { Write-Host "::error::capture incomplete: window sizes home_empty=$sz1 home_library=$sz1b settings=$sz3 settings_bottom=$sz4 player_windowed=$sz5 player_fullscreen=$sz6 (a 0 x 0 window never produced pixels)" }
if ($incomplete -or $barGateFailed) { exit 1 }
