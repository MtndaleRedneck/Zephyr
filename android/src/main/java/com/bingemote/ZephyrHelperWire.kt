package com.bingemote

/** This product's helper identity. The shared client never borrows the sibling's wire identity. */
internal object HelperWire {
    const val PRODUCT = "Zephyr VLC Remote"
    const val DEFAULT_PORT = 8493
    const val DISCOVERY_PORT = 8491
    const val REPLY_MAGIC = "ZEPHYR_VLC_REMOTE_HERE_V1"
    const val TOKEN_HEADER = "X-Zephyr-VLC-Remote-Token"
    const val IO_THREAD = "vlc-remote-io"
    const val MISSING_ROUTE = "Zephyr VLC Remote on the PC is too old for this app."
    const val NO_PC = "Can't reach $PRODUCT on the PC. Check that the PC is on and $PRODUCT is open."
}
