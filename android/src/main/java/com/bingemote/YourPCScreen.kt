package com.bingemote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Tapping the PC pill in Settings lands here: the pairing's status at a glance, and
 * the only repair action - pair again. Not a wizard: everything is already set up, so
 * there is nothing to step through. */
@Composable
fun YourPCScreen(remote: RemoteState, scrollState: ScrollState, onBack: () -> Unit, onPairAgain: () -> Unit, zephyr: Boolean = remote.shownSource == Source.ZEPHYR) {
    val store = remote.store
    // The row that opened this screen decides which PC it describes (the Zephyr PC row opens it too).
    val paired = if (zephyr) remote.zephyrPaired else remote.vlcPaired
    // Reachability is polled for the shown source only; for the other PC a saved pairing reads as Connected.
    val unreachable = if (zephyr != (remote.shownSource == Source.ZEPHYR)) false else if (zephyr) remote.unreachable else !remote.pcReachable
    val connected = paired && !unreachable
    Column(Modifier.fillMaxSize().background(Bg).verticalScroll(scrollState).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        ScreenHeader("Your PC", edge = 0.dp, matchHomeRow = true, onBack = onBack)
        Spacer(Modifier.height(6.dp))
        BackHandler { onBack() }

        SettingsSection("") {
            Text((if (zephyr) "Zephyr PC" else store.pcName.ifBlank { "Your PC" }), color = TextC, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (connected) Color(0xFF4CAF50) else ErrorRed),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (!paired) "Not connected yet" else if (unreachable) "Can't reach your PC" else "Connected",
                    color = TextC, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (!paired) "This phone isn't paired with this PC. Pair it to connect."
                else if (unreachable) "Attempting to reconnect in the background"
                else "Everything is set up. Nothing to do here.",
                color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
            )
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("") {
            PressTile(
                onTap = onPairAgain,
                background = Brush.verticalGradient(listOf(Color(0xFF36363F), Color(0xFF36363F))),
                modifier = Modifier.fillMaxWidth().height(48.dp)
                    .border(0.7.dp, Orange, RoundedCornerShape(16.dp)),
                corner = 16.dp,
            ) {
                Text(if (paired) "Pair again" else "Pair", color = TextC, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (paired) "Only needed for a new phone, or if this phone was removed on the PC."
                else "Enter the code your PC shows to connect this phone.",
                color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
            )
        }
    }
}
