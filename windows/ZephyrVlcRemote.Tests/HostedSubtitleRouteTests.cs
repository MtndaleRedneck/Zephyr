using ZephyrVlcRemote;
using Xunit;

namespace ZephyrVlcRemote.Tests;

// Uses the real HTTP.SYS listener and the process-wide test TLS setup. A private or
// persistent runner is not an acceptable substitute for the disposable hosted VM.
[AttributeUsage(AttributeTargets.Method)]
public sealed class DisposableSubtitleRouteFactAttribute : FactAttribute
{
    public DisposableSubtitleRouteFactAttribute()
    {
        if (Environment.GetEnvironmentVariable("GITHUB_ACTIONS") != "true" ||
            Environment.GetEnvironmentVariable("RUNNER_ENVIRONMENT") != "github-hosted")
            Skip = "Real subtitle route fixture is limited to disposable GitHub-hosted Windows runners.";
    }
}

[Collection("ProgramState")]
public class HostedSubtitleRouteTests : IDisposable
{
    private readonly string root = Path.Combine(Path.GetTempPath(), "subtitle-hosted-" + Guid.NewGuid().ToString("N"));
    public HostedSubtitleRouteTests() => Directory.CreateDirectory(root);
    public void Dispose() { try { Directory.Delete(root, true); } catch { } }

    [DisposableSubtitleRouteFact] public async Task SubtitleRoutesRequireTokenAndCorrectMethod() {
        HelperTestTls.EnsureReady();
        var priorData = Program.DataDir;
        Program.RedirectDataDirForTests(root);
        try {
            using var server = new HttpServer();server.Start();
            using var client = HelperTestTls.Client();
            const string baseUrl = "https://127.0.0.1:8493/subtitles/";
            await SubtitleRouteContract.AssertRequiresToken(client, baseUrl);
            const string token = "unit-subtitle-token";
            lock (Program.PhonesLock) Program.Phones.Add(new Program.PairedPhone { Token = token, Name = "test" });
            try {
                await SubtitleRouteContract.AssertMethods(client, baseUrl, "X-Zephyr-VLC-Remote-Token", token);
            } finally {
                lock(Program.PhonesLock) Program.Phones.RemoveAll(p=>p.Token==token);
            }
        } finally { Program.RedirectDataDirForTests(priorData); }
    }

}
