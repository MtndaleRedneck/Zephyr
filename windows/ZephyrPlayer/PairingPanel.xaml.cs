using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;

namespace ZephyrPlayer
{
    /// <summary>
    /// The pairing surface, identical to the Zephyr VLC Remote pairing: an explainer line,
    /// the phone's name + Pair, a one-time 4-digit code with a Cancel button while it is live
    /// (the session closes by itself after 10 minutes), the paired-phones list with
    /// "New code" (until a phone first connects) and "Remove" on each row, "Remove all
    /// phones...", and a status row for discovery/store findings. One instance, owned by App;
    /// the Settings "Android remote" section opens it too, so every place shows the SAME live
    /// gate - no per-window codes clobbering each other.
    /// </summary>
    public partial class PairingPanel : UserControl
    {
        private readonly PairingGate _gate;
        private readonly PairedStore _store;
        private readonly Action<string> _pairStarted;
        private readonly DispatcherTimer _tick = new() { Interval = TimeSpan.FromSeconds(1) };
        private readonly Action _connChanged;
        private readonly EventHandler _storeChanged;
        private static readonly SolidColorBrush OkGreen = new(Color.FromRgb(0x4C, 0xAF, 0x50));
        private static readonly SolidColorBrush WarnOrange = new(Brand.Orange);

        static PairingPanel() { OkGreen.Freeze(); WarnOrange.Freeze(); }

        /// <param name="pairStarted">Called with the phone name at every code mint;
        /// App attaches it to the token when that code pairs.</param>
        public PairingPanel(PairingGate gate, PairedStore store, Action<string> pairStarted)
        {
            InitializeComponent();
            _gate = gate;
            _store = store;
            _pairStarted = pairStarted;
            _storeChanged = (_, __) => Dispatcher.InvokeAsync(() => { if (_codeShowing && HasNewPhone()) OnPairSucceeded(); else RefreshPhones(); });
            _tick.Tick += (_, __) => { TickSession(); RefreshPhones(); };
            Loaded += (_, __) =>
            {
                // Name-first: opening this surface never creates an unseen code, and Pair
                // stays disabled until a name is typed (the VLC remote's rule).
                CodePanel.Visibility = Visibility.Collapsed;
                PairButton.IsEnabled = !_store.IsBroken && PhoneNameBox.Text.Trim().Length > 0;
                RefreshPhones();
                RefreshStatus();
                _tick.Start();
            };
            _connChanged = () => Dispatcher.InvokeAsync(RefreshStatus);
            Loaded += (_, __) => { ConnectionState.Changed += _connChanged; _store.Changed += _storeChanged; };
            Unloaded += (_, __) => { _tick.Stop(); _gate.CancelCode(); _codeShowing = false; ConnectionState.Changed -= _connChanged; _store.Changed -= _storeChanged; };
        }

