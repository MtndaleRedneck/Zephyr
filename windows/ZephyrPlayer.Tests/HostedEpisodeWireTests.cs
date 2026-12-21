using System;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Threading.Tasks;
using Xunit;

namespace ZephyrPlayer.Tests;

public class HostedEpisodeWireTests
{
    private sealed class Control : IPlaybackControl, IPlaybackEpisodeControl
    {
        private readonly object _gate = new();
        private string? _id;
        private string _state = "Stopped";
        public string Open() { lock (_gate) { _state = "Playing"; return _id = Guid.NewGuid().ToString("N"); } }
        public bool TryOnEpisode(string episode, Action action)
        {
            lock (_gate)
            {
                if (_id != episode) return false;
                action();
                return true;
            }
        }
        public void Play(string url, long? position, string[] subtitles) { Open(); }
        public void Pause() { lock (_gate) _state = "Paused"; }
        public void Resume() { lock (_gate) _state = "Playing"; }
        public void Seek(long position) { }
        public void SetVolume(int volume) { }
        public void Mute(bool mute) { }
        public void SetSpu(int id) { }
        public void SetFullscreen(bool on) { }
        public string StatusJson() { lock (_gate) return JsonSerializer.Serialize(new { state = _state, episodeId = _id }); }
    }

    private const string Token = "hosted-identity-loopback-fixture";
    private static int LocalPort()
    {
        using var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        return ((IPEndPoint)probe.LocalEndpoint).Port;
    }
    private static StringContent Json(string value) => new(value, Encoding.UTF8, "application/json");
    private static HttpClient Client(int port)
    {
        var client = new HttpClient { BaseAddress = new Uri($"http://127.0.0.1:{port}") };
        client.DefaultRequestHeaders.Add("Authorization", "Bearer " + Token);
        return client;
    }
    private static async Task<JsonElement> Fields(HttpResponseMessage response)
    {
        response.EnsureSuccessStatusCode();
        using var d = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        return d.RootElement.Clone();
    }

    [Fact]
    public async Task AcceptedIdMatchesStatusStaleControlIsRejectedAndManualResumeStillWorks()
    {
        var control = new Control();
        int port = LocalPort();
        using var server = new PlaybackServer((u, p, s) => throw new InvalidOperationException("wrong play delegate"),
            t => t == Token, port, loopbackOnly: true, control: control,
            onPlayWithEpisode: (u, p, s) => Task.FromResult<string?>(control.Open()));
        server.Start();
        using var client = Client(port);
        var playRequest = JsonSerializer.Serialize(new { url = "https://127.0.0.1:18080/s/test/1", pin = new string('a', 64) });
        var first = (await Fields(await client.PostAsync("/play", Json(playRequest)))).GetProperty("episodeId").GetString();
        var afterFirst = await Fields(await client.GetAsync("/control/status"));
        Assert.Equal(first, afterFirst.GetProperty("episodeId").GetString());
        using (var pause = new HttpRequestMessage(HttpMethod.Post, "/control/pause") { Content = Json("{}") })
        {
            pause.Headers.Add("X-Expected-Playback-Id", first!);
            Assert.Equal(HttpStatusCode.OK, (await client.SendAsync(pause)).StatusCode);
        }
        var paused = await Fields(await client.GetAsync("/control/status"));
        Assert.Equal("Paused", paused.GetProperty("state").GetString());
        Assert.Equal(first, paused.GetProperty("episodeId").GetString());
        var second = (await Fields(await client.PostAsync("/play", Json(playRequest)))).GetProperty("episodeId").GetString();
        Assert.NotEqual(first, second); // same URL, different accepted open
        Assert.Equal(HttpStatusCode.OK, (await client.PostAsync("/control/pause", Json("{}"))).StatusCode);
        using var stale = new HttpRequestMessage(HttpMethod.Post, "/control/resume") { Content = Json("{}") };
        stale.Headers.Add("X-Expected-Playback-Id", first!);
        Assert.Equal(HttpStatusCode.Conflict, (await client.SendAsync(stale)).StatusCode);
        var untouched = await Fields(await client.GetAsync("/control/status"));
        Assert.Equal(second, untouched.GetProperty("episodeId").GetString());
        Assert.Equal("Paused", untouched.GetProperty("state").GetString());
        Assert.Equal(HttpStatusCode.OK, (await client.PostAsync("/control/resume", Json("{}"))).StatusCode);
        var resumed = await Fields(await client.GetAsync("/control/status"));
        Assert.Equal(second, resumed.GetProperty("episodeId").GetString());
        Assert.Equal("Playing", resumed.GetProperty("state").GetString());
    }

    [Fact]
    public async Task DarkDisplayRejectsStaleItemWithoutWakeAndKeepsManualResumeSemantics()
    {
        var control = new Control();
        var stale = control.Open();
        var current = control.Open();
        control.Pause();
        var dark = true;
        var wakes = 0;
        var display = new DisplayGate(() => dark, () => wakes++);
        int port = LocalPort();
        using var server = new PlaybackServer((u, p, s) => Task.CompletedTask, t => t == Token,
            port, loopbackOnly: true, control: control, display: display);
        server.Start();
        using var client = Client(port);
        using var staleResume = new HttpRequestMessage(HttpMethod.Post, "/control/resume") { Content = Json("{}") };
        staleResume.Headers.Add("X-Expected-Playback-Id", stale);
        Assert.Equal(HttpStatusCode.Conflict, (await client.SendAsync(staleResume)).StatusCode);
        Assert.Equal(0, wakes);
        using var guardedWake = new HttpRequestMessage(HttpMethod.Post, "/control/wake-display");
        guardedWake.Headers.Add("X-Expected-Playback-Id", stale);
        Assert.Equal(HttpStatusCode.BadRequest, (await client.SendAsync(guardedWake)).StatusCode);
        Assert.Equal(0, wakes);
        using var currentResume = new HttpRequestMessage(HttpMethod.Post, "/control/resume") { Content = Json("{}") };
        currentResume.Headers.Add("X-Expected-Playback-Id", current);
        Assert.True((await Fields(await client.SendAsync(currentResume))).GetProperty("woke").GetBoolean());
        Assert.Equal(1, wakes);
        Assert.True((await Fields(await client.PostAsync("/control/resume", Json("{}")))).GetProperty("woke").GetBoolean());
        Assert.Equal(2, wakes);
        Assert.Equal("Paused", (await Fields(await client.GetAsync("/control/status"))).GetProperty("state").GetString());
        dark = false;
        Assert.Equal(HttpStatusCode.OK, (await client.PostAsync("/control/resume", Json("{}"))).StatusCode);
        Assert.Equal("Playing", (await Fields(await client.GetAsync("/control/status"))).GetProperty("state").GetString());
        Assert.Equal(2, wakes);
    }

    [Fact]
    public async Task LegacyPlayDelegateKeepsOriginalAcknowledgement()
    {
        int port = LocalPort();
        var control = new Control();
        using var server = new PlaybackServer((u, p, s) => { control.Open(); return Task.CompletedTask; },
            t => t == Token, port, loopbackOnly: true, control: control);
        server.Start();
        using var client = Client(port);
        var playRequest = JsonSerializer.Serialize(new { url = "https://127.0.0.1:18080/s/test/1", pin = new string('a', 64) });
        var legacy = await Fields(await client.PostAsync("/play", Json(playRequest)));
        Assert.True(legacy.GetProperty("ok").GetBoolean());
        Assert.False(legacy.TryGetProperty("episodeId", out _));
    }
}
