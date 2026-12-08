using System.Windows.Controls;
using System.Windows.Media;
using System.Windows;
namespace ZephyrPlayer {
 public partial class PlaybackPreview : UserControl {
  private static readonly LinearGradientBrush Ombre = new(Color.FromRgb(0xFA, 0x96, 0x35), Color.FromRgb(0xF9, 0x7C, 0x02), new Point(0.5, 0), new Point(0.5, 1));
  static PlaybackPreview() => Ombre.Freeze();
  public PlaybackPreview(PlayerSettings settings) { InitializeComponent(); Update(settings); }
  public void Update(PlayerSettings settings) {
   var orange = new SolidColorBrush(Brand.Orange); var white = new SolidColorBrush(Color.FromRgb(0xF5, 0xF5, 0xF7));
   var ring = settings.BarColorStyle is "orange" or "twotone" ? orange : white;
   var glyph = settings.BarColorStyle is "orange" or "inverse" ? orange : white;
   SkipBackRing.Stroke = SkipForwardRing.Stroke = ring; SkipBackArrow.Fill = SkipForwardArrow.Fill = ring;
   SecondarySkipBackIcon.Stroke = SecondarySkipForwardIcon.Stroke = ring;
   SkipBackLabel.Text = SkipForwardLabel.Text = PlayerSettings.FormatSkip(settings.PrimarySkipSeconds);
   SecondarySkipBackLabel.Text = SecondarySkipForwardLabel.Text = PlayerSettings.FormatSkip(settings.SecondarySkipSeconds);
   SkipBackLabel.Foreground = SkipForwardLabel.Foreground = SecondarySkipBackLabel.Foreground = SecondarySkipForwardLabel.Foreground = glyph;
   var ringIsOrange = ring is SolidColorBrush scb && scb.Color == Color.FromRgb(0xF9, 0x7C, 0x02);
  PlayRing.Stroke = ring; PlayRing.Fill = settings.IconStyle == "filled" ? (ringIsOrange ? Ombre : ring) : Brushes.Transparent;
   PlayGlyph.Fill = settings.IconStyle == "filled" ? new SolidColorBrush(Color.FromRgb(0x0C, 0x0C, 0x0E)) : ring;
   VolumeButton.Foreground = SpeedButton.Foreground = SleepButton.Foreground = CaptionsButton.Foreground = FullscreenButton.Foreground = glyph;
   SpeedButton.Visibility = settings.ShowSpeed ? Visibility.Visible : Visibility.Collapsed; SleepButton.Visibility = settings.ShowSleepTimer ? Visibility.Visible : Visibility.Collapsed;
   ElapsedText.Text = "0:41:12"; RemainingText.Text = "-1:00:56"; SeekBar.Value = 400; VolumeSlider.Value = 62;
  }
 }
}