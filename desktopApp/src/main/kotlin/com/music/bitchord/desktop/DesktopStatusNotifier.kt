package com.music.bitchord.desktop

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Data
import org.jetbrains.skia.Surface
import org.jetbrains.skia.svg.SVGDOM
import org.jetbrains.skia.svg.SVGLengthUnit
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import com.music.bitchord.desktop.tray.DBusMenu
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.imageio.ImageIO

/** A tray icon, on the protocol this desktop actually speaks. */
private const val SNI_INTERFACE = "org.kde.StatusNotifierItem"
private const val SNI_OBJECT_PATH = "/StatusNotifierItem"
private const val SNI_WATCHER_NAME = "org.kde.StatusNotifierWatcher"
private const val SNI_WATCHER_PATH = "/StatusNotifierWatcher"

/** Icone di stato, in `src/main/resources/icons/`. */
private const val ICON_PLAY_RESOURCE = "/icons/icon_play.png"
private const val ICON_PAUSE_RESOURCE = "/icons/icon_pause.png"

@DBusInterfaceName(SNI_WATCHER_NAME)
interface StatusNotifierWatcher : DBusInterface {
    fun RegisterStatusNotifierItem(service: String)
}

/** One icon at one size: `(iiay)`. */
class TrayPixmap(
    @JvmField @Position(0) val width: Int,
    @JvmField @Position(1) val height: Int,
    @JvmField @Position(2) val data: ByteArray,
) : Struct()

@DBusInterfaceName(SNI_INTERFACE)
interface StatusNotifierItem : DBusInterface {

    fun Activate(x: Int, y: Int)
    fun SecondaryActivate(x: Int, y: Int)
    fun ContextMenu(x: Int, y: Int)
    fun Scroll(delta: Int, orientation: String)

    /** Dice all'host di rileggere `IconPixmap`: molti host ignorano `PropertiesChanged`. */
    class NewIcon(path: String) : DBusSignal(path)

    /** Dice all'host di rileggere `ToolTip`. */
    class NewToolTip(path: String) : DBusSignal(path)
}

/**
 * Normalises a StatusNotifier scroll event to wheel notches, positive when
 * scrolling up. Hosts disagree on the unit: Plasma sends 120 per notch,
 * while simpler hosts send one step at a time. Horizontal scrolling is not
 * a volume gesture.
 */
internal fun trayScrollNotches(delta: Int, orientation: String): Float {
    if (delta == 0 || !orientation.equals("vertical", ignoreCase = true)) return 0f
    return if (kotlin.math.abs(delta) >= 60) delta / 120f else delta.toFloat()
}

