package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.runner.Description
import org.junit.runner.notification.RunListener
import java.net.HttpURLConnection
import java.net.URL

/**
 * Emulator tests talk to local stub VLCs, not to a real PC helper. In the product every VLC request goes through the
 * helper relay (pinned TLS); here the one transport seam is pointed at the stub named by the Store the test seeded
 * (host, vlcPort, vlcPassword), exactly like the pre-relay client did. Tests that need the relay path or a different
 * transport replace Vlc.transport themselves and restore it. Test source only: nothing here ships. Enabled by instrumented.sh with -e listener.
 */
class StubVlcTransportListener : RunListener() {
    override fun testRunStarted(description: Description?) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Vlc.transport = { page, query, connectMs, readMs ->
            // A fresh Store per request: tests wipe and re-create the encrypted prefs (new keyset), so a Store kept from an earlier test would read nothing.
            val store = Store(ctx)
            // Same source the product reads (one locked read of the stored pairing, falling back to the plain saved fields).
            val snap = runCatching { store.helperVlcSnapshot() }.getOrNull()
            val host = snap?.endpoint?.host ?: store.host
            val port = snap?.vlcPort ?: store.vlcPort
            val pw = snap?.vlcPassword ?: store.vlcPassword
            val url = "http://$host:$port/requests/$page" + (if (query.isEmpty()) "" else "?$query")
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = connectMs; c.readTimeout = readMs
                val creds = android.util.Base64.encodeToString(":$pw".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                c.setRequestProperty("Authorization", "Basic $creds")
                try { c.connect() } catch (e: java.net.SocketTimeoutException) { throw Vlc.ConnectTimeout("VLC did not answer in time.") }
                when (c.responseCode) {
                    200 -> c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    401 -> throw Vlc.BadAuth("VLC rejected the password.")
                    else -> throw Vlc.VlcError("VLC answered with error ${c.responseCode}.")
                }
            } catch (e: Vlc.BadAuth) { throw e }
            catch (e: Vlc.VlcError) { throw e }
            catch (e: Vlc.ConnectTimeout) { throw e }
            catch (e: Exception) { throw Vlc.Unreachable(e.message ?: "Could not reach VLC.") }
            finally { try { c.inputStream.use { it.readBytes() } } catch (_: Exception) { try { c.errorStream?.use { it.readBytes() } } catch (_: Exception) {} } }
        }
    }
}
