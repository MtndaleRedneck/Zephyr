package com.zephyr.remote

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiAutomation
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.bingemote.PlaybackCardDismissal
import com.bingemote.ShadeFixture
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import org.junit.Assert.assertTrue

/** Runs one real stock SystemUI dismissal, not a touch swipe or app-side cancel. */
internal object PausedSystemUiDismissal {
    private const val SYSTEM_UI = "com.android.systemui"
    private const val CAP = 128 * 1024
    private const val SERIAL = "com.bingemote.playback_shade.RENDER_SERIAL"
    private const val EVENT_COMMAND = "timeout 2s logcat -b events -t 256 -v threadtime -v epoch -v usec -s notification_canceled:I"
    private val event = Regex("^\\s*([0-9]{9,11})\\.([0-9]{6}) +[0-9]+ +[0-9]+ +I +notification_canceled *: \\[(.*)]$")
    private val fields = Regex("^([^,\\[\\]]+),(-?[0-9]+)(?:,-?[0-9]+){5},[^,\\[\\]]*$")
    private data class Lease(val key: String, val serial: Long, val generation: String, val postTime: Long)
    private data class NodeAt(val node: AccessibilityNodeInfo, val depth: Int)
    private data class Shade(val root: AccessibilityNodeInfo, val play: AccessibilityNodeInfo, val row: AccessibilityNodeInfo)

    enum class HostedStep { SELECT_LEASE, DISPATCH, RETIRE, OS_REASON }

    fun dismiss(inst: Instrumentation, device: UiDevice, expectedDelete: PendingIntent, goneMs: Long,
        noAcceptedReceipt: () -> Boolean = { true }) =
        dismissExact(inst, device, expectedDelete, goneMs, null, noAcceptedReceipt)

    fun dismissHosted(inst: Instrumentation, device: UiDevice, expectedDelete: PendingIntent, goneMs: Long,
        step: (HostedStep) -> Unit, noAcceptedReceipt: () -> Boolean) =
        dismissExact(inst, device, expectedDelete, goneMs, step, noAcceptedReceipt)

