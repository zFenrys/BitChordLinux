package com.music.bitchord.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The few lines a resolve has to say about itself. */
internal object DesktopTrackLog {

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

    /** `$XDG_STATE_HOME/bitchord/desktop.log`, or the usual default under $HOME. */
    private val file: Path? by lazy {
        runCatching {
            val state = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.local/state"
            val directory = Path.of(state, "bitchord")
            Files.createDirectories(directory)
            directory.resolve("desktop.log")
        }.getOrNull()
    }

    private var linesSinceRotateCheck = 0

    @Synchronized
    fun log(line: String) {
        val stamped = "${LocalTime.now().format(clock)}  $line"
        println("BitChord: $stamped")
        val target = file ?: return
        runCatching {
            // Bound the file: rotate to desktop.log.1 past 5 MiB, checked
            // occasionally instead of stat-ing on every line.
            if (++linesSinceRotateCheck >= 512) {
                linesSinceRotateCheck = 0
                if (Files.isRegularFile(target) && Files.size(target) > MAX_LOG_BYTES) {
                    Files.move(
                        target,
                        target.resolveSibling("desktop.log.1"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }
            Files.writeString(
                target,
                stamped + System.lineSeparator(),
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
        }
    }

    private const val MAX_LOG_BYTES = 5L * 1024 * 1024
}
