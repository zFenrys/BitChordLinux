package com.music.bitchord.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopTrayScrollTest {

    @Test fun plasmaStyleDeltasAreNormalisedToNotches() {
        assertEquals(1f, trayScrollNotches(120, "vertical"))
        assertEquals(-1f, trayScrollNotches(-120, "vertical"))
        assertEquals(0.5f, trayScrollNotches(60, "vertical"))
    }

    @Test fun stepStyleDeltasPassThrough() {
        assertEquals(1f, trayScrollNotches(1, "vertical"))
        assertEquals(-2f, trayScrollNotches(-2, "vertical"))
    }

    @Test fun horizontalAndZeroDeltasAreIgnored() {
        assertEquals(0f, trayScrollNotches(120, "horizontal"))
        assertEquals(0f, trayScrollNotches(0, "vertical"))
    }
}
