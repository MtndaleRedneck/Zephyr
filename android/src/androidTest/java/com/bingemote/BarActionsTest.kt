package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Test
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import androidx.test.uiautomator.UiSelector
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The five buttons shown in the real shade reach the paired helper and VLC. */
class BarActionsTest {
    @org.junit.After fun cleanSecurePairing() { ZephyrTestSeed.cleanup(InstrumentationRegistry.getInstrumentation().targetContext) }

    private class StubVlc {
        val requests = CopyOnWriteArrayList<String>()
        @Volatile var state = "playing"
        @Volatile var time = 30L
        @Volatile var volume = 128
        @Volatile var beforeStatusResponse: (() -> Unit)? = null
        private val running = AtomicBoolean(true)
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        fun start() {
            thread {
                while (running.get()) {
                    try {
                        val sock = server.accept()
                        thread {
                            try {
                                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                                val line = r.readLine() ?: ""
                                while (true) { val h = r.readLine() ?: break; if (h.isEmpty()) break }
                                val out = sock.getOutputStream()
                                val query = line.substringAfter('?', "")
                                if (line.contains("command=")) {
                                    // Mutate BEFORE recording: the test wakes on the recorded
                                    // request, so the state must already be applied. The request
                                    // line ends with " HTTP/1.1", so val= needs substringBefore(' ')
                                    // as well as '&' - without it toLongOrNull fails and the seek
                                    // silently never applies (the forward seek then reads the OLD
                                    // clock and lands 5s past the expected target).
                                    when {
                                        query.contains("pl_pause") -> state = if (state == "playing") "paused" else "playing"
                                        query.contains("pl_forceresume") -> state = "playing"
                                        query.contains("command=seek") -> java.net.URLDecoder.decode(query.substringAfter("val=", "").substringBefore('&').substringBefore(' '), "UTF-8").let { value -> if(value.endsWith("s")) time += value.dropLast(1).toLong() else time = value.toLong() }
                                        query.contains("command=volume") -> query.substringAfter("val=", "").substringBefore('&').substringBefore(' ').toIntOrNull()?.let { volume = it }
                                    }
                                    requests += query
                                }
                                val body = if (line.contains("playlist.json")) {
                                    """{"uri":"${HapticTickTest.StatusStub.STUB_ITEM_URI}","itemId":${HapticTickTest.StatusStub.STUB_ITEM_ID},"tapStamp":"${HapticTickTest.StatusStub.STUB_TAP_STAMP}"}"""
                                } else {
                                    val status = """{"time":$time,"length":3600,"volume":$volume,"state":"$state","currentplid":${HapticTickTest.StatusStub.STUB_ITEM_ID},"information":{"category":{"meta":{"filename":"demo.mkv"}}}}"""
                                    if (!line.contains("command=")) beforeStatusResponse?.invoke()
                                    status
                                }
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
                                out.flush(); sock.close()
                            } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        fun stop() { running.set(false); try { server.close() } catch (_: Exception) {} }
    }

    /** Pinned TLS fixture with just the three routes the shade exercises. */
    private class FixtureHelper(private val vlcPort: Int) {
        val accepted = CopyOnWriteArrayList<String>()
        private val server = AutoSetupCheckTest.HelperTls.context.serverSocketFactory
            .createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        fun start() = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.use { conn ->
                            val reader = conn.getInputStream().bufferedReader()
                            val route = reader.readLine().orEmpty().split(' ').getOrNull(1)
                            var length = 0
                            while (true) {
                                val header = reader.readLine().orEmpty()
                                if (header.isEmpty()) break
                                if (header.startsWith("Content-Length:", true)) {
                                    length = header.substringAfter(':').trim().toIntOrNull() ?: 0
                                }
                            }
                            val body = CharArray(length)
                            var read = 0
                            while (read < length) {
                                val n = reader.read(body, read, length - read)
                                if (n < 0) break
                                read += n
                            }
                            val json = String(body, 0, read)
                            val out = conn.getOutputStream()
                            fun reject(code: Int) {
                                out.write("HTTP/1.1 $code Fixture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            }
                            when (route) {
                                "/vlc/relay" -> VlcRelayForward.forwardStreaming(vlcPort, null, json, out)
                                "/vlc/item-control" -> {
                                    val request = JSONObject(json)
                                    val command = request.optString("query")
                                    val intent = request.optString("pauseIntent")
                                    val expectedIntent = if (command == "command=pl_pause") intent in setOf("pause", "resume") else intent.isEmpty()
                                    if (request.optString("tapStamp") != HapticTickTest.StatusStub.STUB_TAP_STAMP || !expectedIntent) {
                                        reject(409)
                                    } else {
                                        accepted += command
                                        VlcRelayForward.forwardStreaming(vlcPort, null, json, out)
                                    }
                                }
                                "/volume/get" -> reject(503) // drive the same protected raw VLC-volume fallback
                                else -> reject(404)
                            }
                        }
                    }
                }
            }
        }

        fun stop() = server.close()
    }

    private fun waitFor(what: String, timeoutMs: Long, cond: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (cond()) return
            Thread.sleep(50)
        }
        assertTrue("timeout waiting for: $what", cond())
    }

    @Test
    fun buttonsReachStubPcAndCardFollowsState() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val device = UiDevice.getInstance(inst)
        if (Build.VERSION.SDK_INT >= 33) {
            inst.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        assertTrue("notification shade needs permission", MediaControls.allowed(ctx))
        val stub = StubVlc()
        // Keep the original raw VLC volume-fallback assertion while making the control and
        // status paths genuinely reachable through a pinned, item-aware helper.
        val helper = FixtureHelper(stub.port)
        val service = Intent(ctx, MediaControlsService::class.java)
        val releasePoll = CountDownLatch(1)
        fun screenshot(name: String) {
            if (InstrumentationRegistry.getArguments().getString("allowCaptures") == "false") return
            ctx.getExternalFilesDir(null)?.let { device.takeScreenshot(java.io.File(it, name)) }
        }
        try {
            stub.start()
            helper.start()
            HapticTickTest.seedPrefs(ctx, false, stub.port)
            HapticTickTest.pairWithHelper(Store(ctx), helper.port, "x")
            // This standalone runner starts from the launcher, not MainActivity.
            MediaControlsService.testVisibleDiscovery = true
            assertTrue("controls service start", ctx.startService(service) != null)
            val nm = ctx.getSystemService(NotificationManager::class.java)
            fun bar() = nm.activeNotifications.firstOrNull { it.id == 101 }?.notification
            fun hasLabel(title: String): Boolean {
                device.openNotification()
                return device.findObject(UiSelector().description(title)).waitForExists(5000)
            }
            fun fire(title: String) {
                device.openNotification()
                val button = device.wait(Until.findObject(By.desc(title).enabled(true).clickable(true)), 10000)
                    ?: throw AssertionError("no enabled, clickable custom-row button: $title")
                val bounds = button.visibleBounds
                val x = bounds.centerX()
                val y = bounds.centerY()
                assertTrue("button has no on-screen tap target: $title", !bounds.isEmpty &&
                    x in 0 until device.displayWidth && y in 0 until device.displayHeight)
                // UiObject.click waits for an accessibility content/selection event. A seek
                // can succeed without changing this notification. Inject one real tap, then
                // use the existing stamped wire receipt (not a shade refresh) to prove it.
                assertTrue("could not inject the shade tap: $title", device.click(x, y))
            }
            fun atHelper(query: String) = helper.accepted.count { it == query }
            fun atVlc(query: String) = stub.requests.count { it.substringBefore(' ') == query }
            waitFor("custom notification row", 20000) { bar()?.contentView != null }
            assertFalse("no media token", checkNotNull(bar()).extras.containsKey("android.mediaSession"))
            for (label in listOf("Back 5 seconds", "Volume down", "Pause", "Volume up", "Forward 5 seconds")) {
                assertTrue("missing visible button: $label", hasLabel(label))
            }
            // Prove the tap is accepted while a real status reply is still held, separately
            // from enforcing the original 1600 ms latency budget.
            val pollHeld = CountDownLatch(1)
            val pollDone = CountDownLatch(1)
            val holdOnce = AtomicBoolean(true)
            device.openNotification()
            val pause = device.findObject(UiSelector().description("Pause"))
            assertTrue("no visible Pause button", pause.waitForExists(10000))
            stub.beforeStatusResponse = {
                if (holdOnce.compareAndSet(true, false)) {
                    pollHeld.countDown()
                    try { releasePoll.await(2500, TimeUnit.MILLISECONDS) } finally { pollDone.countDown() }
                }
            }
            val playCommand = "command=pl_pause"
            try {
                assertTrue("did not observe the delayed status reply", pollHeld.await(10, TimeUnit.SECONDS))
                val start = SystemClock.elapsedRealtime()
                assertTrue("could not click Pause", pause.click())
                waitFor("stamped Pause reached helper and VLC during the held reply", 1600) {
                    atHelper(playCommand) == 1 && atVlc(playCommand) == 1
                }
                val latency = SystemClock.elapsedRealtime() - start
                assertTrue("tap exceeded the 1600 ms budget: ${latency}ms", latency < 1600)
                assertEquals("status reply completed before command receipt", 1L, pollDone.count)
                println("BAR_LATENCY_MS=$latency")
            } finally {
                releasePoll.countDown()
                stub.beforeStatusResponse = null
            }
            waitFor("label flips to Play", 15000) { hasLabel("Play") }
            fire("Play")
            waitFor("second stamped toggle reaches helper and VLC", 10000) {
                atHelper(playCommand) == 2 && atVlc(playCommand) == 2
            }
            waitFor("label flips to Pause", 15000) { hasLabel("Pause") }
            val back = "command=seek&val=-5s"
            fire("Back 5 seconds")
            waitFor("stamped seek back reaches helper and VLC", 10000) { atHelper(back) == 1 && atVlc(back) == 1 }
            val forward = "command=seek&val=%2B5s"
            fire("Forward 5 seconds")
            waitFor("stamped seek forward reaches helper and VLC", 10000) { atHelper(forward) == 1 && atVlc(forward) == 1 }
            fire("Volume down")
            waitFor("VLC fallback volume down", 10000) { atVlc("command=volume&val=115") == 1 }
            assertEquals(115, stub.volume)
            fire("Volume up")
            waitFor("VLC fallback volume up", 10000) { atVlc("command=volume&val=128") == 1 }
            assertEquals(128, stub.volume)
            screenshot("compact-bar.png")
            device.pressHome()
            Thread.sleep(500)
            screenshot("status-bar-icon.png")
            assertFalse("row must not create a media token", checkNotNull(bar()).extras.containsKey("android.mediaSession"))
        } finally {
            releasePoll.countDown()
            MediaControlsService.testVisibleDiscovery = false
            ctx.stopService(service)
            helper.stop()
            stub.stop()
        }
    }
}
