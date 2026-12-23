package com.bingemote

import android.app.Instrumentation
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.runner.Description
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Fixed-output diagnostic only; never sends a click, reconnects the accessibility service or changes a test. */
internal class StaleMoviesHandoffProbe private constructor(private val inst: Instrumentation) {
    private val origin = AtomicReference<State<*>>()
    private val observer = Snapshot.registerApplyObserver { changed, _ ->
        for (entry in changed) {
            val state = entry as? State<*> ?: continue
            if (runCatching { state.value is Origin }.getOrDefault(false)) origin.set(state)
        }
    }
    private val worker = thread(name = "movies-handoff-probe", isDaemon = true) {
        runCatching { observe() }
    }

    private fun observe() {
        // Never query the accessibility tree during the paired launch, Phone detour, or in-flight A setup.
        val until = SystemClock.elapsedRealtime() + 60_000L
        var preCaptured = false
        while (SystemClock.elapsedRealtime() < until && !Thread.currentThread().isInterrupted) {
            val records = LoadGate.successes.toList()
            val newPc = records.any { it.kind == "vlc" && it.accepted && it.firstRow == "Folder B1" }
            val rejected = records.any { it.kind == "vlc" && !it.accepted && it.firstRow == "Folder A1" }
            if (newPc && rejected) {
                val at = SystemClock.elapsedRealtime()
                waitTo(at + 1500L)
                sample("AFTER_EARLY")
                waitTo(at + 8000L)
                sample("AFTER_LATE")
                return
            }
            if (newPc && !preCaptured) {
                // The real test may release A almost immediately after B; if already rejected, do not claim a before sample.
                preCaptured = true
                sample("BEFORE_LATE_REPLY")
            }
            Thread.sleep(75)
        }
    }

    private fun waitTo(whenAt: Long) {
        val left = whenAt - SystemClock.elapsedRealtime()
        if (left > 0L) Thread.sleep(left)
    }

    private fun sample(phase: String) {
        if (Thread.currentThread().isInterrupted) return
        val selected = runCatching { (origin.get()?.value as? Origin)?.name }.getOrNull() ?: "UNKNOWN"
        val folder = runCatching {
            val settings = inst.targetContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            if (settings.getString("moviesPhoneTreeUri", "").orEmpty().isBlank()) "EMPTY" else "CONFIGURED"
        }.getOrDefault("UNKNOWN")
        val ui = runCatching {
            val root = inst.uiAutomation.rootInActiveWindow ?: return@runCatching null
            if (root.packageName?.toString() != inst.targetContext.packageName) return@runCatching null
            fun exact(label: String) = root.findAccessibilityNodeInfosByText(label)
                .count { it.isVisibleToUser && it.text?.toString() == label }
            val p = exact("PC")
            val h = exact("Phone")
            val selector = when {
                p == 1 && h == 1 -> "UNIQUE"
                p > 1 || h > 1 -> "AMBIGUOUS"
                else -> "MISSING"
            }
            Array(3) { i -> when (i) {
                0 -> selector
                1 -> if (exact("Pick the Android movies folder first.") > 0) "PRESENT" else "ABSENT"
                else -> if (exact("Folder B1") > 0) "PRESENT" else "ABSENT"
            } }
        }.getOrNull()
        Log.i("ZephyrMoviesProbe", "ZE_ORDINARY_PHONE_HANDOFF phase=$phase;origin=$selected;folder=$folder;" +
            "selector=${ui?.get(0) ?: "UNREADABLE"};prompt=${ui?.get(1) ?: "UNKNOWN"};newerRows=${ui?.get(2) ?: "UNKNOWN"}")
    }

    fun stop() {
        worker.interrupt()
        observer.dispose()
    }

    companion object {
        fun forMethod(description: Description): StaleMoviesHandoffProbe? {
            if (description.className != "com.bingemote.MoviesStaleLoadTest" ||
                description.methodName != "lateOlderPcListingNeverOverwritesTheNewerPcListing") return null
            return StaleMoviesHandoffProbe(InstrumentationRegistry.getInstrumentation())
        }
    }
}
