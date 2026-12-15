package app.termora.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextStyleTest {
    @Test
    fun test() {
        var textStyle = TextStyle()
        assertFalse(textStyle.bold)
        assertTrue(textStyle.bold(true).bold)


        textStyle = textStyle.foreground(255 * 255 * 2)
        textStyle = textStyle.background(255 * 2)

        assertEquals(textStyle.foreground, 255 * 255 * 2)
        assertEquals(textStyle.background, 255 * 2)
        assertFalse(textStyle.italic)

        textStyle = textStyle.italic(true)
        assertTrue(textStyle.italic)

        val rgbBlack = TextStyle.Default
            .foreground(0, rgb = true)
            .background(12, rgb = true)
            .bold(true)
            .hidden(true)
            .overline(true)
            .underlineStyle(TextStyle.UNDERLINE_CURLY)
        assertTrue(rgbBlack.fgRgb)
        assertTrue(rgbBlack.bgRgb)
        assertEquals(0, rgbBlack.foreground)
        assertEquals(12, rgbBlack.background)
        assertTrue(rgbBlack.hidden)
        assertTrue(rgbBlack.overline)
        assertEquals(TextStyle.UNDERLINE_CURLY, rgbBlack.underlineStyle)
        assertEquals(TextStyle.UNDERLINE_CURLY, rgbBlack.effectiveUnderlineStyle)

        val colorsOnly = rgbBlack.copyOnlyColors()
        assertTrue(colorsOnly.fgRgb)
        assertTrue(colorsOnly.bgRgb)
        assertEquals(0, colorsOnly.foreground)
        assertEquals(12, colorsOnly.background)
        assertFalse(colorsOnly.bold)
        assertFalse(colorsOnly.hidden)
        assertFalse(colorsOnly.overline)
        assertEquals(TextStyle.UNDERLINE_NONE, colorsOnly.underlineStyle)

        val resetFg = rgbBlack.foreground(0)
        assertFalse(resetFg.fgRgb)
        assertTrue(resetFg.bgRgb)

        assertEquals(TextStyle.UNDERLINE_SINGLE, TextStyle.Default.underline(true).effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_DOUBLE, TextStyle.Default.doublyUnderline(true).effectiveUnderlineStyle)
    }
}
