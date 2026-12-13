package com.music.bitchord.desktop

import androidx.compose.ui.graphics.Color
import java.io.File

/**
 * KDE Plasma's accent colour, read from kdeglobals.
 *
 * Plasma writes the chosen accent into the selection colours (and, for a
 * custom accent, as General/AccentColor). Reading the file directly keeps
 * this dependency-free and works the same on Plasma Wayland and X11; the
 * caller polls it while the option is enabled, so changing the accent in
 * System Settings is picked up without restarting BitChord.
 */
internal object DesktopKdeAccent {
    private fun configFile(): File {
        val configHome = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".config").path
        return File(configHome, "kdeglobals")
    }

    /** Whether there is a KDE colour configuration to follow at all. */
    val isAvailable: Boolean
        get() = DesktopPlatform.isLinux && configFile().isFile

    fun read(): Color? = runCatching {
        val file = configFile()
        if (!file.isFile) return null
        parse(file.readText())
    }.getOrNull()

    internal fun parse(contents: String): Color? {
        var section = ""
        var generalAccent: Color? = null
        var selectionBackground: Color? = null
        var buttonFocus: Color? = null
        for (rawLine in contents.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
            if (line.startsWith('[') && line.endsWith(']')) {
                section = line.substring(1, line.length - 1).trim()
                continue
            }
            val separator = line.indexOf('=')
            if (separator <= 0) continue
            val key = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            when {
                section == "General" && key == "AccentColor" ->
                    generalAccent = parseColor(value)
                section == "Colors:Selection" && key == "BackgroundNormal" ->
                    selectionBackground = parseColor(value)
                section == "Colors:Button" && key == "DecorationFocus" ->
                    buttonFocus = parseColor(value)
            }
        }
        return generalAccent ?: selectionBackground ?: buttonFocus
    }

    private fun parseColor(value: String): Color? {
        val trimmed = value.trim().trim('"')
        if (trimmed.startsWith('#')) {
            val hex = trimmed.removePrefix("#")
            val rgb = hex.toLongOrNull(16) ?: return null
            return when (hex.length) {
                6 -> Color(0xFF000000L or rgb)
                8 -> Color(rgb)
                else -> null
            }
        }
        val parts = trimmed.split(',').map { it.trim().toIntOrNull() ?: return null }
        if (parts.size !in 3..4 || parts.any { it !in 0..255 }) return null
        return Color(
            red = parts[0],
            green = parts[1],
            blue = parts[2],
            alpha = parts.getOrElse(3) { 255 },
        )
    }
}
