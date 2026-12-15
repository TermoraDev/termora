package app.termora.terminal

import java.awt.image.BufferedImage
import java.text.BreakIterator
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

internal class RenderedCell(
    val text: String,
    val style: TextStyle,
    val width: Int,
    val underlineColor: Int = -1,
    val hasHyperlink: Boolean = false,
)

class TerminalLine {

    companion object {
        private const val BLINK_MASK = 1L shl 5

        /**
         * 渲染缓存（RenderedCell 数组）的全局上限。滚动历史中的行不会再修改，
         * 若不淘汰，用户滚动浏览过的每一行都会一直持有缓存。按缓存创建顺序淘汰最旧的。
         */
        internal const val MAX_RENDER_CACHED_LINES = 2048
        private val renderCacheOrder = ArrayDeque<Pair<TerminalLine, Array<RenderedCell>>>()

        private fun trackRenderCache(line: TerminalLine, cells: Array<RenderedCell>) {
            synchronized(renderCacheOrder) {
                renderCacheOrder.addLast(line to cells)
                while (renderCacheOrder.size > MAX_RENDER_CACHED_LINES) {
                    val (old, oldCells) = renderCacheOrder.removeFirst()
                    // 仅当该行仍持有同一份缓存时才释放，已被 markDirty 重建的新缓存不受影响
                    if (old.cachedGraphemes === oldCells) old.cachedGraphemes = null
                }
            }
        }

        fun createBlank(cols: Int, attr: TextStyle = TextStyle.Default): TerminalLine {
            val line = TerminalLine()
            line.fill(cols, Char.Null, attr)
            return line
        }
    }

    private val chars = TCharArrayList()
    private val styles = TTextStyleArrayList()
    private var complexCells: HashMap<Int, String>? = null
    private var underlineColors: HashMap<Int, Int>? = null
    private var hyperlinks: HashMap<Int, String>? = null
    private var imageSlices: MutableList<TerminalImageSlice>? = null
    private var _version: Long = 0L
    private var cachedAsciiOnly: Byte = -1
    private var cachedHasBlink: Byte = -1
    private var cachedEffectiveLen: Int = -1
    private var cachedGraphemes: Array<RenderedCell>? = null

    val version: Long get() = _version

    var wrapped = false
        set(value) {
            if (field != value) {
                field = value
                markDirty()
            }
        }

    constructor()
    constructor(chars: List<Pair<Char, TextStyle>>) {
        addChars(chars)
    }

    private fun markDirty() {
        _version++
        cachedAsciiOnly = -1
        cachedHasBlink = -1
        cachedEffectiveLen = -1
        cachedGraphemes = null
        if (complexCells?.isEmpty() == true) complexCells = null
        if (underlineColors?.isEmpty() == true) underlineColors = null
        if (hyperlinks?.isEmpty() == true) hyperlinks = null
        if (imageSlices?.isEmpty() == true) imageSlices = null
    }

    private fun getOrCreateComplexCells(): HashMap<Int, String> {
        return complexCells ?: HashMap<Int, String>().also { complexCells = it }
    }

    private fun getOrCreateUnderlineColors(): HashMap<Int, Int> {
        return underlineColors ?: HashMap<Int, Int>().also { underlineColors = it }
    }

    private fun getOrCreateHyperlinks(): HashMap<Int, String> {
        return hyperlinks ?: HashMap<Int, String>().also { hyperlinks = it }
    }

    internal fun hasComplexCells(): Boolean = complexCells != null && complexCells!!.isNotEmpty()
    internal fun hasUnderlineColors(): Boolean = underlineColors != null && underlineColors!!.isNotEmpty()
    internal fun hasHyperlinks(): Boolean = hyperlinks != null && hyperlinks!!.isNotEmpty()
    internal fun hasImages(): Boolean = imageSlices != null && imageSlices!!.isNotEmpty()
    internal fun imageSlices(): List<TerminalImageSlice>? = imageSlices

    internal fun addImageSlice(slice: TerminalImageSlice) {
        clearImagesInRange(slice.startCol, slice.startCol + slice.colCount)
        val list = imageSlices ?: mutableListOf<TerminalImageSlice>().also { imageSlices = it }
        list.add(slice)
        markDirty()
    }

