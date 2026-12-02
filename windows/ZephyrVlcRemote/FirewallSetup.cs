using System.Diagnostics;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text.RegularExpressions;

namespace ZephyrVlcRemote;

/// <summary>
/// The one-time firewall step. Windows needs admin rights to add a firewall rule and the
/// listen permission, so the helper restarts itself once with the UAC prompt, adds a
/// Private-networks-only rule, checks both are really there, and leaves a versioned
/// marker so it never asks again. The marker is VERSIONED: when the required rule or
/// ACL shape changes (the round-7 http.sys shape vs the old exe-scoped shape), an
/// existing install verifies the ACTUAL shape once and re-runs this setup if anything
/// is old, instead of trusting a marker an older build wrote.
/// </summary>
internal static class FirewallSetup
{
    /// <summary>First line of the firewall.ok marker. Bump when the required shape changes.</summary>
    internal const string MarkerVersion = "v4";   // v3: HTTPS listener reservation plus certificate identity and sslcert bindings

    /// <summary>Who the port's URL reservation belongs to.</summary>
    internal enum AclOwnership { None, Ours, Legacy, Foreign }

    /// <summary>Runs inside the elevated copy. Returns the process exit code.
    /// [userSid] is the UNelevated user's SID: the listen permission is scoped to that
    /// account, not everyone. [userDataDir] is that user's data folder, so the markers
    /// land where the user's copy reads them even when another admin approved the UAC.
    /// Both fall back to this process's own identity/folder for direct runs.
    /// Exit 4 means the port is reserved by another app or another Windows user; their
    /// reservation is NEVER overwritten - the caller explains the conflict instead.</summary>
    public static int RunElevated(string? userSid, string? userDataDir)
    {
        var code = RunElevatedCore(userSid, userDataDir);
        if (code != 0 && TlsStepDone)
        {
            // Whole-operation truth: the identity step succeeded and PERSISTS even though a later step did not.
            Program.Log("firewall setup: exit " + code + " after the secure identity step succeeded. Remaining installed from this run: certificate, marker, both sslcert bindings. Not completed: the later firewall/listen-permission step that failed. Setup is idempotent and can be run again.");
            Console.Error.WriteLine("Setup was only partly completed. The secure identity and its bindings were installed and remain; the firewall or listen permission step did not finish. Running setup again continues from here.");
        }
        return code;
    }

    private static bool TlsStepDone;

    /// <summary>The unelevated "is everything in place" check. firewall.ok only records that this check passed; it holds no identity data and the identity marker is a separate, elevated-written file.</summary>
    internal static bool SetupIsCurrent()
    {
        if (!(RulesHaveCurrentShape() && UrlAclNamesCurrentUser())) return false;
        if (HelperTls.RuntimeReady(Program.HttpPort, out var why)) return true;
        // An unreadable store or binding (for example an unelevated read that is refused) cannot be fixed by elevating: report it as a read failure, never as a reason to prompt again.
        if (why.Contains("could not be read") || why.Contains("unreadable")) LastReadFailed = true;
        return false;
    }

