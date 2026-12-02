package com.bingemote.robo

import android.content.Context
import com.bingemote.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

/** The header selector, the pill and the unpaired banner read one source value, and a switch sticks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SourceShownTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private class Never : CoroutineDispatcher() { override fun dispatch(context: CoroutineContext, block: Runnable) { } }

    private fun remote(tag: String): Pair<Store, RemoteState> {
        val plain = ctx.getSharedPreferences("ss-plain-$tag", 0); plain.edit().clear().commit()
        val secrets = ctx.getSharedPreferences("ss-secret-$tag", 0); secrets.edit().clear().commit()
        val store = Store(plain, secrets)
        return store to RemoteState(ctx, store, CoroutineScope(SupervisorJob() + Never()), null, Never())
    }

    @Test fun switchingSticksAndUnpairedBannerFollowsTheSelectedSource() {
        val (store, remote) = remote("a")
        assertEquals(Source.VLC, remote.shownSource)
        remote.selectSource(Source.ZEPHYR)
        assertEquals(Source.ZEPHYR, remote.shownSource)
        assertEquals(Source.ZEPHYR, store.selectedSource)
        assertFalse("nothing paired: banner state is for the shown source", remote.pairedForSelected())
        remote.refreshPairing()
        assertEquals("a refresh must not flip the switch back", Source.ZEPHYR, remote.shownSource)
        remote.selectSource(Source.VLC)
        remote.refreshPairing()
        assertEquals(Source.VLC, remote.shownSource)
    }

    @Test fun anExternalSourceChangeIsPickedUpByTheNextRefresh() {
        val (store, remote) = remote("b")
        store.selectedSource = Source.ZEPHYR
        remote.refreshPairing()
        assertEquals(Source.ZEPHYR, remote.shownSource)
    }
}
