package com.bingemote

import com.zephyr.remote.StreamService

/** App bindings for the shared notification lifecycle. */
internal object MediaControlsStream {
    const val notificationId = StreamService.NOTIF_ID
    val active get() = StreamService.serving
    fun attached() = StreamService.controlsAttached()
    fun detached() = StreamService.controlsDetached()
}

/** Routes controls to this app's existing playback targets. */
internal object MediaControlsPlayback {
    const val repostOnSync = false
    const val suppressStrikesWhileServing = false
    fun configured(store: Store): Boolean = if (store.selectedSource == Source.ZEPHYR) store.zephyrTarget() != null else store.isConfigured

    private fun currentPlayback(store: Store, lastStatus: VlcStatus?): VlcStatus = lastStatus
        ?: SelectedPlayback(store).status()

    fun volumeBy(store: Store, delta: Int, lastStatus: VlcStatus?, onStatus: (VlcStatus) -> Unit): Boolean {
        if (store.selectedSource == Source.ZEPHYR) {
            val zt = store.zephyrTarget() ?: throw java.io.IOException("Zephyr PC isn't paired")
            val st = currentPlayback(store, lastStatus)
            val next = ((st.volumeRaw * 100 / 256) + if (delta > 0) 5 else -5).coerceIn(0, 100)
            com.zephyr.remote.ZephyrClient.volume(zt, next)
            if (!zt.same(store.zephyrTarget())) return false   // re-paired meanwhile: publish nothing about the old PC
            onStatus(st.copy(volumeRaw = next * 256 / 100))
            return true
        }
        val vs = store.helperVlcSnapshot()   // one target (helper AND direct VLC fallback) for the whole operation
        val ep = vs.endpoint
        val helper = if (ep.token.isNotBlank())
            try { HelperClient.volumeGet(ep.host, ep.port, ep.token) } catch (_: Exception) { null }
        else null
        if (helper != null) {
            val win = helper.volume; val winMuted = helper.mute
            // A re-pair mid-sequence drops the rest instead of redirecting it onto
            // the new pairing: the get above belongs to the OLD pairing's PC.
            fun stillCurrent(): Boolean {
                val cur = store.helperVlcSnapshot().endpoint
                return cur.host == ep.host && cur.port == ep.port && cur.token == ep.token
            }
            if (!stillCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return false }
            val next = (win + if (delta > 0) 5 else -5).coerceIn(0, 100)
            HelperClient.volumeSet(ep.host, ep.port, ep.token, next)
            if (winMuted) {
                if (!stillCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return false }
                HelperClient.volumeMute(ep.host, ep.port, ep.token, false)
            }
        } else {
            val st = Vlc.status(ep.host, vs.vlcPort, vs.vlcPassword)   // fresh, bound to this operation's snapshot (the cached lastStatus is not keyed to a PC)
            val next = (st.volumeRaw + delta).coerceIn(0, Vlc.VOLUME_100)
            Vlc.setVolume(ep.host, vs.vlcPort, vs.vlcPassword, next)
            onStatus(st.copy(volumeRaw = next))
        }
        return true
    }

    fun skip(store: Store, deltaSec: Int) = SelectedPlayback(store).skip(deltaSec)

    fun togglePause(store: Store) = SelectedPlayback(store).togglePause()

    fun statusQuery(store: Store): MediaControlsStatusQuery {
        val playback = SelectedPlayback(store)
        return MediaControlsStatusQuery(
            retry = store.selectedSource == Source.VLC,
            status = playback::status,
            heal = {
                val token = playback.pcToken
                store.selectedSource == Source.VLC && token != null && VlcAuthRepair.tryHealOnce(store, token)
            },
        )
    }
}
