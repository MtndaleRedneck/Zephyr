package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.test.runner.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One participant in a simultaneous real Android notification test with one shared PC fixture. */
@RunWith(AndroidJUnit4::class)
class SharedPcNotificationProof {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx = instrumentation.targetContext
    private val manager get() = ctx.getSystemService(NotificationManager::class.java)
    private val role = InstrumentationRegistry.getArguments().getString("role") ?: error("role required")
    private val service get() = Intent(ctx, MediaControlsService::class.java)
    private val base = java.io.File(ctx.filesDir, "shared-pc-proof")

    private fun eventually(label: String, sample: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 12_000
        do {
            if (sample()) return
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        error("$role: $label timed out, rows=" + rows().map {
            "${it.id}:${it.notification.extras.getCharSequence("android.title")}:${it.notification.extras.getCharSequence("android.text")}"
        })
    }

    private fun awaitPhase(phase: Int) {
        val end = SystemClock.elapsedRealtime() + 90_000
        do {
            if (runCatching { java.io.File(base, "phase").readText().trim().toIntOrNull() }.getOrNull() == phase) return
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < end)
        error("$role: host never advanced to phase $phase")
    }

    private fun mark(phase: Int) {
        java.io.File(base, "$role-$phase").writeText("verified\n")
    }

    private fun rows() = manager.activeNotifications.filter {
        it.packageName == ctx.packageName && (it.id == 101 || it.id == 4101 || it.notification.channelId == "remote_controls_v1")
    }

    private fun poll() {
        eventually("controls service did not start") { MediaControlsService.requestObservedPoll != null }
        val done = CountDownLatch(1)
        checkNotNull(MediaControlsService.requestObservedPoll).invoke { done.countDown() }
        assertTrue("$role: controls poll never completed", done.await(15, TimeUnit.SECONDS))
    }

    @Test fun sharedEndpointBothApps() {
        require(role == "binge" || role == "zephyr")
        val localPcId = "ce".repeat(16)
        val token = (if (role == "binge") "ab" else "cd").repeat(32)
        val port = 47891
        ctx.stopService(service)
        FixtureTeardown.resetPlayback(ctx)
        // Keep production polling on through the capture; disabling it lets
        // a real five-second freshness expiry invalidate a valid phase while
        // the runner snapshots SystemUI. We still wait for a definite fresh poll.
        MediaControlsService.disablePeriodicPoll = false
        MediaControlsService.testVisibleDiscovery = true
        try {
            val e = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("setupDone", true)
                .putString("host", "127.0.0.1")
                .putInt("vlcPort", 8901)
                .putBoolean("lockScreenControls", true)
                .putBoolean("demoControls", false)
            assertTrue(FixtureTeardown.seedSourcePrefs(e).commit())
            val store = Store(ctx)
            val pairing = SecurePairSave.save(store.securePairStore, "127.0.0.1", port, "Fixture PC", "fixture-vlc",
                SecureHttp.BoundPin(AutoSetupHarness.HelperTls.pinHex, token), localPcId)
            assertEquals(SecurePairSave.Outcome.SAVED, pairing)
            assertTrue(MediaControlsPlayback.configured(store))
            assertTrue(MediaControls.allowed(ctx))
            awaitPhase(1)
            ctx.startService(service)
            for (phase in 1..3) {
                if (phase != 1) awaitPhase(phase)
                poll()
                if (phase == 3) {
                    eventually("inactive card stayed posted") { rows().isEmpty() }
                    SystemClock.sleep(350)
                    assertTrue("$role: a row returned while stopped", rows().isEmpty())
                } else {
                    val owner = (phase == 1) == (role == "binge")
                    val title = if (!owner) "Playback remote" else if (phase == 1) "Fixture Movie One" else "Fixture Movie Two"
                    val subtitle = if (owner) "Playback remote" else "PC volume"
                    eventually("expected one row for $title / $subtitle") {
                        val row = rows().singleOrNull() ?: return@eventually false
                        row.id == 101 && row.notification.extras.getCharSequence("android.title")?.toString() == title &&
                            row.notification.extras.getCharSequence("android.text")?.toString() == subtitle &&
                            row.notification.contentView != null
                    }
                    val row = rows().single().notification
                    assertNotNull("$role: row tap must open the app", row.contentIntent)
                    checkNotNull(row.contentView).apply(ctx, FrameLayout(ctx)).let { view ->
                        val transport = listOf(R.id.btn_rewind, R.id.btn_play_pause, R.id.btn_forward)
                        for (id in transport) {
                            val button = checkNotNull(view.findViewById<View>(id))
                            assertEquals(if (owner) View.VISIBLE else View.INVISIBLE, button.visibility)
                            assertEquals(owner, button.hasOnClickListeners())
                        }
                        for (id in listOf(R.id.btn_vol_down, R.id.btn_vol_up)) {
                            val button = checkNotNull(view.findViewById<View>(id))
                            assertEquals(View.VISIBLE, button.visibility)
                            assertTrue(button.hasOnClickListeners())
                        }
                        if (owner) assertEquals("Pause", view.findViewById<View>(R.id.btn_play_pause).contentDescription.toString())
                        else assertFalse(view.findViewById<View>(R.id.btn_play_pause).performClick())
                    }
                }
                mark(phase)
            }
            awaitPhase(4) // Keep both processes installed, alive and observed through the last capture.
            assertTrue("$role: inactive row reappeared during host capture", rows().isEmpty())
        } finally {
            ctx.stopService(service)
            MediaControlsService.disablePeriodicPoll = false
            FixtureTeardown.cleanup(ctx)
        }
    }
}
