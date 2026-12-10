package com.music.bitchord.ui.player

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Forwards the mouse wheel to the host's volume. Listens before the children
 * (Initial pass), so overlapping panes cannot swallow it. [enabled] = false
 * leaves the wheel alone, e.g. over scrollable lyrics or queue.
 */
internal fun Modifier.wheelVolume(enabled: Boolean = true, leftHalfOnly: Boolean = false): Modifier =
    if (!enabled) this else pointerInput(leftHalfOnly) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll) continue
                if (event.changes.any { it.isConsumed }) continue
                if (leftHalfOnly && event.changes.first().position.x >= size.width / 2f) continue
                val dy = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
                if (dy == 0f) continue
                PlayerPlatform.host.onVolumeWheel(dy)
                event.changes.forEach { it.consume() }
            }
        }
    }
