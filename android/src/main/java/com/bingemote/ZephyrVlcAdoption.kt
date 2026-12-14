package com.bingemote

internal object ZephyrVlcAdoption {
    /**
     * Writes the adopted VLC password only if the stored pairing is still the PC it was fetched from (same token; a move keeps the token,
     * a re-pair replaces it). The check and the write run under the pairing store's write lock, so a re-pair cannot land between them.
     * On a different or unreadable pairing nothing is written and a leftover request id is cleared only if it is still ours.
     * No network and no suspension under the lock. Lock order: heal monitor, then write lock; the pairing paths never take the heal monitor.
     */
    internal fun storeAdopted(ps: SecurePairStore, token: String, pw: String, reqId: String, getReq: () -> String?, setReq: (String?) -> Unit, commit: () -> Boolean = { true }, expectedRecord: String? = null, expectedPassword: String? = null, requireCurrentSlot: Boolean = false): Boolean =
        SecurePairSave.writerSection(ps) {   // writes the tuple's VLC password: published as one whole tuple on exit
            val cur = try { (SecurePairSave.load(ps) as? PairedCredential.State.Secure)?.credential } catch (e: Exception) { null }
            if (cur == null || cur.token != token) {
                if (getReq() == reqId) setReq(null)
                false
            } else if ((expectedRecord != null && cur.encode() != expectedRecord) ||
                (expectedPassword != null && ps.vlcPassword != expectedPassword) ||
                (requireCurrentSlot && getReq() != reqId)) {
                // Another valid save may keep the token while changing the record or password.
                // Preserve both its value and the replay slot; no ACK may follow this refusal.
                false
            } else {
                val prior = ps.vlcPassword
                ps.vlcPassword = pw
                if (commit()) true
                else {
                    // Nothing may treat the new value as committed. Retain the tagged id
                    // for a retry and do not promise a disk rollback on a failed store.
                    ps.vlcPassword = prior
                    commit()
                    false
                }
            }
        }

    /** After a successful ack: forget the request id only if it is still [reqId]; a newer pairing's or operation's id is never touched. */
    internal fun clearOwnRequest(ps: SecurePairStore, token: String, reqId: String, getReq: () -> String?, setReq: (String?) -> Unit) {
        SecurePairSave.underWriteLock { if (getReq() == reqId) setReq(null) }
    }

    /** Stored form of the request id: a short hash of the pairing token, then the id. Only the id goes on the wire. */
    internal fun tag(token: String, id: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).take(8).joinToString("") { "%02x".format(it) } + "|" + id

    /** (needsStore, id): reuse the stored id only when it carries this PC's tag; anything else (none, untagged, another pairing) gets a fresh id. */
    internal fun requestSlot(token: String, stored: String?): Pair<Boolean, String> {
        val prefix = tag(token, "").substringBefore('|') + "|"
        return if (stored != null && stored.startsWith(prefix) && stored.length > prefix.length) Pair(false, stored.substring(prefix.length))
        else Pair(true, java.util.UUID.randomUUID().toString())
    }

    /** Stores a freshly minted request slot only while the stored pairing is still the PC with [token], under the write lock. */
    internal fun mintSlot(ps: SecurePairStore, token: String, slot: String, setReq: (String) -> Unit): Boolean =
        SecurePairSave.underWriteLock {
            val cur = try { (SecurePairSave.load(ps) as? PairedCredential.State.Secure)?.credential } catch (e: Exception) { null }
            if (cur != null && cur.token == token) { setReq(slot); true } else false
        }
}

internal fun prepareVlcAdoption(store: Store, expectedRecord: String?, expectedPassword: String?, expectedToken: String?): VlcAuthRepair.Session? = SecurePairSave.underWriteLock {
    val held = (store.helperPairing() as? PairedCredential.State.Secure)?.credential ?: return@underWriteLock null
    if ((expectedToken != null && held.token != expectedToken) ||
        (expectedRecord != null && held.encode() != expectedRecord)) return@underWriteLock null
    val baseline = store.vlcPassword
    if (store.secureStoreBroken || (expectedPassword != null && baseline != expectedPassword)) return@underWriteLock null
    val (mint, req) = ZephyrVlcAdoption.requestSlot(held.token, store.vlcAdoptRequestId)
    if (store.secureStoreBroken) return@underWriteLock null
    val slot = ZephyrVlcAdoption.tag(held.token, req)
    if (mint) {
        // A minted replay id must be durable before the adopt request can consume the one-shot grant.
        val priorSlot = store.vlcAdoptRequestId
        store.vlcAdoptRequestId = slot
        if (!store.commitPairing()) {
            store.vlcAdoptRequestId = priorSlot
            return@underWriteLock null
        }
    }
    object : VlcAuthRepair.Session {
        override val host = held.host
        override val port = held.port
        override val token = held.token
        override val requestId = req

        override fun persist(password: String) = ZephyrVlcAdoption.storeAdopted(
            store.securePairStore, token, password, slot, { store.vlcAdoptRequestId },
            { store.vlcAdoptRequestId = it }, store::commitPairing,
            expectedRecord = held.encode(), expectedPassword = baseline, requireCurrentSlot = true,
        )

        private fun ownsLocked(password: String) =
            (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.encode() == held.encode() &&
                store.vlcPassword == password && !store.secureStoreBroken && store.vlcAdoptRequestId == slot
        override fun ownsAck(password: String) = SecurePairSave.underWriteLock { ownsLocked(password) }
        override fun clearAck(password: String) {
            SecurePairSave.underWriteLock { if (ownsLocked(password)) store.vlcAdoptRequestId = null }
        }
    }
}
