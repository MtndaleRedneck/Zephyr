package com.zephyr.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.bingemote.HapticTickTest
import com.bingemote.MediaControlsService
import com.bingemote.ShadeFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class PausedBaselineComparisonTest {
    @Test fun observeFreshPausedSharedRowUnderIdenticalSwipe() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val mode = InstrumentationRegistry.getArguments().getString("swipeDiagnostic")
        require(mode == "motion" || mode == "accessibility")
        val automation = inst.uiAutomation
        val proofDir = java.io.File(ctx.filesDir, "swipe-discriminator").apply { mkdirs() }
        fun capture(label: String) {
            val frame = checkNotNull(automation.takeScreenshot()) { "SystemUI frame unavailable: $label" }
            try {
                java.io.File(proofDir, "$label.jpg").outputStream().use { out ->
                    check(frame.compress(Bitmap.CompressFormat.JPEG, 88, out)) { "capture failed: $label" }
                }
            } finally { frame.recycle() }
        }
        fun touchDrag(label: String, x0: Int, y: Int, x1: Int) {
            capture("$label-before")
            val down = SystemClock.uptimeMillis()
            fun input(action: Int, x: Float) {
                val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y.toFloat(), 0)
                try {
                    e.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(automation.injectInputEvent(e, true)) { "$label action $action rejected" }
                } finally { e.recycle() }
            }
            var ended = false
            try {
                input(MotionEvent.ACTION_DOWN, x0.toFloat())
                for (i in 1..16) {
                    SystemClock.sleep(17)
                    val x = x0 + (x1 - x0) * (i / 16f)
                    input(MotionEvent.ACTION_MOVE, x)
                    if (i == 8) {
                        capture("$label-mid")
                        Log.i("PausedCompare", "$label mid-frame captured with pointer down at $x,$y")
                    }
                }
                input(MotionEvent.ACTION_UP, x1.toFloat())
                ended = true
            } finally {
                if (!ended) runCatching { input(MotionEvent.ACTION_CANCEL, x1.toFloat()) }
            }
            SystemClock.sleep(250)
            capture("$label-after")
        }
        fun dismiss(label: String, node: AccessibilityNodeInfo) {
            val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id
            val offered = node.actionList.any { it.id == action }
            val accepted = if (offered) node.performAction(action) else null
            Log.i("PausedCompare", "$label accessibility diagnostic offered=$offered returned=$accepted")
        }
        val device = UiDevice.getInstance(inst)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        var bound: StreamCoordinator.Bound? = null
        val stockId = 7418
        val ordinaryId = 7419
        fun ordinary() = nm.activeNotifications.singleOrNull { it.id == ordinaryId }
        fun shared() = nm.activeNotifications.singleOrNull { it.id == StreamService.NOTIF_ID }
        fun waitUntil(ms: Long, condition: () -> Boolean): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                if (condition()) return true
                Thread.sleep(50)
            }
            return false
        }
        val commitClock = AtomicLong(0)
        data class Row(val bounds: Rect, val firstAction: Rect, val lastAction: Rect, val headerBottom: Int)
        fun currentRow(): Pair<Row, AccessibilityNodeInfo>? {
            val root = inst.uiAutomation.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != "com.android.systemui") return null
            val found = mutableListOf<Pair<Row, AccessibilityNodeInfo>>()
            var nodes = 0
            var complete = true
            fun box(n: AccessibilityNodeInfo) = Rect().also(n::getBoundsInScreen)
            fun walk(node: AccessibilityNodeInfo, depth: Int, info: MutableList<AccessibilityNodeInfo>?) {
                if (++nodes > 320 || depth > 28) { complete = false; return }
                val isRow = node.viewIdResourceName == "com.android.systemui:id/expandableNotificationRow"
                val data = if (isRow) mutableListOf<AccessibilityNodeInfo>() else info
                if (node.isVisibleToUser) data?.add(node)
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child == null) complete = false else walk(child, depth + 1, data)
                }
                if (isRow && data != null) {
                    val play = data.count { it.viewIdResourceName == "${ctx.packageName}:id/btn_play_pause" && it.contentDescription?.toString() == "Play" }
                    val back = data.filter { it.viewIdResourceName == "${ctx.packageName}:id/btn_rewind" && it.contentDescription?.toString()?.startsWith("Back ") == true }.singleOrNull()
                    val forward = data.filter { it.viewIdResourceName == "${ctx.packageName}:id/btn_forward" && it.contentDescription?.toString()?.startsWith("Forward ") == true }.singleOrNull()
                    val header = data.filter { it.viewIdResourceName == "android:id/app_name_text" }.singleOrNull()
                    if (play == 1 && back != null && forward != null && header != null) found += Row(box(node), box(back), box(forward), box(header).bottom) to node
                }
            }
            walk(root, 0, null)
            return found.singleOrNull().takeIf { complete }
        }
        try {
            device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
            device.executeShellCommand("wm dismiss-keyguard")
            WifiReadiness.require(ctx)
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = false
            MediaControlsService.pollCommitted = { commitClock.set(SystemClock.elapsedRealtime()) }
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            checkNotNull(ctx.startService(bar))
            assertTrue("fixture control service ready", waitUntil(5000) { MediaControlsService.requestObservedPoll != null })
            assertTrue("fixture shared playback notification present after ordinary service startup", waitUntil(18_000) {
                shared()?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "demo.mkv"
            })
            assertTrue("actual shade opened", device.openNotification())
            val selector = ShadeFixture.rowSelector("Play", ctx.packageName)
            val initial = ShadeFixture.row(device, "Play", timeout = 5000L, packageName = ctx.packageName)
            Log.i("PausedCompare", "initial row=${initial.visibleBounds} polls=${stub.polls.get()}")
            Log.i("PausedCompare", "diagnostic-mode=$mode")
            var stable: Pair<Row, AccessibilityNodeInfo>? = null
            val observed = waitUntil(9000L) {
                val snapshot = currentRow()
                val age = SystemClock.elapsedRealtime() - commitClock.get()
                if (snapshot != null && age in 0..1000L) stable = snapshot
                stable != null
            }
            assertTrue("direct SystemUI row and a fresh successful periodic poll", observed)
            val (row, pausedNode) = checkNotNull(stable)
            val startX = (row.bounds.right + row.lastAction.right) / 2
            val endX = row.bounds.left + 3
            val y = row.lastAction.centerY()
            val record = checkNotNull(shared())
            assertEquals("fresh shared Paused row not ongoing", 0, record.notification.flags and Notification.FLAG_ONGOING_EVENT)
            assertEquals("shared notification contains the fixture movie", "demo.mkv", record.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertTrue("safe gesture across the actual non-action body", startX < row.bounds.right - 2 && startX > row.lastAction.right + 2 &&
                y > row.headerBottom && y < row.bounds.bottom && startX - endX >= row.bounds.width() * 3 / 4)
            val copy = record.notification.clone()
            val commands = stub.commands.toList()
            val eligibleSince = commitClock.get()
            val strike = SystemClock.elapsedRealtime()
            Log.i("PausedCompare", "paused-before key=${record.key} flags=${record.notification.flags} channel=${record.notification.channelId} rect=${row.bounds} start=$startX,$y end=$endX,$y pollAgeMs=${strike-eligibleSince}")
            assertTrue("freshness bound before swipe", strike - eligibleSince in 0..1200L)
            if (mode == "motion") touchDrag("paused", startX, y, endX) else dismiss("paused", pausedNode)
            var firstAbsent: Long? = null
            val window = SystemClock.elapsedRealtime() + 1800L
            while (SystemClock.elapsedRealtime() < window) {
                val found = device.hasObject(selector)
                if (!found && firstAbsent == null) firstAbsent = SystemClock.elapsedRealtime() - strike
                Thread.sleep(65)
            }
            val remaining = device.hasObject(selector)
            val after = SystemClock.elapsedRealtime()
            Log.i("PausedCompare", "observed firstAbsentMs=$firstAbsent rowAtEnd=$remaining activeAtEnd=${shared()?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)} deltaSincePollMs=${after - eligibleSince} commandsAdded=${stub.commands.size - commands.size}")
            assertEquals("fixture gesture did not click a playback action", commands, stub.commands.toList())
            fun canceled(key: String, reason: Int): Boolean = device.executeShellCommand("logcat -b events -d -s notification_canceled")
                .lineSequence().any { it.contains("[$key,$reason,") }
            Log.i("PausedCompare", "paused-finish reason2=${canceled(record.key, 2)} shade=$remaining active=${shared() != null}")

            // Remove both services first. The comparator uses the same actual notification's
            // RemoteViews, content and channel, without a foreground owner or clear veto flags.
            // A separate id guarantees its event cannot be confused with the service cleanup.
            MediaControlsService.pollCommitted = null
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            bound = null
            ctx.stopService(Intent(ctx, StreamService::class.java))
            assertTrue("foreground services and app notifications gone before control", waitUntil(8000L) {
                !MediaControlsService.testServiceAlive && !StreamService.serving && nm.activeNotifications.isEmpty()
            })
            assertTrue("old actual shade row gone before posting control", waitUntil(5000L) { !device.hasObject(selector) })
            val stockTitle = "Swipe calibration test"
            val stockSelector = By.res("com.android.systemui", "expandableNotificationRow").hasDescendant(By.text(stockTitle))
            val stock = Notification.Builder(ctx, record.notification.channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(stockTitle)
                .setContentText("Standard Android text notification")
                .setOngoing(false)
                .build()
            nm.notify(stockId, stock)
            val stockRow = checkNotNull(device.wait(Until.findObject(stockSelector), 6000L)) { "stock notification not in the actual shade" }
            val stockBounds = stockRow.visibleBounds
            val stockRecord = checkNotNull(nm.activeNotifications.singleOrNull { it.id == stockId })
            val stockStart = stockBounds.right - stockBounds.width() / 10
            val stockEnd = stockBounds.left + 3
            val stockY = stockBounds.centerY()
            assertTrue("stock swipe starts in actual row body", stockBounds.contains(stockStart, stockY) && stockStart - stockEnd >= stockBounds.width() * 3 / 4)
            Log.i("PausedCompare", "stock-before key=${stockRecord.key} flags=${stockRecord.notification.flags} rect=$stockBounds start=$stockStart,$stockY end=$stockEnd,$stockY")
            if (mode == "motion") touchDrag("stock", stockStart, stockY, stockEnd)
            else {
                val root = checkNotNull(automation.rootInActiveWindow)
                check(root.packageName?.toString() == "com.android.systemui")
                val candidates = mutableListOf<AccessibilityNodeInfo>()
                var visits = 0
                fun find(node: AccessibilityNodeInfo, rowOwner: AccessibilityNodeInfo?) {
                    if (++visits > 320) return
                    val current = if (node.viewIdResourceName == "com.android.systemui:id/expandableNotificationRow") node else rowOwner
                    if (node.isVisibleToUser && node.text?.toString() == stockTitle && current != null) candidates += current
                    for (i in 0 until node.childCount) node.getChild(i)?.let { find(it, current) }
                }
                find(root, null)
                val exact = checkNotNull(candidates.distinct().singleOrNull()) { "exact stock row action unavailable" }
                check(Rect().also(exact::getBoundsInScreen) == stockBounds)
                dismiss("stock", exact)
            }
            val stockGone = waitUntil(3000L) { nm.activeNotifications.none { it.id == stockId } && !device.hasObject(stockSelector) }
            Log.i("PausedCompare", "stock-finish reason2=${canceled(stockRecord.key, 2)} gone=$stockGone")
            if (!stockGone) nm.cancel(stockId)
            assertTrue("stock row removed before custom control", waitUntil(5000L) { nm.activeNotifications.none { it.id == stockId } && !device.hasObject(stockSelector) })
            val clearedFlags = Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
            copy.flags = copy.flags and clearedFlags.inv()
            copy.deleteIntent = null
            nm.notify(ordinaryId, copy)
            assertTrue("ordinary clone is posted without foreground/ongoing/no-clear flags", waitUntil(5000L) {
                ordinary()?.notification?.let { it.channelId == record.notification.channelId && it.flags and clearedFlags == 0 } == true
            })
            // The shade stays open. Accept only a rigid vertical translation of the
            // same measured row and actions. The swipe moves with the row, not the screen.
            var control: Pair<Row, AccessibilityNodeInfo>? = null
            assertTrue("control actual SystemUI row found", waitUntil(8000L) {
                control = currentRow()
                control != null
            })
            val (controlRow, controlNode) = checkNotNull(control)
            val controlRecord = checkNotNull(ordinary())
            Log.i("PausedCompare", "ordinary-before key=${controlRecord.key} flags=${controlRecord.notification.flags} channel=${controlRecord.notification.channelId} rect=${controlRow.bounds} back=${controlRow.firstAction} header=${controlRow.headerBottom}")
            val dy = controlRow.bounds.top - row.bounds.top
            fun shift(r: Rect) = Rect(r).apply { offset(0, dy) }
            assertEquals("only rigid vertical translation, not a resized or otherwise reflowed row", Row(
                shift(row.bounds), shift(row.firstAction), shift(row.lastAction), row.headerBottom + dy
            ), controlRow)
            val controlY = y + dy
            assertTrue("both endpoints lie in the translated row", controlRow.bounds.contains(startX, controlY) &&
                controlRow.bounds.contains(endX, controlY) && controlY > controlRow.headerBottom)
            Log.i("PausedCompare", "ordinary-swipe start=$startX,$controlY end=$endX,$controlY translatedDy=$dy")
            if (mode == "motion") touchDrag("ordinary", startX, controlY, endX) else dismiss("ordinary", controlNode)
            val controlGone = waitUntil(4000L) { ordinary() == null && !device.hasObject(selector) }
            val controlUserClear = canceled(controlRecord.key, 2)
            assertEquals("neither custom-row swipe activated an app button", commands, stub.commands.toList())
            Log.i("PausedCompare", "ordinary-finish reason2=$controlUserClear gone=$controlGone active=${ordinary() != null}")
        } finally {
            nm.cancel(stockId)
            nm.cancel(ordinaryId)
            MediaControlsService.pollCommitted = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(Intent(ctx, StreamService::class.java))
            stub.stop()
            device.pressHome()
        }
    }

}
