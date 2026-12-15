package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class SubtitleClientTest {
    @org.junit.After fun cleanSecurePairing() { ZephyrTestSeed.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }
    @get:Rule val failureDump = FailureDumpRule()

    @org.junit.Before fun isolateFromForegroundPolling() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressHome()
        ctx.stopService(android.content.Intent(ctx,MediaControlsService::class.java))
        Thread.sleep(300)
    }
    private suspend fun awaitCondition(timeoutMs:Long=20000, predicate:()->Boolean) {
        val end=System.currentTimeMillis()+timeoutMs
        while(System.currentTimeMillis()<end){if(predicate())return;delay(50)}
        assertTrue("condition not reached within $timeoutMs ms",predicate())
    }

    private class Stub : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val server = TlsFakePlayer.sslContext.serverSocketFactory.createServerSocket(0)   // the helper is HTTPS-only
        val port = server.localPort
        @Volatile var oldPc = false
        @Volatile var errorCode = 0
        @Volatile var unknown = false
        @Volatile var failLoadOnly = false
        @Volatile var emptyMedia = false
        @Volatile var unavailableList = false
        @Volatile var responseBytes = 0
        @Volatile var delayMs = 0L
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
                    while (n < len) { val k = reader.read(body, n, len-n); if (k < 0) break; n += k }
                    val bodyText = String(body, 0, n)
                    requests.add(line + "\n" + headers.joinToString("\n") + "\n" + bodyText)
                    val json = if (failLoadOnly && line.contains("/subtitles/load")) """{"unknown":true,"error":"uncertain"}""" else if (unavailableList && line.contains("/subtitles/list")) """{"mediaId":"opaque-movie","files":[],"unavailable":true}""" else if (emptyMedia && line.contains("/subtitles/list")) """{"mediaId":"","files":[]}""" else if (errorCode > 0) """{"error":"fixture rejection","unknown":$unknown}""" else if (line.contains("/subtitles/list")) """{"mediaId":"opaque-movie","files":[{"id":"opaque-file","name":"Movie.en.srt","trackIds":[]}]}""" else if (line.contains("/subtitles/media")) """{"mediaId":"opaque-movie"}""" else if (line.contains("/vlc/relay") && bodyText.contains("playlist.json")) """{"uri":"${HapticTickTest.StatusStub.STUB_ITEM_URI}","itemId":${HapticTickTest.StatusStub.STUB_ITEM_ID},"tapStamp":"${HapticTickTest.StatusStub.STUB_TAP_STAMP}"}""" else if (line.contains("/vlc/relay")) """{"time":30,"length":3600,"volume":128,"state":"playing","currentplid":${HapticTickTest.StatusStub.STUB_ITEM_ID},"information":{"category":{"meta":{"filename":"demo.mkv"}}}}""" else """{"ok":true}"""
                    val code = if (failLoadOnly && line.contains("/subtitles/load")) "503 Fixture" else if (oldPc) "404 Not Found" else if (errorCode > 0) "$errorCode Fixture" else "200 OK"
                    if (delayMs > 0) Thread.sleep(delayMs)
                    val bytes = if (responseBytes > 0) ByteArray(responseBytes) { 32 } else json.toByteArray()
                    sock.getOutputStream().write("HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()+bytes)
                }
            } catch (_: Exception) { }
        } }
        override fun close() { running = false; server.close() }
    }
    @Test fun listIsReadOnlyAndLoadSendsOpaqueIdsWithPairingToken() {
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            val listing = HelperClient.subtitleFiles("127.0.0.1", stub.port, ZephyrTestSeed.HELPER_TOKEN)
            assertEquals("Movie.en.srt", listing.files.single().name)
            assertEquals(1, stub.requests.size)
            assertTrue(stub.requests.single().startsWith("GET /subtitles/list"))
            assertTrue(stub.requests.single().contains("X-Zephyr-VLC-Remote-Token: ${ZephyrTestSeed.HELPER_TOKEN}", true))
            assertTrue(HelperClient.loadSubtitle("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN,listing.mediaId,listing.files.single().id))
            val request = stub.requests.last()
            assertTrue(request.startsWith("POST /subtitles/load"))
            assertTrue(request.contains("opaque-movie")); assertTrue(request.contains("opaque-file"))
            assertFalse(request.contains("Movie.en.srt"))
        }
    }
    @Test fun oldPcFailureHidesFolderQuietlyAndKeepsExistingLoadedTracks() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.oldPc = true
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote = RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main) { remote.debugSeedStatus();remote.refreshSubtitleFiles() }
                // The request must actually have happened before we assert the quiet outcome.
                repeat(100) { if (stub.requests.isNotEmpty()) return@repeat; delay(30) }
                assertTrue("subtitle list was never requested", stub.requests.isNotEmpty())
                awaitCondition(8000) { !remote.subtitleFilesLoading }
                // An older PC app hides folder subtitles silently -
                // no error line, no Retry. This is the CONNECTED older-PC case: the
                // VLC link is fine, so its status and embedded tracks stay; only the
                // folder section hides. (Fully disconnected is a UI concern covered
                // by SubtitleSheetTest: the sheet then shows only Off, no stale tracks.)
                assertNull(remote.subtitleFileError)
                assertNull(remote.subtitleFolder)
                assertNotNull("loaded status must survive old PC",remote.status)
            } finally { scope.cancel() }
        }
    }
    @Test fun unavailableMessageClearsOnNextQuietFailure() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.unavailableList = true
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote = RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main) { remote.debugSeedStatus();remote.refreshSubtitleFiles() }
                repeat(100) { if (stub.requests.isNotEmpty()) return@repeat; delay(30) }
                assertTrue("subtitle list was never requested", stub.requests.isNotEmpty())
                awaitCondition(8000) { !remote.subtitleFilesLoading }
                // The helper's own unavailable answer sets the message (sheet shows it + Retry).
                assertEquals("Can't check subtitle files right now.", remote.subtitleFileError)
                // A later quiet check that fails quietly (older PC 404) must clear the leftover.
                stub.oldPc = true; stub.unavailableList = false
                val listCallsBefore = stub.requests.count { it.startsWith("GET /subtitles/list") }
                withContext(Dispatchers.Main) { remote.refreshSubtitleFiles(quiet = true) }
                // A quiet refresh never raises the loading flag - that is its point (no
                // spinner). Wait for the request to actually reach the stub, then for the
                // state write to land, instead of watching a spinner that never shows.
                awaitCondition(8000) { stub.requests.count { it.startsWith("GET /subtitles/list") } > listCallsBefore }
                awaitCondition(8000) { remote.subtitleFileError == null }
                assertNull(remote.subtitleFileError)
                assertNull(remote.subtitleFolder)
            } finally { scope.cancel() }
        }
    }
    @Test fun answeringPcFailureShowsListErrorAndClearsFolder() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.errorCode = 503
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote = RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main) { remote.debugSeedStatus();remote.refreshSubtitleFiles() }
                repeat(100) { if (stub.requests.isNotEmpty()) return@repeat; delay(30) }
                assertTrue("subtitle list was never requested", stub.requests.isNotEmpty())
                awaitCondition(8000) { !remote.subtitleFilesLoading }
                // An ANSWERING helper whose subtitle
                // check fails keeps an honest message (the sheet renders it with
                // Retry); only gone/older/unpaired PCs stay quiet.
                assertEquals("Can't check subtitle files right now.", remote.subtitleFileError)
                assertNull(remote.subtitleFolder)
            } finally { scope.cancel() }
        }
    }
    @Test fun selectFallsBackOnlyForExplicit404() {
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.oldPc = true
            assertFalse(HelperClient.selectSubtitle("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN,-1))
            stub.oldPc = false
            assertTrue(HelperClient.selectSubtitle("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN,-1))
        }
    }
    @Test fun oversizedSubtitleResponseIsRejected() {
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.responseBytes = 524289
            try { HelperClient.subtitleFiles("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN); fail("oversize accepted") }
            catch (_: HelperClient.Unreachable) { }
        }
    }

    @Test fun delayedSelectAndErrorNeverMasqueradeAs404Fallback() {
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.delayMs = 2300
            val start=System.nanoTime()
            assertTrue(HelperClient.selectSubtitle("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN,-1))
            assertTrue((System.nanoTime()-start)/1_000_000 >= 2000)
        }
        ServerSocket(0).use { absent ->
            val port=absent.localPort;absent.close()
            ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", port)   // paired, but nothing listens
            try { HelperClient.selectSubtitle("127.0.0.1",port,ZephyrTestSeed.HELPER_TOKEN,-1);fail("unreachable accepted") }
            catch (_: Exception) { }
        }
    }

    @Test fun quietRefreshCoalescesSlowListingInsteadOfStarvingIt() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.delayMs=3000
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote=RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()}
                // Wall-clock delay(2000) here raced the emulator main dispatcher: when
                // the first listing had not reached the stub yet, the quiet refresh
                // started a second request (run 45355708507). Wait for the request to
                // actually arrive; the 3s server delay keeps it in flight, so the
                // quiet refresh must coalesce deterministically.
                awaitCondition(8000){stub.requests.isNotEmpty()}
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles(quiet=true)}
                awaitCondition(8000){remote.subtitleFolder!=null || remote.subtitleFileError!=null}
                assertEquals("listing error=${remote.subtitleFileError}; requests=${stub.requests}","opaque-movie",remote.subtitleFolder?.mediaId)
                assertEquals(1,stub.requests.size)
                assertFalse(remote.subtitleFilesLoading)
            } finally {scope.cancel()}
        }
    }

    @Test fun pendingSubtitleChoicesCoalesceToLatestOff() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(ctx.filesDir,"subtitle-operations.json").delete()
        Stub().use { stub ->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote=RemoteState(ctx,store,scope)
                // Establish the verified item and its tap stamp before the first listing;
                // the first real identity can clear a listing fetched before it.
                withContext(Dispatchers.Main){remote.pollOnce()}
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()}
                awaitCondition(){remote.subtitleFolder!=null}
                stub.delayMs=2800
                withContext(Dispatchers.Main){remote.pickSubtitle(1)}
                awaitCondition(){stub.requests.any{it.startsWith("POST /subtitles/select")}}
                withContext(Dispatchers.Main){remote.pickSubtitle(2);remote.pickSubtitle(3);remote.pickSubtitle(-1)}
                awaitCondition(){!remote.subtitleFilesLoading && remote.pickedSubtitle == -1}
                val selects=stub.requests.filter{it.startsWith("POST /subtitles/select")}
                assertEquals(2,selects.size)
                assertTrue(selects.last().contains("\"trackId\":-1"))
                assertEquals(-1,remote.pickedSubtitle)
                assertFalse(remote.subtitleFilesLoading)
            } finally {scope.cancel()}
        }
    }

    @Test fun typedSubtitleRejectionDistinguishesPostMutationUnknown() {
        Stub().use {stub->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            stub.errorCode=409
            try{HelperClient.loadSubtitle("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN,"movie","file");fail("rejection accepted")}
            catch (_:HelperClient.SubtitleRejected){}
            stub.unknown=true
            try{HelperClient.loadSubtitle("127.0.0.1",stub.port,ZephyrTestSeed.HELPER_TOKEN,"movie","file");fail("unknown accepted")}
            catch (_:HelperClient.Unreachable){}
        }
    }

    @Test fun supersededLoadUnknownSurvivesLaterOffAndEmptyList() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(ctx.filesDir,"subtitle-operations.json").delete()
        Stub().use {stub->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); ZephyrTestSeed.seedHelper(store, "127.0.0.1", stub.port)
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote=RemoteState(ctx,store,scope)
                // Order matters twice over. (1) The verified status must be in BEFORE the folder
                // refresh: the redesign wipes a just-landed folder when a poll first establishes
                // the media identity ("a new video clears the remembered subtitle pick",
                // RemoteState.kt:514-525), so refreshing before the first poll loses the listing
                // to the poll, every time. (2) The redesign discards a folder listing whose
                // captured pairing generation is bumped mid-flight, and RemoteState init
                // publishes the pairing tuple async (PairingPublication.version++ on every
                // publication): refresh only after the generation holds steady across two reads.
                withContext(Dispatchers.Main){remote.pollOnce()}
                val quietBy=System.currentTimeMillis()+8000
                while(System.currentTimeMillis()<quietBy){
                    val g0=withContext(Dispatchers.Main){store.pairingGeneration}
                    delay(300)
                    val g1=withContext(Dispatchers.Main){store.pairingGeneration}
                    if(g0==g1) break
                }
                val folderBy=System.currentTimeMillis()+8000
                while(remote.subtitleFolder==null && System.currentTimeMillis()<folderBy){withContext(Dispatchers.Main){remote.refreshSubtitleFiles()};delay(200)}
                if(remote.subtitleFolder==null){
                    // The refresh drops silently (swallowed fetch errors land as folder=null,error=null),
                    // so say exactly which leg lost: no pairing record, the direct fetch failing, or the
                    // refresh discarding a listing the same fetch returns fine.
                    val rec=withContext(Dispatchers.Main){store.folderPickerRecord()?.first}
                    val direct=try{
                        if(rec==null) "no-picker-record"
                        else readVlcSubtitleFolder(rec).let{"folder=${it.folder!=null} error=${it.error}"}
                    }catch(e:Exception){"threw ${e.javaClass.simpleName}: ${e.message?.take(100)}"}
                    fail("subtitle folder never landed: source=${store.selectedSource} pickerRecord=${rec!=null} directFetch=[$direct] fileError=${remote.subtitleFileError} pairingGen=${store.pairingGeneration} warningKey=${subtitleWarningKeyFor(store.helperToken).take(8)} helperTokenBlank=${store.helperToken.isBlank()}")
                }
                stub.delayMs=700;stub.failLoadOnly=true
                withContext(Dispatchers.Main){remote.loadSubtitleFile(remote.subtitleFolder!!.files.single())}
                delay(200)
                withContext(Dispatchers.Main){remote.pickSubtitle(-1)}
                delay(3000)
                assertTrue(remote.subtitleOutcomeUnknown)
                assertNotNull(remote.subtitleFileError)
                assertNotEquals(-1,remote.pickedSubtitle)
                stub.delayMs=0;stub.emptyMedia=true
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()};delay(300)
                assertTrue("stopped/empty identity must not clear uncertainty",remote.subtitleOutcomeUnknown)
                stub.emptyMedia=false
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()};delay(300)
                assertTrue("same media resume must not clear uncertainty",remote.subtitleOutcomeUnknown)
                store.host="127.0.0.2" // same paired token, rediscovered address
                val recreated=withContext(Dispatchers.Main){RemoteState(ctx,store,scope)}
                delay(300)
                assertTrue("recreation must preserve uncertainty",recreated.subtitleOutcomeUnknown)
                assertNotNull(recreated.subtitleFileError)
            } finally {scope.cancel()}
        }
    }

    @Test fun preDispatchMarkerSurvivesRecreationDuringSlowMutation() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(ctx.filesDir,"subtitle-operations.json").delete()
        Stub().use{stub->
        ZephyrTestSeed.seedHelper(Store(InstrumentationRegistry.getInstrumentation().targetContext), "127.0.0.1", stub.port)
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val lifecycleToken="c3".repeat(32); val repairedToken="d4".repeat(32)
            val store=Store(ctx); ZephyrTestSeed.seedHelper(store,"127.0.0.1",stub.port,token=lifecycleToken)
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try{
                val remote=RemoteState(ctx,store,scope)
                // Order matters twice over. (1) The verified status must be in BEFORE the folder
                // refresh: the redesign wipes a just-landed folder when a poll first establishes
                // the media identity ("a new video clears the remembered subtitle pick",
                // RemoteState.kt:514-525), so refreshing before the first poll loses the listing
                // to the poll, every time. (2) The redesign discards a folder listing whose
                // captured pairing generation is bumped mid-flight, and RemoteState init
                // publishes the pairing tuple async (PairingPublication.version++ on every
                // publication): refresh only after the generation holds steady across two reads.
                withContext(Dispatchers.Main){remote.pollOnce()}
                val quietBy=System.currentTimeMillis()+8000
                while(System.currentTimeMillis()<quietBy){
                    val g0=withContext(Dispatchers.Main){store.pairingGeneration}
                    delay(300)
                    val g1=withContext(Dispatchers.Main){store.pairingGeneration}
                    if(g0==g1) break
                }
                val folderBy=System.currentTimeMillis()+8000
                while(remote.subtitleFolder==null && System.currentTimeMillis()<folderBy){withContext(Dispatchers.Main){remote.refreshSubtitleFiles()};delay(200)}
                if(remote.subtitleFolder==null){
                    // The refresh drops silently (swallowed fetch errors land as folder=null,error=null),
                    // so say exactly which leg lost: no pairing record, the direct fetch failing, or the
                    // refresh discarding a listing the same fetch returns fine.
                    val rec=withContext(Dispatchers.Main){store.folderPickerRecord()?.first}
                    val direct=try{
                        if(rec==null) "no-picker-record"
                        else readVlcSubtitleFolder(rec).let{"folder=${it.folder!=null} error=${it.error}"}
                    }catch(e:Exception){"threw ${e.javaClass.simpleName}: ${e.message?.take(100)}"}
                    fail("subtitle folder never landed: source=${store.selectedSource} pickerRecord=${rec!=null} directFetch=[$direct] fileError=${remote.subtitleFileError} pairingGen=${store.pairingGeneration} warningKey=${subtitleWarningKeyFor(store.helperToken).take(8)} helperTokenBlank=${store.helperToken.isBlank()}")
                }
                stub.delayMs=2500
                withContext(Dispatchers.Main){remote.loadSubtitleFile(remote.subtitleFolder!!.files.single())}
                delay(300)
                val recreated=withContext(Dispatchers.Main){RemoteState(ctx,store,scope)}
                delay(300)
                assertTrue("in-flight marker must exist before response",recreated.subtitleOutcomeUnknown)
                ZephyrTestSeed.seedHelper(store,"127.0.0.1",stub.port,token=repairedToken)
                val repaired=withContext(Dispatchers.Main){RemoteState(ctx,store,scope)}
                delay(300)
                assertFalse("different pair token must not inherit warning",repaired.subtitleOutcomeUnknown)
                delay(3000)
                ZephyrTestSeed.seedHelper(store,"127.0.0.1",stub.port,token=lifecycleToken)
                withContext(Dispatchers.Main){recreated.refreshSubtitleFiles(quiet=true)}
                delay(300)
                assertFalse("completed request reconciles reconstructed state",recreated.subtitleOutcomeUnknown)
            }finally{scope.cancel()}
        }
    }

}