    internal fun clearImagesInRange(startCol: Int, endColExclusive: Int) {
        val list = imageSlices ?: return
        if (list.isEmpty()) return
        val it = list.iterator()
        var removed = false
        while (it.hasNext()) {
            val s = it.next()
            val sEnd = s.startCol + s.colCount
            if (s.startCol < endColExclusive && sEnd > startCol) {
                it.remove()
                removed = true
            }
        }
        if (removed) {
            markDirty()
        }
    }

    fun size(): Int = chars.size()

    fun charAt(index: Int): Char = chars.get(index)

    fun styleAt(index: Int): TextStyle = styles.getTextStyle(index)

    fun styleValueAt(index: Int): Long = styles.get(index)

    fun cellTextAt(index: Int): String {
        val ch = chars.get(index)
        return when {
            ch.isNull || ch.isSoftHyphen -> ""
            ch.isComplexCell -> complexCells?.get(index) ?: ""
            else -> ch.toString()
        }
    }

    fun underlineColorAt(index: Int): Int {
        return underlineColors?.get(index) ?: -1
    }

    fun hyperlinkAt(index: Int): String? {
        return hyperlinks?.get(index)
    }

    fun fill(count: Int, ch: Char, style: TextStyle) {
        if (count <= 0) return
        chars.fill(count, ch)
        styles.fill(count, style.value)
        markDirty()
    }

    fun addChar(char: Pair<Char, TextStyle>) {
        chars.add(char.first)
        styles.add(char.second)
        markDirty()
    }

    fun addChars(chars: List<Pair<Char, TextStyle>>) {
        if (chars.isEmpty()) return
        for (e in chars) {
            this.chars.add(e.first)
            this.styles.add(e.second)
        }
        markDirty()
    }

    fun appendFrom(other: TerminalLine, fromIndex: Int = 0, toIndex: Int = other.size()) {
        val start = max(0, fromIndex)
        val end = min(toIndex, other.chars.size())
        if (start >= end) return
        val base = chars.size()
        for (idx in start until end) {
            val dest = base + (idx - start)
            chars.add(other.chars.get(idx))
            styles.add(other.styles.get(idx))
            other.complexCells?.get(idx)?.let { getOrCreateComplexCells()[dest] = it }
            other.underlineColors?.get(idx)?.let { getOrCreateUnderlineColors()[dest] = it }
            other.hyperlinks?.get(idx)?.let { getOrCreateHyperlinks()[dest] = it }
        }
        // 重排（合并/切分换行段）时保留起始列落在复制范围内的 Sixel 图像切片，并平移到新位置
        other.imageSlices?.forEach { s ->
            if (s.startCol in start until end) {
                val list = imageSlices ?: mutableListOf<TerminalImageSlice>().also { imageSlices = it }
                list.add(s.copy(startCol = base + (s.startCol - start), colCount = min(s.colCount, end - s.startCol)))
            }
        }
        markDirty()
    }

    private fun ensureCapacity(targetSize: Int) {
        while (chars.size() < targetSize) {
            chars.add(Char.Null)
            styles.add(TextStyle.Default.value)
        }
    }

    private fun isWideHeadAt(line: TerminalLine, idx: Int): Boolean {
        return idx + 1 < line.chars.size() && line.chars.get(idx + 1).isSoftHyphen
    }

    private fun copyMetaInSameLine(srcIndex: Int, dstIndex: Int) {
        val complex = complexCells?.get(srcIndex)
        if (complex != null) {
            getOrCreateComplexCells()[dstIndex] = complex
        } else {
            complexCells?.remove(dstIndex)
        }

        val ul = underlineColors?.get(srcIndex)
        if (ul != null) {
            getOrCreateUnderlineColors()[dstIndex] = ul
        } else {
            underlineColors?.remove(dstIndex)
        }

        val link = hyperlinks?.get(srcIndex)
        if (link != null) {
            getOrCreateHyperlinks()[dstIndex] = link
        } else {
            hyperlinks?.remove(dstIndex)
        }
    }

