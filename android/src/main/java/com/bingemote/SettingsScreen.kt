package com.bingemote

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.zephyr.remote.ZephyrClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.launch

// One orange everywhere: the settings components use the theme's own tokens.
// Dark-on-orange, same as every other label on an orange surface (was 281300, a warm
// brown variant from the Zephyr port that no other on-orange text uses).
private val OnOrange: Color get() = OnAccent

private val ThumbDark = Color(0xFF1B1B1E)
private val PillGradient: Brush get() = OrangeGradient
private val SegmentOnGradient: Brush get() = OrangeGradient

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    remote: RemoteState,
    scrollState: ScrollState,
    pickerListState: LazyListState,
    onBack: () -> Unit,
    onRepair: () -> Unit,
    onFeedback: () -> Unit,
    // CI screenshot state (debug only): open with the Zephyr pairing form expanded.
    onZephyrSetup: () -> Unit = {},
) {
    val store = remote.store
    val context = LocalContext.current
    var mainSkip by remember { mutableStateOf(store.skipMainSec) }
    var secondarySkip by remember { mutableStateOf(store.skipSecondarySec) }
    var haptics by remember { mutableStateOf(store.haptics) }
    var lockControls by remember { mutableStateOf(store.lockScreenControls) }
    var permissionPopup by remember { mutableStateOf(false) }
    var showVolumeOnPc by remember { mutableStateOf(store.showVolumeOnPc) }
    var flash by remember { mutableStateOf(store.buttonFlash) }
    var pickingMovies by remember { mutableStateOf(false) }
    var keepAwake by remember { mutableStateOf(store.keepAwake) }
    if (permissionPopup) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { permissionPopup = false },
            containerColor = Card,
            shape = RoundedCornerShape(20.dp),
            title = { Text("Enable notification controls?", color = TextC, fontWeight = FontWeight.Bold) },
            text = { Text("Allow notifications to show the playback controls in your notification shade.", color = Muted) },
            confirmButton = { DialogConfirm("Enable notifications") {
                permissionPopup = false
                (context as? android.app.Activity)?.let(MediaControls::requestOrOpenSettings)
            } },
            dismissButton = { DialogDismiss("Not now") { permissionPopup = false } },
        )
    }
    val configScope = rememberCoroutineScope()
    var configReadbackRun by remember { mutableStateOf(0) }
    // The helper owns the real state: read it back so both toggles reflect the PC, not
    // just the phone's memory. Helpers without a key leave it absent and the phone-local
    // value stands (best-effort, same as the POST).
    LaunchedEffect(Unit) {
        // The effect's ORIGIN generation: the response applies only while the pairing it
        // was started under is still live.
        val effectGen = store.pairingGeneration
        val run = configReadbackRun
        configScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                // ONE coherent snapshot+generation captured here on IO, never on Main
                // (B5); an unpaired snapshot (blank token) skips the readback.
                val (snap, snapGen) = store.helperVlcSnapshotWithGeneration()
                if (snap.endpoint.token.isBlank() || snapGen != effectGen) return@launch
                val cfg = HelperClient.getConfig(snap.endpoint.host, snap.endpoint.port, snap.endpoint.token)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    // Reject again at the apply moment: a re-pair mid-fetch (generation
                    // moved) or a local toggle since the read started (run superseded)
                    // makes this response stale - the phone-local values stand. The apply
                    // now also lands on Main, not on the IO fetch thread.
                    if (store.pairingGeneration != effectGen || configReadbackRun != run) return@withContext
                    if (cfg.has("volumeOsd")) {
                        val on = cfg.getBoolean("volumeOsd")
                        showVolumeOnPc = on; store.showVolumeOnPc = on
                    }
                    if (cfg.has("keepAwake")) {
                        val on = cfg.getBoolean("keepAwake")
                        keepAwake = on; store.keepAwake = on
                    }
                }
            } catch (_: Exception) { }
        }
    }
    if (pickingMovies) {
        FolderPickerScreen(
            remote,
            pickerListState,
            onPick = {
            // The Zephyr picker already saved on the player; moviesPath is VLC's setting.
            if (store.selectedSource != Source.ZEPHYR) store.moviesPath = it
            pickingMovies = false
        },
            onCancel = { pickingMovies = false },
        )
        return
    }
    Column(
        Modifier.fillMaxSize().background(Bg).verticalScroll(scrollState).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
    ) {
        // Same bar as Home and Movies: 12dp above, 44dp row, 12dp below (68dp).
        ScreenHeader("Settings", hapticsOn = haptics, edge = 0.dp, matchHomeRow = true, onBack = onBack)
        if (store.secureStoreBroken) {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card2).padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    "Your saved sign-ins couldn't be opened this time (secure storage problem). Nothing was deleted. Close and reopen the app; new pairings can't be saved until this clears.",
                    color = ErrorText, fontSize = 13.sp, lineHeight = 18.sp,
                )
            }
        }
        if (store.secureStoreBroken) Spacer(Modifier.height(18.dp)) // first card sits flush under the header, like Home
        BackHandler { onBack() }

        // "Connected Sources" card: the orange source labels ARE the
        // pairing entry points (locked design; the standalone repair button is removed).
        // Each label opens that source's OWN setup screen -
        // never an inline expansion.
        SettingsSection("Connected Sources", modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("first_card")) {
            // A cancelled setup can leave a helper token with no finished pairing: only a
            // COMPLETE setup shows the PC name (teardown A2 edge).
            SourceRow("VLC PC", if (store.isConfigured) store.pcName.ifBlank { store.host } else if (store.pairingNeedsRepair) "Pair this phone again" else "Not paired", hapticsOn = haptics, onLabelClick = onRepair)
            Spacer(Modifier.height(6.dp))
            SourceRow(
                "Zephyr PC",
                // A paired Zephyr source names the PC only (no address), never a bare "Paired".
                if (!remote.zephyrPaired) "Not paired"
                else remote.store.zephyrPcName.ifBlank { "PC" },
                hapticsOn = haptics,
                onLabelClick = onZephyrSetup,
            )
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("PC power") {
            ToggleRow("Keep PC awake while watching", keepAwake, haptics) {
                keepAwake = it; store.keepAwake = it
                configReadbackRun++   // supersede any in-flight read-back
                // The tap's pairing generation: the POST must reach the PC the tap was
                // made against, never a PC paired between the tap and execution.
                val tapGen = store.pairingGeneration
                configScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    // ONE coherent snapshot captured here on IO, never on Main (B5). A
                    // generation moved since the tap = a different PC: the phone-local
                    // choice stands and the POST drops - the same honest no-op as a
                    // failure, no claim the new PC was configured.
                    val (snap, snapGen) = store.helperVlcSnapshotWithGeneration()
                    if (snap.endpoint.token.isBlank() || snapGen != tapGen) return@launch
                    try { HelperClient.setKeepAwake(snap.endpoint.host, snap.endpoint.port, snap.endpoint.token, it) } catch (_: Exception) { }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("Screen can still turn off. Minimized VLC sleeps normally.", color = Muted, fontSize = 11.3.sp)
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Assigned Movies folder") {
            // Phone folder picker (SAF): the Movies screen's Phone origin reads this.
            val pickPhoneTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    store.moviesPhoneTreeUri = uri.toString()
                }
            }
            // Read-only: Browse PC folders is the only way to change it, so a typo can't break the Movies tab.
            // With Zephyr selected the row is the PLAYER's library folder (teardown C7), read live.
            val zephyrSelected = store.selectedSource == Source.ZEPHYR
            var zephyrFolderRow by remember { mutableStateOf<String?>(null) }
            var zephyrFolderFailed by remember { mutableStateOf(false) }
            LaunchedEffect(zephyrSelected) {
                if (zephyrSelected && store.zephyrTarget() != null) {
                    val row = withContext(kotlinx.coroutines.Dispatchers.IO) {
                        try {
                            val zt = store.zephyrTarget() ?: throw java.io.IOException("not paired")
                            com.zephyr.remote.ZephyrClient.libraryFolder(zt).also { if (!zt.same(store.zephyrTarget())) throw java.io.IOException("The PC changed") }
                        } catch (e: Exception) { null }
                    }
                    // NEW-2: loading, unpaired and failed are different rows - a
                    // null answer is the only failure, not the first frames.
                    zephyrFolderFailed = row == null
                    zephyrFolderRow = row
                }
            }
            val folderRowText = if (zephyrSelected) when {
                store.zephyrTarget() == null -> "Pair with the PC first."
                zephyrFolderFailed -> "Couldn't read it from the PC right now."
                zephyrFolderRow == null -> "Reading from the PC..."
                else -> zephyrFolderRow!!.ifBlank { "Not set yet. Tap Browse PC folders." }
            }
            else store.moviesPath.ifBlank { "Not set yet. Tap Browse PC folders." }
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card2).padding(horizontal = 16.dp, vertical = 15.dp),
            ) {
                Text(
                    folderRowText,
                    color = if (folderRowText.startsWith("Not set")) Muted else TextC,
                    fontSize = 14.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            PressTile(
                onTap = { pickingMovies = true },
                background = OrangeGradient,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                corner = 16.dp,
                hapticsOn = haptics,
            ) {
                Text(
                    "Browse PC folders",
                    color = OnAccent,
                    fontSize = 14.sp, fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card2).padding(horizontal = 16.dp, vertical = 15.dp),
            ) {
                Text(
                    phoneFolderDisplay(store.moviesPhoneTreeUri),
                    color = if (store.moviesPhoneTreeUri.isBlank()) Muted else TextC,
                    fontSize = 14.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            PressTile(
                onTap = { pickPhoneTree.launch(null) },
                background = OrangeGradient,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                corner = 16.dp,
            ) {
                Text(
                    "Browse phone folders",
                    color = OnAccent,
                    fontSize = 14.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Skip buttons") {
            Text("Primary skip buttons", color = TextC, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            ChoiceRow(
                options = listOf(5 to "5s", 10 to "10s", 15 to "15s", 30 to "30s"),
                selected = mainSkip,
                haptics = haptics,
            ) { mainSkip = it; store.skipMainSec = it }
            Spacer(Modifier.height(14.dp))
            Text("Secondary skip buttons", color = TextC, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            ChoiceRow(
                options = listOf(15 to "15s", 30 to "30s", 60 to "1m", 120 to "2m", 180 to "3m"),
                selected = secondarySkip,
                haptics = haptics,
            ) { secondarySkip = it; store.skipSecondarySec = it }
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Feel") {
            ToggleRow("Vibrate on press", haptics, haptics, buzzWhenEnabling = true) { haptics = it; store.haptics = it }
            Spacer(Modifier.height(9.dp))
            ToggleRow("Notification shade controls", lockControls, haptics) {
                lockControls = it; store.lockScreenControls = it
                if (it && !MediaControls.allowed(context)) permissionPopup = true
                MediaControls.sync(context, store)
            }
            Spacer(Modifier.height(9.dp))
            ToggleRow("Show volume on PC screen", showVolumeOnPc, haptics) {
                showVolumeOnPc = it; store.showVolumeOnPc = it
                configReadbackRun++   // supersede any in-flight read-back
                // The tap's pairing generation: the POST must reach the PC the tap was
                // made against, never a PC paired between the tap and execution.
                val tapGen = store.pairingGeneration
                configScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    // ONE coherent snapshot captured here on IO, never on Main (B5). A
                    // generation moved since the tap = a different PC: the phone-local
                    // choice stands and the POST drops - the same honest no-op as a
                    // failure, no claim the new PC was configured.
                    val (snap, snapGen) = store.helperVlcSnapshotWithGeneration()
                    if (snap.endpoint.token.isBlank() || snapGen != tapGen) return@launch
                    try { HelperClient.setVolumeOsd(snap.endpoint.host, snap.endpoint.port, snap.endpoint.token, it) } catch (_: Exception) { }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text("Button flash", color = TextC, fontSize = 15.sp)
            Spacer(Modifier.height(10.dp))
            ChoiceRow(
                options = listOf(1 to "All buttons", 0 to "Skip rings only"),
                selected = flash,
                haptics = haptics,
            ) { flash = it; store.buttonFlash = it }

        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Accent color") {
            val accentView = androidx.compose.ui.platform.LocalView.current
            // Saved as a colour, so the order here is free to change. Two rows of four.
            AccentSwatches.withIndex().chunked(4).forEach { row ->
                // Equal-width cells; both rows hold four.
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (row.size < 4) Spacer(Modifier.weight((4 - row.size) / 2f))
                    row.forEach { (i, col) ->
                        val on = AccentPrefs.accent == col
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Box(
                                Modifier.size(48.dp).clip(CircleShape)
                                    .semantics { contentDescription = "Accent color, ${AccentNames[i]}"; selected = on }
                                    .clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { tapHaptic(accentView, haptics); AccentPrefs.choose(col) },
                                contentAlignment = Alignment.Center,
                            ) {
                                // Selected: a white ring on the card with a gap, then a smaller swatch, so the ring never sits on the swatch edge.
                                if (on) Box(Modifier.size(46.dp).border(2.dp, TextC, CircleShape), contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(36.dp).clip(CircleShape).background(col))
                                } else Box(Modifier.size(42.dp).clip(CircleShape).background(col))
                            }
                        }
                    }
                    if (row.size < 4) Spacer(Modifier.weight((4 - row.size) / 2f))
                }
            }
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Phone can't connect?") {
            Text(
                // Per source (S3): the tip names the app you actually use.
                if (store.selectedSource == Source.ZEPHYR)
                    "Open Zephyr Player on the PC and check both are on the same Wi-Fi."
                else
                    "Open Zephyr VLC Remote on the PC and check both are on the same Wi-Fi.",
                color = TextC, fontSize = 14.sp,
            )
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Feedback & bugs") {
            val view = androidx.compose.ui.platform.LocalView.current
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                        tapHaptic(view, haptics)
                        onFeedback()
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // No hard line break: the text wraps on its own at any font size.
                Text(
                    "Send feedback, report a bug, or suggest a feature",
                    color = TextC, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    lineHeight = 20.sp, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null, tint = TextC, modifier = Modifier.size(28.dp),
                )
            }
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("") {
            var checking by remember { mutableStateOf(false) }
            var result by remember {
                mutableStateOf(if (BuildConfig.DEBUG) (context as? android.app.Activity)?.intent?.getStringExtra("updateResult") ?: "" else "")
            }
            LaunchedEffect(result) {
                if (result == "You're up to date.") {
                    kotlinx.coroutines.delay(5000)
                    result = ""
                }
            }
            val scope = rememberCoroutineScope()
            PressTile(
                hapticsOn = haptics,
                onTap = {
                    if (checking) return@PressTile
                    checking = true
                    result = ""
                    scope.launch {
                        val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            Updater.checkDetailed(BuildConfig.VERSION_NAME)
                        }
                        checking = false
                        when (outcome) {
                            is Updater.CheckOutcome.Newer -> {
                                result = "Version " + outcome.info.versionName + " is available."
                                ManualUpdate.offer = outcome.info
                            }
                            Updater.CheckOutcome.NoRelease -> result = "No update is available right now."
                            Updater.CheckOutcome.UpToDate -> result = "You're up to date."
                            Updater.CheckOutcome.Unavailable -> result = "Couldn't check right now. Try again later."
                        }
                    }
                },
                background = OrangeGradient,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                corner = 16.dp,
                enabled = !checking,
            ) {
                Text(
                    if (checking) "Checking\u2026" else "Check for updates",
                    color = OnAccent,
                    fontSize = 14.sp, fontWeight = FontWeight.Bold,
                )
            }
            if (result.isNotEmpty() && result != "You're up to date.") {
                Spacer(Modifier.height(8.dp))
                Text(result, color = Muted, fontSize = 12.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Version ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                if (result == "You're up to date.") {
                    Spacer(Modifier.width(8.dp))
                    Text(result, color = Muted, fontSize = 12.sp)
                }
            }
        }
        // Bottom gap = the screen's own 16.dp padding, same as the sides (the old
        // extra 28.dp spacer left a visibly bigger gap under the last card).
    }
}

@Composable
fun fieldColors(outline: Color = TrackGray) = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextC, unfocusedTextColor = TextC,
    focusedBorderColor = TextC, unfocusedBorderColor = outline,
    cursorColor = Orange,
)

@Composable
fun SettingsSection(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CardGradient).padding(16.dp),
    ) {
        if (title.isNotEmpty()) {
            Text(title, color = TextC, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
        }
        content()
    }
}

@Composable
fun SettingsRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, color = Muted, fontSize = 14.sp, modifier = Modifier.width(80.dp))
        Text(value, color = TextC, fontSize = 14.sp)
    }
}

