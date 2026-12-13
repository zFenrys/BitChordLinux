package com.music.bitchord.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopMprisTest {

    @Test
    fun seekIsRelativeToTheCurrentPosition() {
        // +10s from 2:00 is 2:10, not 0:10.
        assertEquals(130_000L, mprisSeekTargetMs(120_000L, 10_000_000L, 240_000L))
        assertEquals(110_000L, mprisSeekTargetMs(120_000L, -10_000_000L, 240_000L))
    }

    @Test
    fun seekClampsToTheTrack() {
        assertEquals(0L, mprisSeekTargetMs(5_000L, -10_000_000L, 240_000L))
        assertEquals(240_000L, mprisSeekTargetMs(235_000L, 10_000_000L, 240_000L))
        // Unknown duration: only the start clamps.
        assertEquals(999_000L, mprisSeekTargetMs(989_000L, 10_000_000L, 0L))
    }

    @Test
    fun setPositionIsAbsoluteAndOnlyForTheNamedTrack() {
        assertEquals(90_000L, mprisSetPositionTargetMs(true, 90_000_000L, 240_000L))
        assertNull(mprisSetPositionTargetMs(false, 90_000_000L, 240_000L))
        assertEquals(240_000L, mprisSetPositionTargetMs(true, 999_000_000L, 240_000L))
    }

    @Test
    fun openUriRecognisesYouTubeUrls() {
        assertEquals(
            "aGycnsHayoo",
            mprisYouTubeVideoId("https://music.youtube.com/watch?v=aGycnsHayoo&list=RD123"),
        )
        assertEquals(
            "aGycnsHayoo",
            mprisYouTubeVideoId("https://www.youtube.com/watch?v=aGycnsHayoo"),
        )
        assertEquals("aGycnsHayoo", mprisYouTubeVideoId("https://youtu.be/aGycnsHayoo?t=42"))
        assertEquals(
            "aGycnsHayoo",
            mprisYouTubeVideoId("https://www.youtube.com/shorts/aGycnsHayoo"),
        )
        assertNull(mprisYouTubeVideoId("https://example.com/watch?v=aGycnsHayoo"))
        assertNull(mprisYouTubeVideoId("file:///home/manuel/Music/song.flac"))
    }
}
