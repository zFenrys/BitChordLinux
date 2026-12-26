package com.music.bitchord.desktop

import com.music.bitchord.ui.cursor.TextButton
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.geometry.Size
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.ui.player.MusicVideoQualityUi
import com.music.bitchord.ui.LocalDesktopPresentationVisible
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** The view never owns this decoder; only the currently playing video and quality do. */
internal interface DesktopVideoDecoder {
    val frameTimeMs: Long
    fun setOutputMaxEdge(maxEdge: Int) {}
    fun open(stream: InnerTubeXResolver.VideoStream)
    fun seekTo(millis: Long): Boolean
    fun nextFrame(accept: (Long) -> Boolean = { true }): VideoFrame?
    fun close()
}

internal data class MusicVideoPresentation(val id: String, val size: Size, val sequence: Long)

internal data class MusicVideoResources(
    val sessions: Int,
    val decoders: Int,
    val surfaces: Int,
    val handoffs: Int,
    val publishedFrames: Int,
    val publishedBytes: Long,
)

internal class VideoResolveTimeoutException(message: String) : Exception(message)

/** A visible video surface with no frame and no failure ends here, never black forever. */
internal const val VIDEO_SURFACE_TIMEOUT_MS = 30_000L

/** One audio-clocked decoder shared by the currently visible surfaces. */
internal class DesktopVideoSession(
    private val scope: CoroutineScope,
    val clock: StateFlow<DesktopPlaybackState>,
    private val speed: () -> Float,
    private val resolve: suspend (String, Int) -> InnerTubeXResolver.VideoStream?,
    private val decoderFactory: (Job?) -> DesktopVideoDecoder,
    private val onError: (Exception) -> Unit = {},
    private val enabled: StateFlow<Boolean> = MutableStateFlow(true),
    private val resolveTimeoutMs: Long = VIDEO_RESOLVE_TIMEOUT_MS,
    private val firstFrameTimeoutMs: Long = FIRST_FRAME_TIMEOUT_MS,
) : AutoCloseable {
    private val users = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val fullUsers = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val liveSurfaces = MutableStateFlow<Set<String>>(emptySet())
    private val compactOnly = MutableStateFlow<Set<String>>(emptySet())
    private val pendingRelease = mutableMapOf<String, Job>()
    private val compactPending = mutableMapOf<String, Job>()
    private var closed = false
    private val retries = MutableStateFlow(0)
    val held = MutableStateFlow<Int?>(null)
    val quality = MutableStateFlow(MusicVideoQualityUi())
    val aspect = MutableStateFlow(16f / 9f)
    private val latestFrame = MutableStateFlow<Pair<String, VideoFrame>?>(null)
    internal val frame = latestFrame.asStateFlow()
    private val mutablePresentation = MutableStateFlow<MusicVideoPresentation?>(null)
    val presentation = mutablePresentation.asStateFlow()
    private var sequence = 0L
    private var activeSession = false
    private var activeDecoder = false
    private var awaitingDraw = false
    private val drawSignal = Channel<Unit>(Channel.CONFLATED)
    val failed = MutableStateFlow(false)
    val failureMessage = MutableStateFlow<String?>(null)

    private data class SessionRequest(val id: String?, val held: Int?, val retry: Int, val compact: Boolean)

    @Synchronized fun attach(id: String, compact: Boolean = false) {
        if (closed) return
        pendingRelease.remove(id)?.cancel()
        compactPending.remove(id)?.cancel()
        users.value = users.value + (id to ((users.value[id] ?: 0) + 1))
        if (!compact) {
            fullUsers.value = fullUsers.value + (id to ((fullUsers.value[id] ?: 0) + 1))
            compactOnly.value = compactOnly.value - id
        } else if ((fullUsers.value[id] ?: 0) == 0) {
            compactOnly.value = compactOnly.value + id
        }
        liveSurfaces.value = liveSurfaces.value + id
    }

    @Synchronized fun detach(id: String, compact: Boolean = false) {
        val count = (users.value[id] ?: return) - 1
        users.value = if (count > 0) users.value + (id to count) else users.value - id
        if (!compact) {
            val fullCount = ((fullUsers.value[id] ?: 0) - 1).coerceAtLeast(0)
            fullUsers.value = if (fullCount > 0) fullUsers.value + (id to fullCount) else fullUsers.value - id
            if (fullCount == 0 && count > 0) {
                val downgrade = scope.launch(start = CoroutineStart.LAZY) {
                    delay(SURFACE_HANDOFF_MS)
                    applyCompactDowngrade(id, currentCoroutineContext().job)
                }
                compactPending[id] = downgrade
                downgrade.start()
            }
        }
        if (count == 0) {
            compactPending.remove(id)?.cancel()
            val release = scope.launch(start = CoroutineStart.LAZY) {
                delay(SURFACE_HANDOFF_MS)
                expireSurface(id, currentCoroutineContext().job)
            }
            pendingRelease[id] = release
            release.start()
        }
    }

    @Synchronized private fun applyCompactDowngrade(id: String, downgrade: Job) {
        if (compactPending[id] !== downgrade) return
        compactPending.remove(id)
        if ((fullUsers.value[id] ?: 0) == 0 && (users.value[id] ?: 0) > 0) {
            compactOnly.value = compactOnly.value + id
        }
    }

    @Synchronized private fun expireSurface(id: String, release: Job) {
        if (pendingRelease[id] !== release) return
        pendingRelease.remove(id)
        compactPending.remove(id)?.cancel()
        fullUsers.value = fullUsers.value - id
        compactOnly.value = compactOnly.value - id
        liveSurfaces.value = liveSurfaces.value - id
        if (latestFrame.value?.first == id) clearFrame()
    }

    fun retry() { retries.value++ }

    @Synchronized
    private fun publish(id: String, next: VideoFrame, owner: Job, seek: Int): Boolean {
        val audio = clock.value
        if (closed || !owner.isActive || users.value[id] == null || audio.song?.videoId != id ||
            audio.awaitingAudio || audio.seeks != seek) return false
        val old = latestFrame.value
        latestFrame.value = id to next
        drawSignal.tryReceive()
        awaitingDraw = true
        mutablePresentation.value = MusicVideoPresentation(id, next.intrinsicSize, ++sequence)
        old?.second?.close()
        return true
    }

    @Synchronized
    private fun clearFrame() {
        val old = latestFrame.value
        latestFrame.value = null
        awaitingDraw = false
        drawSignal.trySend(Unit)
        mutablePresentation.value = null
        old?.second?.close()
    }

    @Synchronized
    fun withFrame(id: String, draw: (VideoFrame) -> Unit) {
        if (users.value[id] == null) return
        val current = latestFrame.value?.takeIf { it.first == id }?.second ?: return
        draw(current)
        if (awaitingDraw) {
            awaitingDraw = false
            drawSignal.trySend(Unit)
        }
    }

    @Synchronized
    fun resources(): MusicVideoResources {
        val current = latestFrame.value?.second
        return MusicVideoResources(
            if (activeSession) 1 else 0, if (activeDecoder) 1 else 0,
            users.value.values.sum(), pendingRelease.size, if (current == null) 0 else 1,
            current?.let { it.width.toLong() * it.height * 4 } ?: 0L,
        )
    }

    @Synchronized
    private fun setActive(session: Boolean, decoder: Boolean) {
        activeSession = session
        activeDecoder = decoder
    }

    @Synchronized
    private fun recordingBehind(id: String): Boolean =
        awaitingDraw && (users.value[id] ?: 0) > 0

    private val job = scope.launch {
        val media = clock.combine(enabled) { audio, beta ->
            val ended = !audio.isPlaying && audio.durationMs > 0 && audio.positionMs >= audio.durationMs
            audio.song?.takeIf { beta && it.isVideo && !ended }?.videoId
        }.distinctUntilChanged()
        val visibleMedia = media.combine(liveSurfaces) { id, active -> id?.takeIf { it in active } }
            .distinctUntilChanged()
        val activeCompact = visibleMedia.combine(compactOnly) { id, compactSet ->
            id != null && id in compactSet
        }.distinctUntilChanged()
        combine(visibleMedia, held, retries, activeCompact) { id, height, retry, isCompact ->
            SessionRequest(id, height, retry, isCompact)
        }
            .distinctUntilChanged()
            .collectLatest { (id, height, _, isCompact) ->
                if (id == null || latestFrame.value?.first != id) clearFrame()
                failed.value = false
                failureMessage.value = null
                quality.value = MusicVideoQualityUi(held = height)
                if (id == null) return@collectLatest
                val worker = currentCoroutineContext().job
                // Black-screen guarantee: from here the request must end in
                // a presented frame or a visible failure with Retry. Every
                // wait below (clock mismatch, awaiting audio, a decoder
                // discarding frames short of the playhead, a surface that
                // never draws) is checked against this deadline instead of
                // spinning on a black panel forever.
                val firstFrameDeadlineNanos =
                    System.nanoTime() + firstFrameTimeoutMs * 1_000_000L
                fun checkFirstFrameDeadline(produced: Boolean) {
                    if (!produced && System.nanoTime() >= firstFrameDeadlineNanos) {
                        throw VideoResolveTimeoutException(
                            "Video produced no picture within ${firstFrameTimeoutMs / 1000}s — " +
                                "YouTube refused it or the stream never arrived. Audio keeps playing.",
                        )
                    }
                }
                setActive(session = true, decoder = false)
                var decoderToClose: DesktopVideoDecoder? = null
                try {
                    // No quality held means full resolution, never a silent
                    // 1080 cap: the listener chooses a ceiling in the quality
                    // picker or gets the best rendition YouTube offers. The
                    // compact mini-player surface is the one exception, and
                    // only for its own small picture.
                    val targetHeight = if (isCompact) {
                        minOf(height ?: FULL_MAX_HEIGHT, COMPACT_MAX_HEIGHT)
                    } else {
                        height ?: FULL_MAX_HEIGHT
                    }
                    val stream = try {
                        withTimeout(resolveTimeoutMs) { resolve(DesktopPictureLinks.pictureId(id), targetHeight) }
                    } catch (timeout: TimeoutCancellationException) {
                        if (!currentCoroutineContext().isActive) throw timeout
                        throw VideoResolveTimeoutException(
                            "Video timed out after ${resolveTimeoutMs / 1000}s — YouTube refused or did not answer. Audio keeps playing.",
                        )
                    } ?: error("Video unavailable — YouTube refused it. Audio keeps playing.")
                    ensureActive()
                    val decoder = decoderFactory(worker).also { decoderToClose = it }
                    decoder.setOutputMaxEdge(if (isCompact) COMPACT_OUTPUT_MAX_EDGE else FULL_OUTPUT_MAX_EDGE)
                    decoder.open(stream)
                    setActive(session = true, decoder = true)
                    ensureActive()
                    aspect.value = stream.aspect.takeIf { it > 0 } ?: 16f / 9f
                    quality.value = MusicVideoQualityUi(stream.heights, height, stream.height)
                    var lastSeek = -1
                    var lastTargetMs: Long? = null
                    var nextCompactPtsMs = 0L
                    var producedFrame = false
                    while (currentCoroutineContext().isActive) {
                        checkFirstFrameDeadline(producedFrame)
                        val audio = clock.value
                        if (audio.song?.videoId != id || audio.awaitingAudio) { delay(30); continue }
                        if (users.value[id] == null) {
                            users.first { (it[id] ?: 0) > 0 }
                            continue
                        }
                        if (!audio.isPlaying && producedFrame && lastSeek == audio.seeks) {
                            clock.first { it.isPlaying || it.seeks != lastSeek }
                            continue
                        }
                        val target = videoClockPosition(audio, speed())
                        // Compare successive audio clock samples, not video frame PTS:
                        // FFmpeg may seek to an earlier keyframe and otherwise seek forever.
                        val oldTarget = lastTargetMs
                        val jumped = oldTarget != null &&
                            (target < oldTarget - 750 || target > oldTarget + 2_000)
                        lastTargetMs = target
                        // Until a surface records the current image, keep that image in the single slot.
                        // Seeks still replace it immediately and discard any stale output.
                        if (lastSeek == audio.seeks && !jumped && recordingBehind(id) && audio.isPlaying) {
                            withTimeoutOrNull(30) { drawSignal.receive() }
                            continue
                        }
                        if (lastSeek != audio.seeks || jumped) {
                            check(decoder.seekTo(target)) { "Video seek failed" }
                            lastSeek = audio.seeks
                            nextCompactPtsMs = 0L
                        }
                        val context = currentCoroutineContext()
                        val next = decoder.nextFrame { pts ->
                            context.ensureActive()
                            // A decoder discarding frame after frame short of
                            // the playhead is still bounded by the deadline.
                            checkFirstFrameDeadline(producedFrame)
                            pts + 100 >= target && (!isCompact || pts >= nextCompactPtsMs)
                        }
                        if (next == null) {
                            check(producedFrame) { "Video has no decodable frames" }
                            delay(60)
                            continue
                        }
                        var submitted = false
                        try {
                            ensureActive()
                            val wait = ((decoder.frameTimeMs - target - VSYNC_LEAD_MS) / speed().coerceAtLeast(.1f)).toLong()
                            if (wait > 0) delay(wait.coerceAtMost(1000))
                            val latest = clock.value
                            if (latest.song?.videoId != id || latest.seeks != audio.seeks ||
                                (audio.isPlaying && !latest.isPlaying) || latest.awaitingAudio || users.value[id] == null) continue
                            submitted = publish(id, next, worker, audio.seeks)
                            if (submitted && isCompact) {
                                nextCompactPtsMs = decoder.frameTimeMs + COMPACT_MIN_FRAME_INTERVAL_MS
                            }
                            producedFrame = producedFrame || submitted
                        } finally {
                            if (!submitted) next.close()
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    clearFrame()
                    failed.value = true
                    failureMessage.value = error.message
                        ?: "Video unavailable — YouTube refused it. Audio keeps playing."
                    onError(error)
                } finally {
                    val audioNow = clock.value
                    val endedNow = !audioNow.isPlaying && audioNow.durationMs > 0 && audioNow.positionMs >= audioNow.durationMs
                    val keepingSameTrack = !closed &&
                        id in liveSurfaces.value &&
                        audioNow.song?.let { it.videoId == id && it.isVideo } == true &&
                        !endedNow &&
                        enabled.value &&
                        !failed.value
                    if (!keepingSameTrack) clearFrame()
                    try { decoderToClose?.close() } finally { setActive(session = false, decoder = false) }
                }
            }
    }
    @Synchronized
    override fun close() {
        clearFrame()
        closed = true
        pendingRelease.values.forEach { it.cancel() }
        pendingRelease.clear()
        compactPending.values.forEach { it.cancel() }
        compactPending.clear()
        liveSurfaces.value = emptySet()
        compactOnly.value = emptySet()
        fullUsers.value = emptyMap()
        users.value = emptyMap()
        job.cancel()
    }

    private companion object {
        const val SURFACE_HANDOFF_MS = 350L
        const val VSYNC_LEAD_MS = 8L
        const val COMPACT_MAX_HEIGHT = 360
        const val FULL_MAX_HEIGHT = 4320
        const val COMPACT_OUTPUT_MAX_EDGE = 240
        const val FULL_OUTPUT_MAX_EDGE = 8192
        const val COMPACT_MIN_FRAME_INTERVAL_MS = 50L
        const val VIDEO_RESOLVE_TIMEOUT_MS = 20_000L
        const val FIRST_FRAME_TIMEOUT_MS = 30_000L
    }
}

internal object DesktopMusicVideo {
    private val resources = DesktopApplicationResources.owner
    private val scope = resources.scope
    val clock = MutableStateFlow(DesktopPlaybackState())
    @Volatile var speed = 1f
    private val session = resources.own("music-video") {
        DesktopVideoSession(scope, clock, { speed },
            resolve = { id, height ->
                withContext(Dispatchers.IO) {
                    DesktopYouTubePlayback.configure()
                    StreamResolver.resolveVideo(id, height)
                }
            },
            decoderFactory = UnifiedVideoEngine::musicDecoder,
            onError = { DesktopTrackLog.log("music video: ${it.javaClass.simpleName}: ${it.message}") },
            enabled = DesktopVideoBeta.enabled,
        )
    }
    private const val QUALITY_KEY = "music_video_quality"
    init {
        session.held.value = DesktopPersistence().int(QUALITY_KEY, 0).takeIf { it in 144..4320 }
    }
    fun setQuality(height: Int?) {
        val quality = height?.takeIf { it in 144..4320 }
        session.held.value = quality
        scope.launch { DesktopPersistence().saveInt(QUALITY_KEY, quality ?: 0) }
    }
    val held get() = session.held
    val quality get() = session.quality
    val aspect get() = session.aspect
    val presentation get() = session.presentation
    val failed get() = session.failed
    val failureMessage get() = session.failureMessage
    fun withFrame(id: String, draw: (VideoFrame) -> Unit) = session.withFrame(id, draw)
    fun attach(id: String, compact: Boolean = false) = session.attach(id, compact)
    fun detach(id: String, compact: Boolean = false) = session.detach(id, compact)
    fun retry() = session.retry()
    fun stop() { clock.value = DesktopPlaybackState() }
}

internal fun videoClockPosition(state: DesktopPlaybackState, speed: Float, now: Long = System.nanoTime()): Long {
    if (!state.isPlaying || state.awaitingAudio || state.positionSampledAtNanos == 0L) return state.positionMs
    return state.positionMs + ((now - state.positionSampledAtNanos).coerceAtLeast(0L) / 1_000_000.0 * speed).toLong()
}

@Composable
internal fun DesktopMusicVideoSurface(
    id: String,
    fit: Boolean,
    onRendered: (Boolean) -> Unit,
    modifier: Modifier,
    showFailure: Boolean = true,
    compact: Boolean = false,
) {
    val current = DesktopMusicVideo.presentation.collectAsState()
    val failed by DesktopMusicVideo.failed.collectAsState()
    val failureMessage by DesktopMusicVideo.failureMessage.collectAsState()
    val visible = LocalDesktopPresentationVisible.current
    val dimensions by remember(id, visible, current) {
        derivedStateOf { current.value?.takeIf { visible && it.id == id }?.size }
    }
    val report by rememberUpdatedState(onRendered)
    val submitted = remember(id, dimensions) { mutableStateOf(dimensions != null) }
    if (visible) DisposableEffect(id, compact) {
        DesktopMusicVideo.attach(id, compact = compact)
        onDispose {
            DesktopMusicVideo.detach(id, compact = compact)
            report(false)
        }
    }
    LaunchedEffect(id, submitted.value) { report(submitted.value) }
    // Surface-level finite guarantee: the session watchdog only arms when
    // the local clock carries this video. If it never does (phone is the
    // speaker, clock on another track, presentation mismatch), the panel
    // must still end in a clear message with Retry instead of black
    // loading forever.
    var surfaceRetryNonce by remember(id) { mutableStateOf(0) }
    var surfaceTimedOut by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id, visible, dimensions, failed, surfaceRetryNonce) {
        if (visible && dimensions == null && !failed) {
            delay(VIDEO_SURFACE_TIMEOUT_MS)
            surfaceTimedOut = true
        } else {
            surfaceTimedOut = false
        }
    }
    val size = dimensions
    if (size != null) {
        val painter = remember(id, size, current) {
            VideoSurfacePainter(size, { current.value }, { DesktopMusicVideo.withFrame(id, it) }) {
                if (!submitted.value) submitted.value = true
            }
        }
        Image(painter = painter, contentDescription = null, modifier = modifier,
            contentScale = if (fit) ContentScale.Fit else ContentScale.Crop)
    } else if ((failed || surfaceTimedOut) && visible && showFailure) androidx.compose.foundation.layout.Box(modifier.background(androidx.compose.ui.graphics.Color.Black),
        contentAlignment = androidx.compose.ui.Alignment.Center) {
        androidx.compose.foundation.layout.Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
            androidx.compose.material3.Text(
                failureMessage
                    ?: "Video did not start on this computer — audio keeps playing.",
                color = androidx.compose.ui.graphics.Color.White,
            )
            TextButton(onClick = {
                surfaceTimedOut = false
                surfaceRetryNonce++
                DesktopMusicVideo.retry()
            }) { androidx.compose.material3.Text("Retry video") }
        }
    }
}
