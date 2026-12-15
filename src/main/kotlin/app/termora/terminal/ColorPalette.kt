package app.termora.terminal

interface TerminalColor {

    companion object {
        private fun generator(): TerminalColor {
            return object : TerminalColor {}
        }
    }

    object Find {
        val BACKGROUND = generator()
        val FOREGROUND = generator()
    }

    object Basic {
        val BACKGROUND = generator()
        val FOREGROUND = generator()

        val SELECTION_FOREGROUND = generator()
        val SELECTION_BACKGROUND = generator()

        val HYPERLINK = generator()

    }

    object Cursor {
        val BACKGROUND = generator()
    }

    object Normal {
        val BLACK = generator()
        val RED = generator()
        val GREEN = generator()
        val YELLOW = generator()
        val BLUE = generator()
        val MAGENTA = generator()
        val CYAN = generator()
        val WHITE = generator()
    }

    object Bright {
        val BLACK = generator()
        val RED = generator()
        val GREEN = generator()
        val YELLOW = generator()
        val BLUE = generator()
        val MAGENTA = generator()
        val CYAN = generator()
        val WHITE = generator()
    }

}

interface ColorPalette {
    fun getTerminal(): Terminal

    /**
     * @return rgb
     */
    fun getColor(color: TerminalColor): Int

    /**
     * 根据索引获取颜色
     * @return rgb
     */
    fun getXTerm256Color(index: Int): Int

    /**
     * 按 0..255 索引获取动态或默认调色板颜色
     * @return 24-bit rgb，越界返回 [Int.MAX_VALUE]
     */
    fun getPaletteColor(index: Int): Int {
        return if (index in 0..255) getXTerm256Color(index + 1) else Int.MAX_VALUE
    }

    /** 设置 0..255 动态调色板颜色 */
    fun setPaletteColor(index: Int, rgb: Int) {}

    /** 重置指定 0..255 动态调色板颜色 */
    fun resetPaletteColor(index: Int) {}

    /** 重置全部 0..255 动态调色板颜色 */
    fun resetAllPaletteColors() {}

    /** 设置动态基础色（前景 / 背景 / 光标等） */
    fun setDynamicColor(color: TerminalColor, rgb: Int) {}

    /** 重置指定动态基础色 */
    fun resetDynamicColor(color: TerminalColor) {}

    /** 重置全部动态颜色（调色板与基础色，用于 RIS） */
    fun resetAllDynamicColors() {}

}
