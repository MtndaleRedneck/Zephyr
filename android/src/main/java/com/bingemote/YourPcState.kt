package com.bingemote

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable

@Composable
fun YourPCScreen(remote: RemoteState, scrollState: ScrollState, onBack: () -> Unit, onPairAgain: () -> Unit, zephyr: Boolean = remote.shownSource == Source.ZEPHYR) {
    val store = remote.store
    val (unpaired, needsRepair, paired, probe) = rememberDisplayedPcConnection(store, zephyr)
    val status = yourPcStatus(unpaired, needsRepair, paired, probe, if (zephyr) "Zephyr Player" else "Zephyr VLC Remote")
    YourPCContent(scrollState, onBack, onPairAgain,
        if (zephyr) "Zephyr PC" else store.pcName.ifBlank { "Your PC" },
        status.connected, status.title, status.detail, if (paired || needsRepair) "Pair again" else "Pair",
        if (paired || needsRepair) "Only needed for a new phone, or if this phone was removed on the PC."
        else "Enter the code your PC shows to connect this phone.",
    )
}
