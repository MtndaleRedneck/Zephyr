package com.bingemote

import com.zephyr.remote.StreamService
import com.zephyr.remote.StreamTls

/** App bindings for the shared notification lifecycle. */
internal object MediaControlsStream {
    const val notificationId = StreamService.NOTIF_ID
    val active get() = StreamService.serving
    fun identityPin() = StreamTls.pinHex()
    fun attached() = StreamService.controlsAttached()
    fun detached(generation: String) = StreamService.controlsDetached(generation)
    fun ownerRelinquished(generation: String) = StreamService.controlsOwnerRelinquished(generation)
    fun playingLeaseEnded(generation: String, serial: Long) = StreamService.controlsPlayingLeaseEnded(generation, serial)
    fun generation() = StreamService.currentNotificationGeneration()
    fun beginStopFirst(generation: String, serial: Long) = StreamService.controlsSwiped(generation, serial)
    fun interacted(generation: String, serial: Long) = StreamService.controlsInteracted(generation, serial)
    fun stopFirstActive() = StreamService.controlsReplacementBlocked()
    fun observedPlayback(generation: String, playback: SharedStopBudget.VerifiedPlayback) =
        StreamService.observedControlsPlayback(generation, playback)
}

/** Routes controls to this app's existing playback targets. */
internal object MediaControlsPlayback {
    fun configured(store: Store): Boolean = if (store.selectedSource == Source.ZEPHYR) store.zephyrTarget() != null else store.isConfigured

    /** Relative volume on the record owned by the rendered card. Recheck after every
     *  blocking read and never rediscover/reselect a target between a read and a write. */
    fun volumeBy(record: PairedCredential, delta: Int, stillCurrent: () -> Boolean): Boolean {
        if (!stillCurrent()) return false
        val helper = try { HelperClient.volumeGet(record.host, record.port, record.token, record) }
            catch (_: Exception) { null }
        if (!stillCurrent()) return false
        if (helper != null) {
            val next = (helper.volume + if (delta > 0) 5 else -5).coerceIn(0, 100)
            HelperClient.volumeSet(record.host, record.port, record.token, next, record)
            if (helper.mute && stillCurrent()) HelperClient.volumeMute(record.host, record.port, record.token, false, record)
        } else {
            val next = (Vlc.mixerVolumeHeld(record) + delta).coerceIn(0, Vlc.VOLUME_100)
            if (!stillCurrent()) return false
            Vlc.setVolumeHeld(record, next)
        }
        return true
    }

    fun skip(store: Store, deltaSec: Int) = SelectedPlayback(store).skip(deltaSec)

    fun togglePause(store: Store) = SelectedPlayback(store).togglePause()

    fun statusQuery(store: Store, source: Source, native: Store.ZephyrTarget?, generation: Long): MediaControlsStatusQuery {
        val held = if (source == Source.VLC) store.moviePlayTarget(generation) else null
        val status: () -> VlcStatus = if (source == Source.ZEPHYR) ({
            val target = native ?: throw java.io.IOException("Zephyr PC isn't paired")
            val j = com.zephyr.remote.ZephyrClient.controlStatus(target)
            VlcStatus(j.optString("state", "stopped"), j.optString("title", ""), j.optLong("time"),
                j.optLong("length"), j.optInt("volume", 100).coerceIn(0, 100) * 256 / 100,
                j.optBoolean("fullscreen"), emptyList())
        }) else ({
            Vlc.statusHeld(held?.record ?: throw Vlc.Unreachable("Could not reach VLC."))
        })
        return MediaControlsStatusQuery(
            retry = source == Source.VLC,
            status = status,
            heal = {
                store.selectedSource == Source.VLC && held != null && VlcAuthRepair.healNotificationTarget(store, held, generation)
            },
        )
    }
}
