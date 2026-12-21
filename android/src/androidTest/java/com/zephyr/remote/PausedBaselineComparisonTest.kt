package com.zephyr.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        fun poll(): Long {
            val startedAt = SystemClock.elapsedRealtime()
            val pollsBefore = stub.polls.get()
            val complete = CountDownLatch(1)
            val committed = CountDownLatch(1)
            MediaControlsService.pollCommitted = { committed.countDown() }
            try {
                checkNotNull(MediaControlsService.requestObservedPoll) { "fixture poll unavailable" }.invoke { complete.countDown() }
                assertTrue("fixture poll completed (prior=$pollsBefore now=${stub.polls.get()})", complete.await(12, TimeUnit.SECONDS))
                assertTrue("fresh Paused poll was applied", committed.await(1, TimeUnit.SECONDS))
                assertTrue("fixture poll got a new status response", stub.polls.get() > pollsBefore)
                return startedAt
            } finally { MediaControlsService.pollCommitted = null }
        }
        try {
            device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
            device.executeShellCommand("wm dismiss-keyguard")
            WifiReadiness.require(ctx)
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = false
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            checkNotNull(ctx.startService(bar))
            assertTrue("fixture control service ready", waitUntil(5000) { MediaControlsService.requestObservedPoll != null })
            assertTrue("fixture shared playback notification present after ordinary service startup", waitUntil(18_000) {
                shared()?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "demo.mkv"
            })
            assertTrue("actual shade opened", device.openNotification())
            val selector = ShadeFixture.rowSelector("Play", ctx.packageName)
            val initial = ShadeFixture.row(device, "Play", timeout = 5000L, packageName = ctx.packageName)
            Log.i("PausedCompare", "initial prior to refresh: ${initial.visibleBounds} polls=${stub.polls.get()}")
            MediaControlsService.disablePeriodicPoll = true
            val pollStart = poll()
            val eligibleSince = SystemClock.elapsedRealtime()
            val row = ShadeFixture.row(device, "Play", timeout = 2500L, packageName = ctx.packageName)
            val start = ShadeFixture.bodyPoint(row)
            val record = checkNotNull(shared())
            assertEquals("fresh shared Paused row not ongoing", 0, record.notification.flags and Notification.FLAG_ONGOING_EVENT)
            val commands = stub.commands.toList()
            Log.i("PausedCompare", "before key=${record.key} flags=${record.notification.flags} channel=${record.notification.channelId} rect=${row.visibleBounds} start=$start t=$eligibleSince")
            val strike = SystemClock.elapsedRealtime()
            assertTrue("freshness bound before swipe", strike - pollStart < 3000L)
            ShadeFixture.swipeAcrossBody(device, row)
            var firstAbsent: Long? = null
            val window = SystemClock.elapsedRealtime() + 1800L
            while (SystemClock.elapsedRealtime() < window) {
                val found = device.hasObject(selector)
                if (!found && firstAbsent == null) firstAbsent = SystemClock.elapsedRealtime() - strike
                Thread.sleep(65)
            }
            val remaining = device.hasObject(selector)
            val after = SystemClock.elapsedRealtime()
            Log.i("PausedCompare", "observed firstAbsentMs=$firstAbsent rowAtEnd=$remaining activeAtEnd=${shared()?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)} deltaSincePollMs=${after - eligibleSince} upperBoundSincePollStartMs=${after - pollStart} commandsAdded=${stub.commands.size - commands.size}")
            assertEquals("fixture gesture did not click a playback action", commands, stub.commands.toList())
            val eventLog = device.executeShellCommand("logcat -b events -d -s notification_canceled")
            eventLog.lineSequence().filter { ctx.packageName in it }.toList().takeLast(10).forEach { Log.i("PausedCompare", it) }
        } finally {
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(Intent(ctx, StreamService::class.java))
            stub.stop()
            device.pressHome()
        }
    }

}
