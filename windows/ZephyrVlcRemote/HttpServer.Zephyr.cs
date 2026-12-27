using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Net;
using System.Text;
using System.Text.Json;

namespace ZephyrVlcRemote;

/// <summary>
/// LAN HTTP API for the paired phone. Every endpoint except /pair needs the
/// pairing token in X-Zephyr-VLC-Remote-Token, and only private (home network) addresses are served.
/// </summary>
internal sealed partial class HttpServer
{
    internal static SystemMediaRouter SystemMediaControl = new(new WindowsSystemMedia());

    private async Task TrackPlayback()
    {
        while (_running)
        {
            try
            {
                await SystemMediaControl.Observe(() =>
                {
                    var (port, password) = VlcLoopbackTarget();
                    return VlcRelay.Forward(port, password, new("status.json", ""));
                });
            }
            catch (Exception) { } // nothing to remember this round
            await Task.Delay(2000);
        }
    }

    private readonly HttpListener _listener = new();
    private Thread? _thread;
    private volatile bool _running;

    public void Start()
    {
        // HTTPS only. If the identity, key or either binding is not exactly as setup left it, nothing listens (no plaintext fallback).
        if (!HelperTls.RuntimeReady(Program.HttpPort, out var tlsWhy))
        {
            Program.Log("secure listener not started: " + tlsWhy);
            throw new InvalidOperationException("Secure setup is not complete: " + tlsWhy);
        }
        _listener.Prefixes.Add($"https://+:{Program.HttpPort}/");
        _listener.Start();
        if (!HelperTls.VerifyListener(Program.HttpPort, out var hsWhy))
        {
            try { _listener.Stop(); } catch { }
            Program.Log("secure listener stopped: " + hsWhy);
            throw new InvalidOperationException("Secure listener check failed: " + hsWhy);
        }
        _running = true;
        _ = Task.Run(TrackPlayback);
        _thread = new Thread(Loop) { IsBackground = true };
        _thread.Start();
    }