    private static int RunElevatedCore(string? userSid, string? userDataDir)
    {
        try
        {
            // Validate the passed SID before it goes anywhere near an SDDL string; a
            // missing or malformed value falls back to this process's own identity.
            string? sid = null;
            if (!string.IsNullOrWhiteSpace(userSid))
            {
                try { sid = new System.Security.Principal.SecurityIdentifier(userSid).Value; }
                catch { sid = null; }
            }
            sid ??= System.Security.Principal.WindowsIdentity.GetCurrent().User?.Value;
            if (sid == null)
            {
                Console.Error.WriteLine("The listen permission needs a Windows account to scope to; none was available.");
                return 3;
            }
            // The data folder arrives from the unelevated parent. This elevated copy writes two
            // small files there, so it only accepts a folder inside that user's own profile
            // (no ".." tricks, no reparse points); anything else falls back to this process's
            // own data folder.
            var dataDir = ChooseDataDir(Program.DataDir, userDataDir, d => IsDataDirInsideProfile(sid, d));
            // Classify the port reservation FIRST (round-9 N9-5): when it belongs to
            // another app or another Windows user, setup stops BEFORE touching any
            // machine-wide rule - rewriting the shared rules first would break the
            // other install even though setup then stopped with the conflict exit.
            var aclOwner = ClassifyUrlAcl(sid);
            if (aclOwner == AclOwnership.Foreign)
            {
                Program.Log("firewall setup: port " + Program.HttpPort + " is reserved by another app or Windows user; left untouched.");
                Console.Error.WriteLine("The network port Zephyr VLC Remote needs is reserved for another app or another Windows user on this PC.");
                return 4;
            }
            // TLS identity and both wildcard bindings, in the same elevated step (no new prompt), BEFORE any firewall or urlacl change, so a refusal leaves those untouched. Anything the planner
            // refuses (foreign binding, unreadable store or key, no marker for an existing binding) leaves everything as it was.
            var tlsExit = TlsSetup.Run(Program.HttpPort, true);
            if (tlsExit != 0)
            {
                Program.Log("firewall setup: secure identity setup did not complete (exit " + tlsExit + ").");
                Console.Error.WriteLine("Secure setup could not be completed, so Zephyr VLC Remote did not open the network port. No firewall rule or listen permission was changed by this run" + (tlsExit == 9 ? "; an earlier interrupted secure setup is still unresolved." : "; any partial secure-identity step was rolled back where it could be proven (see the log)."));
                return 8;
            }
            TlsStepDone = true;
            // Create-only, unique-Name, journaled rules (ProgramData journal, admin-written). Nothing is deleted or rewritten by DisplayName:
            // earlier builds' rules ("Zephyr VLC Remote", "Zephyr VLC Remote VLC", "Zephyr VLC Remote Helper") stay as found and are reported below.
            ZephyrLifecycle.LifeLog.Sink = Program.Log;
            var specs = ExpectedSpecs(Environment.ProcessPath ?? "");
            var rulesOk = ZephyrLifecycle.ZephyrRules.Install(specs);
            if (!rulesOk) Console.Error.WriteLine("Some firewall rules could not be created as expected; see the helper log. Existing rules were not changed.");
            RemoveStaleVlcRule();
            ReportOtherRules();
            var wdExit = ZephyrLifecycle.WatchdogSetup.RunInstall();   // 0 ok, 5 skipped, 6 failed: the watchdog never blocks the network setup
            Program.Log("firewall setup: watchdog step exit " + wdExit + ".");
            // The listen permission: replace only what is ours (already correct, or the
            // broad Everyone grant a 1.x build wrote). A reservation belonging to another
            // app or another Windows user is NEVER overwritten - that is their port.
            switch (aclOwner)
            {
                case AclOwnership.Ours:
                    break; // already exactly right (no journal entry unless an earlier run of this build wrote one: nothing here proves who created it)
                case AclOwnership.None:
                    {
                        // Create-only: the reservation did not exist. No delete first. Journal it only after the live descriptor reads back as exactly the intended grant.
                        var url = "https://+:" + Program.HttpPort + "/";
                        var grant = ZephyrLifecycle.SddlUtil.PerUserListenGrant(sid);
                        var addRes = UrlAclMigrationPlanner.AddHttpsReservation(
                            () => RunCapture("netsh", "http add urlacl url=" + url + " sddl=" + grant));
                        if (addRes.FirstExit != 0)
                            Program.Log("firewall setup: first https listen-permission add exit " + addRes.FirstExit + " (nothing was deleted or retried)");
                        if (addRes.Exit != 0 || !UrlAclExists())
                        {
                            Program.Log("firewall setup: the listen permission could not be added (netsh exit " + addRes.Exit + "); nothing existing was replaced.");
                            Console.Error.WriteLine("The listen permission could not be added.");
                            return 3;
                        }
                        var (foundNow, liveSddl) = QueryUrlAcl(url);
                        if (foundNow && liveSddl != null && ZephyrLifecycle.SddlUtil.Equivalent(liveSddl, grant))
                        {
                            if (!ZephyrLifecycle.LifecycleJournalStore.Merge(Array.Empty<ZephyrLifecycle.RuleEntry>(), null, null, new ZephyrLifecycle.UrlAclEntry(url, grant)))
                                Program.Log("firewall setup: the listen permission was added but could NOT be journaled; it will never be removed automatically.");
                        }
                        else Program.Log("firewall setup: the listen permission read back differently than added; not journaled, never removed automatically.");
                        break;
                    }
                case AclOwnership.Legacy:
                    // A broad Everyone reservation at https has no creation witness: left as found, never deleted or replaced. The user-scoped check below fails and setup reports it.
                    Program.Log("firewall setup: an Everyone listen permission exists on port " + Program.HttpPort + "; left as found (no creation witness).");
                    break;
            }
            // Verify the reservation really names the intended user, not just the port:
            // a stale or differently-scoped reservation is the exact thing that leaves
            // the System-attributed TCP rule guarded by the wrong account.
            if (!UrlAclNamesUser(sid))
            {
                Program.Log("firewall setup: the listen permission on " + Program.HttpPort +
                    " does not name SID " + sid + " after setup.");
                Console.Error.WriteLine("The listen permission could not be verified.");
                return 3;
            }
            // Old http:// reservation: never deleted here (no creation witness). Reported only.
            try { Program.Log("firewall setup: old http reservation: " + ClassifyOldHttpUrlAcl(sid) + "; left as found."); }
            catch (Exception ex) { Program.Log("firewall setup: old http reservation check failed (" + ex.GetType().Name + "); left alone."); }
            Program.Log("firewall setup: rules added (TCP System/" + Program.HttpPort + ", UDP exe/" +
                Program.DiscoveryPort + "), listen permission scoped to SID " + sid + ".");
            if (!rulesOk || !RulesHaveCurrentShape())
            {
                Console.Error.WriteLine("The firewall rules could not be verified after adding them.");
                return 2;
            }
            // The marker is written by the UNELEVATED copy after it verifies the rules
            // itself: an elevated write would land in the APPROVING admin's profile when
            // someone else's credentials answered the UAC prompt (round-6 N7).
            return 0;
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine("Firewall setup failed: " + ex.Message);
            return 1;
        }
    }

