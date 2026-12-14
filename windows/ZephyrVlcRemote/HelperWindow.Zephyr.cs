namespace ZephyrVlcRemote;

/// <summary>Zephyr's half of the split HelperWindow: only the lifecycle behavior that
/// genuinely differs from BingeMote's (the VLC-password rotation transaction, the pending
/// note, and the CI evidence hooks). Everything visual and shared lives in HelperWindow.cs,
/// which stays byte-identical between the two apps (namespace aside).</summary>
internal sealed partial class HelperWindow
{
    private bool _removing; // one removal operation at a time: the confirm dialog and the awaited transaction both leave gaps a second click could slip through

    private partial string? CancelPairCodeCore() => HttpServer.CancelPairCode();

    private partial bool VlcChangePending() => VlcSetup.Pending;
    // Shipped Zephyr spacing after "Remove all phones...".
    private partial int PhonesTailGap() => 8;

    private partial void IssuePairCode(string pendingName, Program.PairedPhone? replaceFor)
    {
        lock (HttpServer.PairLock)
        {
            Program.PendingPhoneName = pendingName;
            Program.PendingReplaceToken = replaceFor?.Token;
            Program.PairCode = Program.NewPairCode();
            Program.PairCodeIssuedUtc = DateTime.UtcNow;
            Program.PairFailures = 0;
        }
    }

    private partial bool AddPhoneRowExtras(Control row, Label name, Control remove, Program.PairedPhone ph, int rowWidth, Font removeFont, Color btnBg, Color text, Color muted, Color card)
    {
        // Shown while the entry cannot be used: the update's pairing reset knocked it out
        // (dead, can never connect) or it has not connected since this app started. The row
        // says WHY and offers the one-tap repair: a FRESH code for THIS entry. The re-pair
        // replaces the old entry only after the phone pairs with the new code, so the phone
        // keeps its slot, never twins.
        if (!ph.NeedsRepair && ph.LastSeenUtc != null) return false;
        var rePairW = FitWidth("Re-pair", removeFont, 72);
        var labelW = rowWidth - 14 - remove.Width - rePairW - 8 - 10 - 10;
        name.Top = 5;
        name.Height = name.PreferredHeight;
        name.Width = labelW;
        // A known reset says so; a phone that merely has not connected since this app started
        // gets the neutral wording - it may simply be off, and the row clears when it connects.
        var noteText = ph.NeedsRepair
            ? "An update reset this pairing."
            : "Not connected yet.";
        var note = new Label
        {
            Text = noteText,
            AutoEllipsis = true, AutoSize = false,
            Left = 14, Width = labelW,
            Top = row.Height - 20, Height = 16,
            Font = new Font("Segoe UI", 7.5f),
            ForeColor = muted, BackColor = card,
        };
        row.Controls.Add(note);
        var rePair = new ReadableButton
        {
            Text = "Re-pair", Width = rePairW, Height = 30,
            Left = remove.Left - rePairW - 8, Top = (row.Height - 30) / 2,
            Font = removeFont,
            BackColor = btnBg, ForeColor = text,
        };
        rePair.Click += (_, _) => NewCodeFor(ph);
        row.Controls.Add(rePair);
        remove.Top = (row.Height - remove.Height) / 2;
        return true;
    }

    private async void RemovePhone(Program.PairedPhone ph)
    {
        if (_removing) return;
        _removing = true; // before the confirm: the dialog itself is a gap
        try
        {
            if (!ConfirmDialog.Ask(this,
                    "Remove " + ph.Name + "?",
                    "Remove", detail: "It will no longer be able to control this PC.")) return;
            // Generated BEFORE the lock; the removal and the rotation persist as ONE transaction:
            // a refused save rolls both back and nothing changed.
            var newPassword = VlcSetup.GeneratePassword();
            // Off the UI thread: the transaction can wait on LaunchWriteMutex for the duration of a
            // Play inline launch. The transaction itself touches no UI; everything below continues
            // on the UI thread after the await.
            var (ok, gen) = await Task.Run(() => Program.RemovePhonesAndRotatePersist(all => all.Where(x => ReferenceEquals(x, ph)).ToArray(), newPassword));
            if (!ok)
            {
                NoteDialog.Show(this, "Couldn't save the removal, so " + ph.Name + " is still paired. Nothing changed. Try again.");
                RefreshPhones();
                return;
            }
            Program.Log("Phone removed: " + ph.Name + " (" + Program.PhonesCount + " left).");
            RefreshPhones();
            if (!_windowShot)
            {
                try { await ShowRotationOutcomeAsync(ph.Name + " removed.", gen, allRemoved: false); }
                catch (Exception ex) { Program.Log("The removal result could not be shown (" + ex.GetType().Name + "); the removal itself is saved."); }
            }
        }
        catch (Exception ex) // async void: an escape would crash the process; the list re-renders so the window tells the truth
        {
            Program.Log("Phone removal failed unexpectedly (" + ex.GetType().Name + ").");
            try { RefreshPhones(); NoteDialog.Show(this, "Something went wrong while removing " + ph.Name + " - the window shows the current state."); }
            catch (Exception ex2) { Program.Log("The removal failure could not be shown (" + ex2.GetType().Name + ")."); }
        }
        finally { _removing = false; }
    }