/** Publishes the tray icon and its menu, and keeps both in step with playback. */
internal class DesktopStatusNotifierController(
    private val onActivate: () -> Unit,
    private val onPlayPause: () -> Unit,
    private val onVolumeScroll: (Float) -> Unit = {},
) {
    private val lock = Any()
    /** The thread the D-Bus work happens on, replaced whenever it has been shut down. */
    private var worker: ExecutorService? = null

    private fun worker(): ExecutorService = synchronized(lock) {
        worker?.takeIf { !it.isShutdown } ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BitChord-Tray").apply { isDaemon = true }
        }.also { worker = it }
    }

    private var connection: DBusConnection? = null
    private var started = false
    private var nowPlaying: String? = null
    private var playing = false
    private var volumePercent: Int? = null

    /** The app's own logo, rendered once — see [setIcon]. Fallback se i PNG di stato mancano. */
    private var iconPixmaps: List<TrayPixmap> = emptyList()

    /** L'icona mostrata mentre suona. */
    private val playPixmaps: List<TrayPixmap> by lazy { loadPngPixmaps(ICON_PLAY_RESOURCE) }

    /** L'icona mostrata in pausa. */
    private val pausePixmaps: List<TrayPixmap> by lazy { loadPngPixmaps(ICON_PAUSE_RESOURCE) }

    /** Hands the tray the application's own artwork. */
    fun setIcon(svg: ByteArray) {
        if (!isLinuxSession()) {
            // AWT wants one image at the size the tray asks for, not a ladder of pixmaps for a
            // shell to choose from.
            DesktopAwtTray.setIcon(renderTraySvg(svg, AWT_ICON_SIZE)?.toImage())
            return
        }
        val rendered = ICON_SIZES.mapNotNull { size -> renderTraySvg(svg, size) }
        if (rendered.isEmpty()) return
        synchronized(lock) { iconPixmaps = rendered }
        publishProperties(iconChanged = true)
    }

    fun start() {
        // Windows has no StatusNotifierItem; its tray is AWT's — see [DesktopAwtTray].
        if (!isLinuxSession()) {
            DesktopAwtTray.start(onActivate)
            return
        }
        if (synchronized(lock) { started }) return
        synchronized(lock) { started = true }
        worker().execute {
            runCatching {
                // Its own connection, not the shared default — see [DesktopMprisController] for why
                // sharing one breaks both.
                val bus = DBusConnectionBuilder.forSessionBus().withShared(false).build()
                bus.exportObject(SNI_OBJECT_PATH, ExportedItem(this))
                // The menu is a second object on the same connection, which the icon points at
                // through its `Menu` property.
                bus.exportObject(DesktopTrayMenu.OBJECT_PATH, DesktopTrayMenu.Exported())
                DesktopTrayMenu.onLayoutChanged { revision -> announceMenu(revision) }
                val watcher = bus.getRemoteObject(
                    SNI_WATCHER_NAME,
                    SNI_WATCHER_PATH,
                    StatusNotifierWatcher::class.java,
                )
                watcher.RegisterStatusNotifierItem(bus.uniqueName)
                synchronized(lock) { connection = bus }
            }.onFailure { failure ->
                synchronized(lock) {
                    connection?.close()
                    connection = null
                    started = false
                }
                // A session with no watcher is the ordinary case on plenty of desktops; say so once
                // rather than treating it as a fault. The cause chain matters here: a bare
                // "Failed to connect to bus: null" has said nothing useful while the reason sat in
                // a nested throwable.
                DesktopTrackLog.log(
                    buildString {
                        append("tray unavailable: ")
                        append(failure::class.java.simpleName)
                        append(": ")
                        append(failure.message ?: "no message")
                        var cause = failure.cause
                        while (cause != null) {
                            append(" | caused by ")
                            append(cause::class.java.simpleName)
                            append(": ")
                            append(cause.message ?: "no message")
                            cause = cause.cause
                        }
                    },
                )
            }
        }
    }

    fun stop() {
        if (!isLinuxSession()) {
            DesktopAwtTray.stop()
            return
        }
        val bus = synchronized(lock) {
            started = false
            val current = connection
            connection = null
            current
        }
        runCatching { bus?.close() }
        synchronized(lock) {
            worker?.shutdownNow()
            worker = null
        }
    }

    fun update(title: String?, isPlaying: Boolean, volumePercent: Int? = null) {
        if (!isLinuxSession()) {
            DesktopAwtTray.update(title, isPlaying)
            return
        }
        val changed = synchronized(lock) {
            val was = Triple(nowPlaying, playing, this.volumePercent)
            nowPlaying = title
            playing = isPlaying
            this.volumePercent = volumePercent
            was != Triple(title, isPlaying, volumePercent)
        }
        if (!changed) return
        publishProperties()
    }

    /**
     * Pubblica le proprietà aggiornate e manda i segnali `NewIcon` / `NewToolTip`: Plasma e gli altri
     * host aggiornano l'icona solo in risposta a questi, non a `PropertiesChanged`.
     */
    private fun publishProperties(iconChanged: Boolean = false) {
        val bus = synchronized(lock) { connection } ?: return
        val runner = synchronized(lock) { worker } ?: return
        runner.execute {
            runCatching {
                // StatusNotifier hosts listen to this signal to invalidate their icon cache.
                if (iconChanged) bus.sendMessage(StatusNotifierItem.NewIcon(SNI_OBJECT_PATH))
                bus.sendMessage(
                    Properties.PropertiesChanged(
                        SNI_OBJECT_PATH,
                        SNI_INTERFACE,
                        itemProperties(),
                        emptyList(),
                    ),
                )
                bus.sendMessage(StatusNotifierItem.NewIcon(SNI_OBJECT_PATH))
                bus.sendMessage(StatusNotifierItem.NewToolTip(SNI_OBJECT_PATH))
            }.onFailure { DesktopTrackLog.log("tray update failed: ${it.message}") }
        }
    }

    /** Tells the host its copy of the menu is out of date. */
    private fun announceMenu(revision: Int) {
        val bus = synchronized(lock) { connection } ?: return
        val runner = synchronized(lock) { worker } ?: return
        runner.execute {
            runCatching {
                bus.sendMessage(
                    DBusMenu.LayoutUpdated(
                        DesktopTrayMenu.OBJECT_PATH,
                        UInt32(revision.toLong()),
                        DesktopTrayMenu.ROOT,
                    ),
                )
            }.onFailure { DesktopTrackLog.log("tray menu update failed: ${it.message}") }
        }
    }

    /**
     * L'icona giusta per lo stato corrente: play mentre suona, pause altrimenti. Se i PNG non si sono
     * caricati, ripiega sul logo SVG di [setIcon].
     */
    private fun icons(): List<TrayPixmap> {
        val isPlaying = synchronized(lock) { playing }
        val status = if (isPlaying) playPixmaps else pausePixmaps
        return status.ifEmpty { synchronized(lock) { iconPixmaps } }
    }

    private fun tooltipTitle(): String = synchronized(lock) {
        val title = nowPlaying ?: "@bitchord"
        volumePercent?.let { "$title · Volume $it%" } ?: title
    }

    private fun itemProperties(): Map<String, Variant<*>> {
        val pixmaps = icons()
        return mapOf(
            "Category" to Variant("ApplicationStatus"),
            "Id" to Variant("bitchord"),
            "Title" to Variant("@bitchord"),
            "Status" to Variant("Active"),
            // The status icon itself when it has been loaded, and a themed name as the fallback for
            // a host that ignores pixmaps.
            "IconName" to Variant(if (pixmaps.isEmpty()) "multimedia-player" else ""),
            "IconPixmap" to Variant(pixmaps, "a(iiay)"),
            "ToolTip" to Variant(
                ToolTip("", pixmaps, "@bitchord", tooltipTitle()),
            ),
            // Where the host reads the menu from.
            "Menu" to Variant(DBusPath(DesktopTrayMenu.OBJECT_PATH), "o"),
            "ItemIsMenu" to Variant(false),
        )
    }

    /** `(sa(iiay)ss)` — icon name, pixmaps, title, description. */
    class ToolTip(
        @JvmField @Position(0) val iconName: String,
        @JvmField @Position(1) val iconPixmap: List<TrayPixmap>,
        @JvmField @Position(2) val title: String,
        @JvmField @Position(3) val description: String,
    ) : Struct()

    private class ExportedItem(
        private val owner: DesktopStatusNotifierController,
    ) : StatusNotifierItem, Properties {
        override fun getObjectPath(): String = SNI_OBJECT_PATH

        /** Left click: play or pause. */
        override fun Activate(x: Int, y: Int) = owner.onPlayPause()

        /** Middle click: bring the player up. */
        override fun SecondaryActivate(x: Int, y: Int) = owner.onActivate()

        /**
         * Right click, which a host that honours the advertised `Menu` never sends — it opens the
         * dbusmenu instead.
         */
        override fun ContextMenu(x: Int, y: Int) = Unit

        /** Wheel over the tray icon: volume, using the player's configured step. */
        override fun Scroll(delta: Int, orientation: String) {
            val notches = trayScrollNotches(delta, orientation)
            if (notches != 0f) owner.onVolumeScroll(notches)
        }

        // The Variant itself, not its value.
        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(interfaceName: String, property: String): A =
            owner.itemProperties()[property] as A

        override fun GetAll(interfaceName: String): Map<String, Variant<*>> = owner.itemProperties()

        override fun <A : Any?> Set(interfaceName: String, property: String, value: A) = Unit
    }

}

