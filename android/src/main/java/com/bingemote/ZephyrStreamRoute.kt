package com.bingemote

import com.zephyr.remote.StreamCoordinator
import com.zephyr.remote.ZephyrClient

internal fun captureProductStreamTarget(store: Store): StreamTarget.Target =
    if (store.selectedSource == Source.ZEPHYR) playerStreamTarget(
        store.zephyrTarget() ?: throw java.io.IOException("Zephyr PC isn't paired yet."),
    ) else SecurePairSave.underWriteLock {
        val snapshot = store.helperVlcSnapshot()
        val record = (store.helperPairing() as? PairedCredential.State.Secure)?.credential
        zephyrVlcTarget(record, snapshot.endpoint.host, snapshot.vlcPort, snapshot.vlcPassword)
    }

internal fun playerStreamTarget(player: Store.ZephyrTarget, checkHeld: () -> Unit = {}): StreamTarget.Target =
    StreamTarget.Target(object : StreamTarget.Route {
        override val identity = listOf(player.host, player.port, player.token, player.pcId, player.pinHex)
        override fun state() = ZephyrClient.controlStatus(player).opt("state") as? String
        override fun play(target: StreamTarget.Target, url: String, subs: List<String>, name: String?, beforeSend: () -> Unit): String? {
            val prior = StreamCoordinator.servedTarget
            var added = false
            try { return ZephyrClient.play(player, url, subs, beforeSend = {
                checkHeld()
                added = register(target, StreamCoordinator.ServedTarget.ZEPHYR)
            }) }
            catch (e: ZephyrClient.ScreenWoke) {
                if (added) StreamCoordinator.servedReceivers.remove(target)
                StreamCoordinator.servedTarget = prior
                throw e
            }
        }
    }, isPlayer = true)

internal fun zephyrVlcTarget(record: PairedCredential?, host: String, port: Int, password: String, phonePin: () -> String = MediaControlsStream::identityPin): StreamTarget.Target {
    val receiver = record?.let { VlcStreamReceiver(it, phonePin) }
    return StreamTarget.Target(object : StreamTarget.Route {
        override val identity = receiver ?: listOf(host, port, password)
        override fun state() = receiver?.state()
        override fun play(target: StreamTarget.Target, url: String, subs: List<String>, name: String?, beforeSend: () -> Unit): String? {
            return if (url.startsWith("https://", ignoreCase = true)) {
                StreamTarget.playVlc(receiver ?: throw HelperClient.NotPairedSecurely(), url, subs, name, beforeSend) {
                    register(target, StreamCoordinator.ServedTarget.VLC)
                }
            } else {
                // Preserve Zephyr's pre-existing Vlc.playUri compatibility route.
                register(target, StreamCoordinator.ServedTarget.VLC)
                Vlc.playUri(host, port, password, url, subs, name)
                null // legacy stream handoff has no bound episode confirmation
            }
        }
    })
}

private fun register(target: StreamTarget.Target, source: StreamCoordinator.ServedTarget): Boolean {
    val added = StreamCoordinator.servedReceivers.add(target)
    StreamCoordinator.servedTarget = source
    return added
}

internal fun sameMoviePlayer(held: Store.ZephyrTarget, selected: Source, current: Store.ZephyrTarget?,
    expectedEpoch: Long, currentEpoch: Long): Boolean =
    selected == Source.ZEPHYR && expectedEpoch == currentEpoch && held.same(current)

internal fun heldMoviePlayerCurrent(held: Store.ZephyrTarget, remote: RemoteState, epoch: Long): Boolean =
    sameMoviePlayer(held, remote.store.selectedSource, remote.store.zephyrTarget(), epoch, remote.vlcSourceEpoch)

internal fun requireHeldMoviePlayer(held: Store.ZephyrTarget, remote: RemoteState, epoch: Long) {
    if (!heldMoviePlayerCurrent(held, remote, epoch)) throw ZephyrClient.PairingChanged()
}
