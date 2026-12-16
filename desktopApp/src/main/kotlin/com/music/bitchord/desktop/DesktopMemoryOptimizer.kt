package com.music.bitchord.desktop

import kotlinx.coroutines.Dispatchers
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
