package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DisconnectedPlaybackTest {
    // Pairing residue is process- and disk-wide: the polling tests pair for real, so
    // every test starts and ends unpaired. Order-independent.
    @org.junit.Before fun resetPairing() {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        ZephyrTestSeed.cleanup(ctx)
        ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("secrets", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }
    @org.junit.After fun cleanSecurePairing() { ZephyrTestSeed.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }
    @get:Rule val failureDump = FailureDumpRule()

    @Test fun disconnectedPresentationReadsZeroButKeepsCache() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val stub = HapticTickTest.StatusStub(); stub.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            val remote = RemoteState(ctx, Store(ctx), scope)
            remote.pollOnce()
            assertEquals("paused", remote.status?.state)
            assertEquals(remote.status, remote.shownStatus) // connected: presentation is the live status
            stub.failStatus = true
            remote.pollOnce()
            remote.pollOnce()
            assertTrue(remote.unreachable)
            assertNull(remote.shownStatus)        // bar, times and glyph read zero/play
            assertEquals("paused", remote.status?.state) // the cache itself survives the drop
            stub.failStatus = false
            remote.pollOnce()
            assertFalse(remote.unreachable)
            assertEquals(remote.status, remote.shownStatus) // real values return on reconnect
        } finally { scope.cancel(); stub.stop() }
    }

    @Test fun appDisconnectedTapKeepsStateAndSendsNothing() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val stub = HapticTickTest.StatusStub(); stub.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            HapticTickTest.seedPrefs(ctx, false, stub.port)
            val remote = RemoteState(ctx, Store(ctx), scope)
            remote.debugSeedStatus()
            remote.debugForceStatus(unreachable = true, helperDown = true)
            val before = remote.status
            remote.togglePause()
            delay(400)
            assertEquals(before, remote.status)
            assertTrue(stub.commands.isEmpty())
        } finally { scope.cancel(); stub.stop() }
    }

    @Test fun appLostConnectionDoesNotFlipCachedPausedState() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val stub = HapticTickTest.StatusStub(); stub.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            val remote = RemoteState(ctx, Store(ctx), scope)
            remote.pollOnce()
            assertEquals("paused", remote.status?.state)
            stub.stop()
            remote.pollOnce()
            val before = remote.status
            remote.togglePause()
            delay(400)
            assertEquals(before, remote.status)
            assertTrue(stub.commands.isEmpty())
        } finally { scope.cancel(); stub.stop() }
    }
}
