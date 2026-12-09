package com.bingemote

/**
 * The step-3 automatic setup check - the production path, driven once when step 3 opens
 * after a pair that carried the PC-picked password. The PC attests what is actually
 * configured; only then does a VLC probe refine "works now" vs "works when VLC opens".
 * A network or VLC error never becomes a green Done merely because the PC answered.
 */
object AutoSetupCheck {
    enum class Outcome {
        OK,              // VLC answered with the password: remote control works now
        OK_DEFERRED,     // the PC has a vlcrc write waiting: control starts when VLC reopens
        OK_NOT_OPEN,     // the PC attests the settings are written but VLC is closed: control starts when it opens
        REFUSED,         // VERIFIED refusal: the PC probed the running VLC and it rejected the very password the vlcrc holds (a restart loads it)
        INCOMPLETE,      // the PC attests setup never finished (nothing configured, nothing owed) or the phone's half is missing and cannot be healed: retry setup, never a "VLC refused" claim
        BROKEN_PAIRING,  // the PC rejected the pairing token itself: re-pair
        PC_UNREACHABLE,  // the PC itself did not answer: retry
        SETUP_UNKNOWN,   // the PC answered but could not verify VLC settings right now: retry, never re-pair
        UNSUPPORTED,     // the PC is too old to attest VLC setup (no /vlc/setup-status route): the update card, never a retry loop
    }

    fun run(store: Store): Outcome {
        // ONE locked snapshot for the whole check: the attestation, the first probe and the heal's expected identity all refer to this PC.
        val firstSnap = store.helperVlcSnapshot()
        val attest = try {
            HelperClient.vlcSetupStatus(firstSnap.endpoint.host, firstSnap.endpoint.port, firstSnap.endpoint.token)
        } catch (e: HelperClient.BadToken) {
            return Outcome.BROKEN_PAIRING // the pairing itself is broken: re-pair
        } catch (e: HelperClient.PcSetupUnknown) {
            return Outcome.SETUP_UNKNOWN
        } catch (e: HelperClient.MissingRoute) {
            return Outcome.UNSUPPORTED // old helper: no setup-status route - the update card, not a retry loop
        } catch (e: Exception) {
            return Outcome.PC_UNREACHABLE
        }
        // The phone's own half must be whole before ANY green (deferred, probe or relay):
        // a blank stored copy leaves the pairing half-finished, and neither the helper's
        // probe nor the relay ever reports what THIS phone holds, so nothing else ever
        // backfills it. Adopt the PC's current copy once, whatever the attestation says.
        if (store.vlcPassword.isBlank() && !VlcAuthRepair.tryHealOnce(store, firstSnap.endpoint.token)) return Outcome.INCOMPLETE
        // A write waits for VLC to close. Don't probe VLC: the running copy still has its
        // old settings, so a refusal there is expected and means nothing yet.
        if (attest.pending) return Outcome.OK_DEFERRED
        // The PC says nothing is set up at all: never call that done, and never call it a
        // refusal - VLC was never asked. Setup did not finish on the PC.
        if (!attest.configured) return Outcome.INCOMPLETE
        // The helper's VERIFIED probe of the running VLC, when it has one: the probe used the
        // very password the vlcrc holds, so "stale" is a proven refusal by a VLC that read its
        // settings before they were written (a restart loads them). Only this may be REFUSED.
        when (attest.vlcAuth) {
            "ok" -> return Outcome.OK
            "closed" -> return Outcome.OK_NOT_OPEN
            "stale" -> return Outcome.REFUSED
        }
        // Older helper without the verified probe: keep the phone-side probe below.
        // The PC under test is the one the setup check started with (its pairing token). A re-pair elsewhere during the heal aborts the check
        // instead of probing a different PC with the new credentials.
        return try {
            Vlc.status(firstSnap.endpoint.host, firstSnap.vlcPort, firstSnap.vlcPassword)
            Outcome.OK
        } catch (e: Vlc.BadAuth) {
            // The one allowed heal: fetch the PC's current copy once (never push ours at a
            // refusal), then re-check once.
            // A failed heal proves nothing about VLC - the grant may be spent or the PC
            // mid-write - so this unverified path is never a refusal claim. A SPENT adopt
            // grant (helper answered 410) can never clear by retrying: INCOMPLETE, not a
            // "try again" that would loop forever.
            if (!VlcAuthRepair.tryHealOnce(store, firstSnap.endpoint.token))
                return if (VlcAuthRepair.lastFailReason == VlcAuthRepair.FailReason.GRANT_SPENT) Outcome.INCOMPLETE else Outcome.SETUP_UNKNOWN
            try {
                val again = store.helperVlcSnapshot()   // the healed password for the SAME PC
                if (again.endpoint.token != firstSnap.endpoint.token) return Outcome.REFUSED
                Vlc.status(again.endpoint.host, again.vlcPort, again.vlcPassword)
                Outcome.OK
            } catch (e2: Vlc.BadAuth) {
                Outcome.REFUSED
            } catch (e2: Exception) {
                Outcome.OK_NOT_OPEN
            }
        } catch (e: Exception) {
            // VLC is not answering, but the PC attests the settings are written: VLC is
            // simply closed, and control starts when it opens.
            Outcome.OK_NOT_OPEN
        }
    }
}
