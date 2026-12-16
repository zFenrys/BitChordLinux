package com.music.bitchord.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Trims in-memory resources when the window is minimized or hidden in system tray. */
object DesktopMemoryOptimizer {
    private val hidden = AtomicBoolean(false)
    private const val TRAY_POTOKEN_IDLE_MS = 30L * 1_000L
    private const val TRAY_IDLE_TRIM_MS = 120L * 1_000L
    private const val TRAY_ONNX_IDLE_MS = 30L * 1_000L

    fun onWindowShown() { hidden.set(false) }

    private var videoTrimJob: Job? = null

    /**
     * Video just ended or the listener switched to audio-only while the
     * window stays open. The decoder closes on its own; this returns the
     * native/GL pages it held instead of waiting for a tray close.
     * Debounced so rapid track changes coalesce into one trim.
     */
    @Synchronized
    fun onVideoEnded() {
        videoTrimJob?.cancel()
        videoTrimJob = DesktopApplicationResources.owner.scope.launch(Dispatchers.IO) {
            delay(4_000L)
            val before = DesktopPageMemoryPolicy.processResidentBytes()
            DesktopPageMemoryPolicy.trimProcessMemory()
            System.gc()
            delay(1_000L)
            DesktopPageMemoryPolicy.trimNativeHeapOnly()
            val after = DesktopPageMemoryPolicy.processResidentBytes()
            DesktopTrackLog.log("memory: video-ended trim rss before=$before after=$after")
        }
    }

    fun onWindowHidden() {
        // Tray close and WindowState can report the same hidden episode. Never
        // run duplicate disk walks/trims from those two callbacks.
        if (!hidden.compareAndSet(false, true)) return
        // Run all cache eviction and native trimming off the UI/audio path without
        // forcing a Stop-The-World System.gc() that can starve the 200ms audio sink.
        DesktopApplicationResources.owner.scope.launch(Dispatchers.IO) {
            DesktopPoTokenWebView.trimIfIdle(TRAY_POTOKEN_IDLE_MS)
            DesktopTrackAnalyzer.trimIdleSessions(TRAY_ONNX_IDLE_MS)
            DesktopModuleSource.trimIdle()
            DesktopPageMemoryPolicy.trimProcessMemory()
            runCatching { DesktopMediaCache.trim() }
            DesktopTrackLog.log("memory: trimmed inactive artwork, coil cache, idle runtimes, and media cache")
            if (DesktopAppearanceSettings.trayPerformanceMode.value) {
                delay(3_000L)
                if (hidden.get()) {
                    val before = DesktopPageMemoryPolicy.processResidentBytes()
                    System.gc()
                    delay(1_000L)
                    if (hidden.get()) {
                        DesktopPageMemoryPolicy.trimNativeHeapOnly()
                        val after = DesktopPageMemoryPolicy.processResidentBytes()
                        DesktopTrackLog.log("memory: tray GC rss before=" + before + " after=" + after)
                    }
                }
            }
            // Second idle pass: the PoToken WebView only trims if already idle
            // 30s at hide time; if it minted a token just before hiding it would
            // stay resident forever. After 2 minutes hidden, close it for good
            // (it recreates on next token request) and return pages again.
            if (DesktopAppearanceSettings.trayPerformanceMode.value) {
                delay(TRAY_IDLE_TRIM_MS)
                if (hidden.get()) {
                    DesktopPoTokenWebView.trimIfIdle(0L)
                    System.gc()
                    delay(1_000L)
                    if (hidden.get()) {
                        DesktopPageMemoryPolicy.trimNativeHeapOnly()
                        DesktopTrackLog.log(
                            "memory: tray idle trim rss=" +
                                DesktopPageMemoryPolicy.processResidentBytes()
                        )
                    }
                }
            }
        }
    }
}
