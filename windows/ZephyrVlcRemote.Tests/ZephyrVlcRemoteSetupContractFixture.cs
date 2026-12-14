using System.Text.Json;
using Xunit;

namespace ZephyrVlcRemote.Tests;

internal static class VlcSetupContractFixture
{
    internal static void Start(string root)
    {
        Program.RedirectDataDirForTests(Path.Combine(root, "state"));
        Program.StoreBroken = false;
        lock (Program.PhonesLock) { Program.Phones.Clear(); }
        VlcSetup.VlcDirOverride = Path.Combine(root, "vlc");
        VlcRotation.ResetForTests();
        VlcRotation.BackgroundDisabledForTests = true;
        VlcSetup.VlcRunningOverride = () => false;
    }

    internal static void Stop()
    {
        VlcRotation.AwaitQuiescenceForTests(TimeSpan.FromSeconds(5));
        VlcRotation.ResetForTests();
        VlcRotation.BackgroundDisabledForTests = false;
        VlcSetup.VlcRunningOverride = null;
        VlcSetup.VlcDirOverride = null;
        Program.StoreBroken = false;
        lock (Program.PhonesLock) { Program.Phones.Clear(); }
        Program.ResetDataDirForTests();
    }

    internal static bool Finish(string password)
    {
        using var result = JsonDocument.Parse(VlcSetup.SetupFromPhone(password));
        return result.RootElement.GetProperty("ok").GetBoolean();
    }

    internal static void SetVlcRunning(bool running) => VlcSetup.VlcRunningOverride = () => running;

    // Existing product behavior, not an assertion that these policies should converge.
    internal const bool ExplicitFinishMayReplaceDifferentAppliedPassword = false;

    internal static void AssertUnreadable() =>
        Assert.Throws<VlcrcUnreadableException>(() => VlcSetup.SetupAttestation());
}
