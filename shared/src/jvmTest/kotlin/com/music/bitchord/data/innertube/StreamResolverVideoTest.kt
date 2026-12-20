package com.music.bitchord.data.innertube

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamResolverVideoTest {
    @Test fun delayedFallbackWinsWhenPrimaryIsSlow() = runBlocking {
        val started = System.nanoTime()
        val result = StreamResolver.raceDelayedFallback(
            fallbackDelayMs = 30,
            primary = {
                delay(500)
                "primary"
            },
            fallback = { "fallback" },
        )
        assertEquals("fallback", result)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 300)
    }

    @Test fun fastPrimaryDoesNotWaitForFallback() = runBlocking {
        var fallbackStarted = false
        val result = StreamResolver.raceDelayedFallback(
            fallbackDelayMs = 500,
            primary = { "primary" },
            fallback = {
                fallbackStarted = true
                "fallback"
            },
        )
        assertEquals("primary", result)
        assertEquals(false, fallbackStarted)
    }

    @Test fun fastPrimaryFailureStartsFallbackWithoutWaitingOutTheDelay() = runBlocking {
        val started = System.nanoTime()
        val result = StreamResolver.raceDelayedFallback(
            fallbackDelayMs = 5_000,
            primary = { null },
            fallback = { "fallback" },
        )
        assertEquals("fallback", result)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
    }

    @Test fun bothSourcesFailingReturnsNull() = runBlocking {
        val result = StreamResolver.raceDelayedFallback<String>(
            fallbackDelayMs = 1,
            primary = { null },
            fallback = { null },
        )
        assertNull(result)
    }

    @Test fun pickVideoCandidateKeepsRequestedHeightAndPrefersMp4() {
        val candidates = listOf(
            StreamResolver.VideoCandidate("webm1080", 1920, 1080, "video/webm", 4_000),
            StreamResolver.VideoCandidate("mp41080", 1920, 1080, "video/mp4", 3_000),
            StreamResolver.VideoCandidate("mp4720", 1280, 720, "video/mp4", 2_000),
            StreamResolver.VideoCandidate("mp42160", 3840, 2160, "video/mp4", 12_000),
        )
        assertEquals("mp41080", StreamResolver.pickVideoCandidate(candidates, 1080)?.url)
        assertEquals("mp42160", StreamResolver.pickVideoCandidate(candidates, 4320)?.url)
        assertEquals("mp4720", StreamResolver.pickVideoCandidate(candidates, 720)?.url)
    }

    @Test fun muxedCandidateIsUsableButVideoOnlyWinsAtSameHeight() {
        val muxed = StreamResolver.VideoCandidate(
            "muxed720", 1280, 720, "video/mp4", 2_500, videoOnly = false,
        )
        val videoOnly = StreamResolver.VideoCandidate(
            "only720", 1280, 720, "video/webm", 1_500, videoOnly = true,
        )
        assertEquals("muxed720", StreamResolver.pickVideoCandidate(listOf(muxed), 4320)?.url)
        assertEquals(
            "only720",
            StreamResolver.pickVideoCandidate(listOf(muxed, videoOnly), 4320)?.url,
        )
    }
}
