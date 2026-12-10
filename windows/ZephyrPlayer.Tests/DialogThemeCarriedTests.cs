using System;
using System.IO;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using LibVLCSharp.Shared;
using Xunit;

namespace ZephyrPlayer.Tests
{
    /// <summary>CP4 items 84-86: the dark dialog in the 2.0 theme with the shared
    /// hover/pressed layers, and the settings-write failure on that dialog instead of the
    /// stock light MessageBox.</summary>
    public class DialogThemeCarriedTests
    {
        private static void Sta(Action body)
        {
            Exception? error = null;
            var t = new Thread(() => { try { body(); } catch (Exception e) { error = e; } finally { System.Windows.Threading.Dispatcher.CurrentDispatcher.InvokeShutdown(); } });
            t.SetApartmentState(ApartmentState.STA); t.Start();
            Assert.True(t.Join(60000), "STA body timed out");
            if (error != null) throw new Exception("STA body failed", error);
        }

        private static T? Find<T>(DependencyObject root, Func<T, bool> match) where T : DependencyObject
        {
            for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            {
                var c = VisualTreeHelper.GetChild(root, i);
                if (c is T hit && match(hit)) return hit;
                var deeper = Find(c, match);
                if (deeper != null) return deeper;
            }
            return null;
        }

        internal static void Save(Visual v, int w, int h, string name)
        {
            var rtb = new RenderTargetBitmap(Math.Max(1, w), Math.Max(1, h), 96, 96, PixelFormats.Pbgra32);
            rtb.Render(v);
            var png = new PngBitmapEncoder(); png.Frames.Add(BitmapFrame.Create(rtb));
            var dir = Environment.GetEnvironmentVariable("RUNNER_TEMP") ?? Path.GetTempPath();
            using var fs = File.Create(Path.Combine(dir, name));
            png.Save(fs);
        }

        [Fact]
        public void DarkDialog_Themed_WithHoverPressedLayers()
        {
            Sta(() =>
            {
                var dlg = FirewallSetup.NoteWindow("Theme check.", "Zephyr Player");
                dlg.ShowInTaskbar = false;
                dlg.Show(); dlg.UpdateLayout();
                Assert.Equal(Color.FromRgb(0x26, 0x26, 0x2D), ((SolidColorBrush)dlg.Background).Color); // design-language dialog surface (Card)
                var ok = Find<Button>(dlg, _ => true)!;
                Assert.NotNull(ok);
                ok.ApplyTemplate();
                var hl = (Border)ok.Template.FindName("Hl", ok);
                var pr = (Border)ok.Template.FindName("Pr", ok);
                Assert.NotNull(hl); Assert.NotNull(pr);
                Assert.Equal(0.0, hl.Opacity); Assert.Equal(0.0, pr.Opacity);
                Assert.Equal(Colors.White, ((SolidColorBrush)hl.Background).Color);
                var okBg = Assert.IsType<LinearGradientBrush>(ok.Background);      // design language: accent ombre
                Assert.Equal(Color.FromRgb(0xFA, 0x96, 0x35), okBg.GradientStops[0].Color); // accent +20% per channel on top
                Assert.Equal(Color.FromRgb(0xF9, 0x7C, 0x02), okBg.GradientStops[1].Color); // accent at the bottom
                Save(dlg, (int)dlg.ActualWidth, (int)dlg.ActualHeight, "cp4-dark-dialog-render.png");
                dlg.Close();
            });
        }

        [Fact]
        public void SettingsWriteFailure_UsesThemedDialog()
        {
            Sta(() =>
            {
                var dir = Path.Combine(Path.GetTempPath(), "zephyr-cp4-write-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(dir);
                var path = Path.Combine(dir, "settings.json");
                File.WriteAllText(path, "{ not json");
                Core.Initialize();
                using var libvlc = new LibVLC();
                using var player = new LibVLCSharp.Shared.MediaPlayer(libvlc);
                var settings = new PlayerSettings(path);
                var view = new MainWindow(libvlc, player, settings, new VolumeService());
                Window? shown = null;
                Action<Window> h = d =>
                {
                    shown = d;
                    d.ShowInTaskbar = false;
                    d.ContentRendered += (_, __) =>
                    {
                        try { Save(d, (int)d.ActualWidth, (int)d.ActualHeight, "cp4-settings-write-failure.png"); } catch { }
                        d.Close();
                    };
                };
                MainWindow.SettingsWarningShown += h;
                try
                {
                    settings.PrimarySkipSeconds = 15;   // write refused: the file is unreadable
                    var frame = new System.Windows.Threading.DispatcherFrame();
                    var until = DateTime.UtcNow.AddSeconds(15);
                    var timer = new System.Windows.Threading.DispatcherTimer { Interval = TimeSpan.FromMilliseconds(50) };
                    timer.Tick += (_, __) => { if (shown != null && !shown.IsVisible || DateTime.UtcNow > until) { timer.Stop(); frame.Continue = false; } };
                    timer.Start();
                    System.Windows.Threading.Dispatcher.PushFrame(frame);
                }
                finally { MainWindow.SettingsWarningShown -= h; }
                Assert.NotNull(shown);
                Assert.Equal(Color.FromRgb(0x26, 0x26, 0x2D), ((SolidColorBrush)shown!.Background).Color); // design-language dialog surface (Card)
                Assert.Equal("Settings could not be saved", shown.Title);
                Assert.Equal("{ not json", File.ReadAllText(path));   // original preserved
                view.ReleasePlayback();
            });
        }
    }
}
