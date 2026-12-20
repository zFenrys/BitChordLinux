/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop

import com.music.bitchord.data.connect.ConnectProtocol
import com.music.bitchord.data.connect.ConnectTrack
import com.music.bitchord.data.model.Song
import com.music.bitchord.desktop.connect.Control
import com.music.bitchord.desktop.connect.Hello
import com.music.bitchord.desktop.connect.OfficialConnectController
import com.music.bitchord.desktop.connect.OfficialConnectPlayerListener
import com.music.bitchord.desktop.connect.OfficialConnectRemoteSnapshot
import com.music.bitchord.desktop.connect.OfficialConnectRepeat
import com.music.bitchord.desktop.connect.OfficialConnectSpeaker
import com.music.bitchord.desktop.connect.Load
import com.music.bitchord.desktop.connect.OfficialConnectTrack
import com.music.bitchord.desktop.connect.Queue
import com.music.bitchord.desktop.connect.Release
import com.music.bitchord.desktop.connect.State
import com.music.bitchord.desktop.connect.officialLoadFrom
import com.music.bitchord.desktop.connect.officialConnectQueueWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext

/**
 * Block 3 player bridge for official Connect.
 *
 * Reuses the same two levels Cross Control already uses, with no second
 * player logic:
 *
 * - phone speaker -> [PhoneConnectController.remote], which the existing
 *   player, queue, mini-player, tray and media keys already mirror and
 *   control; [PhoneConnectController] routes those controls back here as
 *   official [Control] frames;
 * - desktop speaker -> [DesktopPlaybackService] state/queue/shuffle/repeat
 *   are published as official [State]/[Queue], and incoming [Control]
 *   frames are applied through the service (play/pause/next/previous/seek/
 *   volume/shuffle/repeat/jump), exactly like the Cross Control delegate
 *   in DesktopConnectHost.ServiceDelegate.
 *
 * Block 4 handoff: a [Load] from the phone (this computer selected as the
 * output there) loads that queue into [DesktopPlaybackService] and plays
 * it here, so the phone is only a remote and closing its app cannot stop
 * the music. A [Release] is the phone explicitly taking playback back:
 * local audio pauses and the phone becomes speaker again. A session drop
 * while the desktop is speaker changes nothing locally.
 */
