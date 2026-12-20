package com.music.bitchord.desktop

/** How a Song/Video switch must be routed given who is producing audio. */
internal enum class VideoSwitchRoute {
    /** This computer is the speaker: switch the local rendition. */
    LOCAL,

    /**
     * The phone is the speaker and the listener pressed Song/Video here:
     * take playback back to this computer first, then switch locally.
     * Mutating only the mirrored queue row would open a video panel that
     * no local session can ever fill (black screen, loading forever).
     */
    TAKE_OVER_FIRST,

    /**
     * Automatic music-only conversion while the phone is the speaker:
     * never steal playback for a preference, and never fake the switch
     * on the mirrored row either.
     */
    IGNORE_REMOTE_AUTO,
}

internal fun videoSwitchRoute(manual: Boolean, remoteActive: Boolean): VideoSwitchRoute = when {
    !remoteActive -> VideoSwitchRoute.LOCAL
    manual -> VideoSwitchRoute.TAKE_OVER_FIRST
    else -> VideoSwitchRoute.IGNORE_REMOTE_AUTO
}

/** The rendition a switch press asks for, captured before any takeover. */
internal fun videoSwitchDesiredIsVideo(currentIsVideo: Boolean): Boolean = !currentIsVideo

/**
 * After a takeover the loaded local row may already be the desired
 * rendition (the phone was playing the clip itself): then no lookup is
 * needed, the local video session simply starts.
 */
internal fun videoSwitchAlreadyDesired(currentIsVideo: Boolean, desiredIsVideo: Boolean): Boolean =
    currentIsVideo == desiredIsVideo

/** Bounded wait for a takeover to land locally; never an endless spinner. */
internal const val VIDEO_SWITCH_TAKEOVER_TIMEOUT_MS = 10_000L

/**
 * Default-speaker policy: this computer takes playback once per official
 * Connect session when the phone is speaker with a track, unless the
 * listener explicitly chose the phone in that session (Play on phone or
 * Release). Never re-armed by later state frames: no ping-pong.
 */
internal fun shouldDefaultTakeOver(
    playHereByDefault: Boolean,
    alreadyAttempted: Boolean,
    explicitPhoneChoice: Boolean,
    phoneIsSpeaker: Boolean,
    hasTrack: Boolean,
): Boolean = playHereByDefault && !alreadyAttempted && !explicitPhoneChoice &&
    phoneIsSpeaker && hasTrack
