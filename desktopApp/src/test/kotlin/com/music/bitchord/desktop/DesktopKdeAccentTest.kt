package com.music.bitchord.desktop

import androidx.compose.ui.graphics.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopKdeAccentTest {

    @Test
    fun `reads the selection background as the Plasma accent`() {
        val contents = """
            [Colors:Selection]
            BackgroundAlternate=29,153,243
            BackgroundNormal=61,174,233
            ForegroundNormal=255,255,255
        """.trimIndent()

        assertEquals(Color(61, 174, 233), DesktopKdeAccent.parse(contents))
    }

    @Test
    fun `custom accent wins over selection colours`() {
        val contents = """
            [General]
            AccentColor=145,65,172

            [Colors:Selection]
            BackgroundNormal=61,174,233
        """.trimIndent()

        assertEquals(Color(145, 65, 172), DesktopKdeAccent.parse(contents))
    }

    @Test
    fun `falls back to button focus and rejects malformed colours`() {
        assertEquals(
            Color(0xFF3DAEE9),
            DesktopKdeAccent.parse("[Colors:Button]\nDecorationFocus=#3daee9\n"),
        )
        assertNull(DesktopKdeAccent.parse("[Colors:Selection]\nBackgroundNormal=999,0,0\n"))
        assertNull(DesktopKdeAccent.parse("[General]\nColorScheme=BreezeDark\n"))
    }

    @Test
    fun `accent replaces only accent tokens and picks readable ink`() {
        val accent = Color(61, 174, 233)
        val palette = DesktopTheme.withAccent(DARK_PALETTE, accent)

        assertEquals(accent, palette.accent)
        assertEquals(accent, palette.navAccent)
        assertEquals(Color.White, palette.onAccent)
        assertEquals(DARK_PALETTE.background, palette.background)
        assertEquals(DARK_PALETTE.foreground, palette.foreground)
        assertEquals(Color.Black, DesktopTheme.withAccent(DARK_PALETTE, Color(250, 220, 80)).onAccent)
    }
}
