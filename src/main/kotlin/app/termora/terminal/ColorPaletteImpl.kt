package app.termora.terminal

import app.termora.ApplicationScope
import java.awt.Color
import java.util.concurrent.atomic.AtomicLong

interface ColorTheme {

    /**
     * @return rgb 如果返回 [Int.MAX_VALUE] 表示没有匹配到
     */
    fun getColor(color: TerminalColor): Int
}


open class DefaultColorTheme : ColorTheme {
    companion object {
        fun getInstance(): DefaultColorTheme {
            return ApplicationScope.forApplicationScope().getOrCreate(DefaultColorTheme::class) { DefaultColorTheme() }
        }
    }

    override fun getColor(color: TerminalColor): Int {
        when (color) {
            TerminalColor.Normal.BLACK -> return 0x000000
            TerminalColor.Normal.RED -> return 0xcd0000
            TerminalColor.Normal.GREEN -> return 0x00cd00
            TerminalColor.Normal.YELLOW -> return 0xcdcd00
            TerminalColor.Normal.BLUE -> return 0x1e90ff
            TerminalColor.Normal.MAGENTA -> return 0xcd00cd
            TerminalColor.Normal.CYAN -> return 0x00cdcd
            TerminalColor.Normal.WHITE -> return 0xe5e5e5
            TerminalColor.Bright.BLACK -> return 0x4c4c4c
            TerminalColor.Bright.RED -> return 0xff0000
            TerminalColor.Bright.GREEN -> return 0x00ff00
            TerminalColor.Bright.YELLOW -> return 0xffff00
            TerminalColor.Bright.BLUE -> return 0x4682b4
            TerminalColor.Bright.MAGENTA -> return 0xff00ff
            TerminalColor.Bright.CYAN -> return 0x00ffff
            TerminalColor.Bright.WHITE -> return 0xffffff
            TerminalColor.Basic.FOREGROUND -> return 0xffffff
            TerminalColor.Basic.BACKGROUND -> return Color.black.rgb
            TerminalColor.Basic.SELECTION_BACKGROUND -> return 0xc6dcfc
            TerminalColor.Basic.SELECTION_FOREGROUND -> return Color.black.rgb
            TerminalColor.Basic.HYPERLINK -> return 0x255ab4
            TerminalColor.Find.BACKGROUND -> return 0xffff00
            TerminalColor.Cursor.BACKGROUND -> return 0xc7c7c7
            else -> return 0
        }
    }
}

private val ANSI_COLORS = arrayOf(
    TerminalColor.Normal.BLACK,
    TerminalColor.Normal.RED,
    TerminalColor.Normal.GREEN,
    TerminalColor.Normal.YELLOW,
    TerminalColor.Normal.BLUE,
    TerminalColor.Normal.MAGENTA,
    TerminalColor.Normal.CYAN,
    TerminalColor.Normal.WHITE,
    TerminalColor.Bright.BLACK,
    TerminalColor.Bright.RED,
    TerminalColor.Bright.GREEN,
    TerminalColor.Bright.YELLOW,
    TerminalColor.Bright.BLUE,
    TerminalColor.Bright.MAGENTA,
    TerminalColor.Bright.CYAN,
    TerminalColor.Bright.WHITE,
)

open class ColorPaletteImpl(private val terminal: Terminal) : ColorPalette {
    private val xterm256Colors = Array(240, init = { 0 })
    private val theme by lazy { DefaultColorTheme() }
    private val dynamicBasicColors = HashMap<TerminalColor, Int>()
    private val dynamicPaletteColors = IntArray(256) { -1 }
    private val paletteRevision = AtomicLong(0L)

    init {
        for (r in 0 until 6) {
            for (g in 0 until 6) {
                for (b in 0 until 6) {
                    val idx = 36 * r + 6 * g + b
                    val x = getCubeColorValue(r)
                    val y = getCubeColorValue(g)
                    val z = getCubeColorValue(b)
                    xterm256Colors[idx] = 65536 * x + 256 * y + z
                }
            }
        }

        for (gray in 0..23) {
            val a = 10 * gray + 8
            val idx = 216 + gray
            xterm256Colors[idx] = 65536 * a + 256 * a + a
        }
    }

    override fun getTerminal(): Terminal {
        return terminal
    }

    override fun getColor(color: TerminalColor): Int {
        dynamicBasicColors[color]?.let { return it }
        return getTheme().getColor(color)
    }

    open fun getTheme(): ColorTheme {
        return theme
    }