/** The size Windows draws a tray icon at; AWT scales from it if it must. */
private const val AWT_ICON_SIZE = 32

/** The same pixels AWT wants, which counts them the other way round. */
internal fun TrayPixmap.toImage(): java.awt.image.BufferedImage {
    val image = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val at = (y * width + x) * 4
            val a = data[at].toInt() and 0xFF
            val r = data[at + 1].toInt() and 0xFF
            val g = data[at + 2].toInt() and 0xFF
            val b = data[at + 3].toInt() and 0xFF
            image.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
        }
    }
    return image
}

/**
 * Un PNG delle risorse, scalato a ogni dimensione di [ICON_SIZES] e impacchettato come lo vuole il
 * protocollo (ARGB, un byte per canale). Lista vuota se la risorsa manca o non si legge.
 */
private fun loadPngPixmaps(resource: String): List<TrayPixmap> {
    val pixmaps = runCatching {
        val source = DesktopStatusNotifierController::class.java.getResourceAsStream(resource)
            ?.use { ImageIO.read(it) }
            ?: return@runCatching emptyList<TrayPixmap>()
        ICON_SIZES.map { size ->
            val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val graphics = scaled.createGraphics()
            try {
                graphics.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC,
                )
                graphics.setRenderingHint(
                    RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY,
                )
                graphics.drawImage(source, 0, 0, size, size, null)
            } finally {
                graphics.dispose()
            }
            val argb = ByteArray(size * size * 4)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val pixel = scaled.getRGB(x, y)
                    val at = (y * size + x) * 4
                    argb[at] = (pixel ushr 24).toByte()
                    argb[at + 1] = (pixel ushr 16).toByte()
                    argb[at + 2] = (pixel ushr 8).toByte()
                    argb[at + 3] = pixel.toByte()
                }
            }
            TrayPixmap(size, size, argb)
        }
    }.getOrElse { failure ->
        DesktopTrackLog.log("tray icon $resource failed: ${failure.message}")
        emptyList()
    }
    if (pixmaps.isEmpty()) DesktopTrackLog.log("tray icon $resource not loaded")
    return pixmaps
}

