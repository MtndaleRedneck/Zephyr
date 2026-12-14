package com.bingemote

import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class StreamReceiverBindingTest {
    @Test fun missingStateIsNotProofOfStop() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val record = fixture.credential()
                fixture.server.enqueue(MockResponse().setBody("{}"))
                assertNull(HelperClient.streamReceiverState(record))
                fixture.server.enqueue(MockResponse().setBody("""{"state":"stopped"}"""))
                assertEquals("stopped", HelperClient.streamReceiverState(record))
                repeat(2) {
                    val request = fixture.server.takeRequest(3, TimeUnit.SECONDS)!!
                    assertEquals("/vlc/relay", request.path)
                    assertTrue(request.body.readUtf8().contains("status.json"))
                }
            } finally { restore() }
        }
    }

    @Test fun replacementRecordAtSameAddressAndTokenCannotAnswerForHeldStream() {
        val previous = HelperClient.pairingSource
        val previousNeedsRepair = HelperClient.pairingNeedsRepair
        TlsFixture().use { fixture ->
            val held = fixture.credential()
            val replacement = PairedCredential.of(PairedCredential.newPcId(), held.pinHex, held.host, held.port, held.token)!!
            try {
                HelperClient.pairingSource = { replacement }
                HelperClient.pairingNeedsRepair = { false }
                assertThrows(HelperClient.NotPairedSecurely::class.java) { HelperClient.streamReceiverState(held) }
                var registered = false
                assertThrows(HelperClient.NotPairedSecurely::class.java) {
                    HelperClient.playStreamBound(held, "https://127.0.0.1/demo", "12".repeat(32), emptyList(), null) {
                        registered = true
                    }
                }
                assertFalse("a locally refused handoff is not registered", registered)
                assertEquals(0, fixture.server.requestCount)
            } finally {
                HelperClient.pairingSource = previous
                HelperClient.pairingNeedsRepair = previousNeedsRepair
            }
        }
    }
    @Test fun handoffIsRegisteredBeforeWaitingForAResponse() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                fixture.server.enqueue(MockResponse().setResponseCode(504))
                var registrations = 0
                assertThrows(Vlc.ConnectTimeout::class.java) {
                    HelperClient.playStreamBound(fixture.credential(), "https://127.0.0.1/demo", "12".repeat(32), emptyList(), null) {
                        registrations++
                        assertEquals(0, fixture.server.requestCount)
                    }
                }
                assertEquals(1, registrations)
                assertEquals("/vlc/play-stream", fixture.server.takeRequest(3, TimeUnit.SECONDS)?.path)
            } finally { restore() }
        }
    }

}
