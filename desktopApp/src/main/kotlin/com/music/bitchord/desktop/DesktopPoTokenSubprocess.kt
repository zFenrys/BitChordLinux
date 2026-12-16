package com.music.bitchord.desktop

import com.music.bitchord.data.innertube.potoken.PoTokenException
import com.music.bitchord.data.innertube.potoken.PoTokenMinter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * PoToken minting in a child process, so JavaFX WebKit and its GTK font stack
 * (~340 MB resident) never load into the main process. The helper is this same
 * executable relaunched with --potoken-helper; it owns the BotGuard WebView,
 * answers MINT lines on stdin with OK/ERR lines on stdout, and exits on QUIT,
 * stdin EOF, or when the parent closes it. Tokens travel only over the pipe:
 * never argv, never logs.
 */
internal object DesktopPoTokenHelperMain {
    fun run(): Int = runBlocking {
        val minter = try {
            // Start the JavaFX toolkit in THIS process first: the generator
            // dispatches via Platform.runLater and throws IllegalStateException
            // if the toolkit was never started. `available` is the existing
            // startFx() entry point used by the main process.
            if (!DesktopPoTokenWebView.available) {
                throw PoTokenException("JavaFX unavailable in poToken helper")
            }
            System.err.println("potoken-helper: JavaFX started, creating minter")
            DesktopPoTokenWebView.getNewPoTokenGenerator()
        } catch (t: Throwable) {
            System.err.println(
                "potoken-helper: init failed " + t.javaClass.simpleName + ": " + t.message
            )
            t.stackTrace.take(8).forEach { frame ->
                System.err.println("potoken-helper:   at " + frame)
            }
            return@runBlocking 1
        }
        println("READY")
        System.out.flush()
        val reader = BufferedReader(InputStreamReader(System.`in`))
        while (true) {
            val line = reader.readLine() ?: break
            when {
                line == "QUIT" -> break
                line.startsWith("MINT\t") -> {
                    val identifier = line.removePrefix("MINT\t")
                    try {
                        val token = minter.generatePoToken(identifier)
                        println("OK\t$token")
                    } catch (t: Throwable) {
                        System.err.println(
                            "potoken-helper: mint failed " +
                                t.javaClass.simpleName + ": " + t.message
                        )
                        println("ERR\t${t.javaClass.simpleName}")
                    }
                    System.out.flush()
                }
            }
        }
        runCatching { minter.close() }
        0
    }
}

/** Shared prewarmed helper, so the first mint does not pay cold start. */
internal object DesktopPoTokenSubprocess {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    @Volatile private var current: DesktopPoTokenSubprocessMinter? = null
    @Volatile private var watchdogStarted = false

    // Shed the helper (~326 MB WebKit/font stack) only while the window is
    // hidden AND no mint succeeded recently: active tray playback keeps it,
    // an idle tray session does not. Recreated on next mint or on reopen.
    private const val IDLE_KILL_MS = 2L * 60L * 1_000L
    private const val WATCHDOG_INTERVAL_MS = 15_000L

    fun prewarm() {
        if (!DesktopAppearanceSettings.poTokenSubprocess.value) return
        DesktopTrackLog.log("potoken: prewarm requested")
        ensureWatchdog()
        scope.launch {
            runCatching { obtain() }
                .onFailure {
                    DesktopTrackLog.log(
                        "potoken: prewarm failed " + it.javaClass.simpleName + ": " + it.message
                    )
                }
        }
    }

    suspend fun obtain(): DesktopPoTokenSubprocessMinter {
        ensureWatchdog()
        return mutex.withLock {
            val existing = current
            if (existing != null && !existing.isDead && !existing.isExpired) {
                DesktopTrackLog.log("potoken: reusing prewarmed helper")
                return@withLock existing
            }
            DesktopTrackLog.log("potoken: creating helper minter")
            val created = DesktopPoTokenSubprocessMinter.create()
            current = created
            created
        }
    }

    private fun ensureWatchdog() {
        if (watchdogStarted) return
        watchdogStarted = true
        scope.launch {
            while (true) {
                delay(WATCHDOG_INTERVAL_MS)
                runCatching { watchdogTick() }
                    .onFailure {
                        DesktopTrackLog.log(
                            "potoken: watchdog failed " +
                                it.javaClass.simpleName + ": " + it.message
                        )
                    }
            }
        }
    }

    private suspend fun watchdogTick() {
        if (!DesktopAppearanceSettings.poTokenSubprocess.value) return
        val helper = current
        val windowVisible = DesktopWindowVisibility.visible.value
        if (windowVisible) {
            // Reopened after an idle-kill: prewarm before the next mint.
            if (helper == null || helper.isDead) {
                DesktopTrackLog.log("potoken: window shown, prewarming helper")
                obtain()
            }
            return
        }
        if (helper == null || helper.isDead) return
        val idleMs = System.currentTimeMillis() - helper.lastUsedAtMs
        if (idleMs < IDLE_KILL_MS) return
        mutex.withLock {
            // Recheck under lock: a mint or reopen may have raced the tick.
            val still = current
            if (still !== helper || still.isDead) return
            if (DesktopWindowVisibility.visible.value) return
            if (System.currentTimeMillis() - still.lastUsedAtMs < IDLE_KILL_MS) return
            current = null
            still.close()
            DesktopTrackLog.log(
                "potoken: helper idle-killed after " + (idleMs / 1_000L) +
                    "s without mint while hidden; will recreate on demand"
            )
        }
    }
}

