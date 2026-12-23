package com.zephyr.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import androidx.test.uiautomator.UiDevice
import com.bingemote.BuildConfig
import com.bingemote.MainActivity
import com.bingemote.MediaControlsService
import com.bingemote.MovieStreamAdmission
import com.bingemote.PinPolicy
import com.bingemote.PlaybackCardDismissal
import com.bingemote.ShadeFixture
import com.bingemote.Source
import com.bingemote.Store
import com.bingemote.StreamTarget
import com.bingemote.TlsFakePlayer
import com.bingemote.ZephyrTestSeed
import com.bingemote.playerStreamTarget
import java.io.File
import java.net.URL
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated production-flag phone-path check with a synthetic pinned native PC endpoint. No physical swipe claim. */
@RunWith(AndroidJUnit4::class)
class HostedNativeProductionDismissalTest {
    private enum class Phase {
        SETUP, IDENTITY_HANDOFF, SHADE_READY, SELECT_LEASE, DISPATCH, RETIRE, OS_REASON, RECEIPT, RECOVERY, CLEANUP,
    }

    @Test fun nativeWireIdentityAndSystemUiDismissalReachProductionWriter() {
        // The ordinary all-class tooling may discover this test. The dedicated
        // runner requires named success and cannot accept assumption status.
        assumeTrue(InstrumentationRegistry.getArguments().getString("hosted_production_dismissal") == "isolated_api34")
        var phase = Phase.SETUP
        try {
            verifyProductionPhonePath { phase = it }
        } catch (failure: Throwable) {
            // Only the fixed phase goes into public CI; the raw cause stays in the private runner capture.
            throw AssertionError("ZE_HOSTED_TEST_PHASE/${phase.name}", failure)
        }
    }

