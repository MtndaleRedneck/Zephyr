package com.bingemote

import com.zephyr.remote.StreamService
import com.zephyr.remote.StreamTls

/** App bindings for the shared notification lifecycle. */
internal object MediaControlsStream {
    const val notificationId = StreamService.NOTIF_ID
    val active get() = StreamService.serving
    fun identityPin() = StreamTls.pinHex()
    fun attached() = StreamService.controlsAttached()
    fun detached() = StreamService.controlsDetached()
}

/** Routes controls to this app's existing playback targets. */
internal object MediaControlsPlayback {
    const val repostOnSync = false
    const val suppressStrikesWhileServing = false
    fun configured(store: Store): Boolean = if (store.selectedSource == Source.ZEPHYR) store.zephyrTarget() != null else store.isConfigured

    // The shared service passes cached status for BM's fallback; Zephyr reads the exact captured target.
    @Suppress("UNUSED_PARAMETER")
    fun volumeBy(store: Store, delta: Int, lastStatus: VlcStatus?, onStatus: (VlcStatus) -> Unit): Boolean {
        if (store.selectedSource == Source.ZEPHYR) {
            val target = store.zephyrTarget() ?: throw java.io.IOException("Zephyr PC isn't paired")
            fun stillCurrent() = store.selectedSource == Source.ZEPHYR && target.same(store.zephyrTarget())
            val st = com.zephyr.remote.ZephyrClient.controlStatus(target)
            if (!stillCurrent()) return false
            val next = (st.optInt("volume", 100).coerceIn(0, 100) + if (delta > 0) 5 else -5).coerceIn(0, 100)
            com.zephyr.remote.ZephyrClient.volume(target, next)
            if (!stillCurrent()) return false
            onStatus(VlcStatus(st.optString("state", "stopped"), st.optString("title", ""),
                st.optLong("time"), st.optLong("length"), next * 256 / 100,
                st.optBoolean("fullscreen"), emptyList()))
            return true
        }
        val mixer = store.folderPickerRecord() ?: return false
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
            if (store.pairingGeneration != mixer.second) return false
            val next = (Vlc.mixerVolumeHeld(mixer.first) + delta).coerceIn(0, Vlc.VOLUME_100)
            if (store.pairingGeneration != mixer.second || store.selectedSource != Source.VLC) return false
            Vlc.setVolumeHeld(mixer.first, next)
        }
        return true
    }

    fun skip(store: Store, deltaSec: Int) = SelectedPlayback(store).skip(deltaSec)

    fun togglePause(store: Store) = SelectedPlayback(store).togglePause()

    fun statusQuery(store: Store, source: Source, native: Store.ZephyrTarget?): MediaControlsStatusQuery {
        val vlc = if (source == Source.VLC) store.helperVlcSnapshot() else null
        val status: () -> VlcStatus = if (source == Source.ZEPHYR) ({
            val target = native ?: throw java.io.IOException("Zephyr PC isn't paired")
            val j = com.zephyr.remote.ZephyrClient.controlStatus(target)
            VlcStatus(j.optString("state", "stopped"), j.optString("title", ""), j.optLong("time"),
                j.optLong("length"), j.optInt("volume", 100).coerceIn(0, 100) * 256 / 100,
                j.optBoolean("fullscreen"), emptyList())
        }) else ({
            val target = checkNotNull(vlc)
            Vlc.status(target.endpoint.host, target.vlcPort, target.vlcPassword)
        })
        val pcToken = vlc?.endpoint?.token
        return MediaControlsStatusQuery(
            retry = source == Source.VLC,
            status = status,
            heal = {
                store.selectedSource == Source.VLC && !pcToken.isNullOrBlank() && VlcAuthRepair.tryHealOnce(store, pcToken)
            },
        )
    }
}
