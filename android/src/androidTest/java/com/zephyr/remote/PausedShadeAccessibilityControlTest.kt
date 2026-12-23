package com.zephyr.remote

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import androidx.test.uiautomator.UiDevice
import com.bingemote.HapticTickTest
import com.bingemote.MediaControlsService
import com.bingemote.PlaybackCardDismissal
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Diagnostic only. Run this class alone; it does not exercise a touch gesture. */
@RunWith(AndroidJUnit4::class)
class PausedShadeAccessibilityControlTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext

    private data class Lease(val serial: Long, val generation: String, val delete: PendingIntent,
        val uid: Int, val postTime: Long)
    private data class Receipt(val serial: Long, val generation: String?)
    private data class NodeAt(val node: AccessibilityNodeInfo, val depth: Int)
    private data class ShadeSelection(val root: AccessibilityNodeInfo, val control: AccessibilityNodeInfo,
        val row: AccessibilityNodeInfo)

    private fun ledger(): Long = PlaybackCardDismissal.dismissedThrough(ctx)

    private fun exactPausedLease(): Lease? {
        val generation = StreamService.currentNotificationGeneration() ?: return null
        val manager = ctx.getSystemService(NotificationManager::class.java)
        val post = manager.activeNotifications.singleOrNull() ?: return null
        val n = post.notification
        if (post.id != StreamService.NOTIF_ID || post.tag != null || post.uid != ctx.applicationInfo.uid ||
            post.key != "0|${ctx.packageName}|${StreamService.NOTIF_ID}|null|${post.uid}" ||
            n.contentView == null || (n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return null
        val serial = n.extras.getLong("com.bingemote.playback_shade.RENDER_SERIAL", 0L)
        val delete = n.deleteIntent ?: return null
        if (serial <= 0 || StreamService.currentNotificationGeneration() != generation) return null
        return Lease(serial, generation, delete, post.uid, post.postTime)
    }

    private inline fun waitFor(timeoutMs: Long, ready: () -> Boolean): Boolean {
        val stop = SystemClock.uptimeMillis() + timeoutMs
        do {
            if (ready()) return true
            Thread.sleep(100)
        } while (SystemClock.uptimeMillis() < stop)
        return false
    }

    private fun notExercised(reason: String): Nothing {
        Log.i(TAG, "phase=UNEXERCISED;reason=$reason")
        throw AssertionError("Paused accessibility control not exercised: $reason")
    }

    private fun poll() {
        val done = CountDownLatch(1)
        val request = MediaControlsService.requestObservedPoll ?: notExercised("POLL_UNAVAILABLE")
        request { done.countDown() }
        if (!done.await(5, TimeUnit.SECONDS)) notExercised("POLL_TIMEOUT")
    }

    private fun isStockRow(n: AccessibilityNodeInfo): Boolean =
        n.packageName?.toString() == SYSTEM_UI && n.viewIdResourceName == "$SYSTEM_UI:id/expandableNotificationRow"

    private fun withinRow(child: AccessibilityNodeInfo, row: AccessibilityNodeInfo): Boolean {
        val target = Rect().also(child::getBoundsInScreen)
        val container = Rect().also(row::getBoundsInScreen)
        return !target.isEmpty && !container.isEmpty && container.contains(target.centerX(), target.centerY())
    }

    private fun stockAncestor(child: AccessibilityNodeInfo, root: AccessibilityNodeInfo,
        deadline: Long): AccessibilityNodeInfo {
        var match: AccessibilityNodeInfo? = null
        var node = child
        repeat(MAX_DEPTH) {
            if (SystemClock.uptimeMillis() >= deadline) notExercised("TREE_BUDGET")
            if (node == root) return match ?: notExercised("NO_SCOPED_ROW")
            val parent = node.getParent(0) ?: notExercised("INCOMPLETE_ANCESTRY")
            if (parent.windowId != root.windowId || parent == node) notExercised("TREE_CHANGED")
            if (isStockRow(parent)) {
                if (match != null) notExercised("AMBIGUOUS_ROW")
                match = parent
            }
            node = parent
        }
        notExercised("TREE_BUDGET")
    }

    private fun scanUniqueShade(automation: UiAutomation, wanted: String, deadline: Long): ShadeSelection {
        if (SystemClock.uptimeMillis() >= deadline) notExercised("TREE_BUDGET")
        // getChild(i, 0) controls prefetch, not the connection cache. The
        // public API 34 UiAutomation operation explicitly clears that cache.
        if (!automation.clearCache()) notExercised("CACHE_NOT_CLEARED")
        val root = automation.rootInActiveWindow ?: notExercised("NO_ACTIVE_WINDOW")
        val windowId = root.windowId
        if (root.packageName?.toString() != SYSTEM_UI || root.window?.isActive != true) notExercised("NOT_ACTIVE_SHADE")
        val stack = ArrayDeque<NodeAt>()
        val seen = HashSet<AccessibilityNodeInfo>()
        var target: AccessibilityNodeInfo? = null
        stack.addLast(NodeAt(root, 0))
        var discovered = 1
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            if (SystemClock.uptimeMillis() >= deadline || depth > MAX_DEPTH) notExercised("TREE_BUDGET")
            if (node.windowId != windowId || !seen.add(node)) notExercised("TREE_CHANGED")
            if (node.isVisibleToUser && node.viewIdResourceName == wanted) {
                if (target != null) notExercised("AMBIGUOUS_CONTROL")
                target = node
            }
            val childCount = node.childCount
            if (childCount > MAX_NODES - discovered) notExercised("TREE_BUDGET")
            discovered += childCount
            for (i in 0 until childCount) {
                if (SystemClock.uptimeMillis() >= deadline) notExercised("TREE_BUDGET")
                val child = node.getChild(i, 0) ?: notExercised("INCOMPLETE_TREE")
                stack.addLast(NodeAt(child, depth + 1))
            }
        }
        val control = target ?: notExercised("NO_VISIBLE_CONTROL")
        val row = stockAncestor(control, root, deadline)
        val selection = ShadeSelection(root, control, row)
        checkNodes(selection, wanted)
        return selection
    }

    private fun checkNodes(selection: ShadeSelection, wanted: String) {
        val (root, control, row) = selection
        if (control.windowId != root.windowId || row.windowId != root.windowId ||
            control.viewIdResourceName != wanted || control.contentDescription?.toString() != "Play" ||
            !control.isVisibleToUser || !row.isVisibleToUser || !isStockRow(row) || !withinRow(control, row)) {
            notExercised("ROW_CHANGED_OR_NOT_PAUSED")
        }
        if (row.actionList.none { it.id == AccessibilityNodeInfo.ACTION_DISMISS }) notExercised("DISMISS_NOT_ADVERTISED")
    }

    private fun lastCheck(automation: UiAutomation, selection: ShadeSelection, wanted: String, deadline: Long) {
        if (SystemClock.uptimeMillis() >= deadline) notExercised("TREE_BUDGET")
        if (!automation.clearCache()) notExercised("CACHE_NOT_CLEARED")
        if (!selection.control.refresh() || stockAncestor(selection.control, selection.root, deadline) != selection.row ||
            !selection.row.refresh()) notExercised("TREE_CHANGED")
        // No further walk or app Binder call after checking this active window.
        val active = automation.rootInActiveWindow ?: notExercised("NO_ACTIVE_WINDOW")
        if (active != selection.root || active.packageName?.toString() != SYSTEM_UI ||
            active.window?.isActive != true || selection.row.window?.isActive != true) notExercised("TREE_CHANGED")
        checkNodes(selection, wanted)
        if (SystemClock.uptimeMillis() >= deadline) notExercised("TREE_BUDGET")
    }

    @Test fun samePausedLeaseAccessibilityDismissControl() {
        // An accidental all-class run must never issue the diagnostic action.
        // An explicitly selected but wrong fixture is a visible non-result.
        assumeTrue(InstrumentationRegistry.getArguments().getString("paused_accessibility_control") == "isolated_api34")
        if (Build.VERSION.SDK_INT != 34 || ctx.packageName != "com.zephyr.remote.debug" ||
            Build.HARDWARE != "ranchu" || "x86_64" !in Build.SUPPORTED_ABIS) notExercised("WRONG_FIXTURE")
        val device = UiDevice.getInstance(inst)
        val automation = inst.uiAutomation
        val savedInfoFlags = automation.serviceInfo.flags
        device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
        WifiReadiness.require(ctx)
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        val originalDelay = StreamService.testStopFirstSettleMs
        val originalFresh = StreamService.testForegroundActive
        val originalPoll = MediaControlsService.disablePeriodicPoll
        val originalProbe = MediaControlsService.deleteDispositionForTest
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            StreamService.testStopFirstSettleMs = 2600L
            StreamService.testForegroundActive = false
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            if (!waitFor(5000) { MediaControlsService.requestObservedPoll != null }) notExercised("CONTROLS_NOT_READY")
            poll()
            val receipts = LinkedBlockingQueue<Receipt>(2)
            MediaControlsService.deleteDispositionForTest = { accepted ->
                if (accepted) receipts.offer(Receipt(ledger(), StreamService.currentNotificationGeneration()))
            }
            StreamService.testEvents.removeAll { it == "stop-first-attempt" || it == "owner-exit-queued" }
            if (!device.openNotification()) notExercised("SHADE_NOT_OPEN")
            poll()
            if (!waitFor(5000) { exactPausedLease() != null }) notExercised("EXACT_LEASE_UNAVAILABLE")
            val lease = exactPausedLease() ?: notExercised("EXACT_LEASE_CHANGED")
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            val wanted = "${ctx.packageName}:id/btn_play_pause"
            val deadline = SystemClock.uptimeMillis() + 5500L
            val first = scanUniqueShade(automation, wanted, deadline)
            // A second cache-cleared complete pass is a fixed part of admission,
            // not a retry: if either pass fails or identities change, do not act.
            val final = scanUniqueShade(automation, wanted, deadline)
            if (first != final) notExercised("TREE_CHANGED")
            val issueDeadline = minOf(deadline, SystemClock.uptimeMillis() + 900L)
            if (exactPausedLease() != lease || ledger() >= lease.serial || receipts.isNotEmpty()) notExercised("EXACT_LEASE_CHANGED")
            lastCheck(automation, final, wanted, issueDeadline)
            if (receipts.isNotEmpty()) notExercised("EXACT_LEASE_CHANGED")

            // The app, accessibility, logging and action calls are not atomic.
            // Synthetic UID/time identifies the expected event on the host readout.
            Log.i(TAG, "phase=BEGIN;uid=${lease.uid}")
            if (SystemClock.uptimeMillis() >= issueDeadline) notExercised("TREE_BUDGET")
            val handled = try {
                final.row.performAction(AccessibilityNodeInfo.ACTION_DISMISS)
            } catch (_: RuntimeException) {
                Log.i(TAG, "phase=ACTION_EXCEPTION")
                false
            }
            Log.i(TAG, "phase=ACTION_RETURN;handled=$handled")
            val end = SystemClock.uptimeMillis() + 3000L
            val seen = mutableListOf<Receipt>()
            while (seen.size < 2) {
                val remaining = end - SystemClock.uptimeMillis()
                if (remaining <= 0) break
                seen += receipts.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            }
            val receiptState = when {
                seen.isEmpty() -> "NONE_RECORDED"
                seen.size > 1 -> "MULTIPLE"
                seen.single() == Receipt(lease.serial, lease.generation) -> "EXACT"
                else -> "DIFFERENT"
            }
            val ledgerState = when (val current = ledger()) {
                lease.serial -> "AT_SELECTED"
                else -> if (current < lease.serial) "BELOW_SELECTED" else "ABOVE_SELECTED"
            }
            Log.i(TAG, "phase=END;receipt=$receiptState;ledger=$ledgerState")
            if (!handled || receiptState != "EXACT" || ledgerState != "AT_SELECTED") {
                throw AssertionError("Paused accessibility control did not establish the app handoff; inspect fixed categories")
            }
            // A green method is app-side evidence only. The separately collected
            // exact native event is still required to label a complete positive.
        } finally {
            try {
                automation.serviceInfo = automation.serviceInfo.apply { flags = savedInfoFlags }
                device.pressHome()
            } finally {
                StreamService.testStopFirstSettleMs = originalDelay
                StreamService.testForegroundActive = originalFresh
                MediaControlsService.deleteDispositionForTest = originalProbe
                MediaControlsService.disablePeriodicPoll = originalPoll
                ctx.stopService(bar)
                bound?.let { StreamCoordinator.release(ctx, it) }
                ctx.stopService(stream)
                HapticTickTest.clearPairingAndPrefs(ctx)
                stub.stop()
            }
        }
    }

    private companion object {
        const val TAG = "PausedShadeControl"
        const val SYSTEM_UI = "com.android.systemui"
        const val MAX_DEPTH = 48
        const val MAX_NODES = 640
    }
}
