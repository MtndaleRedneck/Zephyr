package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class PlayerOwnershipTest {
    @Test fun moviePlayerNeedsTheOriginalTupleAndSourceEpoch() {
        val held = Store.ZephyrTarget("pc.local", 8443, "fixture token", "old", "fixture pin")
        val changed = Store.ZephyrTarget("pc.local", 8443, "fixture token", "new", "fixture pin")
        assertTrue(sameMoviePlayer(held, Source.ZEPHYR, held, 3, 3))
        assertFalse(sameMoviePlayer(held, Source.ZEPHYR, changed, 3, 3))
        assertFalse(sameMoviePlayer(held, Source.VLC, held, 3, 3))
        assertFalse(sameMoviePlayer(held, Source.ZEPHYR, held, 3, 5))
    }

    @Test fun queuedPlayerPressUsesOnlyThePlayerCapturedAtTap() {
        val first = Store.ZephyrTarget("pc.local", 8443, "first fixture token", "one", "fixture pin")
        val second = Store.ZephyrTarget("pc.local", 8443, "second fixture token", "two", "fixture pin")
        val owners = MouseButtonOwners()
        val epoch = owners.epoch()
        var current: Store.ZephyrTarget? = first
        val sent = mutableListOf<Pair<Store.ZephyrTarget, Boolean>>()
        fun enqueue(): () -> Unit {
            val held = current
            return { owners.send(epoch, "left", true) {
                heldQueuedPlayer(held, current)?.let { original ->
                    { _, down -> sent.add(original to down); true }
                }
            } }
        }
        val oldPress = enqueue()
        current = second
        oldPress()
        assertTrue(sent.isEmpty())
        val newPress = enqueue()
        newPress()
        current = first
        owners.send(epoch, "left", false) { error("release cannot read current Player") }
        assertEquals(listOf(second to true, second to false), sent)
    }
}