    private fun dismissExact(inst: Instrumentation, device: UiDevice, expectedDelete: PendingIntent, goneMs: Long,
        hostedStep: ((HostedStep) -> Unit)?, noAcceptedReceipt: () -> Boolean) {
        hostedStep?.invoke(HostedStep.SELECT_LEASE)
        val ctx = inst.targetContext
        val pkg = ctx.packageName
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && "x86_64" in Build.SUPPORTED_ABIS &&
            pkg == "com.zephyr.remote.debug") { "stock API 34 synthetic SystemUI dismissal fixture required" }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        fun exactLease(): Lease? {
            val generation = StreamService.currentNotificationGeneration() ?: return null
            val post = nm.activeNotifications.singleOrNull() ?: return null
            val n = post.notification
            val serial = n.extras.getLong(SERIAL, 0L)
            if (post.uid != ctx.applicationInfo.uid || post.id != StreamService.NOTIF_ID || post.tag != null ||
                post.key != "0|$pkg|${StreamService.NOTIF_ID}|null|${post.uid}" || n.contentView == null ||
                n.flags and Notification.FLAG_ONGOING_EVENT != 0 || n.deleteIntent != expectedDelete || serial <= 0 ||
                StreamService.currentNotificationGeneration() != generation) return null
            return Lease(post.key, serial, generation, post.postTime)
        }
        val lease = checkNotNull(exactLease()) { "exact paused app lease unavailable before native dismissal" }
        val automation = inst.uiAutomation
        val savedFlags = automation.serviceInfo.flags
        try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            val endAdmission = SystemClock.uptimeMillis() + 5_500
            val wanted = "$pkg:id/btn_play_pause"
            val first = exactShade(automation, wanted, endAdmission)
            val second = exactShade(automation, wanted, endAdmission)
            check(first == second && exactLease() == lease) { "selected paused lease changed before native dismissal" }
            check(PlaybackCardDismissal.dismissedThrough(ctx) < lease.serial && noAcceptedReceipt()) {
                "the exact paused lease already has accepted dismissal evidence"
            }
            check(automation.clearCache() && second.play.refresh() && second.row.refresh() &&
                stockAncestor(second.play, second.root, endAdmission) == second.row) { "paused shade ancestry changed" }
            check(automation.rootInActiveWindow == second.root && second.root.window?.isActive == true &&
                second.row.window?.isActive == true) { "the exact SystemUI shade is no longer active" }
            checkShade(second, wanted)
            check(noAcceptedReceipt()) { "paused receipt changed before native dismissal" }
            check(SystemClock.uptimeMillis() < endAdmission) { "paused shade selection budget expired" }
            hostedStep?.invoke(HostedStep.DISPATCH)
            val startWall = System.currentTimeMillis()
            val startMono = SystemClock.elapsedRealtime()
            assertTrue("stock SystemUI did not handle the exact Paused row dismissal",
                second.row.performAction(AccessibilityNodeInfo.ACTION_DISMISS))
            val oldRow = ShadeFixture.rowSelector("Play", pkg)
            fun retired() = nm.activeNotifications.none { post ->
                post.key == lease.key && post.notification.contentView != null &&
                    post.notification.deleteIntent == expectedDelete &&
                    post.notification.extras.getLong(SERIAL, 0L) == lease.serial
            }
            hostedStep?.invoke(HostedStep.RETIRE)
            if (hostedStep == null) {
                assertTrue("the old paused controls are still in the actual shade", device.wait(Until.gone(oldRow), goneMs))
                check(retired()) { "old paused controls lease still active after native dismissal" }
            } else {
                // UI disappearance can lead the app-visible NotificationManager retirement.
                // Neither may extend the other's one common budget or replace the OS event.
                val deadline = startMono + goneMs
                var absentAndRetired = false
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (retired()) {
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        if (remaining <= 0) break
                        if (device.wait(Until.gone(oldRow), minOf(remaining, 125L)) && retired() &&
                            SystemClock.elapsedRealtime() <= deadline) {
                            absentAndRetired = true
                            break
                        }
                    }
                    SystemClock.sleep(minOf(35L, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)))
                }
                check(absentAndRetired) { "selected Paused controls and its exact app lease did not retire within one budget" }
            }
            hostedStep?.invoke(HostedStep.OS_REASON)
            val stopWall = System.currentTimeMillis()
            val wallDelta = stopWall - startWall
            val monoDelta = SystemClock.elapsedRealtime() - startMono
            check(wallDelta in 1..15_000 && monoDelta in 1..15_000 && kotlin.math.abs(wallDelta - monoDelta) <= 30 &&
                sawOneUserDismiss(readEvents(automation), lease.key, startWall, stopWall)) {
                "no unique matching native user-dismissal record for the selected Paused row"
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = savedFlags }
        }
    }

    private fun exactShade(automation: UiAutomation, wanted: String, deadline: Long): Shade {
        check(SystemClock.uptimeMillis() < deadline && automation.clearCache()) { "cannot read stock shade cache" }
        val root = checkNotNull(automation.rootInActiveWindow) { "stock shade root missing" }
        check(root.packageName?.toString() == SYSTEM_UI && root.window?.isActive == true) { "stock shade not active" }
        val stack = ArrayDeque<NodeAt>()
        val visited = HashSet<AccessibilityNodeInfo>()
        var target: AccessibilityNodeInfo? = null
        var discovered = 1
        stack.add(NodeAt(root, 0))
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            check(SystemClock.uptimeMillis() < deadline && depth <= 48 && node.windowId == root.windowId && visited.add(node)) {
                "stock shade traversal changed or exceeded budget"
            }
            if (node.isVisibleToUser && node.viewIdResourceName == wanted) {
                check(target == null) { "visible paused control is ambiguous" }
                target = node
            }
            val count = node.childCount
            check(count <= 640 - discovered) { "stock shade traversal exceeded node budget" }
            discovered += count
            for (i in 0 until count) {
                check(SystemClock.uptimeMillis() < deadline) { "stock shade traversal exceeded time budget" }
                stack.addLast(NodeAt(checkNotNull(node.getChild(i, 0)) { "stock shade traversal incomplete" }, depth + 1))
            }
        }
        val control = checkNotNull(target) { "unique visible paused control not found in stock shade" }
        val shade = Shade(root, control, stockAncestor(control, root, deadline))
        checkShade(shade, wanted)
        return shade
    }

    private fun stockAncestor(target: AccessibilityNodeInfo, root: AccessibilityNodeInfo, deadline: Long): AccessibilityNodeInfo {
        var node = target
        var match: AccessibilityNodeInfo? = null
        repeat(32) {
            check(node.windowId == root.windowId && SystemClock.uptimeMillis() < deadline) { "stock shade ancestry changed" }
            if (node == root) return checkNotNull(match) { "stock notification row not found" }
            if (node.packageName?.toString() == SYSTEM_UI && node.viewIdResourceName == "$SYSTEM_UI:id/expandableNotificationRow") {
                check(match == null) { "stock notification row ambiguous" }
                match = node
            }
            node = checkNotNull(node.getParent(0)) { "stock shade ancestry incomplete" }
        }
        error("stock shade ancestry exceeded budget")
    }

    private fun checkShade(shade: Shade, resource: String) {
        val controlBounds = android.graphics.Rect().also(shade.play::getBoundsInScreen)
        val rowBounds = android.graphics.Rect().also(shade.row::getBoundsInScreen)
        check(shade.play.viewIdResourceName == resource && shade.play.contentDescription?.toString() == "Play" &&
            shade.play.isVisibleToUser && shade.row.isVisibleToUser && !controlBounds.isEmpty && !rowBounds.isEmpty &&
            rowBounds.contains(controlBounds.centerX(), controlBounds.centerY()) &&
            shade.row.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }) { "stock paused row cannot be dismissed exactly" }
    }

    private fun readEvents(automation: UiAutomation): String {
        val out = ByteArrayOutputStream()
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(EVENT_COMMAND)).use { input ->
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > CAP) return ""
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    internal fun sawOneUserDismiss(snapshot: String, key: String, startWall: Long, stopWall: Long): Boolean {
        if (snapshot.length > CAP || !snapshot.endsWith("\n")) return false
        var matched = false
        for (line in snapshot.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotBlank() }) {
            if (line == "--------- beginning of events" || line == "--------- switch to events") continue
            val m = event.matchEntire(line) ?: return false
            val parts = fields.matchEntire(m.groupValues[3]) ?: return false
            if (parts.groupValues[1] != key) continue
            val ms = m.groupValues[1].toLong() * 1000 + m.groupValues[2].toLong() / 1000
            if (ms < startWall || ms > stopWall) continue
            if (ms == startWall || ms == stopWall || matched || parts.groupValues[2] != "2") return false
            matched = true
        }
        return matched
    }
}