internal fun renderTraySvg(svg: ByteArray, size: Int): TrayPixmap? = runCatching {
    Data.makeFromBytes(svg).use { data ->
        SVGDOM(data).use { dom ->
            dom.setContainerSize(size.toFloat(), size.toFloat())
            Surface.makeRasterN32Premul(size, size).use { surface ->
                // The container size alone does not resize an SVG with absolute dimensions;
                // ignore percentage lengths (e.g. default 100%) so viewBox scaling is preserved.
                val rootWidth = dom.root?.width
                if (rootWidth != null && rootWidth.unit != SVGLengthUnit.PERCENTAGE && rootWidth.value > 0f) {
                    val scale = size / rootWidth.value
                    surface.canvas.scale(scale, scale)
                }
                dom.render(surface.canvas)
                Bitmap().use { bitmap ->
                    bitmap.allocPixels(ImageInfo(size, size, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL))
                    if (!surface.readPixels(bitmap, 0, 0)) return@runCatching null
                    val bytes = bitmap.readPixels() ?: return@runCatching null

                    val argb = ByteArray(size * size * 4)
                    for (pixel in 0 until size * size) {
                        val at = pixel * 4
                        val b = bytes[at]
                        val g = bytes[at + 1]
                        val r = bytes[at + 2]
                        val a = bytes[at + 3]
                        argb[at] = a
                        argb[at + 1] = r
                        argb[at + 2] = g
                        argb[at + 3] = b
                    }
                    TrayPixmap(size, size, argb)
                }
            }
        }
    }
}.getOrNull()

/** A host picks whichever of these suits its bar; offering one forces a rescale. */
private val ICON_SIZES = listOf(22, 32, 48)

internal fun isLinuxSession(): Boolean =
    DesktopPlatform.isLinux
