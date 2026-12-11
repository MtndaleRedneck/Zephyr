package com.bingemote

/**
 * Zephyr's half of the shared fixture teardown/seed adapter. The shared androidTest
 * fixtures (MoviesStaleLoadTest, NotificationFeedbackTest) are byte-identical across
 * BingeMote and Zephyr; every app-specific behavior they need routes through this
 * object so the shared files never carry app branches. Policy class diverged:
 * the two apps' adapters differ BY DESIGN.
 */
object FixtureTeardown {
    /** Hermetic teardown, Zephyr form: no Secure helper pairing (with the tuple
     *  republished so no later class sees the old pairing) and no Zephyr pairing
     *  left behind. Kept in ZephyrTestSeed, which owns the real save/clear protocol. */
    fun cleanup(ctx: android.content.Context) = ZephyrTestSeed.cleanup(ctx)

    /** A earlier suite in the same app data may have left Zephyr selected; these VLC fixtures need VLC. */
    fun seedSourcePrefs(editor: android.content.SharedPreferences.Editor): android.content.SharedPreferences.Editor =
        editor.putString("selectedSource", "vlc")
}
