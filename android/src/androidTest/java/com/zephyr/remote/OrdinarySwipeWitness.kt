package com.zephyr.remote

import android.app.Instrumentation
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.UiDevice

/** Read-only witness for the synthetic ordinary swipe; never passes a failed assertion. */
internal object OrdinarySwipeWitness {
    private const val SYSTEM_UI = "com.android.systemui"
    private const val ROW_ID = "$SYSTEM_UI:id/expandableNotificationRow"
    private val event = Regex("^\\s*([0-9]{9,11})\\.([0-9]{6}) +[0-9]+ +[0-9]+ +I +notification_canceled *: \\[(.*)]$")
    private val cancellation = Regex("^([^,\\[\\]]+),(-?[0-9]+)(?:,-?[0-9]+){5},[^,\\[\\]]*$")

    fun isSyntheticFixture(pkg: String) = pkg == "com.zephyr.remote.debug" &&
        Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && "x86_64" in Build.SUPPORTED_ABIS

    enum class Reason2 { PARSED_ONE, UNKNOWN }
    data class Stamp(val wall: Long, val elapsedNanos: Long)
    fun mark() = Stamp(System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())

    // This describes the remaining stock row, not the reason its physical swipe failed.
    fun dismissAction(inst: Instrumentation, pkg: String): Boolean? = runCatching {
        val automation = inst.uiAutomation
        if (!automation.clearCache()) return null
        val root = automation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != SYSTEM_UI || root.window?.isActive != true) return null
        val matches = root.findAccessibilityNodeInfosByViewId("$pkg:id/btn_play_pause")
            .filter { it.isVisibleToUser && it.contentDescription?.toString() == "Play" }
        var current: AccessibilityNodeInfo? = matches.singleOrNull()
        repeat(12) {
            val node = current ?: return null
            if (node.windowId != root.windowId) return null
            if (node.viewIdResourceName == ROW_ID && node.packageName?.toString() == SYSTEM_UI && node.isVisibleToUser) {
                return node.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_DISMISS }
            }
            current = node.getParent(0)
        }
        null
    }.getOrNull()

    fun userCancelSeen(device: UiDevice, key: String, started: Stamp, failed: Stamp): Reason2 = runCatching {
        // Matching stays in memory; shell receives no key, timestamp or external string.
        val snapshot = device.executeShellCommand(
            "timeout 3s logcat -b events -t 1024 -v threadtime -v epoch -v usec -s notification_canceled:I"
        )
        parse(snapshot, key, started, failed)
    }.getOrDefault(Reason2.UNKNOWN)

    internal fun parse(snapshot: String, key: String, started: Stamp, failed: Stamp): Reason2 {
        val wallDelta = failed.wall - started.wall
        val elapsedDelta = (failed.elapsedNanos - started.elapsedNanos) / 1_000_000
        if (started.wall <= 0L || wallDelta !in 1..20_000 || elapsedDelta !in 1..20_000 ||
            kotlin.math.abs(wallDelta - elapsedDelta) > 30 || snapshot.length > 200_000) return Reason2.UNKNOWN
        val rows = snapshot.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotBlank() }.toList()
        // UiDevice does not return a remote exit status. Only a completely parsed positive
        // row supports PARSED_ONE, never a negative or a claim of log completeness.
        if (rows.isEmpty() || rows.size > 1025 || !snapshot.endsWith("\n")) return Reason2.UNKNOWN
        var reason: Int? = null
        for (row in rows) {
            if (row == "--------- beginning of events") continue
            val value = event.matchEntire(row) ?: return Reason2.UNKNOWN
            val millis = value.groupValues[1].toLong() * 1000 + value.groupValues[2].toLong() / 1000
            val content = cancellation.matchEntire(value.groupValues[3]) ?: return Reason2.UNKNOWN
            if (content.groupValues[1] != key || millis !in started.wall..failed.wall) continue
            if (millis == started.wall || millis == failed.wall || reason != null) return Reason2.UNKNOWN
            reason = content.groupValues[2].toIntOrNull() ?: return Reason2.UNKNOWN
        }
        return if (reason == 2) Reason2.PARSED_ONE else Reason2.UNKNOWN
    }
}
