package com.music.bitchord.desktop

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

/**
 * Keeps BitChord to one running copy per user. The first copy holds a file lock and listens on a
 * local socket; a later launch (AppImage, .desktop file, package) finds the lock taken, asks the
 * running copy to show its window, and quits. Any failure here starts the app normally instead.
 * Set BITCHORD_ALLOW_MULTIPLE=1 to skip the check (useful when testing a build next to an
 * installed copy).
 */
internal object DesktopSingleInstance {
    /** What a later launch asks the running copy to do. */
    enum class Command(val code: Byte) {
        RAISE(1),
        VOLUME_UP(2),
        VOLUME_DOWN(3),
        ;

        companion object {
            fun fromCode(code: Byte): Command = entries.firstOrNull { it.code == code } ?: RAISE
        }
    }

    /**
     * Volume step for `--volume-up` / `--volume-down`, set once the playback
     * service exists. This is the global-shortcut route on KDE Wayland, where
     * the compositor owns global keys and the app cannot grab them itself:
     * KDE runs the binary with the flag, the second copy signals this socket
     * and exits without raising the window.
     */
    @Volatile
    var onVolumeDelta: ((Float) -> Unit)? = null

    private val directory: Path by lazy {
        val runtime = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }
        val user = System.getProperty("user.name").orEmpty().ifBlank { "user" }
        if (runtime != null) Path.of(runtime).resolve("bitchord")
        else Path.of(System.getProperty("java.io.tmpdir")).resolve("bitchord-$user")
    }

    // Held for the life of the process: letting these be collected would release the lock.
    private var channel: FileChannel? = null
    private var lock: FileLock? = null
    private var server: ServerSocketChannel? = null

    /** True: this is the first copy, carry on starting. False: the running copy was asked to show itself. */
    fun acquireOrSignal(command: Command = Command.RAISE): Boolean {
        if (System.getenv("BITCHORD_ALLOW_MULTIPLE") == "1") return true
        return runCatching {
            Files.createDirectories(directory)
            runCatching { Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------")) }
            val ch = FileChannel.open(directory.resolve("instance.lock"), CREATE, WRITE)
            val held = try { ch.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (held != null) {
                channel = ch
                lock = held
                listen()
                true
            } else {
                ch.close()
                !signalRunningCopy(command)
            }
        }.getOrDefault(true)
    }

    private fun listen() {
        val socket = directory.resolve("instance.sock")
        Files.deleteIfExists(socket) // left behind by a copy that crashed
        val s = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        s.bind(UnixDomainSocketAddress.of(socket))
        server = s
        Thread({
            while (s.isOpen) {
                try {
                    s.accept().use { client ->
                        val buffer = ByteBuffer.allocate(1)
                        val read = client.read(buffer)
                        val command = if (read > 0) Command.fromCode(buffer.get(0)) else Command.RAISE
                        when (command) {
                            Command.RAISE -> DesktopWindowVisibility.raise()
                            Command.VOLUME_UP -> onVolumeDelta?.invoke(VOLUME_STEP)
                            Command.VOLUME_DOWN -> onVolumeDelta?.invoke(-VOLUME_STEP)
                        }
                    }
                } catch (_: Exception) {
                    if (!s.isOpen) break
                }
            }
        }, "BitChord-SingleInstance").apply { isDaemon = true; start() }
    }

    /** The first copy may still be starting up, so retry for a few seconds. */
    private fun signalRunningCopy(command: Command): Boolean {
        val socket = directory.resolve("instance.sock")
        repeat(20) {
            try {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { c ->
                    c.connect(UnixDomainSocketAddress.of(socket))
                    c.write(ByteBuffer.wrap(byteArrayOf(command.code)))
                }
                return true
            } catch (_: Exception) {
                Thread.sleep(150)
            }
        }
        return false
    }

    /**
     * Release the lock and close the activation socket (safe to call multiple
     * times). Revived's relaunch/exit paths call this so a fresh instance
     * never mistakes the exiting process for a running window in the tray.
     */
    fun release() {
        runCatching { server?.close() }
        server = null
        runCatching { lock?.release() }
        lock = null
        runCatching { channel?.close() }
        channel = null
    }

    /** Same 5% step as the in-app Alt+Up/Down volume shortcuts. */
    const val VOLUME_STEP = 0.05f
}
