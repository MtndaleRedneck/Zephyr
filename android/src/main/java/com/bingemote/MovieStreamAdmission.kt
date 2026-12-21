package com.bingemote

import com.zephyr.remote.StreamHandoffGate
import com.zephyr.remote.ZephyrClient
import java.io.IOException

/** The route admits only after its own held-target checks, before sending the request. */
internal class MovieStreamAdmission(
    private val gate: StreamHandoffGate,
    private val armFirstFetch: () -> Unit,
) {
    private var admitted = false

    fun admit() {
        check(!admitted)
        if (!gate.admit()) throw IOException("The stream service is stopping. Try again.")
        admitted = true
    }

    fun <T> play(legacyNeedsGrace: () -> Boolean, send: () -> T): T {
        var expectsFetch = true
        try {
            val result = send()
            if (!admitted && legacyNeedsGrace()) armFirstFetch()
            return result
        } catch (e: ZephyrClient.ScreenWoke) {
            // A wake response proves no movie started. Don't keep a failed new service alive.
            expectsFetch = false
            throw e
        } finally {
            if (admitted) {
                try {
                    // A lost response may still have reached the original target.
                    if (expectsFetch) armFirstFetch()
                } finally {
                    gate.finish()
                }
            }
        }
    }
}
