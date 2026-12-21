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
    var pcCache by remember { mutableStateOf<ZephyrMoviesCache?>(null) }
    // One-shot signal consumed by the LaunchedEffect after load()'s declaration (local
    // functions can only reference locals declared above them, and load is declared later).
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
    var zephyrFolder by remember { mutableStateOf<Pair<Store.ZephyrTarget, String>?>(null) }
    // In-flight guard: a double-tap must not start two movies (two VLCs, two soundtracks).
    var starting by remember { mutableStateOf(demoStarting && BuildConfig.DEBUG) }
    // The row the spinner sits on while the PC starts that movie (no text, just the spinner).
    var startingPath by remember { mutableStateOf<String?>(if (demoStarting && BuildConfig.DEBUG) "demo://m1" else null) }
    // Pairing token of the PC the shown movie list came from; a play after a re-pair is refused, not sent to the new PC.
    var listedZ by remember { mutableStateOf<Store.ZephyrTarget?>(null) }   // Zephyr listing: the Player the list came from
    var listedVlc by remember { mutableStateOf<Store.HelperVlcSnapshot?>(null) }   // direct-VLC listing: the whole target it came from
    var listedTok by remember { mutableStateOf<String?>(null) }
    var listedVlcGeneration by remember { mutableStateOf<Long?>(null) }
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

    var pairingChangedReload by remember { mutableStateOf(false) }

    /** The shown PC listing belongs to the source and pairing it was loaded under: a re-pair
     *  or a source change since makes every shown item the OLD PC's path (same guard as
     *  the sibling app's Movies tab). */
    fun listingPairingStale(): Boolean {
        val wantZephyr = remote.store.selectedSource == Source.ZEPHYR
        return when {
            wantZephyr != viaZephyr -> true   // the listing came from the other source entirely
            viaZephyr -> listedZ?.same(remote.store.zephyrTarget()) != true
            listedVlcGeneration != null && listedVlcGeneration != remote.store.pairingGeneration -> true
            viaHelper -> listedTok != null && listedTok != remote.store.helperEndpoint().token
            else -> listedVlc != null && !remote.store.helperVlcSnapshot().sameTarget(listedVlc)
        }
    }

    /** A stale listing is never shown on the new PC: drop it and reload from the current
     *  pairing's root instead (the same self-refresh the reconnect banner does). */
    fun reloadAfterPairingChange() {
        error = "The pairing changed. Reloading the folder from the current PC."
        items = emptyList()
        pcCache = null
        scrollStack.clear()
        resumeAsk = null
        pairingChangedReload = true   // consumed by the LaunchedEffect below load()
    }

    /** Ask the PC to play a movies-folder file. resume: null = ask if a saved place
     * exists; true = resume; false = start over. */
    fun startPlay(relPath: String, resume: Boolean?, resumeGeneration: Long? = null) {
        if (starting) return
        if (listingPairingStale()) { reloadAfterPairingChange(); return }
        val tapGen = listedVlcGeneration ?: run { reloadAfterPairingChange(); return }
        if (resumeGeneration != null && resumeGeneration != tapGen) { reloadAfterPairingChange(); return }
        val playTok = listedTok
        fun isCurrent() = remote.store.pairingGeneration == tapGen && remote.store.selectedSource == Source.VLC
        starting = true
        scope.launch(Dispatchers.IO) {
            try {
                val target = remote.store.moviePlayTarget(tapGen)
                if (target == null || !isCurrent() || target.record.token != playTok) {
                    withContext(Dispatchers.Main) {
                        if (listedVlcGeneration == tapGen && remote.store.selectedSource == Source.VLC) reloadAfterPairingChange()
                    }
                    return@launch
                }
                val outcome = VlcMovieRequest.play(target, relPath, resume)
                if (outcome == VlcMovieRequest.Outcome.Woke) return@launch
                withContext(Dispatchers.Main) {
                    if (isCurrent()) {
                        if (outcome is VlcMovieRequest.Outcome.Resume) {
                            resumeAsk = ResumeAsk(relPath, outcome.position, outcome.length, tapGen)
                        } else {
                            remote.expectVlcStarting()
                            remote.retry()
                            onBack()
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (isCurrent()) {
                        if (e is HelperClient.BadToken) remote.onHelperBadToken()
                        error = moviePlayFailure(e)
                    }
                }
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
        items = movieFolderRows(raw, dir, atRoot(dir) || helperAtRoot, relative = viaHelper || viaZephyr)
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
        val sourceEpoch = remote.vlcSourceEpoch
        val playerTap = if (toZephyr) remote.store.zephyrTarget() else null
        if (toZephyr && playerTap == null) {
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
        val tapGen = remote.store.pairingGeneration
        starting = true
        scope.launch(Dispatchers.IO) {
            var bound: StreamCoordinator.Bound? = null
            try {
                fun checkPlayerTap() {
                    if (playerTap != null) requireHeldMoviePlayer(playerTap, remote, sourceEpoch)
                }
                checkPlayerTap()
                var admitPlayerHandoff: () -> Unit = { error("Player handoff is not bound") }
                val receiver = if (playerTap != null) playerStreamTarget(playerTap) {
                    checkPlayerTap()
                    admitPlayerHandoff()
                } else captureProductStreamTarget(remote.store)
                if (receiver.isPlayer != toZephyr ||
                    (!toZephyr && remote.store.pairingGeneration != tapGen)) {
                    throw java.io.IOException("The pairing changed while that was starting. Try again.")
                }
                bound = StreamCoordinator.bind(context)
                try {
                    val movieUri = Uri.parse(item.uri)
                    val (url, subs) = StreamCoordinator.handoff(bound, movieUri, item.name, phoneSubs[item.uri] ?: emptyList())
                    // The name rides along so the PC can ask VLC to show it (:meta-title):
                    // for a file without an embedded title tag, VLC's window shows his saved
                    // file name instead of the relay id.
                    val server = bound.server
                    val hostedHandoff = if (com.zephyr.remote.StreamService.hostedPrototypeEnabled())
                        withContext(Dispatchers.Main.immediate) { com.zephyr.remote.StreamService.beginIdentityHandoff(server) }
                    else null
                    val admission = MovieStreamAdmission(server.handoffGate, server::armAwaitingFirstFetch)
                    admitPlayerHandoff = admission::admit
                    val playbackIdentity = admission.play({ !server.servedAny }) {
                        StreamTarget.play(receiver, url, subs, item.name) {
                            if (remote.store.selectedSource != Source.VLC || remote.store.pairingGeneration != tapGen) {
                                throw java.io.IOException("The pairing changed while that was starting. Try again.")
                            }
                            admission.admit()
                        }
                    }
                    // Remember what he started and when: VLC's reported title for a phone serve
                    // is the helper's relay id, then the file's embedded tag - never the name he
                    // gave the file - so the now-playing card and shade bar show this name. The
                    // stamp tells the shade bar that VLC's slow answers while it opens the
                    // stream are expected, not a dead PC. And make sure the bar is running.
                    checkPlayerTap()
                    if (hostedHandoff != null) withContext(Dispatchers.Main.immediate) {
                        com.zephyr.remote.StreamService.confirmIdentityHandoff(server, hostedHandoff, receiver, tapGen, playbackIdentity)
                    }
                    val played = Store(context)
                    played.lastStreamPlayName = item.name
                    played.lastStreamPlayAt = System.currentTimeMillis()
                    MediaControls.sync(context, played)
                } finally {
                    StreamCoordinator.release(context, bound)
                }
                withContext(Dispatchers.Main) {
                    if (playerTap == null || heldMoviePlayerCurrent(playerTap, remote, sourceEpoch)) onBack()
                }
            } catch (e: Exception) {
                bound?.let { StreamCoordinator.stopAfterFailedStart(context, it) }
                withContext(Dispatchers.Main) { error = plainPlayerError(e, "Couldn't start the stream.") }
            } finally { starting = false }
        }
    }

    fun loadVlc(dir: String, restore: Pair<Int, Int>?) {
        val g = gate.bump()
        val gen0 = remote.store.pairingGeneration
        loading = true
        error = null
        scope.launch {
            try {
                val (raw, listedSnap) = withContext(Dispatchers.IO) {
                    val (snapshot, record) = SecurePairSave.underWriteLock {
                        if (remote.store.pairingGeneration != gen0 || remote.store.selectedSource != Source.VLC) null
                        else remote.store.helperVlcSnapshot() to
                            (remote.store.helperPairing() as? PairedCredential.State.Secure)?.credential
                    } ?: throw Vlc.Unreachable("Could not reach VLC.")
                    Vlc.browseHeld(record ?: throw Vlc.Unreachable("Could not reach VLC."), dir) to snapshot
                }
                if (remote.store.pairingGeneration != gen0 || !gate.successCurrent("vlc", g, raw)) return@launch
                listedVlc = listedSnap
                listedVlcGeneration = gen0
                show(raw, dir, false, restore)
                pcCache = ZephyrMoviesCache(items, path, false, false, gen0, null, listedSnap, null, false)
            } catch (e: Exception) {
                if (!gate.isCurrent(g) || remote.store.pairingGeneration != gen0) return@launch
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
        val gen0 = remote.store.pairingGeneration
        loading = true
        error = null
        scope.launch {
            try {
                val (raw, listEp) = withContext(Dispatchers.IO) {
                    val held = SecurePairSave.underWriteLock {
                        if (remote.store.pairingGeneration != gen0 || remote.store.selectedSource != Source.VLC) null
                        else (remote.store.helperPairing() as? PairedCredential.State.Secure)?.credential
                    } ?: throw Vlc.Unreachable("Could not reach the PC.")
                    HelperClient.listMovies(held.host, held.port, held.token, rel, expectedRecord = held) to Store.HelperEndpoint(held.host, held.port, held.token)
                }
                if (!gate.isCurrent(g) || remote.store.pairingGeneration != gen0) return@launch
                listedTok = listEp.token
                listedVlcGeneration = gen0
                val rows = raw.map { (name, dir) ->
                    BrowseItem(name = name, isDir = dir, path = if (rel.isEmpty()) name else "$rel\\$name", uri = "", sizeBytes = 0L)
                }
                show(rows, rel, rel.isEmpty(), restore)
                pcCache = ZephyrMoviesCache(items, path, true, false, gen0, listEp.token, null, null, false)
            } catch (e: Exception) {
                if (!gate.isCurrent(g) || remote.store.pairingGeneration != gen0) return@launch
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
                            val held = SecurePairSave.underWriteLock {
                                if (remote.store.pairingGeneration != gen0) null
                                else (remote.store.helperPairing() as? PairedCredential.State.Secure)?.credential
                            } ?: return@withContext null
                            val onPc = HelperClient.getMoviesFolderHeld(held)
                            if (onPc.isBlank()) {
                                // Superseded while this IO ran: no PC write. (Check-then-act: narrows, does not remove, the window.)
                                if (!gate.isCurrent(g)) return@withContext null
                                // A re-pair since the read means the PC that answered is not the stored one: no push to the new PC.
                                if (remote.store.pairingGeneration != gen0) return@withContext null
                                HelperClient.setMoviesFolderHeld(held, remote.store.moviesPath.trim())
                                "push"
                            } else if (!onPc.trim().equals(remote.store.moviesPath.trim(), ignoreCase = true)) {
                                // The PC's setting wins: pull its folder instead of
                                // pushing the phone's stale copy over it.
                                if (!gate.isCurrent(g)) return@withContext null // superseded: no Store write (narrow check-then-act)
                                // Lands only while the pairing is still the one the read targeted.
                                if (!remote.store.setMoviesPathIfCurrent(onPc, gen0)) return@withContext null
                                "pull"
                            } else null
                        } catch (e2: Exception) { null }
                    }
                    if (!gate.isCurrent(g) || remote.store.pairingGeneration != gen0) return@launch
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
        val sourceEpoch = remote.vlcSourceEpoch
        val held = remote.store.zephyrTarget()
        if (held == null || remote.store.selectedSource != Source.ZEPHYR) {
            loading = false
            error = "Zephyr PC isn't paired yet - pair it in Settings > Connected Sources."
            return
        }
        loading = true
        error = null
        scope.launch {
            try {
                val (zt, listed) = withContext(Dispatchers.IO) {
                    requireHeldMoviePlayer(held, remote, sourceEpoch)
                    held to ZephyrClient.libraryList(held, rel)
                }
                val (atRootZ, rows) = listed
                if (!gate.isCurrent(g)) return@launch
                requireHeldMoviePlayer(zt, remote, sourceEpoch)
                listedZ = zt
                zephyrAtRoot = atRootZ
                show(rows.map { (name, dir) ->
                    BrowseItem(name = name, isDir = dir, path = if (rel.isEmpty()) name else "$rel\\$name", uri = "", sizeBytes = 0L)
                }, rel, atRootZ, restore)
                pcCache = ZephyrMoviesCache(items, path, false, true, null, null, null, zt, atRootZ)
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
        val sourceEpoch = remote.vlcSourceEpoch
        val held = listedZ ?: run { reloadAfterPairingChange(); return }
        starting = true
        scope.launch(Dispatchers.IO) {
            try {
                requireHeldMoviePlayer(held, remote, sourceEpoch)
                val cached = zephyrFolder?.takeIf { held.same(it.first) }?.second
                val folder = (cached ?: ZephyrClient.libraryFolder(held).also { resolved ->
                    requireHeldMoviePlayer(held, remote, sourceEpoch)
                    zephyrFolder = held to resolved
                }).trimEnd('\\')
                if (folder.isBlank()) throw java.io.IOException("No movies folder picked on the PC yet - pick one in the player Settings.")
                val abs = (folder + "\\" + rel).replace('\\', '/')
                val uri = "file:///" + android.net.Uri.encode(abs, "/:")
                ZephyrClient.play(held, uri, emptyList(), beforeSend = { requireHeldMoviePlayer(held, remote, sourceEpoch) })
                withContext(Dispatchers.Main) { if (heldMoviePlayerCurrent(held, remote, sourceEpoch)) onBack() }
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
            if (cached != null) {
                items = cached.rows
                path = cached.path
                viaHelper = cached.helper
                viaZephyr = cached.player
                listedVlcGeneration = cached.generation
                listedTok = cached.token
                listedVlc = cached.vlc
                listedZ = cached.zephyr
                zephyrAtRoot = cached.atRoot
            } else items = emptyList()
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
        if (listingPairingStale()) { reloadAfterPairingChange(); return }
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
                val listGeneration = listedVlcGeneration
                scope.launch(Dispatchers.IO) {
                    try {
                        val held = SecurePairSave.underWriteLock {
                            if (listedFrom == null || listGeneration == null ||
                                remote.store.selectedSource != Source.VLC || remote.store.pairingGeneration != listGeneration ||
                                !remote.store.helperVlcSnapshot().sameTarget(listedFrom)) null
                            else (remote.store.helperPairing() as? PairedCredential.State.Secure)?.credential
                        }
                        if (held == null) {
                            withContext(Dispatchers.Main) { error = "The PC changed since this list loaded. Open Movies again." }
                            return@launch
                        }
                        Vlc.playPcItemHeld(held, item.uri)
                        withContext(Dispatchers.Main) { onBack() }
                    } catch (e: Exception) {
                        // Used to fail silently and just close - stay put and say it didn't play.
                        withContext(Dispatchers.Main) { error = "Couldn't play that one." }
                    } finally { starting = false }
                }
            }
        }
    }

    suspend fun fetchCurrentHelperFolder(generation: Long): String? = withContext(Dispatchers.IO) {
        val held = remote.store.folderPickerRecord()?.takeIf { it.second == generation }?.first ?: return@withContext null
        try { HelperClient.getMoviesFolderHeld(held) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    // Reload only for the source and pairing that asked for the folder.
    var wasLost by remember { mutableStateOf(false) }
    LaunchedEffect(lost) {
        if (lost) wasLost = true
        else if (wasLost) {
            wasLost = false
            if (origin == Origin.PHONE) return@LaunchedEffect
            if (remote.store.selectedSource == Source.ZEPHYR) {
                load(path, listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset)
                return@LaunchedEffect
            }
            val g = gate.current()
            val sourceEpoch = remote.vlcSourceEpoch
            val gen = remote.store.pairingGeneration
            val fetch = fetchCurrentHelperFolder(gen)
            if (!gate.isCurrent(g) || origin == Origin.PHONE || remote.store.selectedSource != Source.VLC ||
                remote.vlcSourceEpoch != sourceEpoch || remote.store.pairingGeneration != gen) return@LaunchedEffect
            if (!fetch.isNullOrBlank() && !fetch.trim().equals(remote.store.moviesPath.trim(), ignoreCase = true)) {
                if (!remote.store.setMoviesPathIfCurrent(fetch, gen)) return@LaunchedEffect
                scrollStack.clear()
                load(rootArgForMode(viaHelper, remote.store.moviesPath.trim()))
            } else {
                load(path, listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset)
            }
        }
    }

    LaunchedEffect(Unit) {
        if (demoPhone && BuildConfig.DEBUG) { gate.bump(); loadPhone(); return@LaunchedEffect }
        if (!remote.pcReachable) { gate.bump(); loading = false; return@LaunchedEffect }
        if (remote.store.selectedSource == Source.ZEPHYR) { load(""); return@LaunchedEffect }
        val g = gate.current()
        val sourceEpoch = remote.vlcSourceEpoch
        val gen = remote.store.pairingGeneration
        val fetch = fetchCurrentHelperFolder(gen)
        if (!gate.isCurrent(g) || origin == Origin.PHONE || remote.store.selectedSource != Source.VLC ||
            remote.vlcSourceEpoch != sourceEpoch || remote.store.pairingGeneration != gen) return@LaunchedEffect
        if (!fetch.isNullOrBlank() && !remote.store.setMoviesPathIfCurrent(fetch, gen)) return@LaunchedEffect
        load(remote.store.moviesPath.trim().ifBlank { path })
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
                    startPlay(ask.path, true, ask.generation)
                }
            },
            dismissButton = {
                DialogDismiss("Start over") {
                    resumeAsk = null
                    startPlay(ask.path, false, ask.generation)
                }
            },
            containerColor = Card,
            shape = RoundedCornerShape(20.dp),
        )
    }
}



/** Keep a listing and its provenance together across the Phone tab. */
private data class ZephyrMoviesCache(
    val rows: List<BrowseItem>, val path: String, val helper: Boolean, val player: Boolean,
    val generation: Long?, val token: String?, val vlc: Store.HelperVlcSnapshot?,
    val zephyr: Store.ZephyrTarget?, val atRoot: Boolean,
)

/** The saved place the PC reported for a movie. */
private data class ResumeAsk(val path: String, val positionSec: Long, val lengthSec: Long, val generation: Long? = null)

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
