using Xunit;

namespace ZephyrPlayer.Tests
{
    public class FullscreenBarWidthTests
    {
        [Theory]
        [InlineData(1920, 880)]
        [InlineData(3840, 880)]
        [InlineData(1400, 770)]
        [InlineData(800, 480)]
        [InlineData(700, 480)]
        [InlineData(400, 352)]
        public void Width_FollowsTheWindow_Between480And880_AndNeverWiderThanAvailableMinusMargins(double available, double expected)
            => Assert.Equal(expected, MainWindow.BarWidth(available), 3);

        [Fact]
        public void Width_NeverNegative() => Assert.Equal(0, MainWindow.BarWidth(10));
    }
}
