package com.music.bitchord.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import kotlin.math.roundToInt
import kotlin.math.truncate

/** Mouse-wheel volume: how many percent one wheel notch moves the volume. */
internal object DesktopScrollVolume {
    private val persistence = DesktopPersistence()
    const val MIN_STEP = 1
    const val MAX_STEP = 20
    const val DEFAULT_STEP = 5

    var stepPercent by mutableStateOf(
        persistence.int("scroll_volume_step_percent", DEFAULT_STEP).coerceIn(MIN_STEP, MAX_STEP)
    )
        private set

    // Fraction of a notch carried over from the last event, and when it arrived.
    // A notched wheel reports ~1.0 per click, but touchpads and high-resolution
    // wheels report many small fractions; acting on the sign alone would move
    // the volume a full step for every one of those events.
    private var pendingDelta = 0f
    private var lastEventNanos = 0L

    /** Accumulates [deltaY] and moves the volume once per whole notch. */
    fun nudge(deltaY: Float, current: Float, set: (Float) -> Unit) {
        if (deltaY == 0f || !deltaY.isFinite()) return
        val now = System.nanoTime()
        if (now - lastEventNanos > 500_000_000L) pendingDelta = 0f
        lastEventNanos = now
        pendingDelta += deltaY
        val notches = truncate(pendingDelta)
        if (notches == 0f) return
        pendingDelta -= notches
        val next = (current - notches * stepPercent / 100f).coerceIn(0f, 1f)
        set(next)
        DesktopPlayerHost.showMessage("Volume ${(next * 100).roundToInt()}%", durationMs = 1_500)
    }

    fun updateStepPercent(value: Int) {
        stepPercent = value.coerceIn(MIN_STEP, MAX_STEP)
        persistence.saveInt("scroll_volume_step_percent", stepPercent)
    }
}

/** Wheel up raises the volume, wheel down lowers it. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.scrollToChangeVolume(
    volume: () -> Float,
    onVolumeChange: (Float) -> Unit,
): Modifier = onPointerEvent(PointerEventType.Scroll) { event ->
    val dy = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
    if (dy == 0f) return@onPointerEvent
    DesktopScrollVolume.nudge(dy, volume(), onVolumeChange)
    event.changes.forEach { it.consume() }
}