    private async void RemoveAllPhones()
    {
        if (_removing) return;
        _removing = true; // before the confirm: the dialog itself is a gap
        try
        {
            if (Program.PhonesCount == 0) return;
            if (!ConfirmDialog.Ask(this,
                    "Remove all phones?",
                    "Remove all", detail: "They will no longer be able to control this PC.")) return;
            var newPassword = VlcSetup.GeneratePassword();
            var (ok, gen) = await Task.Run(() => Program.RemovePhonesAndRotatePersist(all => all, newPassword));
            if (!ok)
            {
                NoteDialog.Show(this, "Couldn't save the removal, so every phone is still paired. Nothing changed. Try again.");
                RefreshPhones();
                return;
            }
            Program.Log("All phones removed.");
            RefreshPhones();
            if (!_windowShot)
            {
                try { await ShowRotationOutcomeAsync("All phones removed.", gen, allRemoved: true); }
                catch (Exception ex) { Program.Log("The removal result could not be shown (" + ex.GetType().Name + "); the removal itself is saved."); }
            }
        }
        catch (Exception ex) // async void: an escape would crash the process; the list re-renders so the window tells the truth
        {
            Program.Log("Remove-all failed unexpectedly (" + ex.GetType().Name + ").");
            try { RefreshPhones(); NoteDialog.Show(this, "Something went wrong while removing the phones - the window shows the current state."); }
            catch (Exception ex2) { Program.Log("The removal failure could not be shown (" + ex2.GetType().Name + ")."); }
        }
        finally { _removing = false; }
    }

    private async Task ShowRotationOutcomeAsync(string label, int gen, bool allRemoved)
    {
        var after = VlcRotation.PassStartCount; // ignore completions of passes already in flight
        VlcRotation.Kick();
        await VlcRotation.AwaitNextPassCompletion(after, TimeSpan.FromSeconds(2));
        // ONE committed snapshot; the disk read below is bound to ITS target, so a rotation staged
        // after the snapshot can never make a fresh read vouch for the wrong target - and one staged
        // before it is the superseded branch.
        var (target, landed, genNow) = VlcRotation.SnapshotCommitted();
        var (vlcOpen, diskHealthy) = await Task.Run(() =>
        {
            var running = VlcSetup.VlcRunning();
            var healthy = target != null && VlcSetup.ReadHealthy().HealthyFor(target); // unreadable is not healthy
            return (running, healthy);
        });
        var outcome = VlcRotation.ClassifyRemovalOutcome(target, landed, genNow, gen, diskHealthy);
        string msg;
        if (outcome == VlcRotation.RemovalOutcome.Superseded)
            // Neither a changed nor an unchanged claim: any per-rotation wording here could
            // describe the wrong rotation. The window's note carries the live state.
            msg = label + " A newer VLC password change has run since this one - the window shows the current state.";
        else if (vlcOpen)
            // An open VLC keeps the password it started with, landed or not: never say done here.
            msg = outcome == VlcRotation.RemovalOutcome.Done
                ? label + " The saved VLC password has changed - but VLC is open, and a VLC that was already open keeps the old password until it's closed. Close every VLC window that was open to finish."
                : label + " VLC is open, so it can still control VLC until every VLC running with the old password is closed.";
        else if (outcome == VlcRotation.RemovalOutcome.Done)
            msg = allRemoved
                ? label + " The saved VLC password has changed."
                : label + " Its saved VLC password has changed. Your other phones keep working.";
        else
            // No cutoff claim before the landing: the helper token is gone, but OLD is still the
            // VLC password until the retry lands, and VLC's own remote answers it whenever VLC runs.
            msg = label + " It can no longer control this PC through Zephyr VLC Remote, but the VLC password hasn't changed yet - it changes on the next automatic retry, and the window shows its state. Until then it could still reach VLC's own remote (port 8080) whenever VLC is open.";
        NoteDialog.Show(this, msg);
    }

