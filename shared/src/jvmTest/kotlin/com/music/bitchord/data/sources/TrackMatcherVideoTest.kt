package com.music.bitchord.data.sources

import com.music.bitchord.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrackMatcherVideoTest {
    private fun song(
        id: String,
        title: String,
        artist: String,
        duration: String? = "3:30",
        isVideo: Boolean = false,
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        isVideo = isVideo,
    )

    @Test fun composerVersusPerformingUnitCreditStillFindsTheVideo() {
        // The field shape: catalogue credits the composer, the upload
        // credits the performing unit. Strict matching refused this.
        val target = TrackMatcher.targetOf(
            song("audio1", "A Beautiful Song", "Keigo Hoashi"),
        )
        val video = song("video1", "A Beautiful Song", "MONACA", duration = "3:42", isVideo = true)
        assertNull(TrackMatcher.bestOfficialVideoForAudio(listOf(video), target))
        assertEquals(video, TrackMatcher.bestVideoForExplicitSwitch(listOf(video), target))
    }

    @Test fun properlyCreditedVideoWinsOverCreditMismatch() {
        val target = TrackMatcher.targetOf(song("audio1", "A Beautiful Song", "Keigo Hoashi"))
        val mismatched = song("video1", "A Beautiful Song", "MONACA", duration = "3:31", isVideo = true)
        val credited = song("video2", "A Beautiful Song", "Keigo Hoashi", duration = "3:50", isVideo = true)
        assertEquals(
            credited,
            TrackMatcher.bestVideoForExplicitSwitch(listOf(mismatched, credited), target),
        )
    }

    @Test fun differentTakeStillRefused() {
        val target = TrackMatcher.targetOf(song("audio1", "A Beautiful Song", "Keigo Hoashi"))
        val live = song("video1", "A Beautiful Song (Live)", "MONACA", duration = "3:31", isVideo = true)
        assertNull(TrackMatcher.bestVideoForExplicitSwitch(listOf(live), target))
    }

    @Test fun farRuntimeOrMissingRuntimeCannotVouch() {
        val target = TrackMatcher.targetOf(song("audio1", "A Beautiful Song", "Keigo Hoashi"))
        val long = song("video1", "A Beautiful Song", "MONACA", duration = "12:00", isVideo = true)
        val unknown = song("video2", "A Beautiful Song", "MONACA", duration = null, isVideo = true)
        assertNull(TrackMatcher.bestVideoForExplicitSwitch(listOf(long), target))
        assertNull(TrackMatcher.bestVideoForExplicitSwitch(listOf(unknown), target))
    }

    @Test fun differentCjkQuotedTitleBySameArtistIsRefused() {
        val target = TrackMatcher.targetOf(
            song("audio1", "藍井エイル「クロイウタ」Music Video", "Eir Aoi", duration = "4:05"),
        )
        val wrong = song(
            "video1",
            "藍井エイル「アクセンティア」Music Video（PS Vitaゲーム主題歌）",
            "Eir Aoi",
            duration = "4:10",
            isVideo = true,
        )
        assertNull(TrackMatcher.bestVideoForExplicitSwitch(listOf(wrong), target))
    }

    @Test fun romajiCatalogueRowFindsKanaMusicVideo() {
        val target = TrackMatcher.targetOf(
            song("audio1", "クロイウタ - Kuroiuta", "Eir Aoi", duration = "4:05"),
        )
        val video = song(
            "video1",
            "藍井エイル「クロイウタ」Music Video",
            "Eir Aoi",
            duration = "4:10",
            isVideo = true,
        )
        assertEquals(video, TrackMatcher.bestVideoForExplicitSwitch(listOf(video), target))
    }

    @Test fun audioRowIsNotAVideoCandidate() {
        val target = TrackMatcher.targetOf(song("audio1", "A Beautiful Song", "Keigo Hoashi"))
        val audio = song("audio2", "A Beautiful Song", "MONACA", duration = "3:31", isVideo = false)
        assertNull(TrackMatcher.bestVideoForExplicitSwitch(listOf(audio), target))
    }
}
