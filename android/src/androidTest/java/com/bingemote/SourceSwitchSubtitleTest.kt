package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Helper-only subtitle work must not run, or survive, when Zephyr Player is the selected source. */
class SourceSwitchSubtitleTest {
    @org.junit.After fun cleanSecurePairing() { ZephyrTestSeed.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }
    private class Stub : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val receivedLoadStamps = CopyOnWriteArrayList<String>()
        private val server = TlsFakePlayer.sslContext.serverSocketFactory.createServerSocket(0)
        val port = server.localPort
        @Volatile var listDelayMs = 0L
        @Volatile var loadDelayMs = 0L
        @Volatile var running = true
        init { thread(isDaemon = true) {
            while (running) try {
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val line = reader.readLine() ?: ""
                    val headers = mutableListOf<String>()
                    while (true) { val h = reader.readLine() ?: break; if (h.isEmpty()) break; headers.add(h) }
                    val len = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val body = CharArray(len); var n = 0
                    while (n < len) { val k = reader.read(body, n, len - n); if (k < 0) break; n += k }
                    requests.add(line)
                    val requestBody = String(body, 0, n)
                    val isLoad = line.contains("/subtitles/load")
                    if (isLoad) {
                        receivedLoadStamps += JSONObject(requestBody).optString("tapStamp")
                        Thread.sleep(loadDelayMs)
                    } else if (line.contains("/subtitles/list")) {
                        Thread.sleep(listDelayMs)
                    }
                    val json = when {
                        line.contains("/vlc/relay") && requestBody.contains("playlist.json") ->
                            """{"uri":"${HapticTickTest.StatusStub.STUB_ITEM_URI}","itemId":${HapticTickTest.StatusStub.STUB_ITEM_ID},"tapStamp":"${HapticTickTest.StatusStub.STUB_TAP_STAMP}"}"""
                        line.contains("/vlc/relay") ->
                            """{"time":30,"length":3600,"volume":128,"state":"playing","currentplid":${HapticTickTest.StatusStub.STUB_ITEM_ID},"information":{"category":{"meta":{"filename":"demo.mkv"}}}}"""
                        isLoad -> """{"ok":true}"""
                        else -> """{"mediaId":"opaque-movie","files":[{"id":"opaque-file","name":"Movie.en.srt"}],"unavailable":false}"""
                    }
                    val bytes = json.toByteArray()
                    sock.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes)
                }
            } catch (_: Exception) { }
        } }
        fun count(path: String) = requests.count { it.contains(path) }
        override fun close() { running = false; server.close() }
    }

    private suspend fun await(ms: Long = 10000, what: String = "condition not reached", p: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (p()) return; delay(40) }
        assertTrue(what, p())
    }

    private fun setup(stub: Stub, source: Source): Triple<Store, RemoteState, CoroutineScope> {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        HapticTickTest.seedPrefs(ctx, false, stub.port)
        val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
        store.selectedSource = source
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        return Triple(store, RemoteState(ctx, store, scope), scope)
    }

    @Test fun refreshAndLoadDoNothingWhilePlayerIsSelected() = runBlocking {
        Stub().use { stub ->
            val (store, remote, scope) = setup(stub, Source.ZEPHYR)
            try {
                withContext(Dispatchers.Main) { remote.refreshSubtitleFiles() }
                withContext(Dispatchers.Main) { remote.loadSubtitleFile(HelperClient.SubtitleFile("opaque-file", "Movie.en.srt")) }
                delay(1200)
                assertEquals("helper subtitle traffic while Player selected", 0, stub.count("/subtitles"))
                // Control: the same call does reach the helper once VLC is the selected source.
                store.selectedSource = Source.VLC
                withContext(Dispatchers.Main) { remote.refreshSubtitleFiles() }
                await { stub.count("/subtitles/list") == 1 }
            } finally { scope.cancel() }
        }
    }

    @Test fun switchDropsQueuedFileLoadAndClearsFolder() = runBlocking {
        Stub().use { stub ->
            val (store, remote, scope) = setup(stub, Source.VLC)
            try {
                // A real item stamp and the listing must come from the same stable pairing.
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                var itemReady = false
                while (!itemReady && android.os.SystemClock.elapsedRealtime() < deadline) {
                    val generation = store.pairingGeneration
                    withContext(Dispatchers.Main) { remote.pollOnce() }
                    itemReady = remote.status?.tapStamp == HapticTickTest.StatusStub.STUB_TAP_STAMP &&
                        generation == store.pairingGeneration
                    if (!itemReady) delay(50)
                }
                assertTrue("paired VLC fixture did not produce a verified item", itemReady)
                withContext(Dispatchers.Main) { remote.refreshSubtitleFiles() }
                await(what = "verified VLC subtitle folder did not arrive") { remote.subtitleFolder != null }
                val file = remote.subtitleFolder!!.files.single()
                stub.loadDelayMs = 2000
                withContext(Dispatchers.Main) { remote.loadSubtitleFile(file) }
                await(what = "stamped first load did not reach the helper") { stub.receivedLoadStamps.isNotEmpty() }
                assertEquals(listOf(HapticTickTest.StatusStub.STUB_TAP_STAMP), stub.receivedLoadStamps.toList())
                assertEquals(1, stub.count("/subtitles/load")) // first load is now in flight at the helper
                withContext(Dispatchers.Main) { remote.loadSubtitleFile(file) } // queued behind it on the same lane
                withContext(Dispatchers.Main) { remote.selectSource(Source.ZEPHYR) }
                assertNull("folder survived the switch", remote.subtitleFolder)
                delay(4500) // the in-flight load finishes; the queued one must be dropped
                assertEquals("queued helper load ran after switching to Player", 1, stub.count("/subtitles/load"))
                assertNull(remote.subtitleFolder)
            } finally { scope.cancel() }
        }
    }

    @Test fun switchDuringListRefreshDiscardsLateAnswer() = runBlocking {
        Stub().use { stub ->
            val (store, remote, scope) = setup(stub, Source.VLC)
            try {
                stub.listDelayMs = 1500
                withContext(Dispatchers.Main) { remote.refreshSubtitleFiles() }
                await { stub.count("/subtitles/list") == 1 }
                withContext(Dispatchers.Main) { remote.selectSource(Source.ZEPHYR) }
                delay(3000)
                assertNull("late list answer landed after the switch", remote.subtitleFolder)
            } finally { scope.cancel() }
        }
    }
}