@Composable
fun ToggleRow(label: String, checked: Boolean, haptics: Boolean, buzzWhenEnabling: Boolean = false, onChange: (Boolean) -> Unit) {
    val view = LocalView.current
    // The whole row toggles, not just the switch.
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp)
            .toggleable(
                value = checked,
                role = androidx.compose.ui.semantics.Role.Switch,
                onValueChange = { next ->
                    // UI spec: other toggles tick only while vibrate is ON; the Vibrate
                    // toggle ticks once when turned ON and stays silent when turned OFF.
                    tapHaptic(view, if (buzzWhenEnabling) next else haptics)
                    onChange(next)
                },
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = TextC, fontSize = 15.sp, modifier = Modifier.weight(1f))
        SettingToggle(checked)
    }
}

/** The shared settings toggle: one 190ms ease-in-out crossfade and thumb slide on every
 * settings switch, so all of them feel identical. Track 52x32dp radius 16dp; ON crossfades
 * gray into the shared OrangeGradient ombre every other filled orange surface uses.
 * Whole-dp thumb: 24dp with 4dp margins, no rim. */
@Composable
fun SettingToggle(checked: Boolean) {
    val fade by animateFloatAsState(if (checked) 1f else 0f, tween(190, easing = FastOutSlowInEasing), label = "track")
    val thumbPad by animateDpAsState(if (checked) 24.dp else 4.dp, tween(190, easing = FastOutSlowInEasing), label = "thumb")
    Box(
        Modifier
            .width(52.dp)
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(TrackGray),
    ) {
        Box(Modifier.fillMaxSize().alpha(fade).background(OrangeGradient))
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = thumbPad)
                .size(24.dp)
                .clip(CircleShape)
                .background(if (checked) ThumbDark else TextC),
        )
    }
}