    fun copyRangeFrom(src: TerminalLine, fromIndex: Int, toIndex: Int) {
        val start = max(0, fromIndex)
        if (start >= toIndex) return
        ensureCapacity(toIndex)
        clearSplitWideCharAtLeft(start)
        clearSplitWideCharAtRight(toIndex)
        clearImagesInRange(start, toIndex)
        val srcSize = src.chars.size()
        for (i in start until toIndex) {
            clearMetaAt(i)
            if (i < srcSize) {
                val ch = src.chars.get(i)
                val sanitizedCh = if ((i == start && ch.isSoftHyphen) ||
                    (i == toIndex - 1 && isWideHeadAt(src, i))
                ) {
                    Char.Space
                } else {
                    ch
                }
                chars.set(i, sanitizedCh)
                styles.set(i, src.styles.get(i))
                if (sanitizedCh == ch) {
                    src.complexCells?.get(i)?.let { getOrCreateComplexCells()[i] = it }
                }
                src.underlineColors?.get(i)?.let { getOrCreateUnderlineColors()[i] = it }
                src.hyperlinks?.get(i)?.let { getOrCreateHyperlinks()[i] = it }
            } else {
                chars.set(i, Char.Null)
                styles.set(i, TextStyle.Default.value)
            }
        }
        markDirty()
    }

    fun slice(fromIndex: Int, toIndex: Int): TerminalLine {
        val line = TerminalLine()
        line.appendFrom(this, fromIndex, toIndex)
        return line
    }

    fun chars(): List<Pair<Char, TextStyle>> {
        val list = ArrayList<Pair<Char, TextStyle>>(this.chars.size())
        for (i in 0 until this.chars.size()) {
            list.add(Pair(this.chars.get(i), this.styles.getTextStyle(i)))
        }
        return list
    }

    fun getText(): String {
        val sb = StringBuilder()

        // 首格为空（Null）但后面仍有文字时（例如 DECLRMM 下的行复制）也要返回文本，Null 视为空格
        if (chars.isEmpty()) {
            return sb.toString()
        }

        for (i in chars.size() - 1 downTo 0) {
            if (chars.get(i).isNull) {
                continue
            }

            for (j in 0..i) {
                val ch = chars.get(j)
                if (ch.isNull) {
                    sb.append(Char.Space)
                } else if (ch.isSoftHyphen) {
                    continue
                } else if (ch.isComplexCell) {
                    sb.append(complexCells?.get(j) ?: "")
                } else {
                    sb.append(ch)
                }
            }

            break
        }

        return sb.toString()
    }


    /**
     * 写入字符
     */
    @JvmOverloads
    fun write(offset: Int, buffer: CharBuffer, srcOffset: Int = 0, srcLength: Int = buffer.size - srcOffset) {
        modifyChars(
            offset,
            srcOffset,
            srcLength,
            buffer
        )
    }

    private fun clearSplitWideCharAtLeft(index: Int) {
        if (index > 0 && index < chars.size() && chars.get(index).isSoftHyphen) {
            chars.set(index - 1, Char.Space)
            clearMetaAt(index - 1)
        }
    }

    private fun clearSplitWideCharAtRight(index: Int) {
        if (index >= 0 && index < chars.size() && chars.get(index).isSoftHyphen) {
            chars.set(index, Char.Space)
            clearMetaAt(index)
        }
    }

    private fun clearMetaAt(index: Int) {
        complexCells?.remove(index)
        underlineColors?.remove(index)
        hyperlinks?.remove(index)
    }

    private fun applyBufferMetaAt(dstIndex: Int, srcIndex: Int, buffer: CharBuffer) {
        val complex = buffer.complexTexts?.get(srcIndex)
        if (complex != null) {
            getOrCreateComplexCells()[dstIndex] = complex
        } else {
            complexCells?.remove(dstIndex)
        }

        if (buffer.underlineColor >= 0) {
            getOrCreateUnderlineColors()[dstIndex] = buffer.underlineColor
        } else {
            underlineColors?.remove(dstIndex)
        }

        if (buffer.hyperlink.isNotEmpty()) {
            getOrCreateHyperlinks()[dstIndex] = buffer.hyperlink
        } else {
            hyperlinks?.remove(dstIndex)
        }
    }

