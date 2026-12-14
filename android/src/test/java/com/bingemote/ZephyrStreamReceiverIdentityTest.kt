package com.bingemote

import com.zephyr.remote.StreamCoordinator
import com.zephyr.remote.ZephyrClient
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ZephyrStreamReceiverIdentityTest {
    @Test fun vlcSettingsDoNotCreateAnExtraWatchdogTarget() {
        TlsFixture().use { fixture ->
            val record = fixture.credential()
            val original = zephyrVlcTarget(record, record.host, 8080, "prior")
            val settingsChanged = zephyrVlcTarget(record, record.host, 8180, "new")
            assertEquals(1, setOf(original, settingsChanged).size)
        }
    }

    @Test fun playerKeepsItsOwnTargetIdentity() {
        val first = playerStreamTarget(Store.ZephyrTarget("pc", 1, "token", "id", "pin"))
        val second = playerStreamTarget(Store.ZephyrTarget("pc", 1, "token", "id", "other"))
        assertNotEquals(first, second)
    }
    @Test fun playerWakeUsesItsOwnEndpointAndUndoesOnlyItsRegistration() {
        TlsFixture().use { fixture ->
            val previousPinSource = ZephyrClient.pinSource
            val target = playerStreamTarget(fixture.target("fixture"))
            val prior = StreamCoordinator.servedTarget
            try {
                ZephyrClient.pinSource = fixture.anyToken()
                StreamCoordinator.servedTarget = StreamCoordinator.ServedTarget.VLC
                fixture.server.enqueue(MockResponse().setBody("""{"woke":true}"""))
                assertThrows(ZephyrClient.ScreenWoke::class.java) {
                    StreamTarget.play(target, "http://127.0.0.1/demo", emptyList()) { error("VLC-only admission callback ran") }
                }
                assertEquals("/play", fixture.server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)?.path)
                assertFalse(StreamCoordinator.servedReceivers.contains(target))
                assertEquals(StreamCoordinator.ServedTarget.VLC, StreamCoordinator.servedTarget)
            } finally {
                StreamCoordinator.servedReceivers.remove(target)
                StreamCoordinator.servedTarget = prior
                ZephyrClient.pinSource = previousPinSource
                ZephyrClient.resetClientsForTests()
            }
        }
    }

    @Test fun playerAdmissionGivesAReusedServerItsFirstFetchWindow() {
        TlsFixture().use { fixture ->
            val previousPinSource = ZephyrClient.pinSource
            val prior = StreamCoordinator.servedTarget
            val gate = com.zephyr.remote.StreamHandoffGate()
            var awaitingFirstFetch = false
            val admission = MovieStreamAdmission(gate) {
                assertFalse(gate.stopIfIdle({ true }) { error("stop before the grace window") })
                awaitingFirstFetch = true
            }
            val target = playerStreamTarget(fixture.target("fixture"), admission::admit)
            try {
                ZephyrClient.pinSource = fixture.anyToken()
                fixture.server.enqueue(MockResponse().setBody("""{"woke":false}"""))
                admission.play({ false }) {
                    StreamTarget.play(target, "http://127.0.0.1/demo", emptyList()) {
                        error("VLC-only admission callback ran")
                    }
                }
                assertEquals("/play", fixture.server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)?.path)
                assertTrue(awaitingFirstFetch)
                assertFalse(gate.stopIfIdle({ !awaitingFirstFetch }) { error("stop during the grace window") })
                awaitingFirstFetch = false
                assertTrue(gate.stopIfIdle({ true }) {})
            } finally {
                StreamCoordinator.servedReceivers.remove(target)
                StreamCoordinator.servedTarget = prior
                ZephyrClient.pinSource = previousPinSource
                ZephyrClient.resetClientsForTests()
            }
        }
    }

    @Test fun nonHttpsVlcKeepsItsCompatibilityDispatch() {
        val previous = Vlc.transport
        val target = zephyrVlcTarget(null, "pc", 8080, "fixture")
        val prior = StreamCoordinator.servedTarget
        val calls = mutableListOf<Pair<String, String>>()
        try {
            Vlc.transport = { page, query, _, _ -> calls += page to query; "{}" }
            StreamTarget.play(target, "http://127.0.0.1/fixture", listOf("http://127.0.0.1/sub")) {
                error("HTTPS-only admission callback ran")
            }
            assertEquals("status.json", calls.single().first)
            assertEquals("command=in_play&input=http%3A%2F%2F127.0.0.1%2Ffixture&option=%3Ainput-slave%3Dhttp%3A%2F%2F127.0.0.1%2Fsub", calls.single().second)
            assertEquals(StreamCoordinator.ServedTarget.VLC, StreamCoordinator.servedTarget)
        } finally {
            Vlc.transport = previous
            StreamCoordinator.servedReceivers.remove(target)
            StreamCoordinator.servedTarget = prior
        }
    }

}
