package com.music.bitchord.desktop

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface

/**
 * Plasma's own on-screen display service, owned by plasmashell. This is the
 * same center-screen OSD KDE uses for volume/brightness: no BitChord window,
 * no focus change, and Plasma owns showing, refreshing and hiding it.
 */
@DBusInterfaceName("org.kde.osdService")
internal interface KdeOsdService : DBusInterface {
    fun showText(icon: String, text: String)
}

/**
 * Volume feedback for Ctrl+Alt+PageUp/PageDown, in-app and via the KDE global
 * shortcut running `--volume-up` / `--volume-down`.
 *
 * Deliberately not `volumeChanged(percent)`: that is Plasma's system-volume
 * bar with no label, so it would be indistinguishable from the system keys.
 * `showText` keeps the native KDE OSD while naming BitChord, with a block bar
 * in the text so the level still reads at a glance.
 */
internal object DesktopVolumeOsd {
    private val worker: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "bitchord-volume-osd").apply { isDaemon = true }
        }
    }

    // Only touched on [worker].
    private var connection: DBusConnection? = null
    private var service: KdeOsdService? = null
    private var lastFailureLogAt = 0L

    fun show(volume: Float) {
        if (!DesktopPlatform.isLinux) return
        val percent = (volume.coerceIn(0f, 1f) * 100).roundToInt()
        worker.execute {
            runCatching {
                val remote = service ?: run {
                    val bus = DBusConnectionBuilder.forSessionBus().withShared(false).build()
                    connection = bus
                    bus.getRemoteObject(
                        "org.kde.plasmashell",
                        "/org/kde/osdService",
                        KdeOsdService::class.java,
                    ).also { service = it }
                }
                remote.showText(iconFor(percent), "BitChord volume ${bar(percent)} $percent%")
            }.onFailure { failure ->
                // No Plasma (or plasmashell restarting): volume already
                // changed, feedback is best-effort. Drop the cached service
                // so the next press reconnects, and do not spam the log on
                // repeated presses.
                runCatching { connection?.close() }
                connection = null
                service = null
                val now = System.nanoTime()
                if (now - lastFailureLogAt > 60_000_000_000L) {
                    lastFailureLogAt = now
                    DesktopTrackLog.log("volume OSD unavailable: ${failure.message}")
                }
            }
        }
    }

    private fun iconFor(percent: Int): String = when {
        percent <= 0 -> "audio-volume-muted"
        percent < 34 -> "audio-volume-low"
        percent < 67 -> "audio-volume-medium"
        else -> "audio-volume-high"
    }

    private fun bar(percent: Int): String {
        val filled = (percent / 10).coerceIn(0, 10)
        return "█".repeat(filled) + "░".repeat(10 - filled)
    }
}