    /**
     * @param offset 从哪一个元素的哪一个下标开始
     */
    private fun modifyChars(offset: Int, srcOffset: Int, count: Int, buffer: CharBuffer) {
        if (offset < 0 || srcOffset < 0 || count <= 0 || srcOffset >= buffer.size) return
        val actualCount = min(count, buffer.size - srcOffset)
        if (actualCount <= 0) return

        for (i in 0 until offset) {
            if (chars.size() > i) {
                if (chars.get(i).isNull) {
                    chars.set(i, Char.Space)
                }
            } else {
                chars.add(Char.Space)
                styles.add(TextStyle.Default.value)
            }
        }

        // 覆盖宽字符右半格时清理左半格，覆盖左半格（右端落在 SoftHyphen 上）时清理右半格
        clearSplitWideCharAtLeft(offset)
        clearSplitWideCharAtRight(offset + actualCount)
        clearImagesInRange(offset, offset + actualCount)

        for (i in 0 until actualCount) {
            val index = offset + i
            val srcIdx = srcOffset + i
            if (index >= chars.size()) {
                chars.add(buffer.chars[srcIdx])
                styles.add(buffer.style)
            } else {
                chars.set(index, buffer.chars[srcIdx])
                styles.set(index, buffer.style)
            }
            applyBufferMetaAt(index, srcIdx, buffer)
        }
        markDirty()
    }

    internal fun effectiveLength(): Int {
        val cached = cachedEffectiveLen
        if (cached >= 0) return cached
        var end = chars.size()
        while (end > 0) {
            val idx = end - 1
            if (chars.get(idx) == Char.Null && styles.get(idx) == 0L &&
                underlineColorAt(idx) < 0 && hyperlinkAt(idx) == null
            ) {
                end--
            } else {
                break
            }
        }
        cachedEffectiveLen = end
        return end
    }

    fun isAsciiOnly(): Boolean {
        val cached = cachedAsciiOnly
        if (cached >= 0) return cached == 1.toByte()
        if (hasComplexCells()) {
            cachedAsciiOnly = 0
            return false
        }
        val len = effectiveLength()
        var ascii = true
        for (i in 0 until len) {
            val c = chars.get(i)
            if (c != Char.Null && c.code !in 0x20..0x7E) {
                ascii = false
                break
            }
        }
        cachedAsciiOnly = if (ascii) 1 else 0
        return ascii
    }

    fun hasBlink(): Boolean {
        val cached = cachedHasBlink
        if (cached >= 0) return cached == 1.toByte()
        val len = effectiveLength()
        var blink = false
        for (i in 0 until len) {
            if ((styles.get(i) and BLINK_MASK) != 0L) {
                blink = true
                break
            }
        }
        cachedHasBlink = if (blink) 1 else 0
        return blink
    }