    private fun getColor(index: Int): Int {

        return when (index) {
            0, 1 -> getColor(TerminalColor.Normal.BLACK)
            2 -> getColor(TerminalColor.Normal.RED)
            3 -> getColor(TerminalColor.Normal.GREEN)
            4 -> getColor(TerminalColor.Normal.YELLOW)
            5 -> getColor(TerminalColor.Normal.BLUE)
            6 -> getColor(TerminalColor.Normal.MAGENTA)
            7 -> getColor(TerminalColor.Normal.CYAN)
            8 -> getColor(TerminalColor.Normal.WHITE)

            9 -> getColor(TerminalColor.Bright.BLACK)
            10 -> getColor(TerminalColor.Bright.RED)
            11 -> getColor(TerminalColor.Bright.GREEN)
            12 -> getColor(TerminalColor.Bright.YELLOW)
            13 -> getColor(TerminalColor.Bright.BLUE)
            14 -> getColor(TerminalColor.Bright.MAGENTA)
            15 -> getColor(TerminalColor.Bright.CYAN)
            16 -> getColor(TerminalColor.Bright.WHITE)
            else -> xterm256Colors.getOrElse(index - 16) { getColor(TerminalColor.Normal.WHITE) }
        }
    }


    private fun getCubeColorValue(value: Int): Int {
        return if (value == 0) 0 else (40 * value + 55)
    }


    override fun getXTerm256Color(index: Int): Int {
        val paletteIdx = index - 1
        if (paletteIdx in 0..255) {
            val dynamic = dynamicPaletteColors[paletteIdx]
            if (dynamic >= 0) return dynamic
        }
        if (index <= 16) return getColor(index)
        return xterm256Colors.getOrElse(index - 17) { getColor(TerminalColor.Normal.WHITE) }
    }

    override fun getPaletteColor(index: Int): Int {
        if (index !in 0..255) return Int.MAX_VALUE
        val dynamic = dynamicPaletteColors[index]
        if (dynamic >= 0) return dynamic
        return if (index < ANSI_COLORS.size) {
            getColor(ANSI_COLORS[index])
        } else {
            xterm256Colors[index - 16]
        }
    }

    override fun setPaletteColor(index: Int, rgb: Int) {
        if (index !in 0..255) return
        val clean = rgb and 0xFFFFFF
        dynamicPaletteColors[index] = clean
        if (index < ANSI_COLORS.size) {
            dynamicBasicColors[ANSI_COLORS[index]] = clean
        }
        notifyPaletteChanged()
    }

    override fun resetPaletteColor(index: Int) {
        if (index !in 0..255) return
        var changed = dynamicPaletteColors[index] != -1
        dynamicPaletteColors[index] = -1
        if (index < ANSI_COLORS.size && dynamicBasicColors.remove(ANSI_COLORS[index]) != null) {
            changed = true
        }
        if (changed) notifyPaletteChanged()
    }

    override fun resetAllPaletteColors() {
        var changed = false
        for (i in dynamicPaletteColors.indices) {
            if (dynamicPaletteColors[i] != -1) {
                dynamicPaletteColors[i] = -1
                changed = true
            }
            if (i < ANSI_COLORS.size && dynamicBasicColors.remove(ANSI_COLORS[i]) != null) {
                changed = true
            }
        }
        if (changed) notifyPaletteChanged()
    }

    override fun setDynamicColor(color: TerminalColor, rgb: Int) {
        val clean = rgb and 0xFFFFFF
        dynamicBasicColors[color] = clean
        val ansiIdx = ANSI_COLORS.indexOf(color)
        if (ansiIdx >= 0) {
            dynamicPaletteColors[ansiIdx] = clean
        }
        notifyPaletteChanged()
    }

    override fun resetDynamicColor(color: TerminalColor) {
        var changed = dynamicBasicColors.remove(color) != null
        val ansiIdx = ANSI_COLORS.indexOf(color)
        if (ansiIdx >= 0 && dynamicPaletteColors[ansiIdx] != -1) {
            dynamicPaletteColors[ansiIdx] = -1
            changed = true
        }
        if (changed) notifyPaletteChanged()
    }

    override fun resetAllDynamicColors() {
        var changed = dynamicBasicColors.isNotEmpty()
        dynamicBasicColors.clear()
        for (i in dynamicPaletteColors.indices) {
            if (dynamicPaletteColors[i] != -1) {
                dynamicPaletteColors[i] = -1
                changed = true
            }
        }
        if (changed) notifyPaletteChanged()
    }

    private fun notifyPaletteChanged() {
        terminal.getTerminalModel().setData(DataKey.PaletteChanged, paletteRevision.incrementAndGet())
    }

}
