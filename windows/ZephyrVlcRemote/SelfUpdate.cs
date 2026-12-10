using System.Diagnostics;
using System.Net.Http;
using System.Security.Cryptography;

namespace ZephyrVlcRemote;

/// <summary>
/// Downloads the installer for an available update, checks it against the release's
/// SHA-256, then hands it to Windows. Only GitHub hosts are followed. Nothing installs
/// on its own: the installer still shows and Windows asks for permission once.
/// </summary>
internal static class SelfUpdate
{
    private static readonly HttpClient Http = new();

    /// <summary>Live download facts for the window: bytes so far, total when the server
    /// says it, and the average speed since the download started.</summary>
    internal readonly record struct DownloadProgress(long Got, long Total, double BytesPerSec);

    /// <summary>Fetch the installer to the temp folder and verify its SHA-256 when the
    /// release published one. Returns the local path; throws on any failure. A download that
    /// stalls for 60 seconds is canceled so the button never sits on "Downloading..." forever.
    /// Slow connections may take as long as they need: only silence counts. The watchdog's
    /// updating marker stays fresh for the whole download, so a long download followed by
    /// the install never looks like two separate gaps to the watchdog.</summary>
    public static async Task<string> Download(string version, string exeUrl, string? sha256, IProgress<DownloadProgress>? progress = null)
    {
        // Round-5: no verified checksum, no execute - an undigested release asset is
        // refused outright instead of being run unverified.
        if (string.IsNullOrWhiteSpace(sha256))
            throw new InvalidOperationException("The release has no SHA-256 digest; the download was not started.");
        return await DownloadCore(version, exeUrl, sha256, progress);
    }