/** Zephyr's Connected Sources row, ported: the orange pill (128 wide, 15dp corner, same
 * gradient/text as Zephyr's VLC PC pill) is the tappable entry point; the value sits
 * right-aligned next to it. Two height families - the pill matches the
 * choice tiles (130/3 = 43.33dp), the full-width action buttons stay 48dp. */
@Composable
fun SourceRow(label: String, value: String, hapticsOn: Boolean, onLabelClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PressTile(
            onTap = onLabelClick,
            background = PillGradient,
            modifier = Modifier.width(128.dp).height((130f / 3f).dp),
            corner = 16.dp,
            hapticsOn = hapticsOn,
        ) {
            Text(label, color = OnOrange, fontSize = 16.4.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            color = TextC,
            fontSize = 14.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun ChoiceRow(options: List<Pair<Int, String>>, selected: Int, haptics: Boolean, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.3.dp)) {
        options.forEach { (value, label) ->
            val isSel = value == selected
            PressTile(
                onTap = { onPick(value) },
                background = if (isSel) SegmentOnGradient else CardGradient,
                modifier = Modifier.weight(1f).height((130f / 3f).dp),
                corner = 16.dp,
                hapticsOn = haptics,
            ) {
                Text(
                    label,
                    color = if (isSel) OnOrange else Muted,
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}


internal fun decodeTreeId(encoded: String): String = java.net.URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8")

/** SAF tree URI -> the friendly path the user recognizes (shows
 * /storage/emulated/0/Movies). Unknown roots show their decoded document id. */
fun phoneFolderDisplay(treeUri: String): String {
    if (treeUri.isBlank()) return "Not set yet. Tap Browse phone folders."
    val decoded = decodeTreeId(treeUri.substringAfterLast("/tree/"))
    return when {
        decoded.startsWith("primary:") -> "/storage/emulated/0/" + decoded.removePrefix("primary:")
        decoded.isBlank() -> treeUri
        else -> decoded
    }
}

/** The Movies screen's phone path line, shortened: the picked folder's own name, then any sub-folders, joined with "/"
 *  ("primary:-Movies" + [-New, Dark Matter] -> "-Movies/-New/Dark Matter"). Display only; the tree URI is untouched.
 *  Nothing picked (or the storage root itself) falls back to phoneFolderDisplay. */
fun phoneCrumb(treeUri: String, subFolders: List<String>): String {
    if (treeUri.isBlank()) return phoneFolderDisplay(treeUri)
    val decoded = decodeTreeId(treeUri.substringAfterLast("/tree/"))
    val name = decoded.substringAfter(':', decoded).trimEnd('/').substringAfterLast('/')
    if (name.isBlank()) return phoneFolderDisplay(treeUri)
    return (listOf(name) + subFolders).joinToString("/")
}