    internal fun renderedCells(): Array<RenderedCell> {
        cachedGraphemes?.let { return it }
        val len = effectiveLength()
        if (len == 0) {
            val empty = emptyArray<RenderedCell>()
            cachedGraphemes = empty
            return empty
        }
        val result = ArrayList<RenderedCell>(len)
        val hasComplex = hasComplexCells()
        val hasUl = hasUnderlineColors()
        val hasLinks = hasHyperlinks()
        var i = 0
        while (i < len) {
            val rawCh = chars.get(i)
            val style = TextStyle(styles.get(i))
            val ulColor = if (hasUl) underlineColorAt(i) else -1
            val hasLink = hasLinks && hyperlinkAt(i) != null

            if (rawCh.isSoftHyphen) {
                result.add(RenderedCell(" ", style, 1, ulColor, hasLink))
                i++
                continue
            }

            if (rawCh.isComplexCell && hasComplex) {
                val text = complexCells?.get(i) ?: " "
                val width = if (i + 1 < len && chars.get(i + 1).isSoftHyphen) {
                    i += 2
                    2
                } else {
                    i++
                    max(1, graphemeDisplayWidth(text))
                }
                result.add(RenderedCell(text, style, width, ulColor, hasLink))
                continue
            }

            val ch = if (rawCh.isNull) Char.Space else rawCh
            if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(chars.get(i + 1))) {
                val text = String(charArrayOf(ch, chars.get(i + 1)))
                result.add(RenderedCell(text, style, 2, ulColor, hasLink))
                i += 2
                continue
            }

            if (i + 1 < len && chars.get(i + 1).isSoftHyphen) {
                result.add(RenderedCell(ch.toString(), style, 2, ulColor, hasLink))
                i += 2
            } else {
                result.add(RenderedCell(ch.toString(), style, 1, ulColor, hasLink))
                i++
            }
        }
        val array = result.toTypedArray()
        cachedGraphemes = array
        trackRenderCache(this, array)
        return array
    }

    fun characters(): MutableList<Triple<String, TextStyle, Int>> {
        val cells = renderedCells()
        val trailing = chars.size() - effectiveLength()
        val characters = ArrayList<Triple<String, TextStyle, Int>>(cells.size + trailing)
        for (cell in cells) {
            characters.add(Triple(cell.text, cell.style, cell.width))
        }
        for (k in 0 until trailing) {
            characters.add(Triple(" ", TextStyle.Default, 1))
        }
        return characters
    }

    private fun <V> shiftMapLeft(map: HashMap<Int, V>?, offset: Int, count: Int) {
        if (map == null || map.isEmpty()) return
        val cutoff = offset + count
        val shifted = ArrayList<Pair<Int, V>>()
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val key = e.key
            if (key >= offset) {
                it.remove()
                if (key >= cutoff) {
                    shifted.add((key - count) to e.value)
                }
            }
        }
        for ((k, v) in shifted) {
            map[k] = v
        }
    }

    private fun <V> shiftMapRight(map: HashMap<Int, V>?, offset: Int, count: Int, cols: Int) {
        if (map == null || map.isEmpty()) return
        val shifted = ArrayList<Pair<Int, V>>()
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val key = e.key
            if (key >= offset) {
                it.remove()
                val newKey = key + count
                if (newKey < cols) {
                    shifted.add(newKey to e.value)
                }
            }
        }
        for ((k, v) in shifted) {
            map[k] = v
        }
    }

    /**
     * 删除字符，删除字符之后，后面的元素会向前推进。
     *
     * @see [eraseChars]
     */
    fun deleteChars(offset: Int, count: Int, c: Pair<Char, TextStyle>) {
        if (count <= 0 || offset < 0 || offset >= chars.size()) return
        val actualCount = min(count, chars.size() - offset)
        clearSplitWideCharAtLeft(offset)
        clearSplitWideCharAtRight(offset + actualCount)
        clearImagesInRange(offset, Int.MAX_VALUE)
        for (i in 0 until actualCount) {
            chars.remove(offset)
            styles.remove(offset)

            chars.add(c.first)
            styles.add(c.second)
        }
        shiftMapLeft(complexCells, offset, actualCount)
        shiftMapLeft(underlineColors, offset, actualCount)
        shiftMapLeft(hyperlinks, offset, actualCount)
        markDirty()
    }

    /**
     * 擦除字符，如果擦除的字符原本有字符那么就用空格代替。如果一旦超出原有的字符的长度，那么只保留样式
     */
    fun eraseChars(offset: Int, count: Int, attr: TextStyle) {
        val actual = actualCount()
        val ch = if (offset + count >= actual) Char.Null else Char.Space
        eraseChars(offset, count, ch, attr)
    }

    /**
     * 擦除字符，如果擦除的字符原本有字符那么就用空格代替。如果一旦超出原有的字符的长度，那么只保留样式
     */
    fun eraseChars(offset: Int, count: Int, c: Pair<Char, TextStyle>) {
        eraseChars(offset, count, c.first, c.second)
    }

    /**
     * 擦除字符，如果擦除的字符原本有字符那么就用空格代替。如果一旦超出原有的字符的长度，那么只保留样式
     */
    fun eraseChars(offset: Int, count: Int, ch: Char, style: TextStyle) {
        if (count <= 0) return
        val start = max(0, offset)
        val end = min(offset + count, chars.size())
        if (start >= end) return

        clearSplitWideCharAtLeft(start)
        clearSplitWideCharAtRight(end)
        clearImagesInRange(start, end)

        for (idx in start until end) {
            chars.set(idx, ch)
            styles.set(idx, style.value)
            clearMetaAt(idx)
        }
        markDirty()
    }

    /**
     * 插入字符
     */
    @JvmOverloads
    fun insertChars(
        offset: Int,
        cols: Int,
        buffer: CharBuffer,
        srcOffset: Int = 0,
        srcLength: Int = buffer.size - srcOffset,
    ) {
        if (srcOffset < 0 || srcLength <= 0 || srcOffset >= buffer.size || offset < 0 || cols <= 0) return
        val available = min(srcLength, buffer.size - srcOffset)
        while (chars.size() < offset) {
            chars.add(Char.Space)
            styles.add(TextStyle.Default.value)
        }
        clearSplitWideCharAtLeft(offset)
        clearSplitWideCharAtRight(offset)
        clearImagesInRange(offset, Int.MAX_VALUE)
        val insertCount = min(available, max(0, cols - offset))
        if (insertCount <= 0) return

        shiftMapRight(complexCells, offset, insertCount, cols)
        shiftMapRight(underlineColors, offset, insertCount, cols)
        shiftMapRight(hyperlinks, offset, insertCount, cols)

        for (i in 0 until insertCount) {
            val idx = offset + i
            val srcIdx = srcOffset + i
            chars.insert(idx, buffer.chars[srcIdx])
            styles.insert(idx, buffer.style)
            while (chars.size() > cols) {
                chars.remove(chars.size() - 1)
                styles.remove(styles.size() - 1)
            }
            applyBufferMetaAt(idx, srcIdx, buffer)
        }
        if (chars.size() == cols) {
            val lastCh = chars.get(cols - 1)
            val lastIsWide = if (lastCh.isComplexCell) {
                graphemeDisplayWidth(complexCells?.get(cols - 1) ?: "") == 2
            } else {
                mk_wcwidth(lastCh) == 2
            }
            if (lastIsWide) {
                chars.set(cols - 1, Char.Space)
                complexCells?.remove(cols - 1)
            }
        }
        markDirty()
    }

    @JvmOverloads
    fun insertCharsInRange(
        offset: Int,
        rightLimitExclusive: Int,
        buffer: CharBuffer,
        srcOffset: Int = 0,
        srcLength: Int = buffer.size - srcOffset,
    ) {
        if (srcOffset < 0 || srcLength <= 0 || srcOffset >= buffer.size || offset < 0 || offset >= rightLimitExclusive) return
        val available = min(srcLength, buffer.size - srcOffset)
        ensureCapacity(rightLimitExclusive)
        clearSplitWideCharAtLeft(offset)
        clearSplitWideCharAtRight(offset)
        clearSplitWideCharAtRight(rightLimitExclusive)
        clearImagesInRange(offset, rightLimitExclusive)
        val span = rightLimitExclusive - offset
        val insertCount = min(available, span)
        if (insertCount <= 0) return

        for (dst in rightLimitExclusive - 1 downTo offset + insertCount) {
            val src = dst - insertCount
            chars.set(dst, chars.get(src))
            styles.set(dst, styles.get(src))
            copyMetaInSameLine(src, dst)
        }
        if (insertCount < span) {
            val tailIdx = rightLimitExclusive - 1
            val lastCh = chars.get(tailIdx)
            val lastIsWide = if (lastCh.isComplexCell) {
                graphemeDisplayWidth(complexCells?.get(tailIdx) ?: "") == 2
            } else {
                !lastCh.isSoftHyphen && !lastCh.isNull && mk_wcwidth(lastCh) == 2
            }
            if (lastIsWide) {
                chars.set(tailIdx, Char.Space)
                complexCells?.remove(tailIdx)
            }
        }
        for (i in 0 until insertCount) {
            val idx = offset + i
            val srcIdx = srcOffset + i
            chars.set(idx, buffer.chars[srcIdx])
            styles.set(idx, buffer.style.value)
            applyBufferMetaAt(idx, srcIdx, buffer)
        }
        markDirty()
    }

    fun deleteCharsInRange(offset: Int, rightLimitExclusive: Int, count: Int, blank: Pair<Char, TextStyle>) {
        if (count <= 0 || offset < 0 || offset >= rightLimitExclusive) return
        val limit = min(rightLimitExclusive, chars.size())
        if (offset >= limit) return
        val actualCount = min(count, limit - offset)
        clearSplitWideCharAtLeft(offset)
        clearSplitWideCharAtRight(offset + actualCount)
        clearSplitWideCharAtRight(rightLimitExclusive)
        clearImagesInRange(offset, rightLimitExclusive)

        for (dst in offset until limit - actualCount) {
            val src = dst + actualCount
            chars.set(dst, chars.get(src))
            styles.set(dst, styles.get(src))
            copyMetaInSameLine(src, dst)
        }
        for (dst in limit - actualCount until limit) {
            chars.set(dst, blank.first)
            styles.set(dst, blank.second.value)
            clearMetaAt(dst)
        }
        markDirty()
    }

    fun actualCount(): Int {
        for (i in chars.size() - 1 downTo 0) {
            if (!chars.get(i).isNull) {
                return i + 1
            }
        }
        return 0
    }

    override fun toString(): String {
        return getText()
    }

}