    private void NewCodeFor(Program.PairedPhone ph)
    {
        if (Program.StoreBroken)
        {
            NoteDialog.Show(this, "The saved pairing data on this PC " + Program.StoreBrokenReason + ", so Zephyr VLC Remote will not pair a phone until that is sorted out. Nothing was changed.");
            return;
        }
        IssuePairCode(ph.Name, ph);
        Program.Log("New pairing code created for \"" + ph.Name + "\".");
        TickStatus();
    }

    private partial Func<Task<string>> CreateDownload(string version, string exeUrl, string sha256, Action<string> setProgressText)
    {
        // Live numbers, never a bare percent: at a slow speed a percent creeps so slowly the
        // line looks frozen, while megabytes, speed and a time guess always move.
        var progress = new Progress<SelfUpdate.DownloadProgress>(dp =>
        {
            var gotMb = (dp.Got / 1048576.0).ToString("0.0");
            if (dp.Total > 0)
            {
                var totalMb = (dp.Total / 1048576.0).ToString("0.0");
                var left = dp.BytesPerSec > 0 ? TimeSpan.FromSeconds((dp.Total - dp.Got) / dp.BytesPerSec) : TimeSpan.Zero;
                var eta = dp.BytesPerSec > 0
                    ? (left.TotalMinutes >= 1.5 ? ", about " + (int)Math.Ceiling(left.TotalMinutes) + " min left" : ", about " + Math.Max((int)Math.Ceiling(left.TotalSeconds), 1) + " s left")
                    : "";
                var pct = (int)Math.Min(100, dp.Got * 100 / dp.Total);
                setProgressText("Downloading update: " + pct + "% (" + gotMb + " of " + totalMb + " MB) - " + SelfUpdate.FormatSpeed(dp.BytesPerSec) + eta);
            }
            else
            {
                setProgressText("Downloading update: " + gotMb + " MB - " + SelfUpdate.FormatSpeed(dp.BytesPerSec));
            }
        });
        return () => SelfUpdate.Download(version, exeUrl, sha256, progress);
    }

    internal void RunStatusTickForShot() => TickStatus();

#if PAIR_CODE_HOOK
    // CI only (compiled out of shipped builds): drive the REAL production handlers so the
    // evidence step can assert state, not just that a picture exists.
    internal void HookRefreshPhones() => RefreshPhones();
    internal void HookRemovePhone(Program.PairedPhone ph) => RemovePhone(ph);
    internal void HookRemoveAll() => RemoveAllPhones();
    internal bool HookRemoving => _removing; // state-shot: the async removal's true completion signal (memory flips before the save inside the transaction)
    internal void HookStartPairing(string name) { _nameBox.Text = name; StartPairing(); }
    internal string[] HookTrayMenuItems() => _menu.Items.Cast<ToolStripItem>().Select(i => i.Text ?? "").ToArray();
    internal bool HookTrayVisible => _tray.Visible;
    internal void HookCaptureWindow(string path)
    {
        ApplyLayout();
        Application.DoEvents();
        using (var bmp = new Bitmap(Width, Height))
        {
            using (var g = Graphics.FromImage(bmp))
            {
                IntPtr hdc = g.GetHdc();
                bool captured = PrintWindow(Handle, hdc, 2);
                g.ReleaseHdc(hdc);
                if (!captured) { g.Clear(BackColor); DrawToBitmap(bmp, new Rectangle(0, 0, Width, Height)); }
            }
            bmp.Save(path, System.Drawing.Imaging.ImageFormat.Png);
        }
    }
    internal void HookCaptureTrayMenu(string path)
    {
        _menu.Show(new Point(60, 60));
        Application.DoEvents();
        System.Threading.Thread.Sleep(500);
        Application.DoEvents();
        using (var bmp = new Bitmap(_menu.Width, _menu.Height))
        {
            _menu.DrawToBitmap(bmp, new Rectangle(0, 0, _menu.Width, _menu.Height));
            bmp.Save(path, System.Drawing.Imaging.ImageFormat.Png);
        }
        _menu.Close();
    }
#endif
}