internal object OfficialConnectPlayerBridge : OfficialConnectPlayerListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private var service: DesktopPlaybackService? = null
    private var publishJob: Job? = null
    private var lastSpeaker: OfficialConnectSpeaker = OfficialConnectSpeaker.NONE
    private var stash: LocalStash? = null
    private var conflictLogged: Boolean = false
    private var lastAdoptedUpcomingIds: List<String>? = null
    // Default-speaker policy, once per session: see shouldDefaultTakeOver.
    private var defaultTakeoverAttempted: Boolean = false
    private var explicitPhoneChoice: Boolean = false
    private var defaultTakeoverJob: Job? = null

    private fun resetDefaultSpeakerPolicy() {
        defaultTakeoverJob?.cancel()
        defaultTakeoverJob = null
        defaultTakeoverAttempted = false
        explicitPhoneChoice = false
    }
    // Wire-queue cache: the publish loop ticks every 250ms, but the queue
    // window only changes when the live queue object, track, or duration
    // does. Rebuilding 171 track frames per tick is pure waste.
    private var cachedLiveQueue: DesktopQueue? = null
    private var cachedWireQueue: Queue? = null
    private var cachedWireSongId: String? = null
    private var cachedWireDurationMs: Long = -1L

    private data class LocalStash(
        val queue: DesktopQueue,
        val selected: Song?,
    )

    fun attach(service: DesktopPlaybackService) {
        this.service = service
        PhoneConnectController.setOfficialControlHandler(OfficialConnectController::sendControl)
        OfficialConnectController.setPlayerListener(this)
        // So this computer appears as a selectable output on the phone
        // without first opening the Connect page.
        OfficialConnectController.ensureConnected()
        publishJob?.cancel()
        publishJob = scope.launch {
            OfficialConnectController.state
                .map { it.connectedPeerId }
                .distinctUntilChanged()
                .collect { peerId ->
                    if (peerId == null) return@collect
                    // Publish loop only while an official session exists.
                    // The session logic throttles position frames to 1s and
                    // suppresses everything while the phone is speaker.
                    while (isActive && OfficialConnectController.state.value.connectedPeerId == peerId) {
                        publishLocal()
                        delay(250L)
                    }
                }
        }
    }

    fun detach(service: DesktopPlaybackService) {
        if (this.service !== service) return
        publishJob?.cancel()
        publishJob = null
        OfficialConnectController.setPlayerListener(null)
        PhoneConnectController.setOfficialControlHandler(null)
        PhoneConnectController.clearOfficialRemote()
        DesktopConnectHost.setSuppressedByOfficial(false)
        restoreStash()
        resetDefaultSpeakerPolicy()
        lastSpeaker = OfficialConnectSpeaker.NONE
        lastAdoptedUpcomingIds = null
        conflictLogged = false
        this.service = null
    }

    override fun onOfficialSessionConnected(peer: Hello) {
        DesktopConnectHost.setSuppressedByOfficial(true)
        // New session: the default-speaker choice re-arms exactly once.
        resetDefaultSpeakerPolicy()
        scope.launch {
            DesktopTrackLog.log("connect: player bridge attached to ${peer.name}")
            publishLocal(force = true)
        }
    }

    override fun onOfficialSessionDisconnected(peer: Hello?) {
        DesktopConnectHost.setSuppressedByOfficial(false)
        resetDefaultSpeakerPolicy()
        scope.launch {
            PhoneConnectController.clearOfficialRemote()
            if (lastSpeaker == OfficialConnectSpeaker.DESKTOP) {
                // The phone was only the remote: closing its app or losing
                // the session must not stop the music playing here. The
                // loaded queue simply becomes an ordinary desktop queue.
                stash = null
                DesktopTrackLog.log(
                    "connect: session ended; this computer keeps playing " +
                        "(phone was only the remote)",
                )
            } else {
                restoreStash()
            }
            lastSpeaker = OfficialConnectSpeaker.NONE
            conflictLogged = false
            lastAdoptedUpcomingIds = null
            DesktopTrackLog.log("connect: player bridge detached${peer?.let { " from ${it.name}" } ?: ""}")
        }
    }

    override fun onOfficialRemote(snapshot: OfficialConnectRemoteSnapshot) {
        scope.launch { applyRemote(snapshot) }
    }

    override fun onOfficialControl(control: Control) {
        scope.launch { applyControl(control) }
    }

    override fun onOfficialLoad(load: Load) {
        scope.launch { applyLoad(load) }
    }

    override fun onOfficialRelease(release: Release) {
        scope.launch { applyRelease(release) }
    }

    /**
     * Phone selected this computer as output: it becomes the engine.
     * Reuses the same remote-queue loading Cross Control already uses, so
     * queue, position, repeat and shuffle land exactly like a local start.
     */
    private fun applyLoad(load: Load) {
        val service = service ?: return
        val cross = PhoneConnectController.remote.value
        if (cross.active && !cross.officialConnect) {
            DesktopTrackLog.log("connect: load ignored; Cross Control owns the player")
            return
        }
        if (DesktopListenTogether.state.value.controlsLocked) {
            DesktopTrackLog.log("connect: load ignored; Listen Together controls are locked")
            return
        }
        val tracks = load.tracks.filter { it.id.isNotBlank() }
        if (tracks.isEmpty()) {
            DesktopTrackLog.log("connect: load ignored; no playable tracks")
            return
        }
        // The phone selecting this computer as output while music is
        // already playing here is a controller attaching, not a handoff:
        // its Load carries a paused copy of the queue and applying it
        // stopped (and reloaded) the playing track. Keep playing and
        // publish the local state so the phone mirrors what is on.
        // A Load that is actually playing a different track is a real
        // handoff and still lands.
        val engineState = service.engine.state.value
        val loadTrackId = tracks.getOrNull(load.index.coerceIn(tracks.indices))?.id
        if (lastSpeaker != OfficialConnectSpeaker.PHONE && service.engine.playingOrStarting &&
            (!load.playing || loadTrackId == engineState.song?.videoId)
        ) {
            lastSpeaker = OfficialConnectSpeaker.DESKTOP
            defaultTakeoverAttempted = true
            explicitPhoneChoice = false
            DesktopTrackLog.log(
                "connect: phone attached as controller; desktop keeps playing " +
                    "'${engineState.song?.title}' uninterrupted",
            )
            scope.launch {
                delay(120L)
                publishLocal(force = true)
            }
            return
        }
        // Keep the desktop's own queue underneath: if the phone later
        // takes playback back and then disconnects, it is restored.
        // While the phone was speaker the stash already holds it.
        if (lastSpeaker != OfficialConnectSpeaker.PHONE) stashLocal()
        PhoneConnectController.clearOfficialRemote()
        lastSpeaker = OfficialConnectSpeaker.DESKTOP
        conflictLogged = false
        defaultTakeoverAttempted = true
        explicitPhoneChoice = false
        val index = load.index.coerceIn(tracks.indices)
        service.loadRemoteQueue(
            tracks = tracks.map { it.toConnectTrack() },
            index = index,
            positionMs = load.positionMs.coerceAtLeast(0L),
            play = load.playing,
            repeatMode = when (OfficialConnectRepeat.normalize(load.repeat)) {
                OfficialConnectRepeat.ALL -> ConnectProtocol.REPEAT_ALL
                OfficialConnectRepeat.ONE -> ConnectProtocol.REPEAT_ONE
                else -> ConnectProtocol.REPEAT_OFF
            },
        )
        // No shuffle toggle here: the handed-over queue order already
        // reflects the phone's shuffle, and toggling would reorder it.
        DesktopTrackLog.log(
            "connect: handoff loaded ${tracks.size} track(s), index=$index, " +
                "playing=${load.playing}; this computer is the speaker",
        )
        // Publish queue/state at once so the phone shows this computer as
        // the playing output instead of waiting for the next tick.
        scope.launch {
            delay(120L)
            publishLocal(force = true)
        }
    }

    /** Phone explicitly took playback back: stop being the speaker. */
    private fun applyRelease(release: Release) {
        val service = service ?: return
        // Explicit phone choice: respected until the next connection.
        explicitPhoneChoice = true
        defaultTakeoverJob?.cancel()
        defaultTakeoverJob = null
        lastSpeaker = OfficialConnectSpeaker.PHONE
        if (release.stop) {
            // Direct engine pause, because service.pause() would route to
            // the phone once its remote state is mirrored again.
            service.engine.pause()
        }
        DesktopTrackLog.log(
            "connect: release received (stop=${release.stop}); phone is speaker again",
        )
        // One inactive state clears this computer on the phone promptly.
        scope.launch {
            delay(120L)
            publishLocal(force = true)
        }
    }

    /**
     * Desktop output menu: play on the phone. Hands the current queue,
     * position, repeat and shuffle over with Load; the phone becomes
     * speaker and this computer its remote.
     */
    fun passToPhone(): Boolean {
        val service = service ?: return false
        val snapshot = OfficialConnectController.state.value
        if (!snapshot.connected) return false
        if (snapshot.speaker == OfficialConnectSpeaker.PHONE) return true
        val (state, queue) = localSnapshot(service)
        val load = officialLoadFrom(state, queue) ?: run {
            DesktopTrackLog.log("connect: cannot pass to phone; nothing portable is loaded")
            return false
        }
        // Pause first: publishing a still-playing local state after the
        // handoff would claim the speaker role straight back.
        service.engine.pause()
        stashLocal()
        val sent = OfficialConnectController.sendLoad(load)
        if (sent) {
            explicitPhoneChoice = true
            defaultTakeoverJob?.cancel()
            defaultTakeoverJob = null
            lastSpeaker = OfficialConnectSpeaker.PHONE
            DesktopTrackLog.log("connect: playback handed to ${snapshot.connectedPeerName ?: "phone"}")
        }
        return sent
    }

    /**
     * Desktop output menu: play here. Takes playback back from the phone
     * at its current place (Release, then load locally), so closing the
     * phone app afterwards cannot stop the music.
     */
    fun takeBackHere(): Boolean {
        val service = service ?: return false
        val snapshot = OfficialConnectController.state.value
        if (!snapshot.connected) return false
        if (snapshot.speaker == OfficialConnectSpeaker.DESKTOP) return true
        val remote = snapshot.remote
        val remoteState = remote.state
        val load = if (remoteState != null) {
            val estimated = if (remoteState.playing && !remoteState.buffering &&
                remote.stateReceivedAtMs > 0L
            ) {
                val elapsed = (System.currentTimeMillis() - remote.stateReceivedAtMs)
                    .coerceAtLeast(0L)
                val at = remoteState.positionMs + (elapsed * remoteState.rate).toLong()
                if (remoteState.durationMs > 0L) at.coerceAtMost(remoteState.durationMs) else at
            } else {
                remoteState.positionMs
            }
            officialLoadFrom(remoteState.copy(positionMs = estimated), remote.queue)
        } else {
            null
        }
        if (!OfficialConnectController.sendRelease()) return false
        PhoneConnectController.clearOfficialRemote()
        lastSpeaker = OfficialConnectSpeaker.DESKTOP
        if (load != null) {
            applyLoad(load)
        } else {
            restoreStash()
            service.play()
            scope.launch {
                delay(120L)
                publishLocal(force = true)
            }
        }
        defaultTakeoverAttempted = true
        explicitPhoneChoice = false
        DesktopTrackLog.log("connect: playback taken back to this computer")
        return true
    }

    /**
     * A brand-new queue picked on the desktop while the phone is speaker
     * plays on the phone: that is a Load, not a jump inside its queue.
     */
    fun loadQueueOnPhone(
        tracks: List<ConnectTrack>,
        index: Int,
        positionMs: Long,
        play: Boolean,
    ): Boolean {
        if (!OfficialConnectController.state.value.connected) return false
        val officialTracks = tracks.map {
            OfficialConnectTrack(
                id = it.videoId,
                title = it.title,
                artist = it.artist,
                album = it.albumName,
                durationMs = it.durationMs,
                thumbnail = it.thumbnailUrl,
                video = it.isVideo,
            )
        }
        val load = Load(
            tracks = officialTracks,
            index = index,
            positionMs = positionMs.coerceAtLeast(0L),
            playing = play,
            repeat = when (service?.repeatState?.value?.uppercase()) {
                "ALL" -> OfficialConnectRepeat.ALL
                "ONE" -> OfficialConnectRepeat.ONE
                else -> OfficialConnectRepeat.OFF
            },
            shuffle = service?.shuffleState?.value ?: false,
        )
        val sent = OfficialConnectController.sendLoad(load)
        if (sent) {
            explicitPhoneChoice = true
            defaultTakeoverJob?.cancel()
            defaultTakeoverJob = null
        }
        return sent
    }

    private fun applyRemote(snapshot: OfficialConnectRemoteSnapshot) {
        val previousSpeaker = lastSpeaker
        lastSpeaker = snapshot.speaker
        val state = snapshot.state

        if (snapshot.speaker == OfficialConnectSpeaker.DESKTOP) {
            // Desktop is speaker, phone is remote: a Queue from the phone
            // is an edit to what plays next (shuffle, queue changes made
            // there). Adopt the upcoming part; identical queues are a
            // no-op in withPartyUpcoming, so the two never ping-pong.
            val queue = snapshot.queue
            val currentId = service?.engine?.state?.value?.song?.videoId
            if (queue != null && currentId != null &&
                queue.tracks.getOrNull(queue.index)?.id == currentId
            ) {
                val upcomingIds = queue.tracks.drop(queue.index + 1).map { it.id }
                if (upcomingIds != lastAdoptedUpcomingIds) {
                    lastAdoptedUpcomingIds = upcomingIds
                    service?.updateRemoteUpcoming(
                        queue.tracks.drop(queue.index + 1).map { it.toConnectTrack() },
                    )
                }
            }
            if (previousSpeaker == OfficialConnectSpeaker.PHONE) {
                PhoneConnectController.clearOfficialRemote()
                restoreStash()
                DesktopTrackLog.log("connect: phone is no longer speaker; desktop player restored")
            }
            return
        }

        if (snapshot.speaker != OfficialConnectSpeaker.PHONE || state?.active != true || state.track == null) {
            if (previousSpeaker == OfficialConnectSpeaker.PHONE) {
                PhoneConnectController.clearOfficialRemote()
                restoreStash()
                DesktopTrackLog.log("connect: phone is no longer speaker; desktop player restored")
            }
            return
        }

        val cross = PhoneConnectController.remote.value
        if (cross.active && !cross.officialConnect) {
            if (!conflictLogged) {
                conflictLogged = true
                DesktopTrackLog.log(
                    "connect: official phone is speaker but Cross Control already owns the player; " +
                        "official mirror suppressed until Cross Control disconnects",
                )
            }
            return
        }
        conflictLogged = false

        if (previousSpeaker != OfficialConnectSpeaker.PHONE) {
            // Never two speakers: pause local audio before mirroring the
            // phone. Direct engine pause, because service.pause() would
            // route to the phone once the remote state is active.
            service?.engine?.pause()
            stashLocal()
            DesktopTrackLog.log("connect: phone is speaker; local playback paused, desktop is remote")
        }

        val queue = snapshot.queue
        val applied = PhoneConnectController.applyOfficialRemote(
            PhoneRemotePlaybackState(
                active = true,
                deviceId = snapshot.peerId,
                deviceName = snapshot.peerName,
                track = state.track.toConnectTrack(),
                queue = queue?.tracks.orEmpty().map { it.toConnectTrack() },
                queueIndex = queue?.index ?: -1,
                isPlaying = state.playing,
                isLoading = state.buffering,
                buffering = state.buffering,
                positionMs = state.positionMs,
                anchorMs = snapshot.stateReceivedAtMs,
                durationMs = state.durationMs,
                volume = state.volume,
                repeatMode = when (OfficialConnectRepeat.normalize(state.repeat)) {
                    OfficialConnectRepeat.ALL -> ConnectProtocol.REPEAT_ALL
                    OfficialConnectRepeat.ONE -> ConnectProtocol.REPEAT_ONE
                    else -> ConnectProtocol.REPEAT_OFF
                },
                shuffle = state.shuffle,
                officialConnect = true,
                playbackRate = state.rate,
            ),
        )
        if (!applied && !conflictLogged) {
            conflictLogged = true
            DesktopTrackLog.log("connect: official mirror suppressed; another remote owns the player")
        }
        if (applied) maybeScheduleDefaultTakeover()
    }

    /**
     * This computer is the speaker by default: once per session, shortly
     * after the phone first shows as speaker with a track (the short wait
     * lets its queue arrive), take playback here at the same place. The
     * phone stays a remote: changing track there controls this computer.
     * An explicit Play on phone / Release cancels and is respected until
     * the next connection; later state frames never re-arm this.
     */
    private fun maybeScheduleDefaultTakeover() {
        val snapshot = OfficialConnectController.state.value
        if (!shouldDefaultTakeOver(
                playHereByDefault = snapshot.playHereByDefault,
                alreadyAttempted = defaultTakeoverAttempted,
                explicitPhoneChoice = explicitPhoneChoice,
                phoneIsSpeaker = snapshot.remote.phoneIsSpeaker,
                hasTrack = snapshot.remote.state?.track != null,
            )
        ) return
        if (defaultTakeoverJob?.isActive == true) return
        defaultTakeoverJob = scope.launch {
            delay(800L)
            defaultTakeoverJob = null
            val current = OfficialConnectController.state.value
            if (!shouldDefaultTakeOver(
                    playHereByDefault = current.playHereByDefault,
                    alreadyAttempted = defaultTakeoverAttempted,
                    explicitPhoneChoice = explicitPhoneChoice,
                    phoneIsSpeaker = current.remote.phoneIsSpeaker,
                    hasTrack = current.remote.state?.track != null,
                )
            ) return@launch
            defaultTakeoverAttempted = true
            DesktopTrackLog.log(
                "connect: phone is speaker; taking playback to this computer by default",
            )
            val ok = takeBackHere()
            DesktopTrackLog.log(
                if (ok) "connect: default takeover succeeded speaker=DESKTOP"
                else "connect: default takeover failed; phone remains speaker this session",
            )
        }
    }

    private fun applyControl(control: Control) {
        val service = service ?: return
        val cross = PhoneConnectController.remote.value
        if (cross.active && !cross.officialConnect) {
            DesktopTrackLog.log("connect: control ${control.action} ignored; Cross Control owns the player")
            return
        }
        if (DesktopListenTogether.state.value.controlsLocked) {
            DesktopTrackLog.log("connect: control ${control.action} ignored; Listen Together controls are locked")
            return
        }
        when (control.action) {
            "play" -> service.play()
            "pause", "stop" -> service.pause()
            "seek" -> control.positionMs?.let { service.seek(it.coerceAtLeast(0L)) }
            "next" -> service.next()
            "previous" -> service.previous()
            "jump" -> control.id?.takeIf { it.isNotBlank() }?.let { id ->
                service.jumpToRemote(id, control.index, positionMs = 0L, play = true)
            }
            "volume" -> control.volume?.let { service.volume(it.coerceIn(0f, 1f).toDouble(), fromRemote = true) }
            "repeat" -> service.loopStatus(
                when (OfficialConnectRepeat.normalize(control.repeat)) {
                    OfficialConnectRepeat.ALL -> "Playlist"
                    OfficialConnectRepeat.ONE -> "Track"
                    else -> "None"
                },
                fromRemote = true,
            )
            "shuffle" -> control.shuffle?.let { service.shuffle(it, fromRemote = true) }
            "autoplay" -> DesktopTrackLog.log("connect: autoplay control ignored for now")
            else -> DesktopTrackLog.log("connect: unknown control ${control.action} ignored")
        }
        // Confirm the new state promptly instead of waiting for the tick.
        scope.launch {
            delay(120L)
            publishLocal(force = true)
        }
    }

    private suspend fun publishLocal(force: Boolean = false) {
        val service = service ?: return
        val snapshot = withContext(Dispatchers.Swing) { localSnapshot(service) }
        OfficialConnectController.publishLocal(snapshot.first, snapshot.second, force = force)
    }

    private fun localSnapshot(service: DesktopPlaybackService): Pair<State, Queue?> {
        val engineState = service.engine.state.value
        val queue = service.liveQueue.value
        val song = engineState.song
        val positionMs = if (engineState.isPlaying && !engineState.isLoading && !engineState.awaitingAudio &&
            engineState.positionSampledAtNanos > 0L
        ) {
            val elapsed = ((System.nanoTime() - engineState.positionSampledAtNanos) / 1_000_000L)
                .coerceAtLeast(0L)
            val estimated = engineState.positionMs + elapsed
            if (engineState.durationMs > 0L) estimated.coerceAtMost(engineState.durationMs) else estimated
        } else {
            engineState.positionMs.coerceAtLeast(0L)
        }
        val durationMs = engineState.durationMs.takeIf { it > 0L }
            ?: song?.let { parseDurationTextMs(it.durationText) }
            ?: 0L
        val state = State(
            active = song != null,
            playing = service.engine.playingOrStarting,
            buffering = engineState.isLoading || (engineState.isPlaying && engineState.awaitingAudio),
            ended = song != null && !engineState.isPlaying && durationMs > 0L &&
                positionMs >= durationMs - 500L && !queue.hasNext,
            track = song?.toOfficialTrack(durationMs),
            positionMs = positionMs,
            durationMs = durationMs,
            volume = DesktopPlayerHost.volumeLevel.value.coerceIn(0f, 1f),
            repeat = when (service.repeatState.value.uppercase()) {
                "ALL" -> OfficialConnectRepeat.ALL
                "ONE" -> OfficialConnectRepeat.ONE
                else -> OfficialConnectRepeat.OFF
            },
            shuffle = service.shuffleState.value,
            rate = service.rateState.value.takeIf { it.isFinite() && it > 0f } ?: 1f,
        )
        val wireQueue = if (queue === cachedLiveQueue &&
            song?.videoId == cachedWireSongId &&
            durationMs == cachedWireDurationMs
        ) {
            cachedWireQueue
        } else {
            val playable = queue.songs.withIndex()
                .filter { (_, item) -> item.localPath == null && item.localUri == null }
            val mappedIndex = playable.indexOfFirst { it.index == queue.index }
            val built = if (mappedIndex >= 0) {
                officialConnectQueueWindow(playable.map { it.value }, mappedIndex) { item ->
                    item.toOfficialTrack(
                        if (item.videoId == song?.videoId) durationMs else parseDurationTextMs(item.durationText) ?: 0L,
                    )
                }
            } else {
                null
            }
            cachedLiveQueue = queue
            cachedWireQueue = built
            cachedWireSongId = song?.videoId
            cachedWireDurationMs = durationMs
            built
        }
        return state to wireQueue
    }

    private fun stashLocal() {
        val service = service ?: return
        if (stash != null) return
        stash = LocalStash(queue = service.liveQueue.value, selected = service.selectedSong.value)
    }

    private fun restoreStash() {
        val service = service ?: return
        val saved = stash ?: return
        stash = null
        service.liveQueue.value = saved.queue
        service.selectedSong.value = saved.selected ?: saved.queue.current
    }
}

private fun Song.toOfficialTrack(durationMs: Long = 0L): OfficialConnectTrack = OfficialConnectTrack(
    id = videoId,
    title = title,
    artist = artist,
    artistId = artistId,
    album = albumName,
    albumId = albumId,
    durationMs = durationMs.takeIf { it > 0L } ?: parseDurationTextMs(durationText),
    thumbnail = thumbnailUrl,
    explicit = isExplicit ?: false,
    video = isVideo,
)

private fun OfficialConnectTrack.toConnectTrack(): ConnectTrack = ConnectTrack(
    videoId = id,
    title = title,
    artist = artist,
    albumName = album,
    thumbnailUrl = thumbnail,
    durationMs = durationMs,
    isVideo = video,
).sanitized()
