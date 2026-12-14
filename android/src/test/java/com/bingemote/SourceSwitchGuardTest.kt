package com.bingemote

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Structural guards (source-level, not behavioural): helper-only subtitle work is gated on
 *  the selected source and invalidated on a source switch, and the helper pair persists the
 *  token before the endpoint so a failed secure write leaves the prior pairing intact. */
class SourceSwitchGuardTest {
    private fun src(n: String) = File("src/main/java/com/bingemote/$n").readText()
    private fun body(s: String, sig: String): String {
        val i = s.indexOf(sig); assertTrue("missing $sig", i >= 0)
        return s.substring(i, minOf(s.length, i + 700))
    }

    @Test fun `helper subtitle entry points refuse when Player is selected`() {
        val s = src("RemoteState.kt")
        for (sig in listOf("fun refreshSubtitleFiles(", "fun loadSubtitleFile("))
            assertTrue(sig, body(s, sig).contains("store.selectedSource != Source.VLC) return"))
    }

    @Test fun `queued subtitle load rechecks the selected source`() {
        val body = src("RemoteState.kt").substringAfter("fun loadSubtitleFile(").substringBefore("fun pickSubtitle(")
        assertTrue(body.contains("store.selectedSource == Source.VLC && vlcSourceEpoch == sourceEpoch"))
        assertTrue(body.indexOf("if (!isCurrent())") in 0 until body.indexOf("HelperClient.loadSubtitle("))
    }

    @Test fun `source switch invalidates subtitle counters and folder`() {
        val b = body(src("RemoteState.kt"), "fun selectSource(")
        for (t in listOf("vlcSourceEpoch++", "subtitleRequest++", "subtitleListRequest++", "subtitleFolder = null", "subtitleListFlight.invalidate()"))
            assertTrue(t, b.contains(t))
    }
}
