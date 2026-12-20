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
    fun cleanup(ctx: android.content.Context) {
        MediaControlsService.testVisibleDiscovery = false
        ctx.getSharedPreferences(SHADE_PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        PlaybackCardDismissal.resetDeliveryFixture()
        ZephyrTestSeed.cleanup(ctx)
    }

    /** Playback fixtures need both the pairing and residual preferences reset before starting. */
    fun resetPlayback(ctx: android.content.Context) {
        cleanup(ctx)
        ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("secrets", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    const val pcHelperTokenHeader = "X-Zephyr-VLC-Remote-Token"
    const val pcHelperName = "Zephyr VLC Remote"
    val settingsTopText = "Connected Sources"
    fun seedDeadHelper(store: Store, port: Int) =
        ZephyrTestSeed.seedHelper(store, "127.0.0.1", port, token = "b3".repeat(32))
    fun settingsScrollDiagnostics(text: String) {
        Triage.tree("settings never scrolled")
        Triage.freshProbe("settings scroll", text)
    }

    fun setupPairedPcFixture(intent: android.content.Intent) {
        intent.putExtra("demopaired", "true")
    }
    /** Zephyr's configured gate for the plain seed: a Secure helper pairing through the
     *  real save protocol, pointed at a dead port - Zephyr is configured only with a
     *  Secure pairing (Store.isConfigured); VLC itself is driven by each class's stub.
     *  Restores the pre-unification ZephyrTestSeed.seedHelper semantics the ported
     *  shared seed had dropped (the 4cc34353 instrumented reds: NotificationTapMatrixTest
     *  x4 and RefinementsUiTest x1 all waited on a card an unconfigured service never posts). */
    fun seedConfigured(ctx: android.content.Context) {
        ZephyrTestSeed.seedHelper(Store(ctx), "127.0.0.1", HapticTickTest.deadPort(), "x")
    }

    /** A earlier suite in the same app data may have left Zephyr selected; these VLC fixtures need VLC. */
    fun seedSourcePrefs(editor: android.content.SharedPreferences.Editor): android.content.SharedPreferences.Editor =
        editor.putString("selectedSource", "vlc")
}