    private async Task Handle(HttpListenerContext ctx)
    {
        try
        {
            var req = ctx.Request;
            var res = ctx.Response;

            if (!IsPrivateAddress(req.RemoteEndPoint.Address))
            {
                Reply(res, 403, "{\"error\":\"not a private address\"}");
                return;
            }

            // CSRF / DNS-rebinding guard (round-5): a browser page always sends Origin;
            // the phone never does - refuse it outright. And the Host header must be an
            // IP literal, localhost, or this machine's name, so a rebound DNS name (which
            // would let a page READ a /pair answer) fails before any route runs.
            if (req.Headers["Origin"] != null)
            {
                Reply(res, 403, "{\"error\":\"origin refused\"}");
                return;
            }
            var hostName = HostNameFromHeader(req.Headers["Host"]);
            if (!(IPAddress.TryParse(hostName, out _)
                  || hostName.Equals("localhost", StringComparison.OrdinalIgnoreCase)
                  || hostName.Equals(Environment.MachineName, StringComparison.OrdinalIgnoreCase)))
            {
                Reply(res, 403, "{\"error\":\"bad host\"}");
                return;
            }

            var path = req.Url?.AbsolutePath?.TrimEnd('/') ?? "";
            // Broken pairing store (round-5/6): say so plainly instead of answering as if
            // the phone were unpaired - the file is preserved and nothing here can succeed.
            if (Program.StoreBroken)
            {
                Reply(res, 503, "{\"error\":\"store broken\",\"detail\":\"The PC's saved pairings could not be read. Pairing and every connected phone are off until that is fixed on the PC - see the Zephyr VLC Remote window.\"}");
                return;
            }
            switch (path)
            {
                case "/ping":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    Reply(res, 200, "{\"ok\":true}");
                    return;

                case "/pair":
                    HandlePair(req, res);
                    return;

#if KEEPAWAKE_HOOK
                // CI-only (never in shipped builds, same gate as the pairing hook): force
                // the keep-awake hold on/off so the e2e can watch it in powercfg /requests.
                // Runs on a listener pool thread on purpose - that exercises the
                // pool-to-UI-thread marshal the hold depends on.
                case "/ci/hold":
                {
                    var on = JsonDocument.Parse(ReadBody(req)).RootElement.GetProperty("on").GetBoolean();
                    PowerWake.SyncToVlc(on);
                    Reply(res, 200, "{\"ok\":true}");
                    return;
                }
#endif

#if BLOCK_NOTICE_HOOK
                // CI-only (never in shipped builds): the input-blocked notice state, so
                // the e2e can assert the title, state transitions and balloon throttle.
                case "/ci/blockstate":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    Reply(res, 200, "{\"blocked\":" + (HelperWindow.BlockNoticeProbe.Blocked ? "true" : "false")
                        + ",\"balloons\":" + HelperWindow.BlockNoticeProbe.Balloons
                        + ",\"title\":" + JsonSerializer.Serialize(HelperWindow.BlockNoticeProbe.Title) + "}");
                    return;
#endif

                // The live mouse connection (item 5): one always-open WebSocket for
                // move/scroll/zoom/button frames, fire-and-forget. Same port, same token
                // check; an old phone simply never opens it and stays on HTTP.
                case "/ws":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    if (!req.IsWebSocketRequest) { Reply(res, 400, "{\"error\":\"websocket expected\"}"); return; }
                    await HandleWs(ctx);
                    return;

                // Any button on the phone: bring the screen back if its idle timer shut it
                // off. The playback buttons talk straight to VLC, so the phone pings this.
                case "/wake-display":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    PowerWake.WakeDisplay();
                    Reply(res, 200, "{\"ok\":true}");
                    return;

                // The phone's gate for VLC-direct buttons: dark (or not yet known) means
                // the first tap only wakes - it must not send the tap's real command.
                case "/screen-state":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    Reply(res, 200, "{\"dark\":" + (PowerWake.DisplayDarkOrUnknown ? "true" : "false") + "}");
                    return;

                case "/config":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    HandleConfig(req, res);
                    return;

                // The phone's Finish step hands over the VLC web-remote password (T36):
                // the full setup drives the rotation target and replies truthfully - ok only
                // after the write landed, "vlc running" while a process holds the write.
                case "/vlc/setup":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    {
                        var pw = JsonDocument.Parse(ReadBody(req)).RootElement.GetProperty("password").GetString() ?? "";
                        Reply(res, 200, VlcSetup.SetupFromPhone(pw));
                    }
                    return;

                // The phone's automatic setup check asks the PC what is actually configured:
                // a network error must never become a green Done on the phone by itself.
                case "/vlc/setup-status":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    {
                        var status = await VlcSetupStatus.Reply<VlcrcUnreadableException>(VlcSetup.SetupAttestation, VlcRelay.ProbeAuth);
                        Reply(res, status.status, status.body);
                    }
                    return;

                // The one-shot adoption fetch: a paired phone that lost its copy of the VLC
                // password (or never finished setup) may fetch it exactly once, by request ID.
                case "/vlc/adopt":
                    {
                        HandleAdopt(req, res);
                    }
                    return;

                // VLC control through the pinned TLS helper channel: the phone no longer talks to VLC's own
                // plain-HTTP port. Only allow-listed requests are forwarded to VLC on 127.0.0.1.
                case "/vlc/relay":
                case "/vlc/item-control":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    if (req.HttpMethod != "POST") { Reply(res, 405, "{}"); return; }
                    {
                        using var doc = JsonDocument.Parse(ReadBody(req));
                        var root = doc.RootElement;
                        string? Str(string name) => root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
                        var chk = VlcRelay.Validate(Str("page"), Str("query"), out var why);
                        if (chk == null) { Reply(res, 400, JsonSerializer.Serialize(new { error = "not allowed", detail = why })); return; }
                        var (vport, vpw) = VlcLoopbackTarget();
                        // A PC-file play through the relay is a play too: it cancels a pending automatic subtitles-off.
                        if (chk.Query.StartsWith("command=in_play&", StringComparison.Ordinal)) await BumpPlayGen();
                        var token = req.Headers["X-Zephyr-VLC-Remote-Token"]!;
                        if (!VlcRelay.IsRelayRouteAllowed(path, chk))
                        { Reply(res, 409, "{\"error\":\"playback protocol update required\"}"); return; }
                        // A tap on another player carries that session's stamp; VLC's stamps never match it.
                        if (path == "/vlc/item-control" &&
                            await SystemMediaControl.Command(chk.Query, Str("tapStamp"), Str("pauseIntent")) is { } handled)
                        { Reply(res, handled.status, handled.body); return; }
                        var answer = await VlcRelay.HandleAuthenticatedRelay(vport, vpw, token, chk,
                            expectedTapStamp: Str("tapStamp"), pauseIntent: Str("pauseIntent"));
                        if (path == "/vlc/relay" && Str("media") == "any" && chk.Query.Length == 0 && chk.Page is "status.json" or "playlist.json")
                        {
                            var vlc = chk.Page == "status.json" ? answer : await VlcRelay.Forward(vport, vpw, new("status.json", ""));
                            if (await SystemMediaControl.Choose(vlc) is { } session)
                                answer = chk.Page == "status.json"
                                    ? SystemMediaRouter.StatusReply(session, vlc)
                                    : SystemMediaRouter.PlaylistReply(session);
                        }
                        Reply(res, answer.status, answer.body);
                    }
                    return;

                // Play a movie that lives on the phone: the phone's stream server is https with its own pinned key;
                // the PC fetches it over that key and VLC only ever gets a loopback address.
                case "/vlc/play-stream":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    if (req.HttpMethod != "POST") { Reply(res, 405, "{}"); return; }
                    {
                        using var doc = JsonDocument.Parse(ReadBody(req));
                        var root = doc.RootElement;
                        string? Str(string name) => root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
                        var peer = req.RemoteEndPoint.Address;
                        var movie = Str("url") is { } mu ? MediaRelay.CheckPhoneUrl(mu, peer) : null;
                        var pin = MediaRelay.ParsePin(Str("pin"));
                        if (movie == null || pin == null || movie.AbsolutePath.Contains("/sub/")) { Reply(res, 400, "{\"error\":\"bad stream\"}"); return; }
                        var subUris = new List<Uri>();
                        if (root.TryGetProperty("subs", out var subsEl))
                        {
                            if (subsEl.ValueKind != JsonValueKind.Array || subsEl.GetArrayLength() > 8) { Reply(res, 400, "{\"error\":\"bad subtitles\"}"); return; }
                            foreach (var se in subsEl.EnumerateArray())
                            {
                                var su = se.ValueKind == JsonValueKind.String ? MediaRelay.CheckPhoneUrl(se.GetString() ?? "", peer) : null;
                                if (su == null || !su.AbsolutePath.Contains("/sub/") || su.Port != movie.Port || su.Host != movie.Host) { Reply(res, 400, "{\"error\":\"bad subtitles\"}"); return; }
                                subUris.Add(su);
                            }
                        }
                        // The phone file's saved name, asked of VLC as the item title (:meta-title).
                        // Verified against a real VLC 3.0.x: the window shows it when the file has no
                        // embedded title tag; a file's own tag always wins, so tagged files are
                        // unchanged. Without it the window shows the relay id for untagged files.
                        string? title = Str("name");
                        if (title != null)
                        {
                            var clean = new StringBuilder(title.Length);
                            foreach (var ch in title) { if (!char.IsControl(ch)) clean.Append(ch); }
                            title = clean.ToString().Trim();
                            if (title.Length > 200) title = title.Substring(0, 200);
                        }
                        var (vport, vpw) = VlcLoopbackTarget();
                        var item = MediaRelay.Register(movie, pin, vport, req.Headers["X-Zephyr-VLC-Remote-Token"]!, title);
                        var query = "command=in_play&input=" + Uri.EscapeDataString(item);
                        foreach (var su in subUris) query += "&option=" + Uri.EscapeDataString(":input-slave=" + MediaRelay.Register(su, pin));
                        if (!string.IsNullOrEmpty(title))
                        {
                            query += "&option=" + Uri.EscapeDataString(":meta-title=" + title);
                            // A file's own embedded title tag beats :meta-title. :video-title sets the playing
                            // window's title and the on-screen title whatever the file's tags say, so a renamed
                            // phone file shows its phone name in VLC even when the original torrent title is tagged.
                            query += "&option=" + Uri.EscapeDataString(":video-title=" + title);
                        }
                        var playGen = await BumpPlayGen();
                        var vlcUp = await Movies.EnsureVlcRunning(vport, vpw, req.LocalEndPoint.Address);
                        if (vlcUp != null) { Reply(res, 500, vlcUp); return; }
                        var answer = await CoordinatedVlc.Run(vport, vpw, (scope, ct) =>
                            VlcRelay.DispatchStart(scope, vport, vpw, new("status.json", query), item, isRelay: true, ct));
                        // Once the exact stream is playing, preserve the original subtitles-off default.
                        if (answer.Status == 200)
                        {
                            if (answer.HostedPlaybackId is { } episode) res.Headers["X-Hosted-Playback-Id"] = episode;
                            _ = SubtitlesOffOnceStarted(vport, vpw, playGen, item);
                        }
                        // Old phones still receive the original VLC JSON and status code.
                        Reply(res, answer.Status, answer.Body);
                    }
                    return;

                case "/subtitles/media":
                    if (!Authorized(req)) { Reply(res,401,"{}"); return; }
                    if (req.HttpMethod != "GET") { Reply(res,405,"{}"); return; }
                    Reply(res,200,await Subtitles.Media(int.TryParse(VlcSetup.ReadVlcrcValue("http-port"),out var mediaPort) && mediaPort is >0 and <=65535 ? mediaPort :8080,VlcSetup.EffectivePassword() ?? ""));
                    return;
                case "/subtitles/list":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    if (req.HttpMethod != "GET") { Reply(res, 405, "{}"); return; }
                    Reply(res, 200, await Subtitles.List(Program.MoviesFolder ?? "", int.TryParse(VlcSetup.ReadVlcrcValue("http-port"), out var listPort) && listPort is > 0 and <= 65535 ? listPort : 8080, VlcSetup.EffectivePassword() ?? ""));
                    return;
                case "/subtitles/select":
                case "/subtitles/select-item":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    if (req.HttpMethod != "POST") { Reply(res, 405, "{}"); return; }
                    {
                        if (path != "/subtitles/select-item") { Reply(res, 409, "{\"error\":\"playback protocol update required\",\"unknown\":false}"); return; }
                        if (PowerWake.ShouldSwallowDiscrete()) { Reply(res, 200, "{\"woke\":true}"); return; }
                        using var doc = JsonDocument.Parse(ReadBody(req));
                        var stamp = doc.RootElement.ValueKind == JsonValueKind.Object && doc.RootElement.TryGetProperty("tapStamp", out var st) && st.ValueKind == JsonValueKind.String ? st.GetString() : null;
                        if (!VlcRelay.IsTapStamp(stamp)) { Reply(res, 409, "{\"error\":\"playback item required\",\"unknown\":false}"); return; }
                        (int status, string body) answer;
                        await _subGate.WaitAsync();
                        try
                        {
                        var (activePort, activePassword) = VlcLoopbackTarget();
                        var coordinated = await CoordinatedVlc.Run(activePort, activePassword, async (scope, ct) =>
                        {
                            var incarnation = CoordinatedVlc.Incarnation(activePort);
                            if (incarnation == null) return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC unavailable\",\"unknown\":false}");
                            var failure = await VlcRelay.CheckCurrentMutation(activePort, activePassword, req.Headers["X-Zephyr-VLC-Remote-Token"]!, cancellation: ct, expectedTapStamp: stamp, observedIncarnation: incarnation);
                            if (failure is { } refused)
                                return CoordinatedVlc.NotSent(refused.status, JsonSerializer.Serialize(new { error = refused.status == 422 ? "VLC rejected the password" : refused.status == 409 ? "playback item changed" : "VLC temporarily unavailable", unknown = false }));
                            Interlocked.Increment(ref _playGen); // an explicit pick always beats the automatic default
                            return await scope.Dispatch(incarnation, null, async deadline =>
                            {
                                if (CoordinatedVlc.Incarnation(activePort) != incarnation)
                                    return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC process changed\",\"unknown\":false}");
                                var reply = await Subtitles.Select(activePort, activePassword, doc.RootElement.GetProperty("trackId").GetInt32(), Program.MoviesFolder ?? "", doc.RootElement.GetProperty("mediaId").GetString(), cancellation: deadline,
                                    checkWrite: async perWrite =>
                                    {
                                        if (perWrite.IsCancellationRequested || CoordinatedVlc.Incarnation(activePort) != incarnation)
                                            return (503, "{\"error\":\"VLC changed or deadline expired\",\"unknown\":false}");
                                        var guard = await VlcRelay.CheckCurrentMutation(activePort, activePassword, req.Headers["X-Zephyr-VLC-Remote-Token"]!,
                                            cancellation: perWrite, expectedTapStamp: stamp, observedIncarnation: incarnation);
                                        if (guard is { } refusal)
                                            return (refusal.status, JsonSerializer.Serialize(new { error = refusal.status == 422 ? "VLC rejected the password" : refusal.status == 409 ? "playback item changed" : "VLC temporarily unavailable", unknown = false }));
                                        return !perWrite.IsCancellationRequested && CoordinatedVlc.Incarnation(activePort) == incarnation
                                            ? null : (503, "{\"error\":\"VLC changed or deadline expired\",\"unknown\":false}");
                                    });
                                return CoordinatedVlc.FromSubtitle(reply);
                            });
                        });
                        answer = (coordinated.Status, coordinated.Body);
                        }
                        finally { _subGate.Release(); }
                        Reply(res, answer.status, answer.body);
                    }
                    return;
                case "/subtitles/load":
                case "/subtitles/load-item":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    if (req.HttpMethod != "POST") { Reply(res, 405, "{}"); return; }
                    {
                        if (path != "/subtitles/load-item") { Reply(res, 409, "{\"error\":\"playback protocol update required\",\"unknown\":false}"); return; }
                        if (PowerWake.ShouldSwallowDiscrete()) { Reply(res, 200, "{\"woke\":true}"); return; }
                        using var doc = JsonDocument.Parse(ReadBody(req));
                        var data = doc.RootElement;
                        var stamp = data.ValueKind == JsonValueKind.Object && data.TryGetProperty("tapStamp", out var st) && st.ValueKind == JsonValueKind.String ? st.GetString() : null;
                        if (!VlcRelay.IsTapStamp(stamp)) { Reply(res, 409, "{\"error\":\"playback item required\",\"unknown\":false}"); return; }
                        (int status, string body) answer;
                        await _subGate.WaitAsync();
                        try
                        {
                        var (activePort, activePassword) = VlcLoopbackTarget();
                        var coordinated = await CoordinatedVlc.Run(activePort, activePassword, async (scope, ct) =>
                        {
                            var incarnation = CoordinatedVlc.Incarnation(activePort);
                            if (incarnation == null) return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC unavailable\",\"unknown\":false}");
                            var failure = await VlcRelay.CheckCurrentMutation(activePort, activePassword, req.Headers["X-Zephyr-VLC-Remote-Token"]!, cancellation: ct, expectedTapStamp: stamp, observedIncarnation: incarnation);
                            if (failure is { } refused)
                                return CoordinatedVlc.NotSent(refused.status, JsonSerializer.Serialize(new { error = refused.status == 422 ? "VLC rejected the password" : refused.status == 409 ? "playback item changed" : "VLC temporarily unavailable", unknown = false }));
                            Interlocked.Increment(ref _playGen); // a loaded subtitle also beats the automatic default
                            return await scope.Dispatch(incarnation, null, async deadline =>
                            {
                                if (CoordinatedVlc.Incarnation(activePort) != incarnation)
                                    return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC process changed\",\"unknown\":false}");
                                var reply = await Subtitles.Load(Program.MoviesFolder ?? "", activePort, activePassword,
                            data.GetProperty("mediaId").GetString() ?? "", data.GetProperty("id").GetString() ?? "", cancellation: deadline,
                                    checkWrite: async perWrite =>
                                    {
                                        if (perWrite.IsCancellationRequested || CoordinatedVlc.Incarnation(activePort) != incarnation)
                                            return (503, "{\"error\":\"VLC changed or deadline expired\",\"unknown\":false}");
                                        var guard = await VlcRelay.CheckCurrentMutation(activePort, activePassword, req.Headers["X-Zephyr-VLC-Remote-Token"]!,
                                            cancellation: perWrite, expectedTapStamp: stamp, observedIncarnation: incarnation);
                                        if (guard is { } refusal)
                                            return (refusal.status, JsonSerializer.Serialize(new { error = refusal.status == 422 ? "VLC rejected the password" : refusal.status == 409 ? "playback item changed" : "VLC temporarily unavailable", unknown = false }));
                                        return !perWrite.IsCancellationRequested && CoordinatedVlc.Incarnation(activePort) == incarnation
                                            ? null : (503, "{\"error\":\"VLC changed or deadline expired\",\"unknown\":false}");
                                    });
                                return CoordinatedVlc.FromSubtitle(reply);
                            });
                        });
                        answer = (coordinated.Status, coordinated.Body);
                        }
                        finally { _subGate.Release(); }
                        Reply(res, answer.status, answer.body);
                    }
                    return;

                case "/movies/list":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    {
                        var rel = req.QueryString["path"] ?? "";
                        var answer = Movies.List(Program.MoviesFolder ?? "", rel);
                        Reply(res, answer.Contains("\"not found\"") || answer.Contains("\"no movies folder\"") ? 404 : 200, answer);
                    }
                    return;

                case "/browse":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    {
                        var answer = Movies.Browse(req.QueryString["path"] ?? "");
                        Reply(res, answer.Contains("\"not found\"") ? 404 : 200, answer);
                    }
                    return;

                case "/movies/play":
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    {
                        // Tapping a movie is a button press: dark screen means this tap only
                        // wakes, the movie does not launch blind. woke:true tells the phone
                        // the tap was consumed (no resume question, no navigation).
                        if (PowerWake.ShouldSwallowDiscrete()) { Reply(res, 200, "{\"ok\":true,\"woke\":true}"); return; }
                        using var doc = JsonDocument.Parse(ReadBody(req));
                        var rr = doc.RootElement;
                        var (activePort, activePassword) = VlcLoopbackTarget();
                        var suppliedPort = rr.TryGetProperty("httpPort", out var hp) ? hp.GetInt32() : activePort;
                        if (activePort != suppliedPort) { Reply(res, 409, "{\"error\":\"VLC endpoint changed\"}"); return; }
                        await BumpPlayGen();
                        var answer = await Movies.Play(
                            Program.MoviesFolder ?? "", rr.GetProperty("path").GetString() ?? "",
                            activePort, activePassword,
                            rr.TryGetProperty("fullscreen", out var fs) && fs.GetBoolean(), req.LocalEndPoint.Address,
                            rr.TryGetProperty("resume", out var rs) ? rs.GetBoolean() : (bool?)null);
                        Reply(res, answer.Status, answer.Body);
                    }
                    return;

                default:
                    if (!Authorized(req)) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
                    RouteCommand(path, ReadBody(req), res, req.Headers["X-Zephyr-VLC-Remote-Token"] ?? "");
                    return;
            }
        }
        catch
        {
            try { Reply(ctx.Response, 500, "{\"error\":\"internal\"}"); } catch { }
        }
    }

    private static bool Authorized(HttpListenerRequest req)
    {
        var token = req.Headers["X-Zephyr-VLC-Remote-Token"];
        if (token == null) return false;
        var firstSeen = false;
        bool found;
        lock (Program.PhonesLock)
        {
            var phone = Program.Phones.FirstOrDefault(p => ConstantTimeEq(token, p.Token));
            found = phone != null;
            if (phone != null) { firstSeen = phone.LastSeenUtc == null; phone.LastSeenUtc = DateTime.UtcNow; }
        }
        if (firstSeen) { try { Program.PhonesChanged?.Invoke(); } catch { } } // the list drops its "not connected yet" note
        return found;
    }

    /// <summary>POST /vlc/adopt: {requestId} fetches the PC's VLC password once per paired
    /// phone; {requestId, ack:true} confirms the phone stored it and spends the grant. The phone
    /// is re-resolved FROM THE TOKEN inside the lock, so a phone the window removed mid-request
    /// gets 401 and marks nothing; replies go out after the lock is released; a failed serve
    /// rolls the staged rotation target back (reverse order with the grant's own restore).</summary>
    private static void HandleAdopt(HttpListenerRequest req, HttpListenerResponse res)
    {
        var token = req.Headers["X-Zephyr-VLC-Remote-Token"];
        using var doc = JsonDocument.Parse(ReadBody(req));
        var r = doc.RootElement;
        var requestId = r.TryGetProperty("requestId", out var ri) ? ri.GetString() ?? "" : "";
        var ack = r.TryGetProperty("ack", out var ak) && ak.GetBoolean();
        if (token == null) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; }
        if (ack)
        {
            AdoptGrant.Result a = null!; // assigned on every path that reaches its use (denied returns first)
            string? name = null;
            var denied = false;
            lock (Program.ConfigSaveLock)
            {
                Program.PairedPhone? phone;
                lock (Program.PhonesLock) { phone = Program.Phones.FirstOrDefault(p => ConstantTimeEq(token, p.Token)); }
                if (phone == null) { denied = true; }
                else
                {
                    name = phone.Name;
                    a = AdoptGrant.Ack(phone, requestId, Program.SaveConfig);
                }
            }
            if (denied) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; } // Reply outside the save lock: no I/O under it
            if (a.Failed) { Reply(res, 503, "{\"ok\":false}"); return; } // persist failed; markers restored (E4)
            if (a.Acked)
            {
                Program.Log("Phone \"" + name + "\" stored the VLC password; its one-time fetch is spent.");
                Reply(res, 200, "{\"ok\":true}");
            }
            else Reply(res, 409, "{\"error\":\"nothing to ack\"}");
            return;
        }
        AdoptGrant.Result result;
        string? servedName = null;
        var kick = false;
        var deniedServe = false;
        try
        {
            // LaunchWriteMutex OUTSIDE ConfigSaveLock (the standing order): the setup exception in
            // ServeForAdoptInMemory can STAGE a target, and staging is serialized with pass writes.
            lock (VlcRotation.LaunchWriteMutex)
            lock (Program.ConfigSaveLock)
            {
                Program.PairedPhone? phone;
                lock (Program.PhonesLock) { phone = Program.Phones.FirstOrDefault(p => ConstantTimeEq(token, p.Token)); }
                if (phone == null) { deniedServe = true; result = null!; }
                else
                {
                    servedName = phone.Name;
                    var backup = VlcRotation.BackupTarget();
                    try
                    {
                        var vlcrcEmpty = string.IsNullOrEmpty(VlcSetup.ReadVlcrcValue("http-password"));
                        result = AdoptGrant.Serve(phone, VlcSetup.ServeForAdoptInMemory, requestId, DateTime.UtcNow, Program.SaveConfig);
                        // A failed persist rolls the grant markers back itself; the staged rotation target rolls back here.
                        if (result.Failed) VlcRotation.RestoreTargetUnderConfigSaveLock(backup);
                        // The setup exception staged the rotation target: it must converge now.
                        kick = result.Served && vlcrcEmpty;
                    }
                    catch
                    {
                        VlcRotation.RestoreTargetUnderConfigSaveLock(backup);
                        throw;
                    }
                }
            }
        }
        catch (VlcrcUnreadableException)
        {
            Reply(res, 503, "{\"error\":\"vlcrc unreadable\"}");
            return;
        }
        if (deniedServe) { Reply(res, 401, "{\"error\":\"bad token\"}"); return; } // Reply outside the save lock: no I/O under it
        if (result.Failed) { Reply(res, 503, "{\"ok\":false}"); return; } // persist failed; markers restored (E4)
        if (result.Served)
        {
            if (!result.Replayed)
                Program.Log("Phone \"" + servedName + "\" fetched the VLC password (one-time; value never logged).");
            Reply(res, 200, JsonSerializer.Serialize(new { password = result.Password }));
        }
        else if (result.Conflict)
            Reply(res, 409, "{\"error\":\"adopt in flight\",\"detail\":\"A fetch is already underway. Retry with the same request id.\"}");
        else if (result.AlreadySpent)
            Reply(res, 410, "{\"error\":\"adopt spent\",\"detail\":\"This phone already fetched its VLC password. Re-pair or set the password by hand.\"}");
        else
            Reply(res, 400, "{\"error\":\"bad request\"}");
        if (kick) VlcRotation.Kick(); // outside the lock: Kick takes Gate and queues a worker
    }

    /// <summary>UI pairing mutations (Start/Cancel/expiry name restore) take this too,
    /// so a /pair never observes half-set pairing state (round-7 review C).</summary>
    internal static readonly object PairLock = new();

    /// <summary>Cancel the on-screen pairing code. Takes PairLock, so a /pair that already holds
    /// it finishes first and one that arrives later finds no code. Returns the typed name.</summary>
    internal static string? CancelPairCode()
    {
        lock (PairLock)
        {
            var name = Program.PendingPhoneName;
            Program.PairCode = null;
            Program.PendingPhoneName = null;
            Program.PendingReplaceToken = null;
            return name;
        }
    }
    /// <summary>Closes the Pair session when its code is older than PairSessionLifetime. Same lock as /pair.
    /// Returns true when a code was closed. A closed session needs the user to press Pair again.</summary>
    internal static bool ExpirePairCodeIfStale(DateTime nowUtc)
    {
        lock (PairLock)
        {
            if (Program.PairCode == null) return false;
            if (nowUtc - Program.PairCodeIssuedUtc < Program.PairSessionLifetime) return false;
            Program.PairCode = null;
            Program.PendingPhoneName = null;
            Program.PendingReplaceToken = null;
            Program.Log("Pairing session closed after 10 minutes.");
            return true;
        }
    }
    private void HandlePair(HttpListenerRequest req, HttpListenerResponse res)
    {
        // Read the request body BEFORE taking the lock: a slow or stalled client must never
        // hold PairLock, or the window's Cancel/Start (same lock) would freeze behind it.
        var body = ReadBody(req);
        lock (PairLock) { HandlePairLocked(body, res); }
    }
    private void HandlePairLocked(string body, HttpListenerResponse res)
    {
        if (Program.PairFailures >= Program.MaxPairFailures)
        {
            Program.Log("Pairing locked - too many wrong codes.");
            Reply(res, 429, "{\"error\":\"locked\",\"detail\":\"Too many wrong codes. Press Pair again in the Zephyr VLC Remote window on the PC.\"}");
            return;
        }
        // Snapshot the pairing state ONCE under the lock: the UI thread also writes it
        // (Start/Cancel/expiry), and a null landing between the check and the compare
        // would turn into an exception instead of an answer (round-7 review C).
        ExpirePairCodeIfStale(DateTime.UtcNow);
        var pairCode = Program.PairCode;
        // No code on screen: guesses here must not count toward the lock, or anyone on the
        // Wi-Fi could lock pairing while he is not even pairing.
        if (pairCode == null)
        {
            Reply(res, 403, "{\"error\":\"bad code\",\"detail\":\"No pairing code is showing on the PC right now. Press Pair in the Zephyr VLC Remote window first.\"}");
            return;
        }
        var code = JsonDocument.Parse(body).RootElement.GetProperty("code").GetString() ?? "";
        // One-shot, rate-limited, and closes after the 10-minute Pair session.
        var valid = pairCode != null
                    && ConstantTimeEq(code, pairCode);
        if (!valid)
        {
            Program.PairFailures++;
            Program.Log("Wrong pairing code entered (" + Program.PairFailures + " of " + Program.MaxPairFailures + ").");
            Reply(res, 403, "{\"error\":\"bad code\",\"detail\":\"Wrong code. Check the code on the PC and try again.\"}");
            return;
        }
        var replaceToken = Program.PendingReplaceToken;
        var selectedExists = replaceToken != null && Program.PhonesSnapshot().Any(p => p.Token == replaceToken && p.LastSeenUtc == null);
        if (replaceToken != null && !selectedExists)
        {
            Reply(res, 409, "{\"error\":\"selected phone changed\"}");
            return;
        }
        if (Program.PhonesCount >= Program.MaxPhones && !selectedExists)
        {
            Program.Log("Pairing refused - already " + Program.MaxPhones + " phones paired.");
            Reply(res, 409, "{\"error\":\"too many phones\",\"detail\":\"This PC already has " + Program.MaxPhones + " phones paired. Remove one in the Zephyr VLC Remote window on the PC to make room.\"}");
            return;
        }
        // Decide the VLC password BEFORE anything is saved or spent, and without changing anything: if an existing
        // vlcrc cannot be read right now, the pairing is refused with a retryable answer (no phone saved, code kept,
        // no password generated or replaced) instead of ending in a half-paired state.
        string plannedVlcPassword;
        try { plannedVlcPassword = VlcSetup.PlanPassword(); }
        catch (VlcrcUnreadableException)
        {
            Program.Log("Pairing refused for now - the VLC settings file could not be read. The code is still valid.");
            Reply(res, 503, "{\"error\":\"vlc settings busy\",\"detail\":\"The PC could not read VLC's settings just now. Try the same code again in a moment.\"}");
            return;
        }
        var token = Program.NewToken();
        // The name typed in the window when Pair was tapped; a code from elsewhere pairs as "Phone N".
        var phoneName = Program.PendingPhoneName;
        Program.PendingPhoneName = null;
        try
        {
            Program.AddPhoneAndPersist(token, phoneName);
        }
        catch (Exception ex)
        {
            // Transactional (round-5 B3): the save failed, so the in-memory add was rolled
            // back and the code is NOT spent - he can try the same code again. The typed
            // name goes back too, so the retry pairs under the name he chose.
            Program.PendingPhoneName = phoneName;
            Program.Log("Pairing could not be saved: " + ex.Message);
            Reply(res, 503, "{\"error\":\"save failed\",\"detail\":\"The pairing worked but could not be saved on the PC. Try the same code again in a moment.\"}");
            return;
        }
        // Persisted: only now is the code spent.
        Program.PairCode = null;
        Program.PairFailures = 0;
        Program.Log("Phone paired as \"" + phoneName + "\" (" + Program.PhonesCount + " total).");
        // Automatic-first VLC setup: the freshly paired phone gets the PC's password in the
        // code-gated pair response, so nobody types anything into VLC's settings.
        var vlcPassword = VlcSetup.ApplyPlannedPassword(plannedVlcPassword);
        Reply(res, 200, JsonSerializer.Serialize(new
        {
            token = token,
            name = Program.MachineLabel(),
            vlcPassword = vlcPassword,
            vlcPending = VlcSetup.Pending,
        }));
        Program.PhonesChanged?.Invoke();
    }

    /// <summary>GET returns the shared settings; POST writes them: movies folder, keep-awake, volume pop-up.</summary>
    private static void HandleConfig(HttpListenerRequest req, HttpListenerResponse res)
    {
        if (req.HttpMethod == "GET")
        {
            Reply(res, 200, JsonSerializer.Serialize(new { moviesFolder = Program.MoviesFolder ?? "", keepAwake = Program.KeepAwakeEnabled, volumeOsd = Program.VolumeOsdEnabled }));
            return;
        }
        var root = JsonDocument.Parse(ReadBody(req)).RootElement;
        string? newFolder = root.TryGetProperty("moviesFolder", out var mf) ? (mf.GetString() ?? "").Trim() : null;
        bool? newKeepAwake = root.TryGetProperty("keepAwake", out var ka) && (ka.ValueKind == JsonValueKind.True || ka.ValueKind == JsonValueKind.False) ? ka.GetBoolean() : null;
        bool? newVolumeOsd = root.TryGetProperty("volumeOsd", out var vo) && (vo.ValueKind == JsonValueKind.True || vo.ValueKind == JsonValueKind.False) ? vo.GetBoolean() : null;
        if (!ApplyConfigChange(newFolder, newKeepAwake, newVolumeOsd)) { Reply(res, 503, "{\"ok\":false,\"detail\":\"The PC could not save the change.\"}"); return; }
        Reply(res, 200, "{\"ok\":true}");
    }

    /// <summary>Change + persist as one unit. Side effects (sleep rules, pop-up) and log lines run
    /// only after the change is on disk; a refused save rolls the settings back and returns false,
    /// so the phone never shows a state the PC will lose at restart.</summary>
    internal static bool ApplyConfigChange(string? newFolder, bool? newKeepAwake, bool? newVolumeOsd)
    {
        string? priorFolder = null; bool priorKeep = true, priorOsd = true;
        var saved = Program.MutateAndPersist(
            () =>
            {
                priorFolder = Program.MoviesFolder; priorKeep = Program.KeepAwakeEnabled; priorOsd = Program.VolumeOsdEnabled;
                if (newFolder != null) Program.MoviesFolder = newFolder;
                if (newKeepAwake is bool k) Program.KeepAwakeEnabled = k;
                if (newVolumeOsd is bool v) Program.VolumeOsdEnabled = v;
            },
            () => { Program.MoviesFolder = priorFolder; Program.KeepAwakeEnabled = priorKeep; Program.VolumeOsdEnabled = priorOsd; },
            "the settings from the phone");
        if (!saved) return false;
        if (newFolder != null)
            Program.Log("Movies folder set from the phone: " + (newFolder.Length == 0 ? "(cleared)" : newFolder));
        if (newKeepAwake is bool k2)
        {
            if (!k2) PowerWake.SyncToVlc(false);
            Program.Log("Keep-awake while a video is loaded in VLC: " + (k2 ? "on" : "off") + ".");
        }
        if (newVolumeOsd is bool v2)
        {
            if (!v2) VolumeOsd.HideNow();
            Program.Log("Volume pop-up on the PC screen: " + (v2 ? "on" : "off") + ".");
        }
        return true;
    }

    /// <summary>A button frame over HTTP from the phone with this token: a press can be swallowed, a release only when it
    /// matches a press swallowed for the same phone and button (see PowerWake.ShouldSwallowButton). A body that cannot be read
    /// falls back to the old rule (the command parse below then fails the same way it always did).</summary>
    private static bool SwallowHttpButton(string body, string token)
    {
        try
        {
            using var d = JsonDocument.Parse(string.IsNullOrWhiteSpace(body) ? "{}" : body);
            var r = d.RootElement;
            var button = r.TryGetProperty("button", out var bp) && bp.ValueKind == JsonValueKind.String ? bp.GetString() : null;
            return PowerWake.ShouldSwallowButton(token, button, r.GetProperty("down").GetBoolean());
        }
        catch (Exception) { return PowerWake.ShouldSwallowDiscrete(); }
    }

    private static void RouteCommand(string path, string body, HttpListenerResponse res, string token)
    {
        // First press while the screen is dark only wakes it - the tap's action is
        // swallowed whole, never half-applied. Continuous touchpad/scroll input is
        // swallowed to the end of the gesture. Reads (volume/get) carry no action and pass.
        var swallowed = path switch
        {
            "/volume/get" => false,
            "/mouse/move" or "/mouse/scroll" or "/mouse/zoom" => PowerWake.ShouldSwallowContinuous(),
            "/mouse/button" => SwallowHttpButton(body, token),
            _ => PowerWake.ShouldSwallowDiscrete(),
        };
        if (swallowed)
        {
            Reply(res, 200, "{\"ok\":true,\"woke\":true}");
            return;
        }
        using var doc = JsonDocument.Parse(string.IsNullOrWhiteSpace(body) ? "{}" : body);
        var r = doc.RootElement;
        switch (path)
        {
            case "/mouse/move":
                MoveDiag.RecordMove(viaLiveSocket: false);
                InputSender.Move((float)r.GetProperty("dx").GetDouble(), (float)r.GetProperty("dy").GetDouble());
                break;
            case "/mouse/button":
                InputSender.Button(
                    r.GetProperty("button").GetString() ?? "left",
                    r.GetProperty("down").GetBoolean());
                break;
            case "/mouse/scroll":
                InputSender.Scroll((float)r.GetProperty("dy").GetDouble());
                break;
            case "/mouse/zoom":
                InputSender.Zoom((float)r.GetProperty("delta").GetDouble());
                break;
            case "/volume/get":
            {
                try
                {
                    var (volume, mute) = VolumeControl.Get();
                    // The phone polls this every cycle, so it doubles as the "a PC update is
                    // waiting" channel: the app shows the update note whenever it is connected
                    // and one is pending. Snapshot the field once, like the window does.
                    var au = Program.AvailableUpdate;
                    Reply(res, 200, JsonSerializer.Serialize(new { volume, mute, updateVersion = au?.Version }));
                }
                catch (VolumeControl.NoAudioDeviceException ex) { NoAudio(res, ex); }
                return;
            }
            case "/volume/set":
            {
                var vol = Math.Clamp(r.GetProperty("volume").GetInt32(), 0, 100);
                try
                {
                    VolumeControl.Set(vol);
                    var (v, m) = VolumeControl.Get();
                    VolumeOsd.Show(v, m);
                }
                catch (VolumeControl.NoAudioDeviceException ex) { NoAudio(res, ex); return; }
                break;
            }
            case "/volume/mute":
                try
                {
                    VolumeControl.SetMute(r.GetProperty("mute").GetBoolean());
                    var (v, m) = VolumeControl.Get();
                    VolumeOsd.Show(v, m);
                }
                catch (VolumeControl.NoAudioDeviceException ex) { NoAudio(res, ex); return; }
                break;
            case "/key":
                InputSender.NamedKey(r.GetProperty("key").GetString() ?? "");
                break;
            case "/type":
                InputSender.TypeText(r.GetProperty("text").GetString() ?? "");
                break;
            default:
                Reply(res, 404, "{\"error\":\"unknown\"}");
                return;
        }
        Reply(res, 200, "{\"ok\":true}");
    }

    /// <summary>Serve one live mouse connection until it drops. Each text frame is a small
    /// JSON command applied as it arrives (frames are ordered, so a click sent after moves
    /// lands after them). No replies: fire-and-forget.</summary>
    private static async Task HandleWs(HttpListenerContext ctx)
    {
        WebSocket? ws = null;
        // This connection's pressed mouse buttons: whatever it still holds when it ends
        // gets released, so a phone that dies mid-drag can't leave the PC's mouse down.
        var pressed = new HashSet<string>();
        // Any frame counts as life (the phone sends a heartbeat every 2 s while open).
        // ~8 s of silence means the phone is gone without a close frame: let go.
        var lastFrameAt = DateTime.UtcNow;
        var lastSeq = -1L;
        using var watchdog = new System.Threading.Timer(_ =>
        {
            if (DateTime.UtcNow - lastFrameAt > TimeSpan.FromSeconds(8))
            {
                Program.Log("Live mouse connection silent for 8s - releasing buttons and closing.");
                try { ws?.Abort(); } catch { }
            }
        }, null, 4000, 4000);
        var token = ctx.Request.Headers["X-Zephyr-VLC-Remote-Token"] ?? "";
        try
        {
            var wsCtx = await ctx.AcceptWebSocketAsync(null);
            ws = wsCtx.WebSocket;
            Program.Log("Live mouse connection opened.");
            var buf = new byte[4096];
            var text = new StringBuilder();
            while (ws.State == WebSocketState.Open)
            {
                var r = await ws.ReceiveAsync(new ArraySegment<byte>(buf), CancellationToken.None);
                if (r.MessageType == WebSocketMessageType.Close)
                {
                    try { await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "", CancellationToken.None); } catch { }
                    break;
                }
                if (r.MessageType != WebSocketMessageType.Text) continue;
                text.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
                // Same bound as ReadBody: a frame stream with no end flag must not grow forever.
                if (text.Length > 64 * 1024) { Program.Log("Live mouse message too large - closing."); break; }
                if (!r.EndOfMessage) continue;
                lastFrameAt = DateTime.UtcNow;
                // Removing a phone must stop its input right away, not when it happens to
                // disconnect: the token check only ran at the handshake.
                if (!StillPaired(token))
                {
                    Program.Log("Live mouse connection closed - the phone was removed.");
                    break;
                }
                DispatchWs(text.ToString(), pressed, ref lastSeq, token);
                text.Clear();
            }
        }
        catch { /* a dropped connection is normal - Wi-Fi blips, the phone sleeps */ }
        finally
        {
            foreach (var b in pressed)
            {
                try { InputSender.Button(b, false); } catch { }
                Program.Log("Released a held " + b + " mouse button from the dropped live connection.");
            }
            try { ws?.Dispose(); } catch { }
            MoveDiag.FlushIfIdle();
            Program.Log("Live mouse connection closed.");
        }
    }

    private static bool StillPaired(string token)
    {
        lock (Program.PhonesLock) { return Program.Phones.Any(p => ConstantTimeEq(token, p.Token)); }
    }

    /// <summary>Apply one frame from the live connection. Anything malformed costs nothing.
    /// Frame numbers are counted: a gap means a frame went missing between phone and PC.</summary>
    private static void DispatchWs(string text, HashSet<string> pressed, ref long lastSeq, string token)
    {
        try
        {
            using var doc = JsonDocument.Parse(text);
            var r = doc.RootElement;
            var cmd = r.GetProperty("cmd").GetString();
            if (cmd == "heartbeat") return; // liveness only, applied above
            if (r.TryGetProperty("seq", out var sq))
            {
                var n = sq.GetInt64();
                if (lastSeq >= 0 && n != lastSeq + 1)
                    Program.Log($"Live connection frame gap: expected {lastSeq + 1}, got {n} ({n - lastSeq - 1} lost).");
                lastSeq = n;
            }
            // First touch while the screen is dark only wakes it: the frame is consumed
            // whole (no half-gestures, no leaked clicks) and nothing is injected.
            if (cmd == "button"
                ? PowerWake.ShouldSwallowButton(token, r.TryGetProperty("button", out var wb) && wb.ValueKind == JsonValueKind.String ? wb.GetString() : null, r.GetProperty("down").GetBoolean())
                : PowerWake.ShouldSwallowContinuous()) return;
            switch (cmd)
            {
                case "move": MoveDiag.RecordMove(viaLiveSocket: true); InputSender.Move((float)r.GetProperty("dx").GetDouble(), (float)r.GetProperty("dy").GetDouble()); break;
                case "button":
                    var b = r.GetProperty("button").GetString() ?? "left";
                    var down = r.GetProperty("down").GetBoolean();
                    if (down) pressed.Add(b); else pressed.Remove(b);
                    InputSender.Button(b, down);
                    break;
                case "scroll": InputSender.Scroll((float)r.GetProperty("dy").GetDouble()); break;
                case "zoom": InputSender.Zoom((float)r.GetProperty("delta").GetDouble()); break;
            }
        }
        catch { }
    }

    /// <summary>503 with a reason the phone can show - plain words, never a raw .NET
    /// exception message (the detail text is UI on the phone).</summary>
    private static void NoAudio(HttpListenerResponse res, VolumeControl.NoAudioDeviceException ex)
    {
        Program.Log("Volume control failed: " + ex.Message);
        Reply(res, 503, JsonSerializer.Serialize(new { error = "no audio device", detail = "The PC's volume control failed. Try again in a moment." }));
    }


}