class CharBuffer : Iterable<Char> {

    companion object {
        private val breakIterator = ThreadLocal.withInitial { BreakIterator.getCharacterInstance(Locale.ROOT) }

        /** 由同一个字素分段器决定新批次有多少 UTF-16 单元属于上一格。 */
        internal fun continuationLength(previous: String, text: String): Int {
            val iterator = breakIterator.get()
            iterator.setText(previous + text)
            iterator.first()
            return (iterator.next() - previous.length).coerceAtLeast(0)
        }

        private fun isAsciiPrintable(text: String): Boolean {
            for (i in 0 until text.length) {
                val code = text[i].code
                if (code !in 0x20..0x7E) {
                    return false
                }
            }
            return true
        }
    }

    val size get() = chars.size
    val chars: CharArray
    val style: TextStyle
    val underlineColor: Int
    val hyperlink: String
    internal val complexTexts: HashMap<Int, String>?
    internal val lastGrapheme: String

    private constructor(
        chars: CharArray,
        style: TextStyle,
        underlineColor: Int,
        hyperlink: String,
        complexTexts: HashMap<Int, String>?,
        lastGrapheme: String,
    ) {
        this.chars = chars
        this.style = style
        this.underlineColor = underlineColor
        this.hyperlink = hyperlink
        this.complexTexts = complexTexts
        this.lastGrapheme = lastGrapheme
    }

