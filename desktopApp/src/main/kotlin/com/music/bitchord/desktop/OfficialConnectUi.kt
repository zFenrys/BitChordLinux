/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.desktop.connect.OfficialConnectController
import com.music.bitchord.desktop.connect.OfficialConnectDeviceUi
import com.music.bitchord.desktop.connect.OfficialConnectPairedPhoneUi
import com.music.bitchord.desktop.connect.OfficialConnectSnapshot
import com.music.bitchord.desktop.connect.OfficialConnectSpeaker
import com.music.bitchord.desktop.icons.DesktopIcons
import com.music.bitchord.ui.cursor.Button
import com.music.bitchord.ui.cursor.IconButton
import com.music.bitchord.ui.cursor.OutlinedButton
import com.music.bitchord.ui.cursor.Switch
import com.music.bitchord.ui.cursor.TextButton
import kotlinx.coroutines.delay

/**
 * Clean Connect page, modelled on the official desktop app: find phones,
 * this computer's name/form, your phones, phones on this network. Playback
 * control itself stays in the main player. Diagnostics are collapsed.
 */
@Composable
internal fun OfficialConnectPage() {
    val state by OfficialConnectController.state.collectAsState()
    var showDiagnostics by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        OfficialConnectController.setPageVisible(true)
        onDispose { OfficialConnectController.setPageVisible(false) }
    }
    LaunchedEffect(state.enabled) {
        if (!state.enabled) return@LaunchedEffect
        while (true) {
            delay(15_000)
            OfficialConnectController.refreshWhilePageOpen()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        OfficialConnectMainCard(state)
        OfficialConnectPairingCard(state)
        OfficialConnectYourPhones(state)
        if (state.enabled) {
            OfficialConnectNetworkPhones(state)
            Text(
                "A paired phone reconnects by itself, after a restart or a new IP address. " +
                    "With this page closed the computer only retries quietly, backing off " +
                    "to once every five minutes; opening this page or the output menu " +
                    "looks again at once. Turning Find Phones off stops all of it.",
                modifier = Modifier.padding(horizontal = panelInset(24.dp)),
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
            )
        }
        OfficialConnectDiagnostics(
            state = state,
            expanded = showDiagnostics,
            onToggle = { showDiagnostics = !showDiagnostics },
        )
    }
}

@Composable
private fun OfficialConnectMainCard(state: OfficialConnectSnapshot) {
    var nameDraft by remember(state.ownName) { mutableStateOf(state.ownName) }

    OfficialConnectCard {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                DesktopIcons.Settings.Wifi,
                contentDescription = null,
                tint = DesktopSecondary,
                modifier = Modifier.size(22.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    "Find Phones on This Network",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = DesktopForeground,
                )
                Text(
                    "Play on BitChord for Android over the same Wi-Fi or Ethernet, " +
                        "the phone's hotspot, or USB tethering. Only phones you pair " +
                        "can be controlled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DesktopSecondary,
                )
            }
            Switch(
                checked = state.enabled,
                onCheckedChange = OfficialConnectController::setEnabled,
            )
        }

        DesktopCardRule()

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                DesktopIcons.Audio.Phone,
                contentDescription = null,
                tint = DesktopSecondary,
                modifier = Modifier.size(20.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    "Name",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = DesktopForeground,
                )
                Text(
                    "What phones call this computer.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DesktopSecondary,
                )
            }
            OutlinedTextField(
                value = nameDraft,
                onValueChange = { nameDraft = it.take(64) },
                singleLine = true,
                modifier = Modifier.width(240.dp),
            )
            if (nameDraft.trim().isNotEmpty() && nameDraft.trim() != state.ownName) {
                OutlinedButton(onClick = { OfficialConnectController.setOwnName(nameDraft) }) {
                    Text("Save")
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.width(32.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "Show As",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = DesktopForeground,
                )
                Text(
                    "The icon phones show for it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DesktopSecondary,
                )
            }
            OfficialConnectFormButton(
                label = "Laptop",
                selected = state.ownForm == "laptop",
                onClick = { OfficialConnectController.setOwnForm("laptop") },
            )
            OfficialConnectFormButton(
                label = "Desktop",
                selected = state.ownForm == "desktop",
                onClick = { OfficialConnectController.setOwnForm("desktop") },
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.width(32.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "Play on This Computer by Default",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = DesktopForeground,
                )
                Text(
                    "When a phone connects while it is playing, playback moves " +
                        "here and the phone stays a remote. Choosing Play on " +
                        "phone is respected until the next connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DesktopSecondary,
                )
            }
            Switch(
                checked = state.playHereByDefault,
                onCheckedChange = OfficialConnectController::setPlayHereByDefault,
            )
        }
    }
}

