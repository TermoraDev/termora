package app.termora.terminal

import kotlin.math.max

val Char.Companion.Null get() = 0x0000.toChar()
val Char.Companion.Space get() = 0x0020.toChar()
val Char.Companion.SoftHyphen get() = 0x00ad.toChar()
val Char.Companion.ComplexCell get() = 0xFFFC.toChar()

val Char.isNull get() = this == Char.Null
val Char.isSoftHyphen get() = this == Char.SoftHyphen
val Char.isComplexCell get() = this == Char.ComplexCell


fun mk_wcwidth(ucs: Char): Int {
    return mk_wcwidth(ucs.code)
}

// BMP 快速查找表（值偏移 +2，0 表示未缓存，1..4 对应宽度 -1..2）
private val bmpWidthCache = ByteArray(65536)

fun mk_wcwidth(ucs: Int): Int {
    if (ucs in 0..0xFFFF) {
        val cached = bmpWidthCache[ucs].toInt()
        if (cached != 0) return cached - 2
        val w = mk_wcwidth0(ucs)
        bmpWidthCache[ucs] = (w + 2).toByte()
        return w
    }
    return mk_wcwidth0(ucs)
}

private fun isZeroWidthCodePoint(ucs: Int): Boolean {
    if (ucs == 0x00AD) return false
    if (ucs == 0x200D ||
        (ucs in 0x200B..0x200F) ||
        (ucs in 0xFE00..0xFE0F) ||
        (ucs in 0x1160..0x11FF) ||
        (ucs in 0x0300..0x036F) ||
        (ucs in 0x1AB0..0x1AFF) ||
        (ucs in 0x1DC0..0x1DFF) ||
        (ucs in 0x20D0..0x20FF) ||
        (ucs in 0xFE20..0xFE2F) ||
        (ucs in 0xE0100..0xE01EF) ||
        ucs == 0xE0001 ||
        (ucs in 0xE0020..0xE007F)
    ) {
        return true
    }
    val type = Character.getType(ucs)
    return type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt() ||
        type == Character.FORMAT.toInt()
}

private fun isEastAsianWide(ucs: Int): Boolean {
    return ucs >= 0x1100 && (
        ucs <= 0x115F ||
            ucs == 0x2329 || ucs == 0x232A ||
            (ucs in 0x2E80..0xA4CF && ucs != 0x303F) ||
            (ucs in 0xA960..0xA97C) ||
            (ucs in 0xAC00..0xD7A3) ||
            (ucs in 0xF900..0xFAFF) ||
            (ucs in 0xFE10..0xFE19) ||
            (ucs in 0xFE30..0xFE6F) ||
            (ucs in 0xFF00..0xFF60) ||
            (ucs in 0xFFE0..0xFFE6) ||
            (ucs in 0x16FE0..0x18D08) ||
            (ucs in 0x1AFF0..0x1B2FB) ||
            (ucs in 0x20000..0x2FFFD) ||
            (ucs in 0x30000..0x3FFFD)
        )
}

private fun mk_wcwidth0(ucs: Int): Int {
    if (ucs == 0) return 0
    if (ucs < 32 || (ucs in 0x7F..0x9F)) return -1
    if (isZeroWidthCodePoint(ucs)) return 0
    if (isEastAsianWide(ucs)) return 2
    // 单个区域指示符按 1 列计，成对旗帜在 graphemeDisplayWidth 中按 2 列计
    if (ucs !in 0x1F1E6..0x1F1FF && Character.isEmojiPresentation(ucs)) return 2
    return 1
}

fun graphemeDisplayWidth(grapheme: String): Int {
    if (grapheme.isEmpty()) return 0
    if (grapheme.length == 1) {
        return max(0, mk_wcwidth(grapheme[0].code))
    }

    val firstCp = grapheme.codePointAt(0)
    var hasVs15 = false
    var hasVs16 = false
    var hasZwj = false
    var hasKeycap = false
    var hasSkinTone = false
    var riCount = 0

    var idx = 0
    while (idx < grapheme.length) {
        val cp = grapheme.codePointAt(idx)
        when {
            cp == 0xFE0E -> hasVs15 = true
            cp == 0xFE0F -> hasVs16 = true
            cp == 0x200D -> hasZwj = true
            cp == 0x20E3 -> hasKeycap = true
            Character.isEmojiModifier(cp) -> hasSkinTone = true
            cp in 0x1F1E6..0x1F1FF -> riCount++
        }
        idx += Character.charCount(cp)
    }

    if (hasVs15 && !isEastAsianWide(firstCp)) return 1
    if (hasZwj || hasKeycap || riCount >= 2 || hasSkinTone) return 2
    if (hasVs16 && firstCp >= 0x00A0 && (Character.isEmoji(firstCp) || firstCp >= 0x1F000)) return 2
    return max(0, mk_wcwidth(firstCp))
}