    constructor(chars: CharArray, style: TextStyle) : this(chars, style, -1, "", null, "")

    @JvmOverloads
    constructor(
        text: String,
        style: TextStyle,
        underlineColor: Int = -1,
        hyperlink: String = "",
    ) {
        this.style = style
        this.underlineColor = underlineColor
        this.hyperlink = hyperlink
        if (isAsciiPrintable(text)) {
            this.chars = text.toCharArray()
            this.complexTexts = null
            this.lastGrapheme = if (text.isEmpty()) "" else text[text.length - 1].toString()
        } else {
            val out = TCharArrayList()
            var map: HashMap<Int, String>? = null
            var prevCellStart = -1
            var lastG = ""
            val it = breakIterator.get()
            it.setText(text)
            var start = it.first()
            var end = it.next()
            while (end != BreakIterator.DONE) {
                val g = text.substring(start, end)
                val w = graphemeDisplayWidth(g)
                if (w == 0) {
                    if (prevCellStart >= 0) {
                        val base = if (out.get(prevCellStart).isComplexCell) {
                            map?.get(prevCellStart) ?: ""
                        } else {
                            out.get(prevCellStart).toString()
                        }
                        val combined = base + g
                        out.set(prevCellStart, Char.ComplexCell)
                        if (map == null) map = HashMap()
                        map[prevCellStart] = combined
                        val newW = graphemeDisplayWidth(combined)
                        val nextIdx = prevCellStart + 1
                        if (newW == 2 && (nextIdx >= out.size() || !out.get(nextIdx).isSoftHyphen)) {
                            out.insert(nextIdx, Char.SoftHyphen)
                        }
                        lastG = combined
                    }
                    start = end
                    end = it.next()
                    continue
                }

                val cellIdx = out.size()
                prevCellStart = cellIdx
                lastG = g
                if (g.length == 1 && !g[0].isComplexCell && !g[0].isSoftHyphen && !g[0].isNull) {
                    out.add(g[0])
                } else {
                    out.add(Char.ComplexCell)
                    if (map == null) map = HashMap()
                    map[cellIdx] = g
                }
                if (w == 2) {
                    out.add(Char.SoftHyphen)
                }
                start = end
                end = it.next()
            }
            this.chars = out.toCharArray()
            this.complexTexts = map
            this.lastGrapheme = lastG
        }
    }

    fun chunked(offset: Int, length: Int): CharBuffer {
        var subMap: HashMap<Int, String>? = null
        val srcMap = complexTexts
        if (srcMap != null && length > 0) {
            val end = offset + length
            for ((k, v) in srcMap) {
                if (k in offset until end) {
                    if (subMap == null) subMap = HashMap()
                    subMap[k - offset] = v
                }
            }
        }
        return CharBuffer(
            chars = chars.copyOfRange(offset, offset + length),
            style = style,
            underlineColor = underlineColor,
            hyperlink = hyperlink,
            complexTexts = subMap,
            lastGrapheme = lastGrapheme,
        )
    }

    fun isEmpty(): Boolean {
        return size == 0
    }

    override fun iterator(): Iterator<Char> {
        return chars.iterator()
    }

}
