/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop.connect

/** Who is producing audio in an official Connect session. */
enum class OfficialConnectSpeaker {
    NONE,
    PHONE,
    DESKTOP,
}

/** The phone's latest published playback, as the desktop player mirrors it. */
data class OfficialConnectRemoteSnapshot(
    val peerId: String? = null,
    val peerName: String? = null,
    val state: State? = null,
    val queue: Queue? = null,
    val stateReceivedAtMs: Long = 0L,
    val speaker: OfficialConnectSpeaker = OfficialConnectSpeaker.NONE,
) {
    val phoneIsSpeaker: Boolean get() = speaker == OfficialConnectSpeaker.PHONE
    val desktopIsSpeaker: Boolean get() = speaker == OfficialConnectSpeaker.DESKTOP
}

/**
 * Pure speaker/throttle/loop-suppression rules for Block 3.
 *
 * One side is the speaker and publishes [State]/[Queue]; the other mirrors it
 * and sends [Control]. A received state therefore never becomes a command,
 * and a command is only accepted from the side that is not speaking:
 *
 * - outgoing controls require the phone to be speaker;
 * - incoming controls require the phone not to be speaker;
 * - local state is published only while the phone is not speaker, apart
 *   from one inactive state when the phone takes over, so the phone's
 *   remote UI can clear the desktop instead of showing two speakers.
 *
 * Position-only local updates are throttled; every meaningful change
 * (track, play/pause, seek-sized position jump, volume, repeat, shuffle,
 * buffering, ended, queue) is published immediately.
 */
