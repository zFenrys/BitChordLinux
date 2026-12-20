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

/** A YouTube video id: the only kind of track the desktop can play (official `isPortable`). */
fun isPortableOfficialTrackId(id: String): Boolean =
    id.length == 11 && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

/**
 * A Load the desktop can actually take: non-portable tracks (local files,
 * addon-only) are dropped and the index follows the playing track. Null
 * when the playing track itself cannot travel — the caller answers
 * `unplayable` and the session carries on, as the official phone expects
 * (PcSpeaker.onError stops the speaker and resumes on the phone).
 */
fun sanitizeOfficialLoad(load: Load): Load? {
    if (load.tracks.isEmpty() || load.index !in load.tracks.indices) return null
    if (!isPortableOfficialTrackId(load.tracks[load.index].id)) return null
    // Bound the work a peer can make us do: keep only the protocol window
    // around the playing track (20 behind, 150 ahead), however large the
    // Load claims to be.
    val start = (load.index - OfficialConnectProtocol.QUEUE_BEHIND).coerceAtLeast(0)
    val end = (load.index + OfficialConnectProtocol.QUEUE_AHEAD + 1).coerceAtMost(load.tracks.size)
    val kept = load.tracks.subList(start, end).withIndex()
        .filter { isPortableOfficialTrackId(it.value.id) }
        .map { (start + it.index) to it.value }
    val index = kept.indexOfFirst { it.first == load.index }
    if (index < 0) return null
    return load.copy(
        tracks = kept.map { it.second },
        index = index,
        positionMs = load.positionMs.coerceAtLeast(0L),
        repeat = OfficialConnectRepeat.normalize(load.repeat),
    )
}

/** The Load that hands [state]/[queue] to the other device, or null if nothing portable is loaded. */
fun officialLoadFrom(state: State?, queue: Queue?): Load? {
    val track = state?.track ?: return null
    if (!isPortableOfficialTrackId(track.id)) return null
    val tracks = queue?.tracks?.takeIf { it.isNotEmpty() } ?: listOf(track)
    val index = queue?.index?.takeIf { it in tracks.indices && tracks[it].id == track.id }
        ?: tracks.indexOfFirst { it.id == track.id }.takeIf { it >= 0 }
        ?: return null
    return sanitizeOfficialLoad(
        Load(
            tracks = tracks,
            index = index,
            positionMs = state.positionMs.coerceAtLeast(0L),
            playing = state.playing,
            repeat = OfficialConnectRepeat.normalize(state.repeat),
            shuffle = state.shuffle,
        ),
    )
}

/**
 * Pure speaker/throttle/loop-suppression rules for Blocks 3-4.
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
 * Block 4 adds explicit handoff ownership on top of the state-derived
 * speaker: a [Load] from the phone means "play this here", so the desktop
 * is the speaker (the engine) and the phone only its remote, even though
 * the phone's last published state still says it was playing. A [Release]
 * is the opposite explicit choice: the phone took the music back, and the
 * desktop must not force itself back in. Ownership only ends when the
 * other side unambiguously takes over again (the phone publishes a new
 * playing state after a [Load], or local playback starts after a
 * [Release]) or the session ends. Ending the session never stops local
 * playback: ownership is session state, not a playback command.
 *
 * Position-only local updates are throttled to one frame per second
 * (see [OfficialConnectIdlePolicy]); every meaningful change (track,
 * play/pause, seek, volume, repeat, shuffle, buffering, ended, queue)
 * is published immediately. Float jitter and same-track metadata
 * refreshes do not count as meaningful, so the 250ms publish loop in
 * the bridge cannot turn into four wire frames per second.
 */
