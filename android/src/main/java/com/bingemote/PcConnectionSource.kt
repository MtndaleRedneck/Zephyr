package com.bingemote

import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException
import com.zephyr.remote.ZephyrClient

/** App transport adapter used by both connection indicators. */
@Composable
internal fun rememberDisplayedPcConnection(store: Store, zephyr: Boolean): DisplayedPcConnection {
    val pairing = if (zephyr) null else store.helperPairing()
    val helper = (pairing as? PairedCredential.State.Secure)?.credential
    val unpaired = pairing is PairedCredential.State.Unpaired
    val needsRepair = pairing is PairedCredential.State.NeedsRepair || pairing is PairedCredential.State.Blocked
    val player = if (zephyr) store.zephyrTarget() else null
    val paired = if (zephyr) player != null else helper != null
    val heldKey = player?.let { listOf(it.host, it.port, it.token, it.pcId, it.pinHex) } ?: helper?.encode()
    val probe = rememberYourPcProbe(heldKey,
        stillHeld = {
            if (zephyr) player?.same(store.zephyrTarget()) == true
            else helper?.encode() == (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.encode()
        },
        probe = {
            try {
                if (player != null) ZephyrClient.controlStatus(player) else HelperClient.pingHeld(checkNotNull(helper))
                YourPcProbe.LIVE
            } catch (e: CancellationException) { throw e }
            catch (e: ZephyrClient.BadToken) { YourPcProbe.REFUSED }
            catch (e: HelperClient.BadToken) { YourPcProbe.REFUSED }
            catch (e: ZephyrClient.KeyChanged) { YourPcProbe.KEY_CHANGED }
            catch (e: HelperClient.KeyChanged) { YourPcProbe.KEY_CHANGED }
            catch (e: Exception) { YourPcProbe.UNREACHABLE }
        })
    return DisplayedPcConnection(unpaired, needsRepair, paired, probe)
}
