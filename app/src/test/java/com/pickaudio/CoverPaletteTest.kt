package com.pickaudio

import com.pickaudio.ui.theme.selectAmbientAccentArgb
import org.junit.Assert.*
import org.junit.Test

class CoverPaletteTest {
    @Test fun picksDominantColorfulHueAndIgnoresNeutralOrTransparentPixels() {
        val red = 0xFFE03030.toInt()
        val blue = 0xFF2060D8.toInt()
        val grey = 0xFF808080.toInt()
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val transparentRed = 0x00FF0000

        val pixels = IntArray(40) { grey } +
            IntArray(20) { white } +
            IntArray(20) { black } +
            IntArray(20) { transparentRed } +
            IntArray(4) { red } +
            IntArray(10) { blue }

        val picked = selectAmbientAccentArgb(pixels)
        assertNotNull(picked)
        val r = (picked!! ushr 16) and 0xFF
        val g = (picked ushr 8) and 0xFF
        val b = picked and 0xFF
        assertTrue("Expected blue-dominant accent, got r=$r g=$g b=$b", b > r && b > g)
    }

    @Test fun returnsNullForMonochromeOrEmptyPixels() {
        assertNull(selectAmbientAccentArgb(IntArray(0)))
        assertNull(selectAmbientAccentArgb(IntArray(16) { 0xFF808080.toInt() }))
        assertNull(selectAmbientAccentArgb(IntArray(16) { 0xFF050505.toInt() }))
        assertNull(selectAmbientAccentArgb(IntArray(16) { 0xFFFAFAFA.toInt() }))
    }
}