    private fun verifyProductionPhonePath(phase: (Phase) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val device = UiDevice.getInstance(inst)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val serialKey = "com.bingemote.playback_shade.RENDER_SERIAL"
        val episode = "0123456789abcdef0123456789abcdef"
        val acceptedPlay = AtomicBoolean(false)
        val pcState = AtomicReference("playing")
        val receipts = LinkedBlockingQueue<Pair<Long, String?>>()
        val stream = Intent(ctx, StreamService::class.java)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val fixtureBytes = ByteArray(256) { (it % 53).toByte() }
        check(BuildConfig.HOSTED_SHADE_PRODUCTION && !StreamService.enableHostedPrototypeForTest &&
            !MediaControlsService.testVisibleDiscovery && Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            "x86_64" in Build.SUPPORTED_ABIS && ctx.packageName == "com.zephyr.remote.debug") {
            "explicit production flag and exact synthetic API 34 runner required"
        }
        val pc = TlsFakePlayer.server()
        val fixture = File(ctx.cacheDir, "hosted-production-diagnostic.bin").apply { writeBytes(fixtureBytes) }
        var primary: Throwable? = null
        try {
            pc.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when (request.path) {
                        "/play" -> if (request.method == "POST" && !acceptedPlay.getAndSet(true))
                            json("""{"episodeId":"$episode"}""") else MockResponse().setResponseCode(409)
                        "/control/status" -> {
                            val identity = if (acceptedPlay.get()) ",\"episodeId\":\"$episode\"" else ""
                            val phase = if (acceptedPlay.get()) pcState.get() else "stopped"
                            json("""{"state":"$phase","title":"CI fixture","time":15,"length":90,"volume":40$identity}""")
                        }
                        "/ping" -> json("""{"ok":true}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            device.executeShellCommand("pm grant com.zephyr.remote.debug android.permission.POST_NOTIFICATIONS")
            WifiReadiness.require(ctx)
            val store = Store(ctx)
            ZephyrTestSeed.seed(store, "127.0.0.1", pc.port, name = "Synthetic CI player")
            store.selectedSource = Source.ZEPHYR
            ActivityScenario.launch(MainActivity::class.java).use {
                check(ctx.startService(bar) != null) { "production controls service did not start" }
                phase(Phase.IDENTITY_HANDOFF)
                val (url, generation) = runBlocking {
                    val bound = StreamCoordinator.bind(ctx)
                    try {
                        val server = bound.server
                        val (playUrl, subtitles) = StreamCoordinator.handoff(bound, Uri.fromFile(fixture), "CI fixture", emptyList())
                        val handoff = withContext(Dispatchers.Main.immediate) {
                            checkNotNull(StreamService.beginIdentityHandoff(server)) { "production handoff did not start" }
                        }
                        check(nm.activeNotifications.any { it.id == StreamService.NOTIF_ID && it.tag == null &&
                            it.notification.channelId == StreamService.CHANNEL }) { "real original Serving frame unavailable" }
                        val pairGen = store.pairingGeneration
                        val admission = MovieStreamAdmission(server.handoffGate, server::armAwaitingFirstFetch)
                        val target = playerStreamTarget(checkNotNull(store.zephyrTarget())) { admission.admit() }
                        val wireId = admission.play({ !server.servedAny }) { StreamTarget.play(target, playUrl, subtitles) }
                        assertTrue("native play went through the pinned fixture peer", acceptedPlay.get())
                        assertEquals("episode is obtained from the native wire reply, not injected", episode, wireId)
                        // Real on-device read from the same StreamService, standing in for PC media fetch.
                        readRange(playUrl, fixtureBytes, 10)
                        assertTrue(server.servedAny)
                        withContext(Dispatchers.Main.immediate) {
                            StreamService.confirmIdentityHandoff(server, handoff, target, pairGen, wireId)
                        }
                        playUrl to checkNotNull(StreamService.currentNotificationGeneration())
                    } finally { StreamCoordinator.release(ctx, bound) }
                }
                fun single(): Notification? = nm.activeNotifications.singleOrNull()?.takeIf {
                    it.id == StreamService.NOTIF_ID && it.tag == null
                }?.notification
                fun controls(playing: Boolean): Notification? = single()?.takeIf {
                    it.contentView != null && ((it.flags and Notification.FLAG_ONGOING_EVENT) != 0) == playing
                }
                waitFor("production writer posts ongoing controls on one key") { controls(true) != null }
                pcState.set("paused")
                waitFor("same production hosted key contains a real Paused frame") { controls(false)?.deleteIntent != null }
                phase(Phase.SHADE_READY)
                device.executeShellCommand("wm dismiss-keyguard")
                assertTrue("stock SystemUI shade opens", device.openNotification())
                ShadeFixture.row(device, "Play", timeout = 5000, packageName = ctx.packageName)
                phase(Phase.SELECT_LEASE)
                val frame = checkNotNull(controls(false))
                val serial = frame.extras.getLong(serialKey)
                check(serial > 0)
                inst.runOnMainSync {
                    MediaControlsService.deleteDispositionForTest = { accepted ->
                        if (accepted) receipts.offer(PlaybackCardDismissal.dismissedThrough(ctx) to StreamService.currentNotificationGeneration())
                    }
                }
                PausedSystemUiDismissal.dismissHosted(inst, device, checkNotNull(frame.deleteIntent), 5000,
                    { phase(Phase.valueOf(it.name)) }) { receipts.isEmpty() }
                phase(Phase.RECEIPT)
                assertEquals("native SystemUI receipt names exactly the production frame", serial to generation,
                    receipts.poll(3, TimeUnit.SECONDS))
                phase(Phase.RECOVERY)
                waitFor("production writer restores the same Serving key after real dismissal") {
                    single()?.channelId == StreamService.CHANNEL && StreamService.currentNotificationGeneration() == generation
                }
                phase(Phase.RECEIPT)
                assertEquals(serial, PlaybackCardDismissal.dismissedThrough(ctx))
                phase(Phase.RECOVERY)
                readRange(url, fixtureBytes, 40)
                pcState.set("playing")
                waitFor("matching fresh Playing restores production controls") {
                    (controls(true)?.extras?.getLong(serialKey) ?: 0L) > serial &&
                        StreamService.currentNotificationGeneration() == generation && StreamService.serving
                }
                assertFalse("no second accepted dismissal", receipts.isNotEmpty())
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (primary == null) phase(Phase.CLEANUP)
            try {
                device.pressHome()
                inst.runOnMainSync { MediaControlsService.deleteDispositionForTest = null }
                ctx.stopService(bar)
                ctx.stopService(stream)
                try {
                    waitFor("production fixture services stop") { !StreamService.serving && !MediaControlsService.testServiceAlive }
                } finally {
                    try { ZephyrTestSeed.cleanup(ctx) } finally { pc.close(); fixture.delete() }
                }
            } catch (cleanup: Throwable) {
                val earlier = primary
                if (earlier == null) throw cleanup
                if (earlier !== cleanup) earlier.addSuppressed(cleanup)
            }
        }
    }

    private fun waitFor(label: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 11_000
        do {
            if (predicate()) return
            SystemClock.sleep(75)
        } while (SystemClock.elapsedRealtime() < end)
        assertTrue(label, predicate())
    }

    private fun readRange(url: String, fixture: ByteArray, start: Int) {
        val connection = URL(url).openConnection() as HttpsURLConnection
        val expected = StreamTls.pinHex()
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val actual = PinPolicy.hashSpki(checkNotNull(chain)[0].publicKey.encoded).joinToString("") { "%02x".format(it) }
                if (actual != expected) throw java.security.cert.CertificateException("synthetic stream key mismatch")
            }
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        try {
            connection.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }.socketFactory
            // The local fixture is authenticated by the exact app SPKI pin above.
            connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            connection.connectTimeout = 3000
            connection.readTimeout = 3000
            connection.setRequestProperty("Range", "bytes=$start-${start + 7}")
            assertEquals(206, connection.responseCode)
            assertArrayEquals(fixture.copyOfRange(start, start + 8), connection.inputStream.use { it.readBytes() })
        } finally { connection.disconnect() }
    }
}
