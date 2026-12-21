package com.music.bitchord.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.music.bitchord.desktop.icons.DesktopIcons
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.compose.resources.painterResource

/**
 * KDE-style volume OSD: a small always-on-top overlay at screen center showing
 * the new level after Ctrl+Alt+PageUp/PageDown (in-app or via the KDE global
 * shortcut running `--volume-up` / `--volume-down`). It never takes focus and
 * dismisses itself; repeated presses just refresh the level and the timer.
 */
internal object DesktopVolumeOsd {
    data class State(val volume: Float, val token: Long)

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    fun show(volume: Float) {
        _state.value = State(volume.coerceIn(0f, 1f), System.nanoTime())
    }

    fun dismiss(token: Long) {
        if (_state.value?.token == token) _state.value = null
    }
}

@Composable
internal fun DesktopVolumeOsdWindow() {
    val osd by DesktopVolumeOsd.state.collectAsState()
    val appIcon by DesktopAppIconSettings.selected.collectAsState()
    val current = osd ?: return

    LaunchedEffect(current.token) {
        delay(1_400L)
        DesktopVolumeOsd.dismiss(current.token)
    }

    val state = rememberWindowState(
        position = WindowPosition.Aligned(Alignment.Center),
        width = 280.dp,
        height = 104.dp,
    )
    Window(
        onCloseRequest = { DesktopVolumeOsd.dismiss(current.token) },
        state = state,
        visible = true,
        title = "BitChord volume",
        undecorated = true,
        transparent = true,
        resizable = false,
        focusable = false,
        alwaysOnTop = true,
    ) {
        // Belt and braces on top of focusable=false: the AWT peer must not grab
        // keyboard focus from whatever app the user is in when the OSD appears.
        DisposableEffect(window) {
            window.focusableWindowState = false
            window.autoRequestFocus = false
            // Utility windows stay out of the taskbar; best effort, the peer
            // may already be displayable by the time this runs.
            runCatching { window.type = java.awt.Window.Type.UTILITY }
            onDispose { }
        }
        MaterialTheme(colorScheme = desktopColorScheme(), typography = desktopTypography()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = 12.dp,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // App icon + name: this is BitChord's volume,
                                // not the system volume KDE shows the same way.
                                Image(
                                    painter = painterResource(appIcon.resource),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(9.dp)),
                                )
                                Column {
                                    Text(
                                        "BitChord",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        "Volume",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = when {
                                        current.volume <= 0f -> DesktopIcons.Audio.VolumeOff
                                        current.volume < 0.5f -> DesktopIcons.Audio.VolumeDown
                                        else -> DesktopIcons.Audio.VolumeUp
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    "${(current.volume * 100).roundToInt()}%",
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(current.volume)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(MaterialTheme.colorScheme.primary),
                            )
                        }
                    }
                }
            }
        }
    }
}
