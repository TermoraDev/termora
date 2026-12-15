package app.termora.terminal

/**
 * example: echo -e "\e[1;5;3;9;4;91mHello World\e[0m"
 */
@JvmInline
value class TextStyle(val value: Long) {

    companion object {
        val Default = TextStyle()
        const val UNDERLINE_NONE = 0
        const val UNDERLINE_SINGLE = 1
        const val UNDERLINE_DOUBLE = 2
        const val UNDERLINE_CURLY = 3
        const val UNDERLINE_DOTTED = 4
        const val UNDERLINE_DASHED = 5
    }

    constructor() : this(0)

    // 前景
    val foreground: Int get() = (value shr 40).toInt() and 0xFFFFFF

    // 背景
    val background: Int get() = (value shr 16).toInt() and 0xFFFFFF

    // 加粗
    val bold: Boolean get() = (value shr 0 and 1L) == 1L

    // 斜体
    val italic: Boolean get() = (value shr 1 and 1L) == 1L

    // 下划线
    val underline: Boolean get() = (value shr 2 and 1L) == 1L

    // 颜色反转
    val inverse: Boolean get() = (value shr 3 and 1L) == 1L

    // 删除线
    val lineThrough: Boolean get() = (value shr 4 and 1L) == 1L

    // 闪烁
    val blink: Boolean get() = (value shr 5 and 1L) == 1L

    // 昏暗
    val dim: Boolean get() = (value shr 6 and 1L) == 1L

    // 双下划线
    val doublyUnderline: Boolean get() = (value shr 7 and 1L) == 1L

    // 前景色是否为显式 24-bit RGB（避免 0x000000..0x000010 与默认色/ANSI16 索引冲突）
    val fgRgb: Boolean get() = (value shr 8 and 1L) == 1L

    // 背景色是否为显式 24-bit RGB
    val bgRgb: Boolean get() = (value shr 9 and 1L) == 1L

    // 隐藏字符（SGR 8）
    val hidden: Boolean get() = (value shr 10 and 1L) == 1L

    // 上划线（SGR 53）
    val overline: Boolean get() = (value shr 11 and 1L) == 1L

    // 下划线样式（SGR 4:0..5）
    val underlineStyle: Int get() = ((value shr 12) and 0x7L).toInt()

    // 统一计算有效下划线样式，兼容旧版 underline/doublyUnderline 布尔位
    val effectiveUnderlineStyle: Int
        get() = when {
            underlineStyle != UNDERLINE_NONE -> underlineStyle
            doublyUnderline -> UNDERLINE_DOUBLE
            underline -> UNDERLINE_SINGLE
            else -> UNDERLINE_NONE
        }

    fun foreground(foreground: Int): TextStyle {
        return copy(foreground = foreground, fgRgb = false)
    }

    fun foreground(foreground: Int, rgb: Boolean): TextStyle {
        return copy(foreground = foreground, fgRgb = rgb)
    }

    fun background(background: Int): TextStyle {
        return copy(background = background, bgRgb = false)
    }

    fun background(background: Int, rgb: Boolean): TextStyle {
        return copy(background = background, bgRgb = rgb)
    }

    fun bold(bold: Boolean): TextStyle {
        return copy(bold = bold)
    }

    fun italic(italic: Boolean): TextStyle {
        return copy(italic = italic)
    }

    fun underline(underline: Boolean): TextStyle {
        return copy(underline = underline)
    }

    fun inverse(inverse: Boolean): TextStyle {
        return copy(inverse = inverse)
    }

    fun lineThrough(lineThrough: Boolean): TextStyle {
        return copy(lineThrough = lineThrough)
    }

    fun blink(blink: Boolean): TextStyle {
        return copy(blink = blink)
    }

    fun dim(dim: Boolean): TextStyle {
        return copy(dim = dim)
    }

    fun doublyUnderline(doublyUnderline: Boolean): TextStyle {
        return copy(doublyUnderline = doublyUnderline)
    }

    fun fgRgb(fgRgb: Boolean): TextStyle {
        return copy(fgRgb = fgRgb)
    }

    fun bgRgb(bgRgb: Boolean): TextStyle {
        return copy(bgRgb = bgRgb)
    }

    fun hidden(hidden: Boolean): TextStyle {
        return copy(hidden = hidden)
    }

    fun overline(overline: Boolean): TextStyle {
        return copy(overline = overline)
    }

    fun underlineStyle(underlineStyle: Int): TextStyle {
        return copy(underlineStyle = underlineStyle)
    }

    fun copyOnlyColors(): TextStyle {
        return TextStyle().copy(
            foreground = foreground,
            background = background,
            fgRgb = fgRgb,
            bgRgb = bgRgb,
        )
    }

    fun copy(
        foreground: Int = this.foreground,
        background: Int = this.background,
        bold: Boolean = this.bold,
        italic: Boolean = this.italic,
        underline: Boolean = this.underline,
        lineThrough: Boolean = this.lineThrough,
        inverse: Boolean = this.inverse,
        blink: Boolean = this.blink,
        dim: Boolean = this.dim,
        doublyUnderline: Boolean = this.doublyUnderline,
        fgRgb: Boolean = this.fgRgb,
        bgRgb: Boolean = this.bgRgb,
        hidden: Boolean = this.hidden,
        overline: Boolean = this.overline,
        underlineStyle: Int = this.underlineStyle,
    ): TextStyle {
        var value: Long = 0

        value = value or ((foreground.toLong() and 0xFFFFFFL) shl 40)
        value = value or ((background.toLong() and 0xFFFFFFL) shl 16)

        if (bold)
            value = value or (1L shl 0)
        if (italic)
            value = value or (1L shl 1)
        if (underline)
            value = value or (1L shl 2)
        if (inverse)
            value = value or (1L shl 3)
        if (lineThrough)
            value = value or (1L shl 4)
        if (blink)
            value = value or (1L shl 5)
        if (dim)
            value = value or (1L shl 6)
        if (doublyUnderline)
            value = value or (1L shl 7)
        if (fgRgb)
            value = value or (1L shl 8)
        if (bgRgb)
            value = value or (1L shl 9)
        if (hidden)
            value = value or (1L shl 10)
        if (overline)
            value = value or (1L shl 11)
        value = value or ((underlineStyle.toLong() and 0x7L) shl 12)

        return TextStyle(value)
    }
}
