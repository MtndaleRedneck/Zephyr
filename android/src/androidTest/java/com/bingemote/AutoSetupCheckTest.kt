package com.bingemote

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * The step-3 automatic check driven for real: AutoSetupCheck runs the production
 * HelperClient / Vlc / VlcAuthRepair code over actual HTTP against fake PC and VLC
 * servers on localhost. No demo states, no assigned UI state - the same calls the
 * setup screen's LaunchedEffect makes.
 */
class AutoSetupCheckTest {
    @org.junit.After fun cleanSecurePairing() { ZephyrTestSeed.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }

    /** Minimal threaded HTTP fake: the handler maps (method, path, authorization, body) to (code, body). */
    private class FakeServer(private val tls: Boolean = false, private val handler: (String, String, String?, String) -> Pair<Int, String>) {
        /** tls = the PC helper (HTTPS-only, paired by the fake key); VLC stays plain HTTP on loopback. */
        private val socket = if (tls) TlsFakePlayer.sslContext.serverSocketFactory.createServerSocket(0) else ServerSocket(0)
        val port: Int = socket.localPort
        @Volatile private var stopped = false
        private val thread = Thread {
            while (!stopped) {
                val s = try { socket.accept() } catch (e: Exception) { break }
                Thread {
                    try {
                        s.soTimeout = 5000
                        val r = BufferedReader(InputStreamReader(s.getInputStream()))
                        val parts = (r.readLine() ?: "").split(" ")
                        var auth: String? = null
                        var length = 0
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", ignoreCase = true)) auth = line.substringAfter(':').trim()
                            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                        }
                        val chars = CharArray(length)
                        if (length > 0) r.read(chars)
                        val (code, body) = handler(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "" }, auth, String(chars))
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        s.getOutputStream().apply {
                            write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                            flush()
                        }
                        s.close()
                    } catch (e: Exception) {
                        try { s.close() } catch (_: Exception) {}
                    }
                }.start()
            }
        }

        fun start(): FakeServer { thread.start(); return this }
        fun stop() { stopped = true; try { socket.close() } catch (_: Exception) {} }
    }

    private fun freshStore(): Store {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE).edit().clear().commit()
        return Store(ctx)
    }

    /** VLC's status endpoint behind a fixed password; 401 for anything else. */
    private fun vlcServer(password: String, hits: AtomicInteger? = null): FakeServer =
        FakeServer { _, path, auth, _ ->
            hits?.incrementAndGet()
            val expected = android.util.Base64.encodeToString(":$password".toByteArray(), android.util.Base64.NO_WRAP)
            if (path.startsWith("/requests/status.json") && auth == "Basic $expected") 200 to "{}"
            else 401 to "{}"
        }.start()

    private fun helperServer(configured: Boolean, pending: Boolean, adoptPassword: String? = null, adoptCalls: AtomicInteger? = null, relayTarget: Int? = null, relayPassword: String? = null, vlcAuth: String? = null, adoptError: Int = 410): FakeServer =
        FakeServer(tls = true) { _, path, _, body ->
            when {
                path == "/vlc/setup-status" -> 200 to ("{\"configured\":$configured,\"pending\":$pending" + (if (vlcAuth != null) ",\"vlcAuth\":\"$vlcAuth\"" else "") + "}")
                // The real helper relays the phone's VLC requests to loopback VLC with the PC's current password.
                path == "/vlc/relay" && relayTarget != null -> VlcRelayForward.forward(relayTarget, relayPassword, body)
                path == "/vlc/adopt" && adoptPassword != null && !body.contains("\"ack\":true") -> {
                    adoptCalls?.incrementAndGet()
                    200 to """{"password":"$adoptPassword"}"""
                }
                path == "/vlc/adopt" && adoptPassword != null -> 200 to """{"ok":true}"""
                path == "/vlc/adopt" -> adoptError to """{"error":"adopt refused"}"""
                else -> 404 to "{}"
            }
        }.start()

    /** Pair through the real secure save path (fixture shape): the store learns the helper
     *  endpoint exactly as a real pairing commit leaves it. A null vlcPassword is the
     *  blank-copy case (the pair reply carried no password). */
    private fun pairWithHelper(store: Store, helperPort: Int, vlcPassword: String?) {
        store.host = "127.0.0.1"; store.helperPort = helperPort
        ZephyrTestSeed.seedHelper(store, "127.0.0.1", helperPort, vlcPassword ?: "")
    }

    @Test
    fun stalePhonePasswordWithSpentGrantIsIncomplete() {
        // The PC's copy is the same superseded password the phone holds, VLC has the
        // current one (relay 401 -> 422 -> the one allowed heal), and the one-shot adopt grant
        // is already spent (410) - the heal can NEVER fix it. A spent grant is "setup
        // didn't finish" (INCOMPLETE), never "try again in a moment" - a retry claim
        // would loop forever against a dead grant.
        val store = freshStore()
        val vlc = vlcServer("new-pw")
        val helper = helperServer(configured = true, pending = false, adoptPassword = null, relayTarget = vlc.port, relayPassword = "old-pw")
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "old-pw")
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun stalePhoneCopyIsHarmlessWhenPcRelays() {
        // Relay world: the probe runs with the PC's current password, never the phone's stored
        // copy - a stale copy on the phone breaks nothing and triggers no adoption fetch.
        // (The adopt-heal still covers the PC's copy being refused and the blank-copy backfill;
        // see refusedWithSpentGrantIsIncomplete and noPasswordAtPairFinishHealsThroughAdopt.)
        val store = freshStore()
        val adoptCalls = AtomicInteger(0)
        val vlc = vlcServer("pw-2") // VLC only takes the PC's current password
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-2", adoptCalls = adoptCalls, relayTarget = vlc.port, relayPassword = "pw-2")
        // The instrumented run points Vlc.transport at the stored password directly (StubVlcTransportListener); this test is about the
        // relay world, where the PC's password is used, so it puts the product relay back for its duration and restores the stub.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "stale") // the phone's copy is wrong
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals(0, adoptCalls.get()) // the phone's copy is never probed: nothing to heal
            assertEquals("stale", store.vlcPassword) // the stored copy is untouched
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun noPasswordAtPairFinishHealsThroughAdopt() {
        // Pair-recovery: the pair reply carried NO password (the PC could not verify the
        // vlcrc at the commit boundary - the explicit-null reply) but the PC has one
        // configured. The relay never probes the phone's copy, so a blank copy would wedge
        // isFullyPaired forever: the check backfills it with the ONE allowed adopt heal,
        // then the probe passes: OK - no re-pair, no "update your PC".
        val store = freshStore()
        val vlc = vlcServer("pw-9")
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-9", relayTarget = vlc.port, relayPassword = "pw-9")
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, null) // NO vlcPassword: the pair finished without one
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals("pw-9", store.vlcPassword)
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun configuredAndVlcAnswersIsOk() {
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false)
        val vlc = vlcServer("pw-1")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun pendingAttestationIsDeferredWithoutPokingVlc() {
        val store = freshStore()
        val vlcHits = AtomicInteger(0)
        val helper = helperServer(configured = false, pending = true)
        val vlc = vlcServer("pw-1", vlcHits) // must never be contacted: old settings still live
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.OK_DEFERRED, AutoSetupCheck.run(store))
            assertEquals(0, vlcHits.get())
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun configuredButVlcClosedIsOkNotOpen() {
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false)
        val deadPort = ServerSocket(0).use { it.localPort } // closed the moment the socket frees
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = deadPort
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.OK_NOT_OPEN, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun refusedOnceHealsViaOneAdoptThenOk() {
        val store = freshStore()
        val adoptCalls = AtomicInteger(0)
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-2", adoptCalls = adoptCalls)
        val vlc = vlcServer("pw-2") // VLC only takes the PC's current password
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "stale") // the phone's copy is wrong
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals(1, adoptCalls.get()) // exactly one adoption fetch
            assertEquals("pw-2", store.vlcPassword) // adopted, never pushed
            assertNull(store.vlcAdoptRequestId) // the ack cleared the persisted request id
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun refusedWithSpentGrantIsIncomplete() {
        // VLC refuses the phone's copy, and the one-shot adopt grant is spent (410): the
        // heal can NEVER fix it, so this is "setup didn't finish" (INCOMPLETE) - never a
        // "try again" that would loop forever against a dead grant.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false) // adopt -> 410
        val vlc = vlcServer("other") // every password the phone has is refused
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "stale")
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
            assertEquals("stale", store.vlcPassword) // a refusal never overwrites the stored copy
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun refusedWithTransientAdoptErrorIsSetupUnknown() {
        // Same refusal, but the adopt fetch fails transiently (503): nothing about VLC is
        // proven - SETUP_UNKNOWN, a retry, never a refusal claim.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, adoptError = 503)
        val vlc = vlcServer("other")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "stale")
            assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(store))
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun helper503IsSetupUnknownNeverDoneNeverRePair() {
        // The helper's setup-status 503 means "could not verify right now" - a distinct
        // retry outcome, never a green Done and never a re-pair refusal.
        val store = freshStore()
        val helper = FakeServer(tls = true) { _, path, _, _ ->
            if (path == "/vlc/setup-status") 503 to """{"ok":false}""" else 404 to "{}"
        }.start()
        val vlc = vlcServer("pw-1")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(store))
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun missingSetupStatusRouteIsUnsupportedNotARetryLoop() {
        // A helper too old for /vlc/setup-status: UNSUPPORTED (the update card), not a retry.
        val store = freshStore()
        val helper = FakeServer(tls = true) { _, _, _, _ -> 404 to "{}" }.start()
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.UNSUPPORTED, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun blankCopyWithVerifiedProbeIsIncomplete() {
        // The verified probe (vlcAuth present) must not skip the phone-side copy check:
        // a blank stored copy with no adopt grant left is INCOMPLETE - never an OK green
        // on the PC's say-so alone.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, vlcAuth = "ok")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "x")
            store.vlcPassword = "" // the phone's own half is missing
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun blankCopyWithVerifiedProbeHealsThenOk() {
        // The same blank copy heals through the adopt grant first; only then does the
        // verified probe's "ok" green the check.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-healed", vlcAuth = "ok")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "x")
            store.vlcPassword = "" // the phone's own half is missing
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals("pw-healed", store.vlcPassword)
        } finally { helper.stop() }
    }

    @Test
    fun pendingWithBlankCopyAndSpentGrantIsIncomplete() {
        // The deferred green must not skip the phone-side copy check either.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = true)
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "x")
            store.vlcPassword = "" // the phone's own half is missing
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun pendingWithBlankCopyHealsThenDeferred() {
        // Blank copy heals first; only then does the pending write defer the green.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = true, adoptPassword = "pw-def")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "x")
            store.vlcPassword = "" // the phone's own half is missing
            assertEquals(AutoSetupCheck.Outcome.OK_DEFERRED, AutoSetupCheck.run(store))
            assertEquals("pw-def", store.vlcPassword)
        } finally { helper.stop() }
    }

    @Test
    fun verifiedStaleProbeIsRefused() {
        // vlcAuth "stale": the helper probed the running VLC with the vlcrc's own password
        // and VLC rejected it - the VERIFIED refusal, the only probe-only path that may say so.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, vlcAuth = "stale")
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.REFUSED, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun postHealRecheckRefusalIsRefused() {
        // The heal succeeds and the re-check is refused again: VLC has now answered no to
        // the PC's freshly served copy - a verified refusal, REFUSED stands.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-2")
        val vlc = vlcServer("other") // refuses every password it is offered
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "stale")
            assertEquals(AutoSetupCheck.Outcome.REFUSED, AutoSetupCheck.run(store))
            assertEquals("pw-2", store.vlcPassword) // the heal's adopted copy is stored
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun nothingConfiguredIsIncompleteNotGreenAndNotRefused() {
        val store = freshStore()
        val vlcHits = AtomicInteger(0)
        val helper = helperServer(configured = false, pending = false)
        val vlc = vlcServer("pw-1", vlcHits)
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = vlc.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
            assertEquals(0, vlcHits.get()) // no probe: the PC says nothing is set up
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun pcDownIsUnreachable() {
        val store = freshStore()
        val deadPort = ServerSocket(0).use { it.localPort }
        store.host = "127.0.0.1"; store.helperPort = deadPort; store.vlcPort = deadPort
        ZephyrTestSeed.seedHelper(store, "127.0.0.1", deadPort, "pw-1")
        assertEquals(AutoSetupCheck.Outcome.PC_UNREACHABLE, AutoSetupCheck.run(store))
    }

    @Test
    fun badTokenIsBrokenPairing() {
        val store = freshStore()
        val helper = FakeServer(tls = true) { _, _, _, _ -> 401 to """{"error":"bad token"}""" }.start()
        try {
            store.host = "127.0.0.1"; store.helperPort = helper.port; store.vlcPort = helper.port
            ZephyrTestSeed.seedHelper(store, "127.0.0.1", helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.BROKEN_PAIRING, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }
}