@Composable
private fun OfficialConnectFormButton(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) {
        Button(onClick = onClick) { Text(label) }
    } else {
        OutlinedButton(onClick = onClick) { Text(label) }
    }
}

@Composable
private fun OfficialConnectPairingCard(state: OfficialConnectSnapshot) {
    val pairing = state.pairing ?: return
    val active = pairing.status == "connecting" || pairing.status == "waiting"
    if (!active && pairing.status !in setOf("declined", "failed", "cancelled")) return

    OfficialConnectCard {
        Text(
            when (pairing.status) {
                "waiting" -> "Pairing with ${pairing.name}"
                "connecting" -> "Connecting to ${pairing.name}…"
                "declined" -> "Pairing declined"
                "cancelled" -> "Pairing cancelled"
                else -> "Pairing failed"
            },
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = DesktopForeground,
        )
        pairing.code?.takeIf { active }?.let { code ->
            Text(
                code,
                fontFamily = FontFamily.Monospace,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 6.sp,
                color = DesktopForeground,
            )
        }
        pairing.message?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (active) {
                OutlinedButton(onClick = OfficialConnectController::cancelPairing) {
                    Text("Cancel")
                }
            } else {
                TextButton(onClick = OfficialConnectController::dismissPairingMessage) {
                    Text("Dismiss")
                }
            }
        }
    }
}

@Composable
private fun OfficialConnectYourPhones(state: OfficialConnectSnapshot) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    OfficialConnectSectionTitle("YOUR PHONES")
    OfficialConnectCard {
        if (state.pairedPhones.isEmpty()) {
            OfficialConnectPhoneRow(
                name = "No phones paired yet",
                subtitle = "Open BitChord on your phone on this network, then pair it below.",
                online = false,
            )
        } else {
            state.pairedPhones.forEachIndexed { index, phone ->
                if (index > 0) DesktopCardRule()
                OfficialConnectPairedPhoneRow(state, phone)
            }
        }
    }
    }
}

@Composable
private fun OfficialConnectPairedPhoneRow(
    state: OfficialConnectSnapshot,
    phone: OfficialConnectPairedPhoneUi,
) {
    val connected = state.connectedPeerId == phone.id
    val available = state.devices.any { it.id == phone.id }
    val pairingActive = state.pairing?.status in setOf("connecting", "waiting")
    val subtitle = when {
        connected && state.speaker == OfficialConnectSpeaker.PHONE ->
            "Playing on this phone" +
                (state.remote.state?.track?.title?.let { " — $it" } ?: "")
        connected && state.speaker == OfficialConnectSpeaker.DESKTOP ->
            "Connected · Playing on this computer"
        connected -> "Connected"
        !state.enabled -> "Paired · Connect is off"
        available -> "Paired · On this network"
        state.scanning -> "Paired · Looking on this network…"
        else -> "Paired · Not seen on this network"
    }

    OfficialConnectPhoneRow(
        name = phone.name,
        subtitle = subtitle,
        online = connected || available,
    ) {
        if (connected) {
            when (state.speaker) {
                OfficialConnectSpeaker.PHONE -> Button(
                    onClick = { OfficialConnectPlayerBridge.takeBackHere() },
                ) {
                    Text("Play here")
                }
                OfficialConnectSpeaker.DESKTOP -> OutlinedButton(
                    onClick = { OfficialConnectPlayerBridge.passToPhone() },
                ) {
                    Text("Play on phone")
                }
                OfficialConnectSpeaker.NONE -> Unit
            }
            OutlinedButton(onClick = OfficialConnectController::disconnect) {
                Text("Disconnect")
            }
        } else if (state.enabled && available) {
            Button(
                onClick = { OfficialConnectController.pair(phone.id) },
                enabled = !pairingActive && !state.scanning,
            ) {
                Text("Connect")
            }
        }
        TextButton(onClick = { OfficialConnectController.forget(phone.id) }) {
            Text("Forget", color = Color(0xFFFF6B63))
        }
    }
}