class OfficialConnectSessionLogic(
    private val positionPublishIntervalMs: Long = 1_000L,
) {
    private var peerId: String? = null
    private var peerName: String? = null
    private var remoteState: State? = null
    private var remoteQueue: Queue? = null
    private var remoteStateAtMs: Long = 0L
    private var localState: State? = null
    private var speaker: OfficialConnectSpeaker = OfficialConnectSpeaker.NONE

    private var lastPublishedState: State? = null
    private var lastPublishedQueue: Queue? = null
    private var lastPublishedAtMs: Long = Long.MIN_VALUE / 2
    private var inactivePublishedForPhoneSpeaker: Boolean = false
    private var connectedAtMs: Long = 0L

    val snapshot: OfficialConnectRemoteSnapshot
        get() = OfficialConnectRemoteSnapshot(
            peerId = peerId,
            peerName = peerName,
            state = remoteState,
            queue = remoteQueue,
            stateReceivedAtMs = remoteStateAtMs,
            speaker = speaker,
        )

    fun onConnected(peer: Hello, nowMs: Long = System.currentTimeMillis()): OfficialConnectRemoteSnapshot {
        connectedAtMs = nowMs
        peerId = peer.id
        peerName = peer.name
        remoteState = null
        remoteQueue = null
        remoteStateAtMs = 0L
        lastPublishedState = null
        lastPublishedQueue = null
        lastPublishedAtMs = Long.MIN_VALUE / 2
        inactivePublishedForPhoneSpeaker = false
        speaker = chooseSpeaker()
        return snapshot
    }

    fun onDisconnected(): OfficialConnectRemoteSnapshot {
        peerId = null
        peerName = null
        remoteState = null
        remoteQueue = null
        remoteStateAtMs = 0L
        speaker = OfficialConnectSpeaker.NONE
        lastPublishedState = null
        lastPublishedQueue = null
        inactivePublishedForPhoneSpeaker = false
        return snapshot
    }

    fun onRemoteState(state: State, receivedAtMs: Long): OfficialConnectRemoteSnapshot {
        remoteState = state.copy(
            positionMs = state.positionMs.coerceAtLeast(0L),
            durationMs = state.durationMs.coerceAtLeast(0L),
            volume = state.volume.coerceIn(0f, 1f),
            repeat = OfficialConnectRepeat.normalize(state.repeat),
            rate = state.rate.takeIf { it.isFinite() && it > 0f } ?: 1f,
        )
        remoteStateAtMs = receivedAtMs
        speaker = chooseSpeaker()
        if (speaker != OfficialConnectSpeaker.PHONE) {
            inactivePublishedForPhoneSpeaker = false
        }
        return snapshot
    }

    fun onRemoteQueue(queue: Queue): OfficialConnectRemoteSnapshot {
        remoteQueue = queue.copy(
            tracks = queue.tracks.take(OfficialConnectProtocol.QUEUE_BEHIND + 1 + OfficialConnectProtocol.QUEUE_AHEAD),
            index = if (queue.tracks.isEmpty()) 0 else queue.index.coerceIn(queue.tracks.indices),
        )
        return snapshot
    }

    fun onPeerRenamed(name: String): OfficialConnectRemoteSnapshot {
        if (name.isNotBlank()) peerName = name
        return snapshot
    }

    /** True only while the phone is speaker: the desktop is its remote. */
    fun canSendControl(): Boolean = peerId != null && speaker == OfficialConnectSpeaker.PHONE

    /**
     * True while the desktop is speaker, or while nobody is and a phone
     * command (for example Play on a restored desktop queue) can make the
     * desktop the speaker. While the phone speaks, its controls are echoes
     * or a protocol error and are ignored.
     */
    fun canApplyControl(): Boolean = peerId != null && speaker != OfficialConnectSpeaker.PHONE

    /**
     * Records the desktop's current playback and returns the frames to send
     * now, in wire order. Empty means throttled or suppressed because the
     * phone is speaker.
     */
    fun publishLocal(
        state: State,
        queue: Queue?,
        nowMs: Long,
        force: Boolean = false,
    ): List<OfficialConnectMessage> {
        val normalized = state.copy(
            positionMs = state.positionMs.coerceAtLeast(0L),
            durationMs = state.durationMs.coerceAtLeast(0L),
            volume = state.volume.coerceIn(0f, 1f),
            repeat = OfficialConnectRepeat.normalize(state.repeat),
            rate = state.rate.takeIf { it.isFinite() && it > 0f } ?: 1f,
        )
        localState = normalized
        speaker = chooseSpeaker()

        // On connect the phone's first State is already on its way. A
        // paused desktop track must not claim speaker before it arrives;
        // a playing desktop track is unambiguous and publishes at once.
        if (remoteState == null && !normalized.playing && nowMs - connectedAtMs < FIRST_STATE_GRACE_MS) {
            return emptyList()
        }

        if (speaker == OfficialConnectSpeaker.PHONE) {
            // One inactive frame on takeover clears the desktop on the
            // phone; after that the speaker publishes and we stay quiet.
            if (!inactivePublishedForPhoneSpeaker) {
                inactivePublishedForPhoneSpeaker = true
                val inactive = State(active = false, playing = false, volume = normalized.volume)
                lastPublishedState = inactive
                lastPublishedAtMs = nowMs
                return listOf(inactive)
            }
            return emptyList()
        }
        inactivePublishedForPhoneSpeaker = false

        val meaningful = force || lastPublishedState == null ||
            meaningfulStateChange(lastPublishedState!!, normalized)
        val positionDue = normalized.playing &&
            nowMs - lastPublishedAtMs >= positionPublishIntervalMs
        val queueChanged = queue != null && queue != lastPublishedQueue

        if (!meaningful && !positionDue && !queueChanged) return emptyList()

        val messages = mutableListOf<OfficialConnectMessage>()
        if (queue != null && (force || queueChanged || lastPublishedQueue == null)) {
            messages += queue
            lastPublishedQueue = queue
        }
        if (meaningful || positionDue || messages.isNotEmpty()) {
            messages += normalized
            lastPublishedState = normalized
            lastPublishedAtMs = nowMs
        }
        return messages
    }

    private fun chooseSpeaker(): OfficialConnectSpeaker {
        val remote = remoteState
        val local = localState
        return when {
            remote?.active == true && remote.playing -> OfficialConnectSpeaker.PHONE
            local?.active == true && local.playing -> OfficialConnectSpeaker.DESKTOP
            remote?.active == true && local?.active != true -> OfficialConnectSpeaker.PHONE
            local?.active == true && remote?.active != true -> OfficialConnectSpeaker.DESKTOP
            // Both loaded but paused: keep the previous speaker so the UI
            // does not flap between two paused tracks.
            speaker == OfficialConnectSpeaker.PHONE && remote?.active == true -> OfficialConnectSpeaker.PHONE
            speaker == OfficialConnectSpeaker.DESKTOP && local?.active == true -> OfficialConnectSpeaker.DESKTOP
            remote?.active == true -> OfficialConnectSpeaker.PHONE
            local?.active == true -> OfficialConnectSpeaker.DESKTOP
            else -> OfficialConnectSpeaker.NONE
        }
    }

    private fun meaningfulStateChange(previous: State, next: State): Boolean {
        if (previous.copy(positionMs = next.positionMs) != next) return true
        // A seek is a position jump the phone cannot extrapolate; ordinary
        // playback advance inside the throttle window is not.
        val drift = kotlin.math.abs(next.positionMs - previous.positionMs)
        return drift > SEEK_JUMP_MS
    }

    private companion object {
        const val SEEK_JUMP_MS = 2_500L
        const val FIRST_STATE_GRACE_MS = 1_500L
    }
}

/** Queue window around [index]: 20 behind, the track, 150 ahead. */
fun <T> officialConnectQueueWindow(
    items: List<T>,
    index: Int,
    map: (T) -> OfficialConnectTrack,
): Queue? {
    if (items.isEmpty() || index !in items.indices) return null
    val start = (index - OfficialConnectProtocol.QUEUE_BEHIND).coerceAtLeast(0)
    val end = (index + OfficialConnectProtocol.QUEUE_AHEAD + 1).coerceAtMost(items.size)
    return Queue(
        tracks = items.subList(start, end).map(map),
        index = index - start,
    )
}