    private static async Task<string> DownloadCore(string version, string exeUrl, string? sha256, IProgress<DownloadProgress>? progress = null)
    {
        using var stall = new CancellationTokenSource(TimeSpan.FromSeconds(60));
        var watch = Stopwatch.StartNew();
        Program.Log("Update " + version + ": download started.");
        var current = exeUrl;
        var markerWritten = false;
        var downloaded = false;
        void RefreshMarker()
        {
            try { File.WriteAllText(Program.UpdatingMarkerPath, DateTime.UtcNow.ToString("O")); markerWritten = true; } catch { }
        }
        try
        {
        // The download can run many minutes on a slow connection; the marker tells the
        // watchdog an update is in progress from the first byte, not only from the
        // installer's start.
        RefreshMarker();
        var lastMarkerRefresh = watch.Elapsed;
        for (var hops = 0; ; hops++)
        {
            var host = new Uri(current).Host;
            if (!host.Equals("github.com", StringComparison.OrdinalIgnoreCase) &&
                !host.EndsWith(".githubusercontent.com", StringComparison.OrdinalIgnoreCase))
                throw new InvalidOperationException("The download address was not trusted: " + host);
            using var req = new HttpRequestMessage(HttpMethod.Get, current);
            req.Headers.UserAgent.ParseAdd("ZephyrVlcRemotePC");
            using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, stall.Token);
            var code = (int)resp.StatusCode;
            if (code is >= 300 and < 400)
            {
                var loc = resp.Headers.Location ?? throw new InvalidOperationException("The download could not start.");
                current = new Uri(new Uri(current), loc).ToString();
                if (hops >= 5) throw new InvalidOperationException("The download redirected too many times.");
                continue;
            }
            resp.EnsureSuccessStatusCode();
            // Fresh random folder: a predictable %TEMP% name can be pre-planted.
            var dest = Path.Combine(Path.GetTempPath(), "zvr-update-" + Guid.NewGuid().ToString("N"),
                "Zephyr-VLC-Remote-PC-" + version + ".exe");
            Directory.CreateDirectory(Path.GetDirectoryName(dest)!);
            var total = resp.Content.Headers.ContentLength ?? -1;
            await using (var fs = File.Create(dest))
            {
                await using var src = await resp.Content.ReadAsStreamAsync(stall.Token);
                var buf = new byte[64 * 1024];
                long got = 0;
                int n;
                while ((n = await src.ReadAsync(buf, stall.Token)) > 0)
                {
                    await fs.WriteAsync(buf.AsMemory(0, n), stall.Token);
                    got += n;
                    // Every arrived chunk proves the download is alive: the 60 seconds only
                    // ever count silence.
                    stall.CancelAfter(TimeSpan.FromSeconds(60));
                    if (watch.Elapsed - lastMarkerRefresh > TimeSpan.FromSeconds(30))
                    {
                        RefreshMarker();
                        lastMarkerRefresh = watch.Elapsed;
                    }
                    var secs = Math.Max(watch.Elapsed.TotalSeconds, 0.001);
                    progress?.Report(new DownloadProgress(got, total, got / secs));
                }
            }
            Program.Log("Update " + version + ": downloaded " + (new FileInfo(dest).Length / 1024 / 1024) + " MB in " + (int)watch.Elapsed.TotalSeconds + " s.");
            var hashWatch = Stopwatch.StartNew();
            if (sha256 != null)
            {
                using var sha = SHA256.Create();
                await using var rs = File.OpenRead(dest);
                var hex = Convert.ToHexString(await sha.ComputeHashAsync(rs)).ToLowerInvariant();
                if (!hex.Equals(sha256, StringComparison.OrdinalIgnoreCase))
                {
                    try { File.Delete(dest); } catch { }
                    throw new InvalidOperationException("The download did not match the release's SHA-256.");
                }
            }
            Program.Log("Update " + version + ": checksum verified in " + (int)hashWatch.Elapsed.TotalSeconds + " s.");
            downloaded = true;
            return dest;
        }
        }
        finally
        {
            // A download that never reached the installer must not leave a fresh marker behind:
            // no install is running, so the watchdog owes this app its normal attention. A
            // finished download hands the marker to LaunchAndQuit, which writes it again.
            if (markerWritten && !downloaded)
                try { File.Delete(Program.UpdatingMarkerPath); } catch { }
        }
    }

    /// <summary>"850 KB/s" or "2.4 MB/s".</summary>
    internal static string FormatSpeed(double bytesPerSec) =>
        bytesPerSec >= 1048576.0 ? (bytesPerSec / 1048576.0).ToString("0.0") + " MB/s"
        : Math.Max(bytesPerSec / 1024.0, 1).ToString("0") + " KB/s";

    /// <summary>Open the downloaded installer (it asks Windows for permission once) and
    /// quit so it can replace the running exe.</summary>
    public static void LaunchAndQuit(string path, int quitDelayMs = 0)
    {
        Program.Log("Starting the downloaded installer silently, quitting for the update. The installer writes its own timed log (update-install.log) next to this one.");
        // Tell the watchdog an install is about to run so its 5-minute check cannot start a
        // copy mid-install. Fresh for 3 minutes; any normal start deletes it.
        try { File.WriteAllText(Program.UpdatingMarkerPath, DateTime.UtcNow.ToString("O")); } catch { }
        // One Windows permission prompt, a small progress bar, done: no wizard pages,
        // and it keeps the choices from the first install. The installer relaunches the app.
        Process.Start(new ProcessStartInfo(path)
        {
            UseShellExecute = true,
            Arguments = "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /CLOSEAPPLICATIONS /LOG=\"" + Path.Combine(Program.DataDir, "update-install.log") + "\"",
        });
        if (quitDelayMs <= 0) { System.Windows.Forms.Application.Exit(); return; }
        // Leave the "Installing update" line on screen for a moment so the window does not just vanish.
        var t = new System.Windows.Forms.Timer { Interval = quitDelayMs };
        t.Tick += (_, _) => { t.Stop(); System.Windows.Forms.Application.Exit(); };
        t.Start();
    }
}
