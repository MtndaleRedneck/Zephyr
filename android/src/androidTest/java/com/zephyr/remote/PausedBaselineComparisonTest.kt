package com.zephyr.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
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
        val device = UiDevice.getInstance(inst)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        var bound: StreamCoordinator.Bound? = null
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
        data class Row(val bounds: Rect, val firstAction: Rect, val headerBottom: Int)
        fun currentRow(): Row? {
            val root = inst.uiAutomation.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != "com.android.systemui") return null
            val found = mutableListOf<Row>()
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
                    val header = data.filter { it.viewIdResourceName == "android:id/app_name_text" }.singleOrNull()
                    if (play == 1 && back != null && header != null) found += Row(box(node), box(back), box(header).bottom)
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
            var stable: Row? = null
            val observed = waitUntil(9000L) {
                val snapshot = currentRow()
                val age = SystemClock.elapsedRealtime() - commitClock.get()
                if (snapshot != null && age in 0..1000L) stable = snapshot
                stable != null
            }
            assertTrue("direct SystemUI row and a fresh successful periodic poll", observed)
            val row = checkNotNull(stable)
            val startX = (row.bounds.left + row.firstAction.left) / 2
            val endX = row.bounds.right - 3
            val y = row.firstAction.centerY()
            val record = checkNotNull(shared())
            assertEquals("fresh shared Paused row not ongoing", 0, record.notification.flags and Notification.FLAG_ONGOING_EVENT)
            assertEquals("shared notification contains the fixture movie", "demo.mkv", record.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertTrue("safe gesture across the actual non-action body", startX > row.bounds.left + 2 && startX < row.firstAction.left - 2 &&
                y > row.headerBottom && y < row.bounds.bottom && endX - startX >= row.bounds.width() * 3 / 4)
            val commands = stub.commands.toList()
            val eligibleSince = commitClock.get()
            val strike = SystemClock.elapsedRealtime()
            Log.i("PausedCompare", "before key=${record.key} flags=${record.notification.flags} channel=${record.notification.channelId} rect=${row.bounds} start=$startX,$y end=$endX,$y pollAgeMs=${strike-eligibleSince}")
            assertTrue("freshness bound before swipe", strike - eligibleSince in 0..1200L)
            assertTrue("physical gesture injected", device.swipe(startX, y, endX, y, 15))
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
            val eventLog = device.executeShellCommand("logcat -b events -d -s notification_canceled")
            eventLog.lineSequence().filter { ctx.packageName in it }.toList().takeLast(10).forEach { Log.i("PausedCompare", it) }
        } finally {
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
