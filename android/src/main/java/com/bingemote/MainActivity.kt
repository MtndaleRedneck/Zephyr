package com.bingemote

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        /** Screenshot-rig only: arms the subtitle sheet's lose-connection-mid-view
         *  transition (see the subtitlepreviewlost intent extra). Debug builds only. */
        var previewLostRigArmed = false
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val a = ev.actionMasked
        // The one place every raw touch enters the app (the Compose root view
        // overrides dispatchTouchEvent, so a view-level OnTouchListener never
        // fires). A system cancel marks the gesture: it must not seek.
        if (a == android.view.MotionEvent.ACTION_CANCEL) RawTouch.cancelAt = ev.eventTime
        if (BuildConfig.DEBUG && (a == android.view.MotionEvent.ACTION_DOWN || a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL)) {
            android.util.Log.i("BMSeek", "raw action=$a")
        }
        return super.dispatchTouchEvent(ev)
    }

    private lateinit var store: Store
    private lateinit var remote: RemoteState
    private var screen: MutableState<String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Test isolation: never inherit the transition rig from an earlier preview
        // Activity in the same process (interrupted test, config change).
        if (BuildConfig.DEBUG) previewLostRigArmed = false
        AccentPrefs.init(this)
        // Debug capture only: pick a swatch by index so a render can show it.
        if (BuildConfig.DEBUG) intent.getIntExtra("accent", -1).let { if (it in AccentSwatches.indices) AccentPrefs.choose(AccentSwatches[it]) }
        store = Store(this)
        // 1.1 -> 1.2: retarget a saved BingeMote helper pairing to Zephyr VLC
        // Remote (HelperClient.DEFAULT_PORT) and flag the one-time "what changed" notice.
        // The migration and the debug seeds below write helper/VLC tuple fields, and each write publishes the tuple (a Keystore load): they run
        // together on IO, in this order, and RemoteState waits for the job before it first publishes or polls.
        val startup = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            store.migrateLegacyHelperPort()
            if (BuildConfig.DEBUG && intent.hasExtra("demopaired")) { try { store.helperToken = "demo-token" } catch (e: SecureStoreUnavailable) { } }
            if (BuildConfig.DEBUG && intent.hasExtra("pairdemo")) { try { store.helperToken = "" } catch (e: SecureStoreUnavailable) { } }
        }
        if (BuildConfig.DEBUG) DebugRig.manyMovies = intent.hasExtra("manymovies")
        if (BuildConfig.DEBUG) intent.getStringExtra("pickeruri")?.let { DebugRig.pickerInitialUri = android.net.Uri.parse(it) }
        // Screenshot rig: a stand-in PC name so the Your PC card renders paired.
        if (BuildConfig.DEBUG && intent.hasExtra("pcdemo")) store.pcName = "MY-PC"
        // Screenshot rig seeds (stand-in VLC pairing for "demopaired", no saved pairing for "pairdemo") run in the startup job above. Debug only.
        if (BuildConfig.DEBUG && intent.hasExtra("pairdemo")) { try { store.pcName = "" } catch (e: SecureStoreUnavailable) { } }
        remote = RemoteState(this, store, lifecycleScope, startup)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("demostatus", false)) remote.debugSeedStatus()
        if (BuildConfig.DEBUG && intent.hasExtra("demopaired")) { remote.debugForcePaired = true; remote.refreshPairing() }
        // Screenshot-rig only: render one status-notice review scenario per capture.
        // Polling is frozen (setupDone=false -> pollOnce no-ops) or leftover rig prefs
        // would re-trip unreachable/helperDown over the forced states mid-capture.
        if (BuildConfig.DEBUG && intent.hasExtra("statuscase")) store.setupDone = false
        if (BuildConfig.DEBUG) when (intent.getStringExtra("statuscase")) {
            "cur-g" -> remote.debugForceStatus(unreachable = true, helperDown = true)
            "prop-g" -> remote.debugForceStatus(unreachable = true, helperDown = false)
            "cur-e" -> { remote.debugSeedStatus(); remote.debugForceStatus(unreachable = false, helperDown = true) }
            // Genuinely connected: VLC answering AND helper answering (the sheet's
            // below-Off content only renders in this state since 1.12.16).
            "cur-ok" -> { remote.debugSeedStatus(); remote.debugForceStatus(unreachable = false, helperDown = false) }
            "prop-e" -> { remote.debugSeedStatus(); remote.mockHeroNote = "Zephyr VLC Remote on the PC isn't answering - open it to use mouse, keyboard and PC volume." }
            "prop-unpaired" -> { remote.debugSeedStatus(); remote.mockHeroNote = "This phone isn't paired with the PC anymore - pair again." }
            // The real shipped "Zephyr Player moved" hero notice on a connected hero.
            "moved-zephyr" -> { remote.debugSeedStatus(); remote.debugForceStatus(unreachable = false, helperDown = false); remote.debugShowZephyrMoved("Living Room PC") }
            // Post-1.11.0 production states: the REAL shipped notice branches
            // (post-debounce helper notice / 401 pair-again), no mock slot.
            "prod-e" -> { remote.debugSeedStatus(); remote.debugForceStatus(unreachable = false, helperDown = true, helperNotice = true) }
            "prod-unpaired" -> { remote.debugSeedStatus(); remote.debugForceStatus(unreachable = false, helperDown = true, unpaired = true) }
        }
        // Subtitle previews seed AFTER any statuscase so a seeding case (cur-e etc.)
        // can't wipe the preview's tracks, and the case's connected/disconnected
        // flags still govern what the sheet shows.
        if (BuildConfig.DEBUG && intent.getBooleanExtra("subtitlepreview", false)) remote.debugSubtitlePreview()
        // Screenshot-rig only: the sheet opens with connected content, then the
        // connection drops mid-view so UI tests see the live transition to Off-only.
        // The drop is armed here and fired by the sheet once the connected rows have
        // actually composed (never on a timer racing cold startup). Polling stays
        // frozen (statuscase sets setupDone=false), so nothing flips it back.
        if (BuildConfig.DEBUG && intent.getBooleanExtra("subtitlepreviewlost", false)) {
            remote.debugSubtitlePreview()
            previewLostRigArmed = true
        }
        // UI-test rig only: seeds the stale folder-message state AFTER the sheet's
        // opening check has run, so the next failing quiet check is what clears it.
        if (BuildConfig.DEBUG && intent.getBooleanExtra("subtitleseedstaleerror", false)) {
            lifecycleScope.launch {
                kotlinx.coroutines.delay(3000)
                remote.debugSeedSubtitleListError()
            }
        }
        if (BuildConfig.DEBUG && intent.hasExtra("lockcontrols")) {
            store.lockScreenControls = true
            store.demoControls = true
            MediaControls.sync(this, store)
        }
        // CI screenshot state: force the update offer dialog with mock release notes.
        if (BuildConfig.DEBUG && intent.getStringExtra("screen") == "update") {
            ManualUpdate.offer = UpdateInfo(
                versionName = "9.9.9",
                notes = listOf("## v9.9.9", "Example improvement one", "Example improvement two"),
                apkUrl = "",
                size = 0,
                sha256 = null,
            )
        }
        setContent {
            val current = remember { mutableStateOf(
                if (BuildConfig.DEBUG && intent.hasExtra("screen")) intent.getStringExtra("screen") ?: "setup"
                else initialScreenForConfiguredInstall(store.setupDone)) }
            screen = current
            // Scroll positions live above the screen switch so leaving a screen and
            // coming back lands you where you were - except Settings, which is
            // re-entered at the top (each navigation into it resets settingsScroll).
            val settingsScroll = rememberScrollState(initial = if (BuildConfig.DEBUG && intent.hasExtra("updateResult")) Int.MAX_VALUE else 0)
            val navigationScope = rememberCoroutineScope()
            // Pairing opened from the Home "not paired" card returns to Home, not to Settings.
            var pairFromHome by remember { mutableStateOf(false) }
            // Which PC the PC screen describes (the VLC PC row and the Zephyr PC row both open it), and whether this is the first-ever setup.
            var yourPcZephyr by remember { mutableStateOf(remote.shownSource == Source.ZEPHYR) }
            var firstRun by remember { mutableStateOf(!store.setupDone) }
            // Any way back to Home or Settings (system Back included) clears the pairing-origin flag.
            LaunchedEffect(current.value) { if (current.value == "main" || current.value == "settings") pairFromHome = false }
            fun openSettings(resetScroll: Boolean = false) {
                navigateWithScroll(navigationScope, if (resetScroll) settingsScroll else null) { current.value = "settings" }
            }
            // Fresh entry into a sub-page starts at the top (same pattern as openSettings(resetScroll)). Back to Settings is
            // unchanged: it keeps its position (openSettings() without reset).
            fun openFromTop(route: String, scroll: androidx.compose.foundation.ScrollState) {
                navigateWithScroll(navigationScope, scroll) { current.value = route }
            }
            if (BuildConfig.DEBUG && intent.hasExtra("updateResult")) {
                androidx.compose.runtime.LaunchedEffect(settingsScroll.maxValue) {
                    if (settingsScroll.maxValue > 0 && settingsScroll.maxValue < Int.MAX_VALUE)
                        settingsScroll.scrollTo(settingsScroll.maxValue)
                }
            }
            val setupScroll = rememberScrollState()
            val yourpcScroll = rememberScrollState()
            val feedbackScroll = rememberScrollState()
            val moviesListState = rememberLazyListState()
            val pickerListState = rememberLazyListState()
            BingeMoteTheme {
                when (current.value) {
                    "setup" -> SetupScreen(
                        remote,
                        setupScroll,
                        onDone = {
                            // First setup, or pairing started from Home: back to Home. Otherwise: the PC screen, showing Connected.
                            val toHome = firstRun || pairFromHome
                            firstRun = false; pairFromHome = false
                            store.selectedSource = Source.VLC; remote.start()
                            if (toHome) current.value = "main" else { yourPcZephyr = false; current.value = "yourpc" }
                        },
                        onCancel = if (store.setupDone || (BuildConfig.DEBUG && intent.hasExtra("setupcancel"))) ({ if (pairFromHome) { pairFromHome = false; current.value = "main" } else if (remote.vlcPaired) { yourPcZephyr = false; current.value = "yourpc" } else openSettings() }) else null,
                        demoVlcPending = BuildConfig.DEBUG && intent.hasExtra("vlcpending"),
                        demoPair = BuildConfig.DEBUG && intent.hasExtra("pairdemo"),
                        demoPreselect = BuildConfig.DEBUG && intent.hasExtra("pairdemoselect"),
                        demoAuto = if (BuildConfig.DEBUG) intent.getStringExtra("pairdemoauto") ?: "" else "",
                    )
                    "mouse" -> MouseScreen(remote) { current.value = "main" }
                    // CI screenshot states (debug builds only): open with the sheet forced open.
                    "keyboard" -> MouseScreen(remote, startKeyboardOpen = true) { current.value = "main" }
                    "subtitles" -> MainScreen(
                        remote,
                        onMouse = { current.value = "mouse" },
                        onMovies = { moviesListState.requestScrollToItem(0); current.value = "movies" },   // non-suspending: scrollToItem waits for the list's first layout, which never comes before the screen is shown
                        onSettings = { openSettings(resetScroll = true) },
                        startSubtitlesOpen = true,
                    )
                    "movies" -> MoviesScreen(remote, moviesListState, onBack = { current.value = "main" }, demoResumeAsk = BuildConfig.DEBUG && intent.hasExtra("resumeask"), demoPhone = BuildConfig.DEBUG && intent.hasExtra("manymovies"))
                    // CI screenshot state (debug builds only): the resume dialog over the list.
                    "movies-resume" -> MoviesScreen(remote, moviesListState, onBack = { current.value = "main" }, demoResumeAsk = BuildConfig.DEBUG)
                    "movies-starting" -> MoviesScreen(remote, moviesListState, onBack = { current.value = "main" }, demoPhone = BuildConfig.DEBUG, demoStarting = BuildConfig.DEBUG)
                    // CI screenshot state (debug builds only): Phone origin with demo rows.
                    "movies-phone" -> MoviesScreen(remote, moviesListState, onBack = { current.value = "main" }, demoPhone = BuildConfig.DEBUG)
                    "settings" -> SettingsScreen(
                        remote,
                        settingsScroll,
                        pickerListState,
                        onBack = { current.value = "main" },
                        onRepair = { yourPcZephyr = false; openFromTop("yourpc", yourpcScroll) },
                        onFeedback = { openFromTop("feedback", feedbackScroll) },
                        // Already paired: open the PC screen on Connected first; only an unpaired Zephyr PC goes straight to Find your PC.
                        onZephyrSetup = { if (remote.zephyrPaired) { yourPcZephyr = true; openFromTop("yourpc", yourpcScroll) } else current.value = "setup-zephyr" },
                    )
                    // Zephyr Player pairing is its OWN screen: separate
                    // screen for Zephyr, separate screen for VLC - never inline.
                    "setup-zephyr" -> ZephyrSetupScreen(
                        remote,
                        onDone = {
                            if (!store.setupDone) {
                                store.setupDone = true
                                firstRun = false
                                store.selectedSource = Source.ZEPHYR
                                remote.start()
                                current.value = "main"
                            } else if (pairFromHome) { pairFromHome = false; current.value = "main" }
                            else { yourPcZephyr = true; current.value = "yourpc" }
                        },
                        onCancel = { if (pairFromHome) { pairFromHome = false; current.value = "main" } else if (remote.zephyrPaired) { yourPcZephyr = true; current.value = "yourpc" } else current.value = "settings" },
                    )
                    // CI screenshot state (debug builds only): the Zephyr setup screen,
                    // captured under the historical "settings-pair" shot name.
                    "settings-pair" -> ZephyrSetupScreen(
                        remote,
                        onDone = { current.value = "settings" },
                        onCancel = { current.value = "settings" },
                    )
                    // CI screenshot states: step 2 of the Zephyr setup screen, fresh
                    // (find/address/code/pair) and with a saved pairing (re-entry: the same plain form, no card).
                    "settings-pair-2" -> ZephyrSetupScreen(
                        remote,
                        onDone = { current.value = "settings" },
                        onCancel = { current.value = "settings" },
                        initialStep = 2,
                    )
                    "pairdemo-chosen" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "chosen")
                    "pairdemo-code" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "code")
                    "pairdemo-error" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "error")
                    "pairdemo-success-ok" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "success-ok")
                    "pairdemo-success-bad" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "success-bad")
                    "pairdemo-success-cant" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "success-cant")
                    "pairdemo-success-checking" -> ZephyrSetupScreen(remote, onDone = { current.value = "settings" }, onCancel = { current.value = "settings" }, initialStep = 2, demo = "success-checking")
                    "icondemo" -> DebugIconDemo()
                    "settings-pair-paired" -> {
                        // Debug capture only: fake a saved pairing so re-entry with a
                        // token (plain form, Back leaves) renders. Captured LAST in the rig; demo values never ship.
                        try { remote.store.saveZephyrPairing(SecureHttp.BoundPin("cd".repeat(32), "ef".repeat(32)), "192.168.1.50", remote.store.zephyrPort, "Demo PC") } catch (e: SecureStoreUnavailable) { }
                        ZephyrSetupScreen(
                            remote,
                            onDone = { current.value = "settings" },
                            onCancel = { current.value = "settings" },
                            initialStep = 2,
                        )
                    }
                                        "yourpc" -> YourPCScreen(
                        remote,
                        yourpcScroll,
                        onBack = { openSettings() },
                        onPairAgain = { if (yourPcZephyr) { pairFromHome = false; current.value = "setup-zephyr" } else openFromTop("setup", setupScroll) },
                        zephyr = yourPcZephyr,
                    )
                    "feedback" -> FeedbackScreen(remote, feedbackScroll) { openSettings() }
                    else -> MainScreen(
                        remote,
                        onMouse = { current.value = "mouse" },
                        onMovies = { moviesListState.requestScrollToItem(0); current.value = "movies" },   // non-suspending: scrollToItem waits for the list's first layout, which never comes before the screen is shown
                        onSettings = { openSettings(resetScroll = true) },
                        // The unpaired card goes straight to the selected source's pairing screen.
                        onPairSelected = {
                            pairFromHome = true
                            if (store.selectedSource == Source.ZEPHYR) current.value = "setup-zephyr"
                            else openFromTop("setup", setupScroll)
                        },
                    )
                }
                UpdateHost(store, "Zephyr")
            }
        }
    }

    private val notifPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { MediaControls.sync(this, store) }

    private fun deliverHostedOpen() {
        // A recreated Activity may receive the same launch Intent. The stream owns
        // the single-use proof, so no instance restore can make the old URI valid.
        val uri = intent?.data?.takeIf { it.scheme == "stream-open" } ?: return
        com.zephyr.remote.StreamService.requestedVisibleShadeReopen(uri)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.data?.scheme == "stream-open") {
            setIntent(intent)
            if (MediaControls.isActuallyResumed(this)) deliverHostedOpen()
        }
    }

    override fun onResume() {
        super.onResume()
        MediaControls.activityResumed(this)
        deliverHostedOpen()
    }

    override fun onPause() {
        if (MediaControls.activityPaused(this)) com.zephyr.remote.StreamService.hostedAppBackgrounded()
        super.onPause()
    }

    override fun onStart() {
        MediaControls.permissionRequest = { notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
        super.onStart()
        MediaControls.activityStarted(this)
        PhoneSwitches.hold(this, "app")
        PhoneSwitches.applyScreen(this, store.keepScreenOn)
        if (::remote.isInitialized && store.setupDone) remote.start()
        MediaControlsService.activityTaskOpened()
        MediaControls.sync(this, store)
        com.zephyr.remote.ZephyrClient.startInputLeases()
    }

    override fun onStop() {
        MediaControls.activityStopped(this)
        PhoneSwitches.release(this, "app")
        com.zephyr.remote.ZephyrClient.stopInputLeases()
        if (::remote.isInitialized) remote.stop()
        if (::remote.isInitialized) remote.releaseOwnedMouseButtons()
        super.onStop()
    }

    /** Volume buttons control VLC volume (the movie list is touch only). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!::remote.isInitialized || !store.setupDone) return super.onKeyDown(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { remote.volumeStep(true); true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { remote.volumeStep(false); true }
            else -> super.onKeyDown(keyCode, event)
        }
    }
}
