package com.music.bitchord.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopVideoSwitchPolicyTest {
    @Test
    fun localSpeakerSwitchesLocally() {
        assertEquals(VideoSwitchRoute.LOCAL, videoSwitchRoute(manual = true, remoteActive = false))
        assertEquals(VideoSwitchRoute.LOCAL, videoSwitchRoute(manual = false, remoteActive = false))
    }

    @Test
    fun manualSwitchWhilePhoneIsSpeakerTakesOverFirst() {
        assertEquals(VideoSwitchRoute.TAKE_OVER_FIRST, videoSwitchRoute(manual = true, remoteActive = true))
    }

    @Test
    fun autoSwitchWhilePhoneIsSpeakerNeverStealsPlayback() {
        assertEquals(VideoSwitchRoute.IGNORE_REMOTE_AUTO, videoSwitchRoute(manual = false, remoteActive = true))
    }

    @Test
    fun defaultTakeoverOncePerSessionUnlessExplicitPhoneChoice() {
        assertTrue(shouldDefaultTakeOver(true, false, false, true, true))
        assertFalse(shouldDefaultTakeOver(false, false, false, true, true))
        assertFalse(shouldDefaultTakeOver(true, true, false, true, true))
        assertFalse(shouldDefaultTakeOver(true, false, true, true, true))
        assertFalse(shouldDefaultTakeOver(true, false, false, false, true))
        assertFalse(shouldDefaultTakeOver(true, false, false, true, false))
    }

    @Test
    fun desiredRenditionIsCapturedBeforeTakeover() {
        assertTrue(videoSwitchDesiredIsVideo(currentIsVideo = false))
        assertFalse(videoSwitchDesiredIsVideo(currentIsVideo = true))
        assertTrue(videoSwitchAlreadyDesired(currentIsVideo = true, desiredIsVideo = true))
        assertFalse(videoSwitchAlreadyDesired(currentIsVideo = false, desiredIsVideo = true))
    }
}