    /// <summary>Explains the prompt (dark dialog), relaunches elevated for the one-time
    /// setup, and returns true only when the rules + listen permission are really in
    /// place. Any decline or failure shows ONE dark note and returns false so the caller
    /// leaves cleanly instead of falling through to a misleading listen error.</summary>
    public static bool ExplainAndRelaunch()
    {
        var ok = ConfirmDialog.Ask(null,
            "Windows will ask for permission once. Click Yes so your phone can find this PC.",
            "Continue", defaultYes: true);
        if (!ok)
        {
            NoteDialog.Show(null, "No problem. Zephyr VLC Remote will offer setup again next time you open it.");
            return false;
        }

        for (var attempt = 1; ; attempt++)
        {
            int? exitCode = null;
            var conflict = false;
            var refused = false;
            var native = 0;
            try
            {
                var exe = Environment.ProcessPath!;
                var sid = System.Security.Principal.WindowsIdentity.GetCurrent().User?.Value ?? "";
                var psi = new ProcessStartInfo(exe, "--install-firewall \"" + sid + "\" \"" + Program.DataDir + "\"")
                {
                    Verb = "runas",
                    UseShellExecute = true,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden,
                };
                Program.Log("setup: attempt " + attempt + ", asking Windows for permission.");
                Process? p;
                try { p = Process.Start(psi); }
                catch (System.ComponentModel.Win32Exception wex)
                {
                    refused = true; native = wex.NativeErrorCode;
                    Program.Log("setup: Windows refused to start the permission step: " + wex.GetType().Name + ", native error " + wex.NativeErrorCode + ", HRESULT 0x" + wex.HResult.ToString("X8") + ", program under LocalAppData=" + exe.StartsWith(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), StringComparison.OrdinalIgnoreCase));
                    throw;
                }
                if (p == null) throw new InvalidOperationException("The elevated setup did not start.");
                // The Windows prompt can wait on the person; do not call a slow click a failure.
                if (!p.WaitForExit(300_000)) { Program.Log("setup: no answer from the permission step after 300 s."); throw new InvalidOperationException("Setup timed out."); }
                exitCode = p.ExitCode;
                conflict = exitCode == 4;
                Program.Log("setup: permission step ended with exit code " + exitCode + ".");
                // Verify the ACTUAL shape and ACL owner, not name/port existence: a rule
                // the migration failed to rewrite must not pass here (round-8).
                LastReadFailed = false;
                var verified = RulesHaveCurrentShape() && UrlAclNamesCurrentUser();
                if (exitCode != 0 || !verified)
                {
                    Program.Log("setup: not verified (exit code " + exitCode + ", rules and permission in place: " + verified + ").");
                    if (LastReadFailed)
                        // Elevation cannot fix an unreadable firewall/ACL API: say so, and
                        // do NOT re-elevate or retry in a loop (round-9 N9-8).
                        NoteDialog.Show(null, "Windows Firewall settings could not be read on this PC, so setup cannot check its own work. Zephyr VLC Remote will close now; a restart of Windows usually fixes the read.");
                    throw new InvalidOperationException("Setup could not be verified.");
                }
                return true;
            }
            catch (Exception ex)
            {
                if (!refused) Program.Log("setup: failed: " + ex.GetType().Name + (ex is System.ComponentModel.Win32Exception w2 ? ", native error " + w2.NativeErrorCode : "") + ".");
                if (conflict)
                {
                    NoteDialog.Show(null,
                        "Something else on this PC has already reserved the network port Zephyr VLC Remote needs (" + Program.HttpPort + "), and it is not one of ours, so setup stopped without changing it. Zephyr VLC Remote will close now; freeing that port needs whoever manages this PC.");
                    return false;
                }
                if (refused && native == 1223)
                {
                    NoteDialog.Show(null, "No problem. Zephyr VLC Remote will offer setup again next time you open it.");
                    return false;
                }
                if (refused)
                {
                    if (attempt < 3 && ConfirmDialog.Ask(null,
                        "Windows blocked the permission step. Try again, or right-click Zephyr VLC Remote and choose Run as administrator once.",
                        "Try again", defaultYes: true))
                        continue;
                    return false;
                }
                if (!LastReadFailed)
                {
                    // Setup failed partway or timed out. Say what is true in every case:
                    // setup did not finish (rules may or may not exist).
                    if (attempt < 3 && ConfirmDialog.Ask(null,
                        "Setup did not finish, so your phone can't find this PC yet. Try again?",
                        "Try again", defaultYes: true))
                        continue;
                }
                return false;
            }
        }
    }

    /// <summary>One firewall rule's shape, read through the Windows Firewall COM API
    /// (HNetCfg.FwPolicy2). Rule DATA is language-independent - unlike netsh's display
    /// text, which is localized and made the old text parse re-ask for setup on every
    /// launch on a non-English PC (round-8 N-1).</summary>
    internal sealed record RuleShape(string Name, int Protocol, string LocalPorts, int Direction,
        bool Enabled, int Profiles, string RemoteAddresses, string ApplicationName, int Action);

    /// <summary>True when the last firewall/ACL READ failed at the API level (distinct
    /// from "read fine, not ours"): the user gets a plain could-not-read note and setup
    /// does NOT re-elevate, because admin cannot fix an unreadable API (round-9 N9-8).</summary>
    internal static bool LastReadFailed;

    /// <summary>All rules carrying any of [names], via the firewall COM API. Null when
    /// the API itself failed (treated as "not current" - setup is re-offered, never skipped).</summary>
    internal static List<RuleShape>? ReadRulesByName(params string[] names)
    {
        try
        {
            var policyType = Type.GetTypeFromProgID("HNetCfg.FwPolicy2");
            if (policyType == null) { LastReadFailed = true; return null; }
            dynamic policy = Activator.CreateInstance(policyType)!;
            var list = new List<RuleShape>();
            foreach (dynamic r in policy.Rules)
            {
                string name;
                try { name = (string)r.Name; } catch { continue; }
                if (!names.Any(n => string.Equals(n, name, StringComparison.OrdinalIgnoreCase))) continue;
                list.Add(new RuleShape(
                    name,
                    (int)r.Protocol,
                    (string)(r.LocalPorts ?? "") ?? "",
                    (int)r.Direction,
                    (bool)r.Enabled,
                    (int)r.Profiles,
                    (string)(r.RemoteAddresses ?? "") ?? "",
                    (string)(r.ApplicationName ?? "") ?? "",
                    (int)r.Action));
            }
            return list;
        }
        catch (Exception ex)
        {
            LastReadFailed = true;
            Program.Log("firewall shape check: the Windows Firewall API could not be read (" + ex.GetType().Name + "); treating setup as not done.");
            return null;
        }
    }

    /// <summary>One rule carries the required shape: direction In, enabled, Private
    /// ONLY (any Domain/Public bit fails), LocalSubnet ONLY ("*" fails), the exact
    /// port, and the exact program (System for the http.sys TCP rule, this exe for UDP).</summary>
    internal static bool RuleMatches(RuleShape r, int protocol, int port, string program)
    {
        if (r.Protocol != protocol) return false;
        if (r.Action != 1) return false; // NET_FW_ACTION_ALLOW - a same-named BLOCK rule is not our shape (round-9 N9-4)
        if (r.Direction != 1 || !r.Enabled) return false; // NET_FW_RULE_DIR_IN
        if (r.Profiles != 2) return false;                // NET_FW_PROFILE2_PRIVATE only
        if (!string.Equals(r.RemoteAddresses.Trim(), "LocalSubnet", StringComparison.OrdinalIgnoreCase)) return false;
        if (!string.Equals(r.LocalPorts.Trim(), port.ToString(), StringComparison.Ordinal)) return false; // exactly our port - '47823,80' opens more than our shape (round-10 N10-5)
        return string.Equals(r.ApplicationName.Trim(), program, StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>True when BOTH helper rules exist AND carry the current shape: TCP
    /// program=System + LocalSubnet + Private (http.sys owns the listener in the kernel,
    /// so an exe-scoped TCP rule would never match), UDP exe-scoped + LocalSubnet +
    /// Private (the discovery socket lives in this process). EVERY rule under our name
    /// must match (round-8 N-3: a stale broader rule beside a correct one still fails)
    /// and the legacy 1.x rule must be entirely gone. Name-only checks pass on the old
    /// 1.x shape, which is exactly the upgrade bug this guards against.</summary>
    public static bool RulesHaveCurrentShape()
    {
        // Our own journaled-shape rules read Exact by live read. This says nothing about OTHER rules (older builds' broader ones may still exist): see ReportOtherRules.
        return ZephyrLifecycle.ZephyrRules.AllExact(ExpectedSpecs(Environment.ProcessPath ?? ""));
    }

    /// <summary>Four rules (Private LocalSubnet, Public LocalSubnet4) per port: TCP is System (http.sys), UDP is this exe. VLC gets no rule: it binds 127.0.0.1 and the helper relays for the phone.</summary>
    internal static ZephyrLifecycle.RuleSpec[] ExpectedSpecs(string exe)
    {
        var l = new List<ZephyrLifecycle.RuleSpec>();
        l.AddRange(ZephyrLifecycle.ZephyrRules.ForPort("Zephyr VLC Remote " + Program.HttpPort + " TCP", "TCP", Program.HttpPort, "System"));
        l.AddRange(ZephyrLifecycle.ZephyrRules.ForPort("Zephyr VLC Remote " + Program.DiscoveryPort + " UDP", "UDP", Program.DiscoveryPort, exe));
        return l.ToArray();
    }

    /// <summary>The display name of the VLC web-remote rule earlier builds created. Obsolete: VLC now binds 127.0.0.1 and the helper relays for the phone, so the rule grants inbound access nothing uses.</summary>
    internal const string StaleVlcRuleDisplay = "Zephyr VLC Remote VLC web remote (Private)";

    /// <summary>Removes the obsolete VLC web-remote rule from existing installs, by journaled key only (the same delete rule as uninstall:
    /// removed only where the journal proves this build family created it and the by-key read-back still matches; anything else is left as found and logged).
    /// A rule an earlier build created without journaling stays and shows up in ReportOtherRules and the vlc.exe firewall inventory.</summary>
    internal static void RemoveStaleVlcRule()
    {
        var (st, j) = ZephyrLifecycle.LifecycleJournalStore.Read();
        if (st != ZephyrLifecycle.JournalState.Present || j == null) return;
        var stale = j.Rules.Where(r => r.DisplayName == StaleVlcRuleDisplay).ToList();
        if (stale.Count == 0) return;
        var kept = ZephyrLifecycle.ZephyrRules.RemoveJournaled(stale);
        if (kept.Count == stale.Count) return;
        var keptKeys = new HashSet<string>(kept.Select(k => k.Key));
        var rules = j.Rules.Where(r => r.DisplayName != StaleVlcRuleDisplay || keptKeys.Contains(r.Key)).ToList();
        ZephyrLifecycle.LifecycleJournalStore.Replace(new ZephyrLifecycle.LifecycleJournal(1, rules, j.Watchdog, j.Uncertain, j.UrlAcl));
        Program.Log("firewall setup: removed the obsolete VLC web-remote firewall rule (VLC is loopback-only now; the helper relays for the phone).");
    }

    internal static readonly string[] LegacyRuleNames = { Program.FirewallRule, Program.VlcFirewallRule, Program.LegacyFirewallRule };

    /// <summary>Report, never touch: other enabled inbound allow rules naming our ports or carrying earlier Zephyr names.</summary>
    internal static void ReportOtherRules()
    {
        var (_, j) = ZephyrLifecycle.LifecycleJournalStore.Read();
        var owned = new HashSet<string>(j?.Rules.Select(r => r.Key) ?? Enumerable.Empty<string>());
        var (ok, list) = ZephyrLifecycle.ZephyrRules.Conflicts(owned, new HashSet<int> { Program.HttpPort, Program.DiscoveryPort }, new HashSet<string>(LegacyRuleNames), new HashSet<string>(new[] { Environment.ProcessPath ?? "", Movies.FindVlc() ?? "" }.Where(x => x.Length > 0)));
        if (!ok) { Program.Log("firewall inventory: other rules could not be read; the boundary is not claimed."); return; }
        if (list.Count == 0) Program.Log("firewall inventory: no other enabled inbound allow rules found for these ports or earlier Zephyr names.");
        foreach (var c in list) Program.Log("firewall inventory: existing rule left as found (not created by this build, not removed): " + c);
    }

    internal static bool RulesHaveCurrentShape(List<RuleShape>? rules, string exePath)
    {
        if (rules == null) return false;
        if (rules.Any(r => string.Equals(r.Name, Program.LegacyFirewallRule, StringComparison.OrdinalIgnoreCase))) return false;
        var ours = rules.Where(r => string.Equals(r.Name, Program.FirewallRule, StringComparison.OrdinalIgnoreCase)).ToList();
        var tcp = ours.Where(r => r.Protocol == 6).ToList();
        var udp = ours.Where(r => r.Protocol == 17).ToList();
        if (tcp.Count == 0 || udp.Count == 0 || tcp.Count + udp.Count != ours.Count) return false;
        return tcp.All(r => RuleMatches(r, 6, Program.HttpPort, "System"))
            && udp.All(r => RuleMatches(r, 17, Program.DiscoveryPort, exePath));
    }

    /// <summary>True when the port's reservation names the CURRENT user (read-only check
    /// the unelevated copy can run: netsh http show urlacl needs no admin).</summary>
    public static bool UrlAclNamesCurrentUser()
    {
        var sid = System.Security.Principal.WindowsIdentity.GetCurrent().User?.Value;
        return sid != null && UrlAclNamesUser(sid);
    }

    /// <summary>The port's reservation record straight from http.sys (typed API, no
    /// netsh display text - the "SDDL:" label is localized and a regex on it fails
    /// OPEN; round-9 N9-3). Found=false: no reservation for the exact URL. Sddl null
    /// on any read error: existing-but-unreadable, i.e. Foreign - we never delete
    /// what we cannot read.</summary>
    private static (bool Found, string? Sddl) QueryUrlAcl(string urlPrefix)
    {
        // http.h lifecycle: HttpInitialize with HTTP_INITIALIZE_CONFIG is required
        // before the query, HttpTerminate after.
        uint initRc = HttpInitialize(new HttpApiVersion { Major = 1, Minor = 0 }, HttpInitializeConfig, IntPtr.Zero);
        if (initRc != 0)
        {
            LastReadFailed = true;
            Program.Log("http.sys init failed (win32 " + initRc + "); treating the reservation as unreadable/foreign.");
            return (true, null);
        }
        try
        {
            var query = new HttpServiceConfigUrlAclQuery
            {
                QueryDesc = HttpServiceConfigQueryExact,
                KeyDesc = new HttpServiceConfigUrlAclKey { UrlPrefix = urlPrefix },
                Token = 0,
            };
            // The record's strings live inside the output buffer past the struct, so
            // size for content: on ERROR_INSUFFICIENT_BUFFER/ERROR_MORE_DATA the API
            // reports the needed size through pReturnLength (http.h). Any other error
            // is a READ error - never "no reservation" (round-9 N9-3 fail-closed,
            // round-10 B10-1).
            var outSize = 256;
            for (var attempt = 0; attempt < 3; attempt++)
            {
                var buf = System.Runtime.InteropServices.Marshal.AllocHGlobal(outSize);
                try
                {
                    uint rc = HttpQueryServiceConfiguration(IntPtr.Zero, HttpServiceConfigUrlAclQueryId,
                        ref query, System.Runtime.InteropServices.Marshal.SizeOf(query), buf, outSize,
                        out int needed, IntPtr.Zero);
                    // No matching record: ERROR_FILE_NOT_FOUND (2) per http.h
                    // (round-10 B10-1). NO other code maps to absent: a made-up
                    // "not found" would route an EXISTING reservation through the
                    // None branch and its blind delete. Every other error is a
                    // read error, i.e. Foreign. The live tests pin what absent
                    // returns.
                    if (rc == ErrorInsufficientBuffer || rc == ErrorMoreData)
                    {
                        if (needed > outSize) { outSize = needed; continue; }
                        LastReadFailed = true;
                        return (true, null);
                    }
                    // No matching record: ERROR_FILE_NOT_FOUND (2) ONLY - proven
                    // by gate 40511800617 (absent plant returned win32 2). Every
                    // other nonzero code is a READ error, i.e. foreign (N9-3, B10-1).
                    if (rc == ErrorFileNotFound) return (false, null);
                    if (rc != 0)
                    {
                        LastReadFailed = true;
                        Program.Log("urlacl query failed (win32 " + rc + "); treating the reservation as unreadable/foreign.");
                        return (true, null);
                    }
                    var set = System.Runtime.InteropServices.Marshal.PtrToStructure<HttpServiceConfigUrlAclSet>(buf);
                    return (true, set.Param.StringSecurityDescriptor);
                }
                finally { System.Runtime.InteropServices.Marshal.FreeHGlobal(buf); }
            }
            LastReadFailed = true;
            return (true, null);
        }
        catch (Exception ex) when (ex is DllNotFoundException or EntryPointNotFoundException or System.Runtime.InteropServices.MarshalDirectiveException)
        {
            LastReadFailed = true;
            return (true, null);
        }
        finally { HttpTerminate(HttpInitializeConfig, IntPtr.Zero); }
    }

    private const int HttpServiceConfigUrlAclQueryId = 2; // HttpServiceConfigUrlAclInfo
    private const int HttpServiceConfigQueryExact = 0;
    private const uint HttpInitializeConfig = 0x2;
    private const uint ErrorFileNotFound = 2;
    private const uint ErrorInsufficientBuffer = 122;
    private const uint ErrorMoreData = 234;

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential, CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private struct HttpServiceConfigUrlAclKey
    {
        [System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)]
        public string UrlPrefix;
    }

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential, CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private struct HttpServiceConfigUrlAclQuery
    {
        public int QueryDesc;
        public HttpServiceConfigUrlAclKey KeyDesc;
        public int Token;
    }

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential, CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private struct HttpServiceConfigUrlAclParam
    {
        [System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)]
        public string StringSecurityDescriptor;
    }

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential, CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private struct HttpServiceConfigUrlAclSet
    {
        public HttpServiceConfigUrlAclKey KeyDesc;
        public HttpServiceConfigUrlAclParam Param;
    }

    [System.Runtime.InteropServices.DllImport("httpapi.dll", ExactSpelling = true)]
    private static extern uint HttpQueryServiceConfiguration(IntPtr serviceHandle, int configId,
        ref HttpServiceConfigUrlAclQuery input, int inputLength, IntPtr output, int outputLength,
        out int returnLength, IntPtr overlapped);

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
    private struct HttpApiVersion { public ushort Major; public ushort Minor; }

    [System.Runtime.InteropServices.DllImport("httpapi.dll", ExactSpelling = true)]
    private static extern uint HttpInitialize(HttpApiVersion version, uint flags, IntPtr reserved);

    [System.Runtime.InteropServices.DllImport("httpapi.dll", ExactSpelling = true)]
    private static extern uint HttpTerminate(uint flags, IntPtr reserved);

    /// <summary>Pure classification of one reservation SDDL: us (an exact per-user grant
    /// for [sid]), a legacy broad grant our 1.x builds wrote (Everyone, nothing else),
    /// nobody, or something else - another app or another Windows user, which must
    /// never be overwritten. EXACT whole-descriptor equality on both sides: a multi-ACE
    /// descriptor that merely CONTAINS our user or an Everyone ACE is foreign (round-9
    /// T4), and SDDL aliases (WD, LA, SY) normalize through the parser, never substrings.</summary>
    internal static AclOwnership ClassifySddl(string? sddl, string? sid)
    {
        if (string.IsNullOrWhiteSpace(sddl)) return AclOwnership.Foreign;
        string normalized;
        try
        {
            normalized = new System.Security.AccessControl.RawSecurityDescriptor(sddl)
                .GetSddlForm(System.Security.AccessControl.AccessControlSections.All);
        }
        catch { return AclOwnership.Foreign; }
        if (sid != null)
        {
            try
            {
                var ours = new System.Security.AccessControl.RawSecurityDescriptor("D:(A;;GX;;;" + sid + ")")
                    .GetSddlForm(System.Security.AccessControl.AccessControlSections.All);
                if (normalized == ours) return AclOwnership.Ours;
            }
            catch { }
        }
        try
        {
            var legacy = new System.Security.AccessControl.RawSecurityDescriptor("D:(A;;GX;;;WD)")
                .GetSddlForm(System.Security.AccessControl.AccessControlSections.All);
            if (normalized == legacy) return AclOwnership.Legacy;
        }
        catch { }
        return AclOwnership.Foreign;
    }

    /// <summary>Classifies the port's LIVE reservation. A reservation that exists but
    /// cannot be read or parsed is Foreign, never None (round-9 N9-3: the netsh-text
    /// version returned None on an unparsed block and setup would have DELETED a
    /// reservation it could not read).</summary>
    /// <summary>Ownership of the OLD http:// reservation, for migration planning only (UrlAclMigrationPlanner). Nothing deletes it yet.</summary>
    /// <summary>The plain-http port of the earlier helper builds. Report-only; never a deletion target.</summary>
    internal const int LegacyHttpPort = 8492;
    internal static AclOwnership ClassifyOldHttpUrlAcl(string? sid)
    {
        var (found, sddl) = QueryUrlAcl("http://+:" + LegacyHttpPort + "/");
        return found ? ClassifySddl(sddl, sid) : AclOwnership.None;
    }

    internal static AclOwnership ClassifyUrlAcl(string? sid)
    {
        var (found, sddl) = QueryUrlAcl("https://+:" + Program.HttpPort + "/");
        if (!found) return AclOwnership.None;
        return ClassifySddl(sddl, sid);
    }

    private static string VlcInventoryPath(string? dataDir = null) =>
        Path.Combine(dataDir ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Zephyr VLC Remote"), "vlc-firewall-inventory.txt");

    /// <summary>One line per existing vlc.exe firewall rule: name, profile, action, enabled, path.</summary>
    private static string InventoryVlcRules()
    {
        var psi = new ProcessStartInfo("powershell",
            """
            -NoProfile -NonInteractive -Command "Get-NetFirewallRule -ErrorAction SilentlyContinue | ForEach-Object { $af = $_ | Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue; if ($af -and $af.Program -like '*vlc.exe') { $_.DisplayName+'|'+$_.Profile+'|'+$_.Action+'|'+$_.Enabled+'|'+$af.Program } }"
            """)
        {
            RedirectStandardOutput = true,
            UseShellExecute = false,
            CreateNoWindow = true,
        };
        using var p = Process.Start(psi)!;
        if (!p.WaitForExit(20000)) { try { p.Kill(); } catch { } return ""; }
        return p.StandardOutput.ReadToEnd();
    }

    /// <summary>Log the saved vlc.exe rule inventory (called once after setup ran).</summary>
    public static void LogVlcRuleInventory()
    {
        try
        {
            var path = VlcInventoryPath();
            if (!File.Exists(path)) return;
            var lines = File.ReadAllText(path).Trim();
            if (lines.Length == 0) { Program.Log("vlc.exe firewall rules on this PC: none besides what Zephyr VLC Remote adds."); return; }
            foreach (var line in lines.Split('\n', StringSplitOptions.RemoveEmptyEntries))
                Program.Log("vlc.exe firewall rule present: " + line.Trim());
        }
        catch { }
    }

    private static string VlcRuleMarkerPath(string? dataDir = null) =>
        Path.Combine(dataDir ?? Program.DataDir, "vlc-firewall-rule-owned.txt");

    /// <summary>Remove what setup added: both helper rules and, when it is ours, the
    /// listen permission. Runs elevated at uninstall. [userSid] is the UNINSTALLING
    /// user's SID (the unelevated uninstaller passes it): the ACL is deleted only when
    /// it names that user or is the broad 1.x Everyone grant - another user's or
    /// another app's reservation stays. The vlc.exe rule is deliberately left: it may
    /// be shared, and only the ownership marker proves it ours.</summary>
    public static int RemoveElevated(string? userSid)
    {
        string? sid = null;
        if (!string.IsNullOrWhiteSpace(userSid))
        {
            try { sid = new System.Security.Principal.SecurityIdentifier(userSid).Value; }
            catch { sid = null; }
        }
        if (sid == null)
        {
            // whoami gave the uninstaller nothing: without the user's SID our per-user
            // grant cannot be told from another user's, so the reservation STAYS
            // (round-8 N-11: never misclassify an empty SID as a foreign owner).
            Console.Error.WriteLine("The uninstalling user's account could not be determined, so the listen permission on " + Program.HttpPort + " was left in place.");
            return 0;
        }
        // Classify the reservation BEFORE touching any rule (round-9 N9-5): when it is
        // another app's or another Windows user's, their install likely owns the
        // machine-wide rules too - deleting the rules out from under them would break
        // their copy, so nothing is touched.
        var owner = ClassifyUrlAcl(sid);
        if (owner == AclOwnership.Foreign)
        {
            Console.Error.WriteLine("The listen permission on " + Program.HttpPort + " belongs to another app or Windows user; the firewall rules were left in place too.");
            return 0;
        }
        // Rules and watchdog: only what the protected journal says this build created, by unique key, each read back. Earlier builds' rules and the legacy task are left.
        ZephyrLifecycle.LifeLog.Sink = Program.Log;
        ZephyrLifecycle.ZephyrRules.UninstallCleanup(ZephyrLifecycle.WatchdogSetup.RemoveJournaled, RemoveJournaledUrlAcl);
        // Binding cleanup is decided by the identity marker's proof, not by the listen-permission owner: a missing reservation must not strand an owned binding.
        // Only a reservation that is another app's or another user's (handled above) leaves the machine-wide binding alone.
        TlsSetup.Remove(Program.HttpPort);   // removes only the exact bindings the marker proves are ours; cert, key and marker stay (pairing survives a reinstall); see the log for what remains
        return 0;
    }

    /// <summary>Uninstall: delete the https reservation only if the journal says this build added it AND the live descriptor is still equivalent to the journaled one; then it must read back absent.</summary>
    internal static bool RemoveJournaledUrlAcl(ZephyrLifecycle.UrlAclEntry e)
    {
        try
        {
            var (found, sddl) = QueryUrlAcl(e.Url);
            if (!found) return true;
            if (sddl == null || !ZephyrLifecycle.SddlUtil.Equivalent(sddl, e.Sddl)) { Program.Log("uninstall cleanup: listen permission left (changed since it was added, or unreadable)."); return false; }
            Run("netsh", "http delete urlacl url=" + e.Url);
            if (QueryUrlAcl(e.Url).Found) { Program.Log("uninstall cleanup: listen permission delete returned but it still reads back; left in the journal."); return false; }
            return true;
        }
        catch (Exception ex) { Program.Log("uninstall cleanup: listen permission not removed: " + ex.Message); return false; }
    }

    internal static bool UrlAclExists()
    {
        return QueryUrlAcl("https://+:" + Program.HttpPort + "/").Found;
    }

    /// <summary>True when the port's reservation is EXACTLY a per-user grant for this
    /// SID, via the typed query + normalized whole-descriptor equality. A substring is
    /// never enough (round-9 T4: ...-1001 vs ...-10012, multi-ACE descriptors).</summary>
    internal static bool UrlAclNamesUser(string sid)
    {
        return ClassifyUrlAcl(sid) == AclOwnership.Ours;
    }


    internal static bool RuleExists()
    {
        var rules = ReadRulesByName(Program.FirewallRule);
        return rules != null && rules.Count > 0;
    }

    /// <summary>True when <paramref name="dir"/> is an absolute path under the profile folder of
    /// <paramref name="sid"/> (from the ProfileList registry key) with no reparse point on any
    /// existing component.</summary>
    internal static bool IsDataDirInsideProfile(string sid, string dir)
    {
        try
        {
            string? profile;
            using (var k = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(@"SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\" + sid))
                profile = k?.GetValue("ProfileImagePath") as string;
            return profile != null && IsPathInside(profile, dir) && !HasReparsePoint(profile, dir);
        }
        catch { return false; }
    }

    /// <summary>The supplied folder wins only if the final check passes; otherwise the process's own
    /// trusted default, which nothing has overwritten, is used.</summary>
    internal static string ChooseDataDir(string trustedDefault, string? supplied, Func<string, bool> validate) =>
        !string.IsNullOrWhiteSpace(supplied) && validate(supplied) ? supplied : trustedDefault;

    /// <summary>Pure path check: absolute, normalized, strictly inside <paramref name="root"/>.</summary>
    internal static bool IsPathInside(string root, string dir)
    {
        if (string.IsNullOrWhiteSpace(root) || string.IsNullOrWhiteSpace(dir)) return false;
        if (!Path.IsPathRooted(dir) || !Path.IsPathRooted(root)) return false;
        var r = Path.GetFullPath(root).TrimEnd('\\', '/') + Path.DirectorySeparatorChar;
        var d = Path.GetFullPath(dir).TrimEnd('\\', '/') + Path.DirectorySeparatorChar;
        return d.Length > r.Length && d.StartsWith(r, StringComparison.OrdinalIgnoreCase);
    }

    internal static bool HasReparsePoint(string root, string dir)
    {
        var cur = new DirectoryInfo(Path.GetFullPath(dir));
        var stop = Path.GetFullPath(root).TrimEnd('\\', '/');
        // Every existing component from the folder up to and INCLUDING the profile root: a profile
        // folder that is itself a junction or symlink is not accepted (setup then uses its own folder).
        while (cur != null)
        {
            if (cur.Exists && (cur.Attributes & FileAttributes.ReparsePoint) != 0) return true;
            if (string.Equals(cur.FullName.TrimEnd('\\', '/'), stop, StringComparison.OrdinalIgnoreCase)) break;
            cur = cur.Parent;
        }
        return false;
    }

    private static int Run(string file, string args) => RunCapture(file, args).Exit;

    private static (int Exit, string Output) RunCapture(string file, string args)
    {
        var psi = new ProcessStartInfo(file, args) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true };
        using var p = Process.Start(psi)!;
        // Drain both streams: an unread redirected pipe can fill and block the child
        // (and therefore WaitForExit) forever (round-8 N-13).
        var stdout = p.StandardOutput.ReadToEndAsync();
        var stderr = p.StandardError.ReadToEndAsync();
        // A hung netsh must not hang setup (or the unelevated parent waiting on it) forever.
        if (!p.WaitForExit(30_000))
        {
            try { p.Kill(entireProcessTree: true); } catch { }
            Program.Log("firewall setup: " + file + " did not finish in 30 s and was stopped.");
            return (-1, "");
        }
        Task.WaitAll(new Task[] { stdout, stderr }, 5_000);
        return (p.ExitCode, (stdout.IsCompletedSuccessfully ? stdout.Result : "") + (stderr.IsCompletedSuccessfully ? stderr.Result : ""));
    }
}
