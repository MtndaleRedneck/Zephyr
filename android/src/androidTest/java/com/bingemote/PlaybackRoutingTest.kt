package com.bingemote
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
class PlaybackRoutingTest {
 @Test fun notificationVolumeUsesTheRenderedNativeSource() {
  val player = TlsFakePlayer.server()
  val inst = InstrumentationRegistry.getInstrumentation()
  val ctx = inst.targetContext
  val store = Store(ctx)
  val service = android.content.Intent(ctx, MediaControlsService::class.java)
  val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
  val status = """{"state":"playing","title":"Fixture movie","length":120,"volume":80}"""
  fun awaitCard(): android.app.Notification {
   val deadline = android.os.SystemClock.elapsedRealtime() + 8000
   while (android.os.SystemClock.elapsedRealtime() < deadline) {
    val n = nm.activeNotifications.firstOrNull { it.id == 101 }?.notification
    if (n?.contentView != null) return n
    Thread.sleep(50)
   }
   error("Zephyr volume requires a rendered card")
  }
  try {
   FixtureTeardown.cleanup(ctx)
   androidx.test.uiautomator.UiDevice.getInstance(inst)
       .executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
   store.lockScreenControls = true
   store.selectedSource = Source.VLC
   ZephyrTestSeed.seed(store, "127.0.0.1", player.port)
   store.selectedSource = Source.ZEPHYR
   MediaControlsService.testVisibleDiscovery = true
   MediaControlsService.disablePeriodicPoll = true
   player.enqueue(MockResponse().setBody(status))
   ctx.startService(service)
   val readyBy = android.os.SystemClock.elapsedRealtime() + 5000
   while (MediaControlsService.requestObservedPoll == null && android.os.SystemClock.elapsedRealtime() < readyBy) Thread.sleep(25)
   val polled = java.util.concurrent.CountDownLatch(1)
   checkNotNull(MediaControlsService.requestObservedPoll).invoke { polled.countDown() }
   assertTrue(polled.await(5, TimeUnit.SECONDS))
   val row = awaitCard().contentView
   assertEquals("/control/status", player.takeRequest(2, TimeUnit.SECONDS)?.path)
   player.enqueue(MockResponse().setBody(status))
   player.enqueue(MockResponse().setBody("{}"))
   player.enqueue(MockResponse().setBody(status))
   inst.runOnMainSync {
    val view = row.apply(ctx, android.widget.FrameLayout(ctx))
    assertTrue(view.findViewById<android.view.View>(R.id.btn_vol_up).performClick())
   }
   assertEquals("/control/status", player.takeRequest(2, TimeUnit.SECONDS)?.path)
   val volume = checkNotNull(player.takeRequest(2, TimeUnit.SECONDS))
   assertEquals("/control/volume", volume.path)
   assertEquals(85, org.json.JSONObject(volume.body.readUtf8()).getInt("volume"))
  } finally {
   ctx.stopService(service)
   MediaControlsService.disablePeriodicPoll = false
   FixtureTeardown.cleanup(ctx)
   player.shutdown()
  }
 }
 @Test fun noStatusDoesNotInventSeekOrVolumeAndBackgroundUsesSelectedPlayer() = runBlocking {
  val z=TlsFakePlayer.server(); val v=MockWebServer();v.start()
  val ctx=InstrumentationRegistry.getInstrumentation().targetContext
  val s=Store(ctx);s.selectedSource=Source.ZEPHYR;ZephyrTestSeed.seed(s, "127.0.0.1", z.port)
  s.host="127.0.0.1";s.vlcPort=v.port;s.helperPort=v.port;s.vlcPassword="test"
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
  try {
   val r=RemoteState(ctx,s,scope);assertNull(r.status);r.skip(10);r.volumeStep(false)
   assertNull(z.takeRequest(1,TimeUnit.SECONDS));assertNull(v.takeRequest(1,TimeUnit.SECONDS))
   val controls=SelectedPlayback(s)
   z.enqueue(MockResponse().setBody("""{"state":"Playing","time":50,"length":500,"volume":60}"""))
   z.enqueue(MockResponse().setBody("{}"));controls.skip(30)
   assertEquals("/control/status",z.takeRequest().path)
   val seek=z.takeRequest();assertEquals("/control/seek",seek.path);assertTrue(seek.body.readUtf8().contains("80"))
   z.enqueue(MockResponse().setBody("""{"state":"Playing","time":80,"length":500}"""))
   z.enqueue(MockResponse().setBody("{}"));controls.togglePause()
   assertEquals("/control/status",z.takeRequest().path);assertEquals("/control/pause",z.takeRequest().path)
   s.selectedSource=Source.VLC
   try { controls.skip(10);fail("Source change must drop queued background command") } catch (_: IllegalStateException) {}
   assertNull("background selected Zephyr must never drive VLC",v.takeRequest(1,TimeUnit.SECONDS))
  } finally { scope.cancel();s.selectedSource=Source.VLC;ZephyrTestSeed.clear(s);z.shutdown();v.shutdown() }
 }
 @Test fun selectedZephyrGetsStatusAndCommandsWithoutVlcTraffic() = runBlocking {
  val z=TlsFakePlayer.server(); val v=MockWebServer(); v.start()
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
  val ctx=InstrumentationRegistry.getInstrumentation().targetContext
  val s=Store(ctx); s.selectedSource=Source.ZEPHYR; ZephyrTestSeed.seed(s, "127.0.0.1", z.port)
  s.host="127.0.0.1";s.vlcPort=v.port;s.helperPort=v.port;s.setupDone=true;s.vlcPassword="test"
  val r=RemoteState(ctx,s,scope)
  try {
   z.enqueue(MockResponse().setBody("""{"state":"Playing","time":50,"length":500,"volume":60,"muted":false,"fullscreen":false}"""))
   r.pollOnce(); assertEquals("/control/status",z.takeRequest(2,TimeUnit.SECONDS)!!.path)
   assertEquals(50,r.status!!.timeSec);assertFalse(r.unreachable)
   z.enqueue(MockResponse().setBody("{}"));r.skip(10)
   val skip=z.takeRequest(3,TimeUnit.SECONDS)!!;assertEquals("/control/seek",skip.path);assertTrue(skip.body.readUtf8().contains("60"))
   z.enqueue(MockResponse().setBody("{}"));r.togglePause();assertEquals("/control/pause",z.takeRequest(3,TimeUnit.SECONDS)!!.path)
   z.enqueue(MockResponse().setBody("{}"));r.volumeStep(true);assertEquals("/control/volume",z.takeRequest(3,TimeUnit.SECONDS)!!.path)
   assertNull("selected Zephyr must never talk to VLC/helper",v.takeRequest(1,TimeUnit.SECONDS))
  } finally { scope.cancel();s.selectedSource=Source.VLC;ZephyrTestSeed.clear(s);z.shutdown();v.shutdown() }
 }
}