/// <summary>Answers UDP discovery broadcasts so the phone can find this PC by itself.</summary>
internal sealed class DiscoveryResponder : IDisposable
{
    private UdpClient? _udp;
    private Thread? _thread;
    private volatile bool _running;

    public void Start()
    {
        // Exclusive claim on 8491: BingeMote keeps 8489 and the Player keeps 8490, and
        // nothing else may co-bind ours. ICMP port-unreachable must not kill the loop.
        var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp)
        {
            ExclusiveAddressUse = true,
            EnableBroadcast = true,
        };
        try { sock.IOControl(-1744830452 /* SIO_UDP_CONNRESET */, new byte[] { 0 }, null); } catch { /* non-Windows */ }
        sock.Bind(new IPEndPoint(IPAddress.Any, Program.DiscoveryPort));
        _udp = new UdpClient { Client = sock };
        _running = true;
        _thread = new Thread(Loop) { IsBackground = true };
        _thread.Start();
    }

    private void Loop()
    {
        var any = new IPEndPoint(IPAddress.Any, 0);
        while (_running)
        {
            try
            {
                var data = _udp!.Receive(ref any);
                if (!HttpServer.IsPrivateAddress(any.Address)) continue;
                if (Encoding.UTF8.GetString(data).Trim() != Program.DiscoverMagic) continue;
                var payload = $"{Program.ReplyMagic}|{Program.MachineLabel()}|{Program.HttpPort}";
                var reply = Encoding.UTF8.GetBytes(payload);
                _udp.Send(reply, reply.Length, any);
            }
            catch
            {
                if (!_running) break;
                // A repeating network error (adapter flapping) must not spin the core:
                // wait a beat before listening again.
                try { Thread.Sleep(200); } catch { }
            }
        }
    }

    public void Dispose()
    {
        _running = false;
        try { _udp?.Close(); } catch { }
    }
}
