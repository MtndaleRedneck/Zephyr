package com.bingemote

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class InactiveYourPcStatusTest {
    @Test fun savedInactivePlayerIsNotConnectedUntilItsOwnAuthenticatedReply() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val device = UiDevice.getInstance(inst)
        val server = TlsFakePlayer.server()
        val store = Store(ctx)
        try {
            store.setupDone = true
            store.selectedSource = Source.VLC
            ZephyrTestSeed.seed(store, "127.0.0.1", server.port)
            server.enqueue(MockResponse().setBody("""{"state":"stopped"}""").setBodyDelay(2, TimeUnit.SECONDS))
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("screen", "settings"))
            val row = device.wait(Until.findObject(By.text("Zephyr PC")), 30000)
            assertNotNull(row)
            row!!.click()
            assertNotNull(device.wait(Until.findObject(By.text("Checking connection")), 4000))
            assertFalse(FreshUi.has("Connected"))
            assertEquals("/control/status", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertNotNull(device.wait(Until.findObject(By.text("Connected")), 10000))
            assertNotNull(device.wait(Until.findObject(By.text("Phone can't connect?")), 3000))
            device.pressBack()
        } finally {
            ZephyrTestSeed.clear(store)
            server.shutdown()
        }
    }
}