internal class DesktopPoTokenSubprocessMinter private constructor(
    private val process: Process,
    private val writer: BufferedWriter,
    private val reader: BufferedReader,
) : PoTokenMinter {
    private val mutex = Mutex()
    private val startedAtMs = System.currentTimeMillis()

    /** Last successful mint (or spawn); drives the idle-kill watchdog. */
    @Volatile
    var lastUsedAtMs: Long = startedAtMs
        private set

    @Volatile
    override var isDead: Boolean = false
        private set

    // The helper owns the integrity token; recycle it well inside its lifetime.
    override val isExpired: Boolean
        get() = System.currentTimeMillis() - startedAtMs > MAX_LIFETIME_MS

    override suspend fun generatePoToken(identifier: String): String {
        require('\t' !in identifier && '\n' !in identifier) { "bad identifier" }
        return mutex.withLock {
            if (isDead || !process.isAlive) {
                isDead = true
                throw PoTokenException("poToken helper is dead")
            }
            withTimeout(MINT_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    writer.write("MINT\t$identifier\n")
                    writer.flush()
                    val reply = reader.readLine()
                        ?: throw PoTokenException("poToken helper closed the pipe")
                    when {
                        reply.startsWith("OK\t") -> {
                            lastUsedAtMs = System.currentTimeMillis()
                            reply.removePrefix("OK\t")
                        }
                        reply.startsWith("ERR\t") ->
                            throw PoTokenException("poToken helper mint failed: ${reply.removePrefix("ERR\t")}")
                        else -> throw PoTokenException("poToken helper protocol error")
                    }
                }
            }
        }
    }

    override fun close() {
        isDead = true
        runCatching {
            writer.write("QUIT\n")
            writer.flush()
        }
        runCatching { process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }
        if (process.isAlive) process.destroyForcibly()
    }

    companion object {
        private const val MAX_LIFETIME_MS = 50L * 60L * 1_000L
        private const val MINT_TIMEOUT_MS = 20_000L
        private const val READY_TIMEOUT_MS = 60_000L

        /** Spawns the helper and waits for READY; throws if it cannot start. */
        suspend fun create(): DesktopPoTokenSubprocessMinter = withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val command = helperCommand()
                ?: throw PoTokenException("cannot resolve own executable for poToken helper")
            DesktopTrackLog.log("potoken: spawning helper via " + command.first())
            val process = ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val minter = DesktopPoTokenSubprocessMinter(process, writer, reader)
            try {
                val ready = withTimeout(READY_TIMEOUT_MS) { reader.readLine() }
                if (ready != "READY") throw PoTokenException("poToken helper did not become ready")
                DesktopTrackLog.log(
                    "potoken: helper READY in " + (System.currentTimeMillis() - started) + "ms"
                )
            } catch (t: Throwable) {
                DesktopTrackLog.log(
                    "potoken: helper failed " + t.javaClass.simpleName + ": " + t.message
                )
                minter.close()
                throw t
            }
            minter
        }

        /**
         * Same executable, helper argument. AppImage and jpackage launchers
         * re-exec cleanly; a dev run replays the java command line. The child
         * inherits the environment, so mullvad-exclude on the parent covers it.
         */
        private fun helperCommand(): List<String>? {
            System.getenv("APPIMAGE")?.takeIf { it.isNotBlank() }?.let { appImage ->
                if (File(appImage).isFile) {
                    DesktopTrackLog.log("potoken: helper mode=appimage")
                    return listOf(appImage, "--potoken-helper")
                }
            }
            System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }?.let { app ->
                if (File(app).isFile) {
                    DesktopTrackLog.log("potoken: helper mode=jpackage")
                    return listOf(app, "--potoken-helper")
                }
            }
            // Dev run (Gradle :desktopApp:run): ProcessHandle arguments do not
            // reliably carry -cp/main class, so rebuild the java command from
            // this process classpath and the known main class. Preserve only
            // app-relevant system properties; never log the classpath.
            val javaBin = ProcessHandle.current().info().command().orElse(null)
                ?.takeIf { File(it).name.startsWith("java") }
                ?: File(System.getProperty("java.home"), "bin/java").absolutePath
            val classpath = System.getProperty("java.class.path")
                ?.takeIf { it.isNotBlank() } ?: return null
            val props = System.getProperties().stringPropertyNames()
                .filter { key ->
                    key.startsWith("bitchord.") || key.startsWith("compose.") ||
                        key.startsWith("skiko.") || key == "java.library.path"
                }
                .sorted()
                .map { key -> "-D" + key + "=" + System.getProperty(key) }
            DesktopTrackLog.log(
                "potoken: helper mode=dev main=com.music.bitchord.desktop.MainKt props=" + props.size
            )
            return listOf(javaBin, "-Xmx256m", "-XX:+ExplicitGCInvokesConcurrent") +
                props +
                listOf("-cp", classpath, "com.music.bitchord.desktop.MainKt", "--potoken-helper")
        }
    }
}