class OfficialConnectSessionLogic(
    private val positionPublishIntervalMs: Long = OfficialConnectIdlePolicy.POSITION_PUBLISH_INTERVAL_MS,
) {
    private var peerId: String? = null
    private var peerName: String? = null
    private var remoteState: State? = null
    private var remoteQueue: Queue? = null
    private var remoteStateAtMs: Long = 0L
    private var localState: State? = null
    private var speaker: OfficialConnectSpeaker = OfficialConnectSpeaker.NONE

    /** Explicit handoff ownership from [Load]/[Release]; see class doc. */
    private var explicitSpeaker: OfficialConnectSpeaker? = null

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
        explicitSpeaker = null
        speaker = chooseSpeaker()
        return snapshot
    }

    /**
     * Session ended (phone app closed, network drop, manual disconnect).
     * This only forgets session ownership; it is never a reason to stop
     * local playback, which keeps playing as an ordinary desktop queue.
     */
    fun onDisconnected(): OfficialConnectRemoteSnapshot {
        peerId = null
        peerName = null
        remoteState = null
        remoteQueue = null
        remoteStateAtMs = 0L
        speaker = OfficialConnectSpeaker.NONE
        explicitSpeaker = null
        lastPublishedState = null
        lastPublishedQueue = null
        inactivePublishedForPhoneSpeaker = false
        return snapshot
    }

    /**
     * The phone handed playback over: the desktop becomes the speaker and
     * the phone its remote. The phone's previously published state is
     * superseded by the handoff, so it is dropped instead of competing
     * with the queue the desktop is about to play; publishing restarts
     * from scratch so the phone promptly shows this computer as the
     * playing output.
     */
    fun onLoad(load: Load): OfficialConnectRemoteSnapshot {
        explicitSpeaker = OfficialConnectSpeaker.DESKTOP
        remoteState = null
        remoteStateAtMs = 0L
        val window = load.tracks.take(OfficialConnectProtocol.QUEUE_BEHIND + 1 + OfficialConnectProtocol.QUEUE_AHEAD)
        remoteQueue = Queue(
            tracks = window,
            index = if (window.isEmpty()) 0 else load.index.coerceIn(window.indices),
        )
        inactivePublishedForPhoneSpeaker = false
        lastPublishedState = null
        lastPublishedQueue = null
        lastPublishedAtMs = Long.MIN_VALUE / 2
        speaker = OfficialConnectSpeaker.DESKTOP
        return snapshot
    }

    /**
     * The phone explicitly took the music back. That choice is respected:
     * the desktop stops being the speaker and publishes one inactive state
     * to clear itself on the phone, then stays quiet until local playback
     * is started on the desktop itself or a new [Load] arrives.
     */
    fun onRelease(): OfficialConnectRemoteSnapshot {
        explicitSpeaker = OfficialConnectSpeaker.PHONE
        inactivePublishedForPhoneSpeaker = false
        speaker = OfficialConnectSpeaker.PHONE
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
        if (explicitSpeaker == OfficialConnectSpeaker.DESKTOP &&
            remoteState?.active == true && remoteState?.playing == true
        ) {
            // A playing state published after a Load is the phone taking
            // playback back without a Release; never two speakers.
            explicitSpeaker = null
        }
        speaker = chooseSpeaker()
        if (speaker != OfficialConnectSpeaker.PHONE) {
            inactivePublishedForPhoneSpeaker = false
        }
        return snapshot
    }

    fun onRemoteQueue(queue: Queue): OfficialConnectRemoteSnapshot {
        val window = queue.tracks.take(OfficialConnectProtocol.QUEUE_BEHIND + 1 + OfficialConnectProtocol.QUEUE_AHEAD)
        remoteQueue = queue.copy(
            tracks = window,
            index = if (window.isEmpty()) 0 else queue.index.coerceIn(window.indices),
        )
        return snapshot
    }

    fun onPeerRenamed(name: String): OfficialConnectRemoteSnapshot {
        if (name.isNotBlank()) peerName = name
        return snapshot
    }

    /** The desktop handed playback to the phone: the phone is speaker now. */
    fun onLoadSent(): OfficialConnectRemoteSnapshot {
        explicitSpeaker = OfficialConnectSpeaker.PHONE
        speaker = OfficialConnectSpeaker.PHONE
        inactivePublishedForPhoneSpeaker = false
        lastPublishedState = null
        lastPublishedQueue = null
        return snapshot
    }

    /** The desktop took the music back (Release sent): it is speaker again. */
    fun onReleaseSent(): OfficialConnectRemoteSnapshot {
        explicitSpeaker = OfficialConnectSpeaker.DESKTOP
        speaker = OfficialConnectSpeaker.DESKTOP
        inactivePublishedForPhoneSpeaker = false
        lastPublishedState = null
        lastPublishedQueue = null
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
        if (explicitSpeaker == OfficialConnectSpeaker.PHONE &&
            normalized.active && normalized.playing
        ) {
            // Playback started on the desktop itself after a Release:
            // that is a new local choice, not the desktop forcing itself
            // back in against the phone's selection.
            explicitSpeaker = null
        }
        speaker = chooseSpeaker()

        // On connect the phone's first State is already on its way. A
        // paused desktop track must not claim speaker before it arrives;
        // a playing desktop track is unambiguous and publishes at once.
        // After an explicit handoff (Load or Release) ownership is already
        // decided, so a paused loaded queue, or the one inactive frame
        // clearing the desktop after a Release, publishes at once too.
        if (explicitSpeaker == null &&
            remoteState == null && !normalized.playing && nowMs - connectedAtMs < FIRST_STATE_GRACE_MS
        ) {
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
            OfficialConnectIdlePolicy.isMeaningfulStateChange(
                lastPublishedState!!,
                normalized,
                nowMs - lastPublishedAtMs,
            )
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
        explicitSpeaker?.let { return it }
        val remote = remoteState
        val local = localState
        return when {
            // Explicit handoff ownership wins over stale states: after a
            // Load the phone is the remote even if its last state said
            // playing; after a Release the phone is speaker even if the
            // desktop still holds the handed-back queue paused.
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

    private companion object {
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
