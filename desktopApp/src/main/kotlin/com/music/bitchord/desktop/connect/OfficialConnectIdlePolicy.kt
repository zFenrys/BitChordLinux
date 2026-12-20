/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop.connect

/**
 * Block 5 idle policy, in one place so the behaviour is auditable:
 *
 * - Find Phones off: no discovery, no reconnect timer, no session. Zero
 *   network activity from Connect.
 * - No paired phone: no background scan at all. Discovery only happens
 *   when the user opens the Connect page (or pairs from it).
 * - Paired phone, page closed: one scan at app start / output-menu open,
 *   then a background retry with backoff (15s, 30s, 1m, 2m, 4m, then
 *   every 5m) until the phone is found. Between retries there are no
 *   sockets and no polling; a scan itself is a ~2.5s mDNS browse.
 * - Connect page open: the page refreshes every 15s, as before; the
 *   background retry is cancelled while the page owns discovery.
 * - Manual disconnect: no background retry until the user reconnects
 *   explicitly (page open, scan button, or pairing).
 *
 * The official desktop rescans every 12s forever. This is the deliberate
 * full-idle trade: a phone that comes home is picked up within at most
 * five minutes, or instantly when the user opens the page/output menu.
 */
object OfficialConnectIdlePolicy {
    /** Backoff steps after a missed scan / dropped session, then the cap repeats. */
    val reconnectDelaysMs: List<Long> = listOf(
        15_000L,
        30_000L,
        60_000L,
        120_000L,
        240_000L,
        300_000L,
    )

    /** Automatic scans (start, menu open) closer than this are coalesced. */
    const val MIN_AUTOMATIC_SCAN_INTERVAL_MS: Long = 10_000L

    /** Position-only state frames: at most one per second on the wire. */
    const val POSITION_PUBLISH_INTERVAL_MS: Long = 1_000L

    /** Position-only remote-state notifications to the player bridge. */
    const val REMOTE_NOTIFY_INTERVAL_MS: Long = 1_000L

    /** Position-only log summary, at most this often. */
    const val STATE_LOG_SUMMARY_INTERVAL_MS: Long = 60_000L

    fun reconnectDelayMs(attempt: Int): Long =
        reconnectDelaysMs[attempt.coerceIn(0, reconnectDelaysMs.lastIndex)]

    /**
     * Whether a background retry may be scheduled at all. Every false here
     * means Connect stays completely quiet until the user acts.
     */
    fun shouldScheduleBackgroundRetry(
        enabled: Boolean,
        pairedPhoneCount: Int,
        connected: Boolean,
        manualDisconnectSuppressed: Boolean,
        pageVisible: Boolean,
    ): Boolean =
        enabled &&
            pairedPhoneCount > 0 &&
            !connected &&
            !manualDisconnectSuppressed &&
            !pageVisible

    /** Whether an automatic (non-explicit) scan may start now. */
    fun shouldStartAutomaticScan(
        enabled: Boolean,
        pairedPhoneCount: Int,
        connected: Boolean,
        manualDisconnectSuppressed: Boolean,
        nowMs: Long,
        lastAutomaticScanAtMs: Long,
    ): Boolean =
        enabled &&
            pairedPhoneCount > 0 &&
            !connected &&
            !manualDisconnectSuppressed &&
            nowMs - lastAutomaticScanAtMs >= MIN_AUTOMATIC_SCAN_INTERVAL_MS

    /**
     * A state change worth an immediate wire frame / log line / bridge
     * notification. Ordinary position advance, float jitter in volume or
     * rate, and track-metadata refreshes for the same track are not.
     *
     * [elapsedMs] is the time since [previous] was published/received, so
     * a seek is a position the other side cannot extrapolate, not merely
     * a position that moved.
     */
    fun isMeaningfulStateChange(previous: State, next: State, elapsedMs: Long): Boolean {
        if (previous.active != next.active ||
            previous.playing != next.playing ||
            previous.buffering != next.buffering ||
            previous.ended != next.ended ||
            previous.track?.id != next.track?.id ||
            previous.repeat != next.repeat ||
            previous.shuffle != next.shuffle
        ) {
            return true
        }
        // An inactive state is the remote mirroring the speaker's clock:
        // its advancing position is not a seek and not news. Only the
        // active/playing/speaker transitions above matter.
        if (!previous.active && !next.active) return false
        if (kotlin.math.abs(previous.volume - next.volume) > VOLUME_EPSILON) return true
        if (kotlin.math.abs(previous.rate - next.rate) > RATE_EPSILON) return true
        if (previous.durationMs != next.durationMs && next.durationMs > 0L) return true
        val expected = if (previous.playing && !previous.buffering) {
            previous.positionMs + (elapsedMs.coerceAtLeast(0L) * previous.rate).toLong()
        } else {
            previous.positionMs
        }
        return kotlin.math.abs(next.positionMs - expected) > SEEK_JUMP_MS
    }

    /**
     * Whether a received remote [State] is worth a log line. The phone
     * publishes its state about four times a second while it is the
     * remote; logging every frame drowns the log and writes the file
     * four times a second. Meaningful changes log at once, position-only
     * frames at most once a minute as a summary.
     */
    fun shouldLogRemoteState(
        previous: State?,
        previousSpeaker: OfficialConnectSpeaker?,
        next: State,
        speaker: OfficialConnectSpeaker,
        nowMs: Long,
        lastLoggedAtMs: Long,
    ): Boolean {
        if (previous == null || previousSpeaker != speaker) return true
        if (isMeaningfulStateChange(previous, next, nowMs - lastLoggedAtMs)) return true
        return nowMs - lastLoggedAtMs >= STATE_LOG_SUMMARY_INTERVAL_MS
    }

    /**
     * Whether a received remote [State] should wake the player bridge and
     * snapshot collectors. Meaningful changes always do; position-only
     * frames at most once a second (the mirror extrapolates between).
     */
    fun shouldNotifyRemoteState(
        previous: State?,
        previousSpeaker: OfficialConnectSpeaker?,
        next: State,
        speaker: OfficialConnectSpeaker,
        nowMs: Long,
        lastNotifiedAtMs: Long,
    ): Boolean {
        if (previous == null || previousSpeaker != speaker) return true
        if (isMeaningfulStateChange(previous, next, nowMs - lastNotifiedAtMs)) return true
        return nowMs - lastNotifiedAtMs >= REMOTE_NOTIFY_INTERVAL_MS
    }

    private const val SEEK_JUMP_MS: Long = 1_500L
    private const val VOLUME_EPSILON: Float = 0.01f
    private const val RATE_EPSILON: Float = 0.01f
}
