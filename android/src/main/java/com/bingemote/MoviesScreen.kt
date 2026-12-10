package com.bingemote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.animation.core.animateFloat
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.zephyr.remote.PhoneMovies
import com.zephyr.remote.StreamCoordinator
import com.zephyr.remote.ZephyrClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** File origin for the Movies screen: PC = the existing
 * PC-folder behavior; Phone = browse the assigned Android folder and stream to
 * the Zephyr Player. File-level (not local) because the K2 compiler crashes on
 * enum-entry access from nested Compose lambdas over a function-local enum. */
enum class Origin(val label: String) { PC("PC"), PHONE("Phone") }

/**
 * The movies folder picked in Settings, on the TV-couch model: it opens there and never
 * climbs above it. Touch only: tap a folder to open it, tap a movie to play it,
 * "Up one folder" walks back out but never above the assigned folder.
 */

/** Root argument for load() in the current listing mode. Helper mode lists
 *  folder-relative paths ("" is the folder root) and its jail rejects rooted
 *  paths; VLC mode takes absolute paths. Passing the absolute root while the
 *  helper is active breaks the listing - the changed-root reconnect bug. */
internal fun rootArgForMode(helperMode: Boolean, absRoot: String): String =
    if (helperMode) "" else absRoot

@Composable
fun MoviesScreen(remote: RemoteState, listState: LazyListState, onBack: () -> Unit, demoResumeAsk: Boolean = false, demoPhone: Boolean = false, demoStarting: Boolean = false) {
    val scope = rememberCoroutineScope()
    val root = remote.store.moviesPath.trim()
    var path by remember { mutableStateOf(root) }
    var items by remember { mutableStateOf<List<BrowseItem>>(emptyList()) }
    // The last good PC listing (rows + path): switching back to the PC tab shows THESE while
    // the fresh load runs, instead of a full-screen "Loading...".
    var pcCache by remember { mutableStateOf<Pair<List<BrowseItem>, String>?>(null) }
    // One-shot signal consumed by the LaunchedEffect after load()'s declaration (local
    // functions can only reference locals declared above them, and load is declared later).
    var pairingChangedReload by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    // Orders loader results: a superseded load must not write items/path/loading/error (see LoadGate).
    val gate = remember { LoadGate() }
    // Where each folder was scrolled to before we walked into a child, so ".." lands
    // you back on the folder you came from instead of the top of the list.
    val scrollStack = remember { mutableStateListOf<Triple<String, Int, Int>>() }

    var origin by remember { mutableStateOf(if (demoPhone && BuildConfig.DEBUG) Origin.PHONE else Origin.PC) }
    val context = LocalContext.current
    // Asked ONCE at the first phone stream on Android 13+ so the stream service's
    // Stop action shows (teardown C1); the flag lives in the store, never nags again.
    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun askStreamNotifPermissionOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        if (remote.store.notifPermissionAsked) return
        remote.store.notifPermissionAsked = true
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    // Stack of (SAF folder document URI, display name) below the assigned tree root
    // (SAF has no parent lookup, so the stack is how "up" and the breadcrumb work).
    val phoneStack = remember { mutableStateListOf<Pair<Uri, String>>() }
    // Movie doc-uri string -> its sidecar subtitle URIs (same folder, matching base name).
    var phoneSubs by remember { mutableStateOf<Map<String, List<Uri>>>(emptyMap()) }

    fun phoneTree(): Uri? = remote.store.moviesPhoneTreeUri.takeIf { it.isNotBlank() }?.let(Uri::parse)

    // VLC closed? The helper (always in the tray) lists and plays instead. In helper mode
    // paths are relative to the movies folder.
    var viaHelper by remember { mutableStateOf(false) }
    // PC origin browsing the Zephyr Player's /library instead (selected source).
    var viaZephyr by remember { mutableStateOf(false) }
    // The player's OWN at-root flag: its paths are relative, so they can never be
    // compared to the (absolute) VLC folder (teardown C4).
    var zephyrAtRoot by remember { mutableStateOf(true) }
    // Remembered (C17): a recomposition must not force a folder refetch mid-browse.
    var zephyrFolder by remember { mutableStateOf<String?>(null) }
    // In-flight guard: a double-tap must not start two movies (two VLCs, two soundtracks).
    var starting by remember { mutableStateOf(demoStarting && BuildConfig.DEBUG) }
    // The row the spinner sits on while the PC starts that movie (no text, just the spinner).
    var startingPath by remember { mutableStateOf<String?>(if (demoStarting && BuildConfig.DEBUG) "demo://m1" else null) }
    // Pairing token of the PC the shown movie list came from; a play after a re-pair is refused, not sent to the new PC.
    var listedZ by remember { mutableStateOf<Store.ZephyrTarget?>(null) }   // Zephyr listing: the Player the list came from
    var listedVlc by remember { mutableStateOf<Store.HelperVlcSnapshot?>(null) }   // direct-VLC listing: the whole target it came from
    var listedTok by remember { mutableStateOf<String?>(null) }
    // PC unreachable: the same state the home hero reads. The approved Movies design shows
    // the orange reconnect banner under the header and reloads by itself when the PC is back.
    val lost = !remote.pcReachable && !remote.expectingVlc
    // The PC found a saved place in this movie: offer Resume / Start over (Preview 1).
    var resumeAsk by remember {
        mutableStateOf(
            // CI screenshot state (debug builds only): the dialog as he'd see it.
            if (demoResumeAsk && BuildConfig.DEBUG) ResumeAsk("demo.mkv", 34 * 60 + 12, 110 * 60 + 24) else null,
        )
    }

    /** Ask the PC to play a movies-folder file. resume: null = ask if a saved place
     * exists; true = resume; false = start over. */
    fun startPlay(relPath: String, resume: Boolean?) {
        if (starting) return
        // Only the Zephyr branch can fail here and it takes no pairing lock; the VLC snapshot is taken on the IO thread below (playMovie).
        if (remote.store.selectedSource == Source.ZEPHYR) { try { StreamTarget.capture(remote.store) } catch (e: Exception) { error = e.message; return } }
        starting = true
        val playTok = if (remote.store.selectedSource == Source.ZEPHYR) null else listedTok
        scope.launch(Dispatchers.IO) {
            try {
                val snap = remote.store.helperVlcSnapshot()   // helper target and VLC credentials from one consistent read
                val ep = snap.endpoint
                if (playTok != null && ep.token != playTok) {   // re-paired since the list loaded: nothing is sent
                    withContext(Dispatchers.Main) { error = "The PC changed since this list loaded. Open Movies again." }
                    return@launch
                }
                val resp = HelperClient.playMovie(
                    ep.host, ep.port, ep.token, relPath,
                    snap.vlcPort, snap.vlcPassword, fullscreen = true, resume = resume,
                )
                // Screen was dark: the tap only woke the PC. Nothing else happens - the
                // press sink was the feedback, and the next tap plays normally.
                if (resp.optBoolean("woke", false)) return@launch
                val ask = resp.optJSONObject("ask")
                if (ask != null) {
                    withContext(Dispatchers.Main) {
                        resumeAsk = ResumeAsk(relPath, ask.optLong("position", 0), ask.optLong("length", 0))
                    }
                } else {
                    remote.expectVlcStarting()
                    remote.retry()
                    withContext(Dispatchers.Main) { onBack() }
                }
            } catch (e: HelperClient.BadToken) {
                // A revoked pairing is never "the movie failed": route to pair-again and
                // say so (round-8 N-5).
                withContext(Dispatchers.Main) {
                    remote.onHelperBadToken()
                    error = e.message ?: "The PC rejected the pairing token."
                }
            } catch (e: Exception) {
                // Typed phone-safe wording (Unreachable, ConnectTimeout) passes through; a
                // raw exception message (e.g. a JSON parse error) is never shown (round-7 S6-2).
                withContext(Dispatchers.Main) { error = e.message?.takeIf { e is HelperClient.Unreachable || e is HelperClient.ConnectTimeout } ?: "The PC could not start the movie." }
            } finally { starting = false }
        }
    }

    fun atRoot(p: String) =
        if (viaZephyr) zephyrAtRoot
        else if (viaHelper) p.isEmpty()
        else root.isNotEmpty() && p.trimEnd('\\', '/').equals(root.trimEnd('\\', '/'), ignoreCase = true)

    fun show(raw: List<BrowseItem>, dir: String, helperAtRoot: Boolean, restore: Pair<Int, Int>? = null) {
        // Locked to the assigned folder: no "up" once we are standing on it. The helper's
        // listing has no ".." row of its own, so make one from the relative path.
        val up = when {
            atRoot(dir) || helperAtRoot -> emptyList()
            // The Zephyr player's list has no ".." rows: make one from the relative path,
            // like the helper path does.
            viaHelper || viaZephyr -> listOf(BrowseItem(name = "..", isDir = true, path = dir.substringBeforeLast('\\', ""), uri = "", sizeBytes = 0L))
            else -> raw.filter { it.name == ".." }
        }
        val dirs = raw.filter { it.isDir && it.name != ".." }
        val files = raw.filter { !it.isDir && isVideoFile(it.name) }
        items = up + dirs + files
        path = dir
        loading = false
        scope.launch {
            if (restore != null) listState.scrollToItem(restore.first, restore.second)
            else listState.scrollToItem(0)
        }
    }

    /** Absolute VLC path -> helper path relative to the movies folder. */
    fun toRel(dir: String): String {
        val root = remote.store.moviesPath.trim().trimEnd('\\', '/')
        if (root.isEmpty()) return ""
        val d = dir.trimEnd('\\', '/')
        return when {
            d.equals(root, ignoreCase = true) -> ""
            d.startsWith(root, ignoreCase = true) -> d.substring(root.length).trimStart('\\', '/')
            else -> ""
        }
    }

    /** Helper-relative path -> absolute VLC path. */
    fun toAbs(rel: String): String {
        val root = remote.store.moviesPath.trim().trimEnd('\\', '/')
        return if (rel.isEmpty()) root else root + "\\" + rel
    }

    fun loadPhone(restore: Pair<Int, Int>? = null) {
        val g = gate.bump()
        if (demoPhone && BuildConfig.DEBUG) {
            // CI screenshot state only: fake phone listing, no SAF access.
            items = listOf(
                BrowseItem(name = "Documentaries", isDir = true, path = "demo://d1", uri = "demo://d1", sizeBytes = 0L),
                BrowseItem(name = "The Big Example Movie (2024).mkv", isDir = false, path = "demo://m1", uri = "demo://m1", sizeBytes = 4_280_000_000L),
                BrowseItem(name = "Another Sample Film.mp4", isDir = false, path = "demo://m2", uri = "demo://m2", sizeBytes = 1_640_000_000L),
            ) + (if (DebugRig.manyMovies) (1..40).map { BrowseItem(name = "Demo Film %02d.mkv".format(it), isDir = false, path = "demo://x$it", uri = "demo://x$it", sizeBytes = 1_000_000_000L) } else emptyList())
            loading = false
            error = null
            return
        }

        val tree = phoneTree()
        if (tree == null) {
            loading = false
            items = emptyList()
            error = "Pick the Android movies folder first."
            return
        }
        loading = true
        error = null
        scope.launch {
            try {
                val folder = phoneStack.lastOrNull()?.first
                    ?: PhoneMovies.childUri(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
                val listing = withContext(Dispatchers.IO) { PhoneMovies.list(context, tree, folder) }
                if (!gate.isCurrent(g)) return@launch
                val rows = mutableListOf<BrowseItem>()
                if (!listing.atRoot) rows.add(BrowseItem(name = "..", isDir = true, path = "", uri = "", sizeBytes = 0L))
                listing.folders.forEach { f -> rows.add(BrowseItem(name = f.name, isDir = true, path = f.uri.toString(), uri = f.uri.toString(), sizeBytes = 0L)) }
                listing.movies.forEach { m -> rows.add(BrowseItem(name = m.name, isDir = false, path = m.uri.toString(), uri = m.uri.toString(), sizeBytes = m.sizeBytes)) }
                phoneSubs = listing.movies.associate { it.uri.toString() to it.subtitles }
                items = rows
                loading = false
                scope.launch { if (restore != null) listState.scrollToItem(restore.first, restore.second) else listState.scrollToItem(0) }
            } catch (e: Exception) {
                if (!gate.isCurrent(g)) return@launch
                loading = false
                error = plainPlayerError(e, "Couldn't open that folder on the phone.")
            }
        }
    }

    /** Phone-origin tap on a movie: serve it and hand the URL to the SELECTED
     *  target. Zephyr PC takes the Zephyr play call; VLC PC gets the same URL
     *  through VLC's in_play. No silent fallback between targets.
     *  Sidecar subtitles ride as :input-slave options on the VLC route. */
    fun streamPlay(item: BrowseItem) {
        if (starting) return
        askStreamNotifPermissionOnce()
        val toZephyr = remote.store.selectedSource == Source.ZEPHYR
        if (toZephyr && remote.store.zephyrTarget() == null) {
            error = "Not paired with the Zephyr Player yet."
            return
        }
        // Connection gate, before anything starts: no service, no "Serving a movie" notification while the PC is not
        // connected. Only unreachable gates; vlcClosed / vlcRefused keep their own failure path below.
        // Same test as the status pill: the Zephyr Player answers for itself; a VLC target is also reachable while the PC helper answers.
        if (if (toZephyr) remote.unreachable else !remote.pcReachable) {
            error = "The PC isn't connected. Connect, then pick the movie."
            return
        }
        starting = true
        scope.launch(Dispatchers.IO) {
            var serviceStarted = false
            var bound: StreamCoordinator.Bound? = null
            try {
                val receiver = StreamTarget.capture(remote.store)   // locked pairing read stays off Main; same failure message via the catch below
                bound = StreamCoordinator.bind(context)
                serviceStarted = true
                try {
                    val movieUri = Uri.parse(item.uri)
                    val (url, subs) = StreamCoordinator.handoff(bound, movieUri, item.name, phoneSubs[item.uri] ?: emptyList())
                    // The name rides along so the PC can ask VLC to show it (:meta-title):
                    // for a file without an embedded title tag, VLC's window shows his saved
                    // file name instead of the relay id.
                    StreamTarget.play(receiver, url, subs, item.name)
                    // Remember what he started and when: VLC's reported title for a phone serve
                    // is the helper's relay id, then the file's embedded tag - never the name he
                    // gave the file - so the now-playing card and shade bar show this name. The
                    // stamp tells the shade bar that VLC's slow answers while it opens the
                    // stream are expected, not a dead PC. And make sure the bar is running.
                    val played = Store(context)
                    played.lastStreamPlayName = item.name
                    played.lastStreamPlayAt = System.currentTimeMillis()
                    MediaControls.sync(context, played)
                    bound.server.armAwaitingFirstFetch()   // whole attempt succeeded: keep the service until the player's first fetch (or 30 s)
                } finally {
                    StreamCoordinator.release(context, bound)
                }
                withContext(Dispatchers.Main) { onBack() }
            } catch (e: Exception) {
                // The tap started the service; a failed handoff or play must not leave it running.
                if (serviceStarted) StreamCoordinator.stopAfterFailedStart(context, bound)
                withContext(Dispatchers.Main) { error = plainPlayerError(e, "Couldn't start the stream.") }
            } finally { starting = false }
        }
    }

    fun loadVlc(dir: String, restore: Pair<Int, Int>?) {
        val g = gate.bump()
        loading = true
        error = null
        scope.launch {
            try {
                val (raw, listedSnap) = withContext(Dispatchers.IO) {
                    val s = remote.store.helperVlcSnapshot()
                    Vlc.browse(s.endpoint.host, s.vlcPort, s.vlcPassword, dir) to s
                }
                if (!gate.successCurrent("vlc", g, raw)) return@launch
                listedVlc = listedSnap
                show(raw, dir, false, restore)
                pcCache = items to path
            } catch (e: Exception) {
                if (!gate.isCurrent(g)) return@launch
                loading = false
                // Only a dead VLC/PC shows the connection message; a VLC error (bad folder,
                // VLC itself upset) is shown where he is - no mode flip, no jump to the top.
                error = if (e is Vlc.Unreachable)
                    "Couldn't open that folder. Check the Movies folder in Settings, and that the PC is on."
                else e.message ?: "Couldn't open that folder."
            }
        }
    }

    fun loadHelper(rel: String, restore: Pair<Int, Int>? = null, healed: Boolean = false) {
        val g = gate.bump()
        loading = true
        error = null
        scope.launch {
            try {
                val (raw, listEp) = withContext(Dispatchers.IO) {
                    val s = remote.store.helperEndpoint()
                    HelperClient.listMovies(s.host, s.port, s.token, rel) to s
                }
                if (!gate.isCurrent(g)) return@launch
                listedTok = listEp.token
                val rows = raw.map { (name, dir) ->
                    BrowseItem(name = name, isDir = dir, path = if (rel.isEmpty()) name else "$rel\\$name", uri = "", sizeBytes = 0L)
                }
                show(rows, rel, rel.isEmpty(), restore)
                pcCache = items to path
            } catch (e: Exception) {
                if (!gate.isCurrent(g)) return@launch
                // Self-heal once: the PC may have lost or never received the folder. If the
                // PC's copy is empty or different, re-save the phone's copy and retry.
                if (!healed && remote.store.helperToken.isNotBlank() && remote.store.moviesPath.isNotBlank()) {
                    // heal: null = none, "push" = PC folder was blank and we pushed
                    // the phone's copy, "pull" = PC had a different folder and won.
                    val heal = withContext(Dispatchers.IO) {
                        try {
                            // Strict read: a failed get throws and lands in the catch
                            // below (no heal) - an unknown PC state must never look
                            // like "PC has none" and trigger a push over its folder.
                            val hep = remote.store.helperEndpoint()   // read and push target the same PC
                            val onPc = HelperClient.getMoviesFolderStrict(hep.host, hep.port, hep.token)
                            if (onPc.isBlank()) {
                                // Superseded while this IO ran: no PC write. (Check-then-act: narrows, does not remove, the window.)
                                if (!gate.isCurrent(g)) return@withContext null
                                // A re-pair since the read means the PC that answered is not the stored one: no push to the new PC.
                                if (remote.store.helperEndpoint().token != hep.token) return@withContext null
                                HelperClient.setMoviesFolder(hep.host, hep.port, hep.token, remote.store.moviesPath.trim())
                                "push"
                            } else if (!onPc.trim().equals(remote.store.moviesPath.trim(), ignoreCase = true)) {
                                // The PC's setting wins: pull its folder instead of
                                // pushing the phone's stale copy over it.
                                if (!gate.isCurrent(g)) return@withContext null // superseded: no Store write (narrow check-then-act)
                                // Lands only while the pairing is still the one the read targeted.
                                if (!remote.store.setMoviesPathIfSnapshot(onPc, hep)) return@withContext null
                                "pull"
                            } else null
                        } catch (e2: Exception) { null }
                    }
                    if (!gate.isCurrent(g)) return@launch
                    if (heal == "pull") {
                        // The folder changed under us: the relative path we were
                        // loading belongs to the old folder and may not exist under
                        // the new root, and saved navigation state is stale. Start
                        // at the new root, same as a folder change while connected.
                        scrollStack.clear()
                        loadHelper("", null, healed = true)
                        return@launch
                    }
                    if (heal == "push") { loadHelper(rel, restore, healed = true); return@launch }
                }
                if (e is HelperClient.ConnectTimeout) {
                    // The PC app can't answer at all - fall back to VLC for this listing.
                    viaHelper = false
                    loadVlc(toAbs(rel), restore)
                    return@launch
                }
                loading = false
                if (e is HelperClient.BadToken) {
                    // A revoked pairing is never "the folder failed": same pair-again
                    // route as the play path (round-9 N9-10).
                    remote.onHelperBadToken()
                }
                error = e.message?.takeIf { e is HelperClient.Unreachable || e is HelperClient.ConnectTimeout || e is HelperClient.BadToken } ?: "Couldn't open that folder on the PC."
            }
        }
    }

    /** PC origin with Zephyr as the selected source: browse the player's /library. */
    fun loadZephyr(rel: String, restore: Pair<Int, Int>? = null) {
        val g = gate.bump()
        if (remote.store.zephyrTarget() == null) {
            loading = false
            error = "Zephyr PC isn't paired yet - pair it in Settings > Connected Sources."
            return
        }
        loading = true
        error = null
        scope.launch {
            try {
                val (zt, listed) = withContext(Dispatchers.IO) {
                    val t = remote.store.zephyrTarget()
                        ?: throw java.io.IOException("Zephyr PC isn't paired yet - pair it in Settings > Connected Sources.")
                    val listed = ZephyrClient.libraryList(t, rel)
                    if (!t.same(remote.store.zephyrTarget())) throw java.io.IOException("The PC changed while this loaded. Open Movies again.")   // the answer belongs to the PC it was asked of
                    t to listed
                }
                val (atRootZ, rows) = listed
                if (!gate.isCurrent(g)) return@launch
                listedZ = zt
                zephyrAtRoot = atRootZ
                show(rows.map { (name, dir) ->
                    BrowseItem(name = name, isDir = dir, path = if (rel.isEmpty()) name else "$rel\\$name", uri = "", sizeBytes = 0L)
                }, rel, atRootZ, restore)
                pcCache = items to path
            } catch (e: Exception) {
                if (!gate.isCurrent(g)) return@launch
                loading = false
                error = plainPlayerError(e, "Couldn't open that folder on the Zephyr Player.")
            }
        }
    }

    /** PC-origin file tap with Zephyr selected: the player opens its own local file. */
    fun startZephyrPlay(rel: String) {
        if (starting) return
        starting = true
        scope.launch(Dispatchers.IO) {
            try {
                val zt = remote.store.zephyrTarget()
                    ?: throw java.io.IOException("Zephyr PC isn't paired yet - pair it in Settings > Connected Sources.")
                // The list came from one Player; play only there (the client also refuses a changed pairing).
                if (listedZ != null && !listedZ!!.same(zt)) throw java.io.IOException("The PC changed since this list loaded. Open Movies again.")
                if (zephyrFolder == null) { val f = ZephyrClient.libraryFolder(zt); if (!zt.same(remote.store.zephyrTarget())) throw java.io.IOException("The PC changed since this list loaded. Open Movies again."); zephyrFolder = f }
                val folder = zephyrFolder.orEmpty().trimEnd('\\')
                if (folder.isBlank()) throw java.io.IOException("No movies folder picked on the PC yet - pick one in the player Settings.")
                val abs = (folder + "\\" + rel).replace('\\', '/')
                val uri = "file:///" + android.net.Uri.encode(abs, "/:")
                ZephyrClient.play(zt, uri, emptyList())
                withContext(Dispatchers.Main) { onBack() }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { error = plainPlayerError(e, "Couldn't play that one.") }
            } finally { starting = false }
        }
    }

    fun load(dir: String, restore: Pair<Int, Int>? = null) {
        // Selected-source routing: with Zephyr selected the PC origin IS the player.
        if (remote.store.selectedSource == Source.ZEPHYR) {
            viaHelper = false
            viaZephyr = true
            loadZephyr(toRel(dir), restore)
            return
        }
        viaZephyr = false
        if (!remote.pcReachable) { gate.bump(); loading = false; return }
        if (viaHelper) { loadHelper(dir, restore); return }
        // The PC app first (it answers instantly whether VLC is open or closed - the same
        // order as the Settings folder picker); VLC is only the fallback. This skips the
        // 4-second wait on a closed VLC that made the tab feel slow.
        if (remote.store.helperToken.isNotBlank()) {
            viaHelper = true
            loadHelper(toRel(dir), restore)
            return
        }
        loadVlc(dir, restore)
    }

    /** The shown PC listing belongs to the source and pairing it was loaded under: a re-pair
     *  or a source change since makes every shown item the OLD PC's path (same guard as
     *  the sibling app's Movies tab). */
    fun listingPairingStale(): Boolean {
        val wantZephyr = remote.store.selectedSource == Source.ZEPHYR
        return when {
            wantZephyr != viaZephyr -> true   // the listing came from the other source entirely
            viaZephyr -> listedZ != null && !listedZ!!.same(remote.store.zephyrTarget())
            viaHelper -> listedTok != null && listedTok != remote.store.helperEndpoint().token
            else -> listedVlc != null && !remote.store.helperVlcSnapshot().sameTarget(listedVlc)
        }
    }

    /** A stale listing is never shown on the new PC: drop it and reload from the current
     *  pairing's root instead (the same self-refresh the reconnect banner does). */
    fun reloadAfterPairingChange() {
        error = "The pairing changed. Reloaded the folder from the current PC."
        items = emptyList()
        pcCache = null
        scrollStack.clear()
        resumeAsk = null
        pairingChangedReload = true   // consumed by the LaunchedEffect below load()
    }

    // The reload a stale-listing rejection asked for (declared here because load() is local).
    // load(root) is the root in every mode: toRel(root) is "" for the helper and the player, the absolute root for VLC.
    LaunchedEffect(pairingChangedReload) {
        if (pairingChangedReload) { pairingChangedReload = false; load(root) }
    }

    fun switchOrigin(o: Origin) {
        if (origin == o) return
        origin = o
        error = null
        // Every tab switch starts the folder list at the top.
        scope.launch { listState.scrollToItem(0) }
        if (o == Origin.PHONE) loadPhone() else {
            // Show the last good PC listing while the fresh one loads (never the other
            // tab's rows); only a first-ever PC load falls back to the Loading row.
            val cached = pcCache
            if (cached != null) { items = cached.first; path = cached.second }
            else items = emptyList()
            loading = true
            // The retained path comes from the DISPLAYED PC listing: after a re-pair it is
            // an old-PC path, so reload from the current pairing's root instead. load()
            // itself stays unguarded - it is the reload funnel.
            if (listingPairingStale()) reloadAfterPairingChange() else load(path)
        }
    }

    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            remote.store.moviesPhoneTreeUri = uri.toString()
            phoneStack.clear()
            origin = Origin.PHONE
            items = emptyList()
            error = null
            loadPhone()
        }
    }

    fun upOne() {
        fun popPos(forPath: String): Pair<Int, Int>? {
            val top = scrollStack.lastOrNull() ?: return null
            if (top.first != forPath) return null
            scrollStack.removeAt(scrollStack.size - 1)
            return top.second to top.third
        }
        if (viaZephyr) {
            val parent = path.substringBeforeLast('\\', "")
            loadZephyr(parent, popPos(parent))
            return
        }
        if (viaHelper) {
            val parent = path.substringBeforeLast('\\', "")
            loadHelper(parent, popPos(parent))
            return
        }
        val parent = path.trimEnd('\\', '/').substringBeforeLast('\\', "")
        if (parent.isNotBlank()) load(parent, popPos(parent))
    }

    fun open(item: BrowseItem) {
        if (!item.isDir && !starting) startingPath = item.path
        if (origin == Origin.PHONE) {
            when {
                item.name == ".." -> {
                    if (phoneStack.isNotEmpty()) phoneStack.removeAt(phoneStack.size - 1)
                    loadPhone()
                }
                item.isDir -> {
                    phoneStack.add(Uri.parse(item.uri) to item.name)
                    loadPhone()
                }
                else -> streamPlay(item)
            }
            return
        }
        when {
            item.isDir -> {
                if (item.name == "..") {
                    // Walking up: drop the spot we saved for this folder's parent on the
                    // way down and land back on it, instead of jumping to the top.
                    val top = scrollStack.lastOrNull()
                    val restore = if (top != null && top.first == item.path) {
                        scrollStack.removeAt(scrollStack.size - 1)
                        top.second to top.third
                    } else null
                    if (viaZephyr) loadZephyr(item.path, restore) else if (viaHelper) loadHelper(item.path, restore) else load(item.path, restore)
                } else {
                    scrollStack.add(Triple(path, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset))
                    if (viaZephyr) loadZephyr(item.path) else if (viaHelper) loadHelper(item.path) else load(item.path)
                }
            }
            viaZephyr -> startZephyrPlay(item.path)
            viaHelper -> startPlay(item.path, null)
            else -> {
                if (starting) return
                starting = true
                val listedFrom = listedVlc
                scope.launch(Dispatchers.IO) {
                    try {
                        val s = remote.store.helperVlcSnapshot()
                        // Play only on the PC and VLC credentials this list came from.
                        if (listedFrom != null && !s.sameTarget(listedFrom)) {
                            withContext(Dispatchers.Main) { error = "The PC changed since this list loaded. Open Movies again." }
                            return@launch
                        }
                        Vlc.playUri(s.endpoint.host, s.vlcPort, s.vlcPassword, item.uri)
                        withContext(Dispatchers.Main) { onBack() }
                    } catch (e: Exception) {
                        // Used to fail silently and just close - stay put and say it didn't play.
                        withContext(Dispatchers.Main) { error = "Couldn't play that one." }
                    } finally { starting = false }
                }
            }
        }
    }

    // Auto-reload on reconnect: the 1s poll has already proven the PC answers before this
    // fires, so there is no Try again button - the screen just fills itself again.
    var wasLost by remember { mutableStateOf(false) }
    LaunchedEffect(lost) {
        if (lost) wasLost = true
        else if (wasLost) {
            wasLost = false
            // Same rule as screen entry: the PC's folder wins when the helper answers.
            // Without this, a folder changed on the PC during the outage kept the
            // phone's stale copy (and could push it back over the PC's choice).
            val g0 = gate.current()
            val fetch = withContext(Dispatchers.IO) {
                // The snapshot captured BEFORE the fetch keys the write below: a re-pair
                // mid-fetch means the answer belongs to the old PC, so the write skips.
                val snap = remote.store.helperVlcSnapshot()
                if (snap.endpoint.token.isBlank()) null
                else HelperClient.getMoviesFolder(snap.endpoint.host, snap.endpoint.port, snap.endpoint.token)?.let { it to snap.endpoint }
            }
            // Superseded by a newer load, or the user is on the phone list now: do not write the PC folder or reload over it.
            if (!gate.isCurrent(g0) || origin == Origin.PHONE) return@LaunchedEffect
            if (fetch != null && fetch.first.isNotBlank() && !fetch.first.trim().equals(remote.store.moviesPath.trim(), ignoreCase = true)) {
                // New root: the old relative path and saved scroll spots no longer
                // exist, so viewport preservation only applies within the same folder.
                // The write lands only while the pairing is still the fetch's pairing.
                if (!remote.store.setMoviesPathIfSnapshot(fetch.first, fetch.second)) return@LaunchedEffect
                scrollStack.clear()
                load(rootArgForMode(viaHelper, remote.store.moviesPath.trim()))
            } else {
                load(path, listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset)
            }
        }
    }

    // The PC's setting wins when the helper has one; the phone's copy is the fallback.
    LaunchedEffect(Unit) {
        // Debug demo list only: show it at once, never wait on a PC/helper round trip (the demo seed holds a token for an address that does not exist).
        if (demoPhone && BuildConfig.DEBUG) { gate.bump(); loadPhone(); return@LaunchedEffect }
        if (!remote.pcReachable) { gate.bump(); loading = false; return@LaunchedEffect }
        val g0 = gate.current()
        val fetch = withContext(Dispatchers.IO) {
            val snap = remote.store.helperVlcSnapshot()
            if (snap.endpoint.token.isBlank()) null
            else HelperClient.getMoviesFolder(snap.endpoint.host, snap.endpoint.port, snap.endpoint.token)?.let { it to snap.endpoint }
        }
        if (!gate.isCurrent(g0)) return@LaunchedEffect // a load started while the PC answered: it owns the screen now
        // The write lands only while the pairing is still the fetch's pairing; if it was
        // skipped, the load below uses the phone's current folder, never the old PC's value.
        if (fetch != null && fetch.first.isNotBlank()) remote.store.setMoviesPathIfSnapshot(fetch.first, fetch.second)
        if (demoPhone && BuildConfig.DEBUG) loadPhone() else load(remote.store.moviesPath.trim().ifBlank { path })
    }

    // Inside a folder, Back goes up one level first (never above the assigned folder).
    val view = LocalView.current
    val insidePhoneFolder = origin == Origin.PHONE && phoneStack.isNotEmpty()
    BackHandler(enabled = insidePhoneFolder) {
        phoneStack.removeAt(phoneStack.size - 1)
        loadPhone()
    }
    val insideFolder = origin == Origin.PC && if (viaZephyr) !zephyrAtRoot else root.isNotEmpty() && !atRoot(path)
    BackHandler(enabled = insideFolder) { upOne() }
    BackHandler(enabled = !insideFolder && !insidePhoneFolder) { onBack() }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(Bg)) {
        ScreenHeader("Movies", hapticsOn = remote.store.haptics, matchHomeRow = true, onBack = onBack)
        // No banner above the toggle: Home and Movies keep header, toggle and path line at identical
        // positions whatever the connection says. The reconnect notice rides at the top of the list below.
        // Origin selector, pinned at the very top: orange = active origin (dark text),
        // muted = inactive. It never moves, whichever tab is showing.
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(14.dp))   // same radius as the folder and file rows below
                .background(Card),
        ) {
            listOf(Origin.PC, Origin.PHONE).forEach { o ->
                val sel = origin == o
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (sel) OrangeGradient else androidx.compose.ui.graphics.Brush.linearGradient(listOf(Card, Card)))
                        .clickable { tapHaptic(view, remote.store.haptics); switchOrigin(o) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(o.label, color = if (sel) OnAccent else Muted, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        // Folder path line, BELOW the toggle and shown in BOTH tabs. Always rendered -
        // a blank path reserves the same one-line height - so the list below never moves.
        val pathLine = if (origin == Origin.PHONE)
            phoneCrumb(remote.store.moviesPhoneTreeUri, phoneStack.map { it.second })
        else pcCrumb(remote.store.moviesPath, path)
        // One line, never wrapping; a long path scrolls so the CURRENT folder (the end) is what shows.
        val pathScroll = androidx.compose.foundation.rememberScrollState()
        androidx.compose.runtime.LaunchedEffect(pathLine, pathScroll.maxValue) { pathScroll.scrollTo(pathScroll.maxValue) }
        Text(
            pathLine.ifBlank { " " },
            color = Muted, fontSize = 13.sp,
            maxLines = 1, softWrap = false,
            modifier = Modifier.padding(horizontal = 16.dp).horizontalScroll(pathScroll),
        )
        Spacer(Modifier.height(10.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
        ) {
            if (origin == Origin.PC && lost) item {
                // The reconnect banner, verbatim from the home hero (same gradient, radius, ink, sizes, strings), inside the list so nothing above it moves.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 5.dp)
                        .shadow(10.dp, RoundedCornerShape(20.dp), ambientColor = Orange, spotColor = Orange)
                        .clip(RoundedCornerShape(20.dp))
                        .background(OrangeGradient)
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                ) {
                    Column {
                        Text("Trying to reconnect", color = OnAccent, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text("Both devices need to be on the same network", color = OnAccentSub, fontSize = 14.sp, letterSpacing = 0.sp)
                    }
                }
            }
            when {
                // While the banner says the PC is gone, the list area stays quiet: no spinner,
                // no error card, no wrong "No videos" - just the last list if there is one.
                origin == Origin.PC && lost && items.isEmpty() -> Unit
                loading && items.isEmpty() && (!lost || origin == Origin.PHONE) -> item { ListMessage("Loading\u2026", loading = true) }
                error != null && (!lost || origin == Origin.PHONE) -> item {
                    if (origin == Origin.PHONE && phoneTree() == null)
                        ListMessage(error!!, isError = true, actionLabel = "Pick folder", onAction = { pickTree.launch(DebugRig.pickerInitialUri) })
                    else
                        ListMessage(error!!, isError = true, actionLabel = "Try again", onAction = { if (origin == Origin.PHONE) loadPhone() else load(path) })
                }
                items.isEmpty() -> item { ListMessage("No videos in this folder.") }
                else -> items(items.size, key = { items[it].path }, contentType = { items[it].isDir }) { i ->
                    val item = items[i]
                    PressTile(
                        onTap = { if (remote.pcReachable || origin == Origin.PHONE) open(item) },
                        // Reuse the existing Store rather than constructing encrypted
                        // preferences for each row during composition and scrolling.
                        hapticsOn = remote.store.haptics,
                        background = CardGradient,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp),
                        corner = 16.dp,
                    ) {
                        Box {
                            BrowseRowContent(
                                name = if (item.name == "..") "Up one folder" else if (item.isDir) item.name else displayName(item.name),
                                kind = when {
                                    item.name == ".." -> BrowseKind.Up
                                    item.isDir -> BrowseKind.Folder
                                    else -> BrowseKind.Movie
                                },
                                detail = if (!item.isDir && item.sizeBytes > 0) formatSize(item.sizeBytes) else null,
                            )
                            if (starting && startingPath == item.path) {
                                Box(
                                    Modifier.matchParentSize().background(Color(0x73000000), RoundedCornerShape(14.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    RowSpinner()
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
    // While the PC starts the movie the only visual is the spinner on the tapped row; this
    // invisible layer swallows every other tap so a second movie cannot be started.
    if (starting) {
        Box(
            Modifier.fillMaxSize().clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {},
            ),
        )
    }
    }
    resumeAsk?.let { ask ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { resumeAsk = null },
            title = { Text("Keep watching?", color = TextC, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "You're ${fmtClock(ask.positionSec)} in (of ${fmtClock(ask.lengthSec)}).",
                    color = TextC,
                )
            },
            confirmButton = {
                DialogConfirm("Resume") {
                    resumeAsk = null
                    startPlay(ask.path, true)
                }
            },
            dismissButton = {
                DialogDismiss("Start over") {
                    resumeAsk = null
                    startPlay(ask.path, false)
                }
            },
            containerColor = Card,
            shape = RoundedCornerShape(20.dp),
        )
    }
}



/** The saved place the PC reported for a movie. */
private data class ResumeAsk(val path: String, val positionSec: Long, val lengthSec: Long)

/** 34:12 or 1:50:24. */
private fun fmtClock(sec: Long): String {
    val h = sec / 3600; val m = (sec % 3600) / 60; val ss = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, ss) else "%d:%02d".format(m, ss)
}

/** The PC path line, shortened: the last two folders of the root, then any sub-folders, joined with forward slashes, the same as the phone tab
 *  ("C:\\Users\\you\\Desktop\\Movies" -> "Desktop/Movies"; inside Cars -> "Desktop/Movies/Cars"). Display only: the full path stays in the
 *  store and goes to the PC unchanged. Nothing set yet shows "Movies". */
internal fun pcCrumb(root: String, path: String): String {
    fun parts(p: String) = p.replace('/', '\\').split('\\').filter { it.isNotBlank() }
    val rootParts = parts(root)
    val pathParts = parts(path.ifBlank { root })
    val under = rootParts.isNotEmpty() && pathParts.size >= rootParts.size &&
        rootParts.indices.all { pathParts[it].equals(rootParts[it], ignoreCase = true) }
    val base = (if (under) rootParts else pathParts).filter { !it.endsWith(":") }.takeLast(2)
    val rel = if (under) pathParts.drop(rootParts.size) else emptyList()
    val line = (base + rel).joinToString("/")
    return line.ifBlank { pathParts.joinToString("/").ifBlank { "Movies" } }
}

/** "C:\Users\you\Desktop\Movies" -> "Desktop > Movies" for the path line. */
fun prettyPath(path: String): String {
    val parts = path.replace('/', '\\').split('\\').filter { it.isNotBlank() && !it.endsWith(":") }
    return parts.takeLast(2).joinToString(" \u203A ").ifBlank { path }
}



/** Teardown C5: raw "Player returned N" plumbing becomes one plain sentence;
 *  already-plain messages (pairing errors, BadToken) pass through untouched. */
internal fun plainPlayerError(e: Exception, fallback: String): String {
    val m = e.message ?: return fallback
    if (e is Vlc.PcStreamError) return m
    // Typed errors already carry one plain sentence written for him: pass it through.
    if (e is com.zephyr.remote.ZephyrClient.PairFailed || e is com.zephyr.remote.ZephyrClient.BadToken
        || e is com.zephyr.remote.ZephyrClient.ScreenWoke || e is com.zephyr.remote.ZephyrClient.PairingChanged || e is com.zephyr.remote.ZephyrClient.PinUnavailable || e is HelperClient.BadPairCode || e is HelperClient.BadToken || e is HelperClient.Unreachable) return m
    if (m.startsWith("Player returned")) return "Zephyr Player had a problem. Try again."
    // Raw plumbing never reaches the screen (S2): socket text, timeouts and the
    // stream server's "server not ready" each get one plain sentence.
    if (m.contains("server not ready", true) || m.contains("no wi-fi", true) || m.contains("network is unreachable", true))
        return "Your phone needs to be on Wi-Fi to play from it."
    if (m.contains("failed to connect", true) || m.contains("connection refused", true)
        || m.contains("connect timed out", true) || m.contains("timeout", true)
        || m.contains("unable to resolve host", true) || m.contains("connection reset", true)
        || m.contains("no route to host", true) || m.contains("end of stream", true)
        || m.contains("software caused connection abort", true))
        return "Can't reach the PC. Check it's on and on the same Wi-Fi, then try again."
    if (m.startsWith("{") || m.contains("Json", false) || m.contains("JSON")) return fallback
    // S-5 (allowlist, not deny-list): only messages a typed exception carried as a
    // user-facing sentence pass through. Anything else - "Read timed out",
    // "Connection reset", "unexpected end of stream on http://..." - gets the
    // caller's plain fallback, never raw plumbing.
    return fallback
}

/** Small rotating ring, always a three-quarter arc so it reads as a spinner in any frame. No text. */
@Composable
private fun RowSpinner() {
    val turn by androidx.compose.animation.core.rememberInfiniteTransition(label = "spin").animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.LinearEasing)
        ),
        label = "spinAngle",
    )
    androidx.compose.foundation.Canvas(Modifier.size(32.dp)) {
        val w = 4.dp.toPx()
        drawArc(
            color = Orange,
            startAngle = turn,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2),
            size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = w, cap = androidx.compose.ui.graphics.StrokeCap.Round),
        )
    }
}
