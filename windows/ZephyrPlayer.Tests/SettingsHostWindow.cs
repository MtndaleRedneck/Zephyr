using System.Windows;

namespace ZephyrPlayer.Tests
{
    /// <summary>Test-only window that hosts the Settings panel the way the Home window does,
    /// exposing the same members the panel tests use.</summary>
    internal sealed class SettingsHostWindow : Window
    {
        public SettingsPanel Panel { get; }
        public SettingsHostWindow(PlayerSettings settings, PairedStore store, System.Action openPairing)
        {
            Title = "Zephyr Settings"; ShowInTaskbar = false; Width = 1180; Height = 900;
            Panel = new SettingsPanel(settings, store, openPairing);
            Content = Panel;
        }
        public new object? FindName(string name) => Panel.FindName(name);
        public void SelectSection(string key) => Panel.SelectSection(key);
    }
}