        private void OnAppLink(object sender, RoutedEventArgs e)
        {
            try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("https://github.com/MtndaleRedneck/Zephyr/releases/latest") { UseShellExecute = true }); } catch { }
        }

        private void OnPhoneNameChanged(object sender, System.Windows.Controls.TextChangedEventArgs e)
        {
            PhoneNameHint.Visibility = PhoneNameBox.Text.Length == 0
                ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            if (PairButton != null)
                PairButton.IsEnabled = !_store.IsBroken && PhoneNameBox.Text.Trim().Length > 0;
        }

        /// <summary>Mint a fresh code for the name, like the VLC remote's Pair press: any older
        /// code is replaced and the name box clears (the name rides with the code, not the box).</summary>
        private void Mint(string name, bool userStarted)
        {
            _pairStarted(name);
            PhoneNameBox.Clear();
            PairCodeText.Text = _gate.NewCode(userStarted);
        }

        // Window-side "a code is on screen" flag: the gate's HasActiveCode goes false at
        // expiry, so gating session work on it meant the code NEVER renewed (review blocker 1).
        private bool _codeShowing;
        // Success is a new phone in the store, never just "the code went away" (a lock, expiry
        // or cancel also clears the code).
        private HashSet<string> _tokensAtShow = new();
        private bool HasNewPhone() => _store.Entries().Any(e => !_tokensAtShow.Contains(e.Token));

        private void OnPair(object sender, RoutedEventArgs e)
        {
            if (_store.IsBroken) return;
            var name = PhoneNameBox.Text.Trim();
            if (name.Length == 0) { PhoneNameBox.Focus(); return; }
            _store.PendingReplaceToken = null;
            Mint(name, userStarted: true);
            ShowCode();
        }

        private void OnCancelCode(object sender, RoutedEventArgs e)
        {
            _gate.CancelCode();
            _store.PendingReplaceToken = null;
            _codeShowing = false;
            CodePanel.Visibility = Visibility.Collapsed;
        }

        private void TickSession()
        {
            if (!_codeShowing) return; // cancelled / paired: stay in the name + Pair state
            if (_gate.Locked)
            {
                // Too many wrong codes: take the code down and say so, instead of leaving a
                // code on screen that the phone can no longer use. Pair (a person) re-opens it.
                _gate.CancelCode();
                _codeShowing = false;
                CodePanel.Visibility = Visibility.Collapsed;
                RefreshStatus();
                return;
            }
            var left = _gate.CodeTimeLeft;
            if (left == null)
            {
                // Spent by a successful pair or cancelled: never mint a hidden code (N4b).
                _codeShowing = false;
                CodePanel.Visibility = Visibility.Collapsed;
                return;
            }
            if (left.Value <= TimeSpan.FromSeconds(2))
            {
                // A Pair session lasts one code lifetime (10 minutes): it closes by itself, so guessing is
                // never left open for hours. Pressing Pair again (a person) starts a new session.
                _gate.CancelCode();
                _codeShowing = false;
                CodePanel.Visibility = Visibility.Collapsed;
                RefreshStatus();
                return;
            }
            var t = left.Value;
            ExpiresText.Text = $"Code expires in {(int)t.TotalMinutes}:{t.Seconds:00}";
        }

        private void ShowCode()
        {
            if (!_codeShowing) _tokensAtShow = _store.Entries().Select(e => e.Token).ToHashSet();
            _codeShowing = true;
            CodePanel.Visibility = Visibility.Visible;
            var left = _gate.CodeTimeLeft ?? TimeSpan.FromMinutes(10);
            ExpiresText.Text = $"Code expires in {(int)left.TotalMinutes}:{left.Seconds:00}";
            RefreshStatus();
        }

        /// <summary>Called by App (UI thread) when a phone completes pairing.</summary>
        public void OnPairSucceeded()
        {
            _codeShowing = false;
            CodePanel.Visibility = Visibility.Collapsed;
            RefreshPhones();
            RefreshStatus();
        }

        public void RefreshPhones()
        {
            var entries = _store.Entries();
            var cards = entries.Select(e => new PhoneCard {
                Name = e.Name, Token = e.Token,
                Detail = PhoneStatus(_store.IsConnected(e.Token), _store.LastSeen(e.Token), DateTime.Now),
                Paired = e.PairedAt is DateTime date ? "Paired " + date.ToLocalTime().ToString("d") : "Previously paired",
                RemoveId = "Remove:" + e.Name,
                RemoveName = "Remove " + e.Name,
                NewCodeVisibility = _store.LastSeen(e.Token) == null ? Visibility.Visible : Visibility.Collapsed,
                NewCodeId = "NewCode:" + e.Name,
                NewCodeName = "New code for " + e.Name,
            }).ToList();
            // The panel's tick refreshes every second; replacing an unchanged list rebuilt every card each second, so UI
            // Automation (screen readers, CI's card lookups) kept losing the row buttons mid-lookup. Only swap the
            // list when a card changed. A class (reference equality), not an anonymous type: automation peers match
            // items by Equals, and an unchanged card matched its OLD peer whose container was gone.
            if (!(PhoneList.ItemsSource is System.Collections.Generic.List<PhoneCard> shown && shown.Select(c => c.Key).SequenceEqual(cards.Select(c => c.Key))))
                PhoneList.ItemsSource = cards;
            NoPhonesText.Visibility = entries.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            RemoveAllButton.Visibility = entries.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        }

        internal sealed class PhoneCard
        {
            public string Name { get; init; } = "";
            public string Token { get; init; } = "";
            public string Detail { get; init; } = "";
            public string Paired { get; init; } = "";
            public string RemoveId { get; init; } = "";
            public string RemoveName { get; init; } = "";
            public Visibility NewCodeVisibility { get; init; } = Visibility.Collapsed;
            public string NewCodeId { get; init; } = "";
            public string NewCodeName { get; init; } = "";
            internal string Key => string.Join("", Name, Token, Detail, Paired, NewCodeVisibility);
        }

        /// <summary>"Connected now", "Last seen today, 3:41 PM", "Last seen yesterday", "Last seen Oct 28", or "Not connected this session".</summary>
        internal static string PhoneStatus(bool connected, DateTime? lastSeenUtc, DateTime nowLocal)
        {
            if (connected) return "Connected now";
            if (lastSeenUtc is not DateTime seen) return ""; // a phone that has not connected shows a "New code" button instead of a status line
            var local = seen.ToLocalTime();
            if (local.Date == nowLocal.Date) return "Last seen today, " + local.ToString("t");
            if (local.Date == nowLocal.Date.AddDays(-1)) return "Last seen yesterday";
            return "Last seen " + local.ToString(local.Year == nowLocal.Year ? "MMM d" : "MMM d, yyyy");
        }

        private void RefreshStatus()
        {
            WarningPanel.Visibility = Visibility.Visible;
            var ip = ConnectionState.PrimaryIPv4();
            ThisPcText.Text = ip != null ? "This PC: " + ip : "This PC: address unavailable";
            ResetPairingsButton.Visibility = _store.CanResetUnreadable ? Visibility.Visible : Visibility.Collapsed;
            if (_store.IsBroken)
            {
                if(!_store.CanResetUnreadable){StatusDot.Fill=WarnOrange;StatusText.Text="Saved pairings are temporarily unavailable or in use. Close the other app and reopen this screen. Nothing was changed.";return;}
                // N5 fail-closed surfaced plainly: the pairings file could not be read,
                // nothing was deleted, and new pairing stays off until it is fixed.
                StatusDot.Fill = WarnOrange;
                StatusText.Text = "Saved pairings could not be read. Pairing is paused and nothing was deleted. You can reset pairings below; every phone will need to pair again.";
            }
            else if (ip == null)
            {
                StatusDot.Fill = WarnOrange;
                StatusText.Text = "No network address found. Connect this PC to the same Wi-Fi as your phone.";
            }
            else if (_gate.Locked)
            {
                StatusDot.Fill = WarnOrange;
                StatusText.Text = "Too many wrong codes were entered. Press Pair again to get a new code.";
            }
            else if (ConnectionState.DiscoveryOff)
            {
                StatusDot.Fill = WarnOrange;
                StatusText.Text = "Find my PC is off: another app is using it. Pair with the code above instead.";
            }
            else
            {
                StatusDot.Fill = OkGreen;
                StatusText.Text = "";
                WarningPanel.Visibility = Visibility.Collapsed;
            }
        }

        /// <summary>Test seam: no modal dialogs on test threads.</summary>
        internal static bool SuppressDialogsForTest;

        private void OnResetPairings(object sender,RoutedEventArgs e)
        {
            if(!_store.CanResetUnreadable)return;
            // The app's own dark confirm (CP4: no stock light MessageBox); No is the default.
            if(!SuppressDialogsForTest&&!FirewallSetup.Confirm(Window.GetWindow(this),"Reset all saved pairings? Every paired phone will be removed and must pair again. The unreadable file will be kept privately for recovery.","Reset pairings","Reset","Cancel"))return;
            try{_store.ResetUnreadablePairings();PairButton.IsEnabled=PhoneNameBox.Text.Trim().Length>0;RefreshPhones();RefreshStatus();}
            catch{StatusText.Text="Pairings could not be reset. Nothing was changed; try closing and reopening the Player.";}
        }

        /// <summary>A paired phone that never connected: one tap gives a fresh code under the same name, which replaces the old entry when the phone enters it.</summary>
        private void OnNewCodeForPhone(object sender, RoutedEventArgs e)
        {
            if (_store.IsBroken) return;
            if (sender is not Button b || b.Tag is not string token) return;
            var entry = _store.Entries().FirstOrDefault(x => x.Token == token);
            if (entry == null) return;
            _store.PendingReplaceToken = token;
            Mint(entry.Name, userStarted: true);
            ShowCode();
        }

        private void OnRemovePhone(object sender, RoutedEventArgs e)
        {
            if (sender is not Button b || b.Tag is not string token) return;
            var entry = _store.Entries().FirstOrDefault(x => x.Token == token);
            if (entry == null) return;
            // Same confirm as the VLC remote's Remove; No is the default.
            if (!SuppressDialogsForTest && !FirewallSetup.Confirm(Window.GetWindow(this),
                    "Remove " + entry.Name + "? It stops controlling this PC right away.",
                    "Remove", "Remove", "Cancel")) return;
            try
            {
                _store.Remove(token);
            }
            catch (InvalidOperationException)
            {
                // Broken/refused store: nothing changed; say so instead of
                // letting the exception reach the unhandled handler (round-3 P4).
                WarningPanel.Visibility = Visibility.Visible; StatusDot.Fill = WarnOrange;
                StatusText.Text = "That change could not be saved - nothing was changed. Close and reopen the Player; if it still fails, send feedback from Settings and we will help.";
                return;
            }
            RefreshPhones();
            RefreshStatus();
        }

        /// <summary>"Remove all phones..." - the VLC remote's one-tap clear, behind the same confirm.</summary>
        private void OnRemoveAllPhones(object sender, RoutedEventArgs e)
        {
            var entries = _store.Entries();
            if (entries.Count == 0) return;
            if (!SuppressDialogsForTest && !FirewallSetup.Confirm(Window.GetWindow(this),
                    "Remove all phones? They stop controlling this PC right away.",
                    "Remove all", "Remove all", "Cancel")) return;
            var removed = 0;
            try
            {
                foreach (var entry in entries) { _store.Remove(entry.Token); removed++; }
            }
            catch (InvalidOperationException)
            {
                // Some phones may already be gone: show the real list, and say so when it is only partly cleared.
                if (removed > 0) { RefreshPhones(); RefreshStatus(); }
                WarningPanel.Visibility = Visibility.Visible; StatusDot.Fill = WarnOrange;
                StatusText.Text = removed > 0
                    ? "Some phones were removed, but the rest could not be: that change could not be saved. Close and reopen the Player; if it still fails, send feedback from Settings and we will help."
                    : "That change could not be saved - nothing was changed. Close and reopen the Player; if it still fails, send feedback from Settings and we will help.";
                return;
            }
            RefreshPhones();
            RefreshStatus();
        }
    }
}