@Composable
private fun OfficialConnectNetworkPhones(state: OfficialConnectSnapshot) {
    val phones = state.devices.filter { !it.paired && !it.connected }
    val pairingActive = state.pairing?.status in setOf("connecting", "waiting")

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = panelInset(24.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "PHONES ON THIS NETWORK",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp,
            color = DesktopSecondary,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = OfficialConnectController::scan,
            enabled = !state.scanning && !pairingActive,
        ) {
            Icon(
                DesktopIcons.Actions.Refresh,
                contentDescription = "Look again",
                tint = DesktopSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }

    OfficialConnectCard {
        when {
            phones.isNotEmpty() -> {
                phones.forEachIndexed { index, phone ->
                    if (index > 0) DesktopCardRule()
                    OfficialConnectNetworkPhoneRow(phone, pairingActive, state.scanning)
                }
            }
            state.scanning -> OfficialConnectPhoneRow(
                name = "Looking for phones…",
                subtitle = "Open BitChord on your phone on this network.",
                online = false,
            )
            else -> OfficialConnectPhoneRow(
                name = "No phones found",
                subtitle = "Open BitChord on your phone on this network, with Connect on.",
                online = false,
            )
        }
    }
    }
}

@Composable
private fun OfficialConnectNetworkPhoneRow(
    phone: OfficialConnectDeviceUi,
    pairingActive: Boolean,
    scanning: Boolean,
) {
    OfficialConnectPhoneRow(
        name = phone.name,
        subtitle = "BitChord for Android",
        online = true,
    ) {
        Button(
            onClick = { OfficialConnectController.pair(phone.id) },
            enabled = !pairingActive && !scanning,
        ) {
            Text("Pair")
        }
    }
}

@Composable
private fun OfficialConnectPhoneRow(
    name: String,
    subtitle: String,
    online: Boolean,
    actions: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(
                    if (online) DesktopAccent.copy(alpha = 0.16f)
                    else DesktopForeground.copy(alpha = 0.07f),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                DesktopIcons.Audio.Phone,
                contentDescription = null,
                tint = if (online) DesktopAccent else DesktopSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = DesktopForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions()
    }
}

@Composable
private fun OfficialConnectDiagnostics(
    state: OfficialConnectSnapshot,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = panelInset(20.dp)),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Diagnostics",
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onToggle) {
                Text(if (expanded) "Hide" else "Show")
                Icon(
                    if (expanded) DesktopIcons.Window.ExpandLess else DesktopIcons.Window.ExpandMore,
                    contentDescription = null,
                    tint = DesktopSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (expanded) {
            val diagnosticsScroll = rememberScrollState()
            SelectionContainer {
                Text(
                    if (state.diagnostics.isEmpty()) {
                        "No diagnostics yet."
                    } else {
                        state.diagnostics.takeLast(40).joinToString("\n")
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(diagnosticsScroll),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = DesktopSecondary,
                )
            }
            Text(
                state.keyCustody.ifBlank {
                    "Pairing keys go to KWallet/Secret Service when available, " +
                        "otherwise to official-connect.json with 600 permissions."
                },
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
            )
        }
    }
}

@Composable
private fun OfficialConnectSectionTitle(title: String) {
    Text(
        title,
        modifier = Modifier.padding(horizontal = panelInset(24.dp)),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        color = DesktopSecondary,
    )
}

@Composable
private fun OfficialConnectCard(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = panelInset(20.dp))
            .clip(RoundedCornerShape(14.dp))
            .background(DesktopCardFill)
            .border(1.dp, DesktopCardEdge, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        content()
    }
}
