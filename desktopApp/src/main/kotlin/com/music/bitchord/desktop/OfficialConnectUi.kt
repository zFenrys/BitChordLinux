/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.desktop.connect.OfficialConnectController
import com.music.bitchord.desktop.connect.OfficialConnectSpeaker
import com.music.bitchord.ui.cursor.Button
import com.music.bitchord.ui.cursor.OutlinedButton
import com.music.bitchord.ui.cursor.TextButton

/**
 * Official Connect test surface: scan on request, pair with the six-digit
 * code, resume a paired phone, and see who is speaker. The real remote
 * control lives in the main player; no periodic scan or final toggle yet
 * (Block 5).
 */
@Composable
internal fun OfficialConnectTestCard() {
    val state by OfficialConnectController.state.collectAsState()
    val pairingActive = state.pairing?.status == "connecting" || state.pairing?.status == "waiting"
    val diagnosticsScroll = rememberScrollState()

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
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Official Connect (test)",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = DesktopForeground,
                )
                Text(
                    "Pair with the official BitChord Android app. This computer is “${state.ownName}”. " +
                        "Scan runs only when you press the button.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DesktopSecondary,
                )
            }
            Button(
                onClick = OfficialConnectController::scan,
                enabled = !state.scanning && !pairingActive,
            ) {
                Text(if (state.scanning) "Scanning…" else "Scan")
            }
        }

        Text(
            state.status,
            style = MaterialTheme.typography.bodySmall,
            color = DesktopSecondary,
        )

        if (state.connected) {
            val remote = state.remote
            val speakerText = when (state.speaker) {
                OfficialConnectSpeaker.PHONE ->
                    "Playing on ${state.connectedPeerName ?: "phone"}" +
                        (remote.state?.track?.title?.let { " — $it" } ?: "") +
                        ". This computer is the remote: use the player controls."
                OfficialConnectSpeaker.DESKTOP ->
                    "Playing on this computer. ${state.connectedPeerName ?: "Phone"} is the remote."
                OfficialConnectSpeaker.NONE ->
                    "Connected to ${state.connectedPeerName ?: "phone"}. Nobody is playing yet."
            }
            Text(
                speakerText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = DesktopForeground,
            )
            if (state.speaker == OfficialConnectSpeaker.PHONE) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = PhoneConnectController::previous) { Text("Previous") }
                    Button(onClick = PhoneConnectController::togglePlayPause) {
                        Text(if (remote.state?.playing == true) "Pause" else "Play")
                    }
                    OutlinedButton(onClick = PhoneConnectController::next) { Text("Next") }
                }
            }
        }

        state.pairing?.let { pairing ->
            if (pairingActive || pairing.status == "paired") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(DesktopForeground.copy(alpha = 0.06f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        when (pairing.status) {
                            "waiting" -> "Pairing with ${pairing.name}"
                            "paired" -> "Paired with ${pairing.name}"
                            else -> "Connecting to ${pairing.name}…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = DesktopForeground,
                    )
                    pairing.code?.let { code ->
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
                    if (pairingActive) {
                        TextButton(onClick = OfficialConnectController::cancelPairing) {
                            Text("Cancel pairing")
                        }
                    }
                }
            }
        }

        if (state.devices.isNotEmpty()) {
            DesktopCardRule()
            for (device in state.devices) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            device.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = DesktopForeground,
                        )
                        Text(
                            buildString {
                                append("${device.host}:${device.port} · ${device.via.name.lowercase()}")
                                append(
                                    when {
                                        device.connected -> " · connected"
                                        device.paired -> " · paired"
                                        else -> " · not paired"
                                    },
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = DesktopSecondary,
                        )
                    }
                    if (device.connected) {
                        OutlinedButton(onClick = OfficialConnectController::disconnect) {
                            Text("Disconnect")
                        }
                    } else {
                        Button(
                            onClick = { OfficialConnectController.pair(device.id) },
                            enabled = !pairingActive && !state.scanning,
                        ) {
                            Text(if (device.paired) "Connect" else "Pair")
                        }
                    }
                    if (device.paired && !device.connected) {
                        TextButton(onClick = { OfficialConnectController.forget(device.id) }) {
                            Text("Forget")
                        }
                    }
                }
            }
        }

        if (state.diagnostics.isNotEmpty()) {
            DesktopCardRule()
            Text(
                "Diagnostics",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = DesktopForeground,
            )
            SelectionContainer {
                Text(
                    state.diagnostics.takeLast(30).joinToString("\n"),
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
                "Pairing keys are stored in official-connect.json with 600 permissions, " +
                    "not in KWallet yet.",
                style = MaterialTheme.typography.bodySmall,
                color = DesktopSecondary,
            )
        }
    }
}
