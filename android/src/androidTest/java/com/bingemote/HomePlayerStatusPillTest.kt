package com.bingemote

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class HomePlayerStatusPillTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device = UiDevice.getInstance(inst)

    private fun openHome() {
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("screen", "main"))
    }

    @Test fun pairedHomeStartsCheckingAndWaitsForAuthenticatedReply() {
        val server = TlsFakePlayer.server()
        val store = Store(ctx)
        try {
            store.setupDone = true
            store.selectedSource = Source.ZEPHYR
            ZephyrTestSeed.seed(store, "127.0.0.1", server.port)
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    if (request.path == "/control/status") okhttp3.mockwebserver.MockResponse()
                        .setBody("""{"state":"stopped"}""").setBodyDelay(2, TimeUnit.SECONDS)
                    else okhttp3.mockwebserver.MockResponse().setResponseCode(404)
            }
            openHome()
            assertTrue(device.wait(Until.hasObject(By.text("Checking")), 10000))
            assertFalse(FreshUi.has("Connected"))
            device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "home-player-status-checking.png"))
            assertTrue(device.wait(Until.hasObject(By.text("Connected")), 15000))
            device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "home-player-status-connected.png"))
        } finally {
            ZephyrTestSeed.clear(store)
            store.selectedSource = Source.VLC
            server.shutdown()
        }
    }
}
