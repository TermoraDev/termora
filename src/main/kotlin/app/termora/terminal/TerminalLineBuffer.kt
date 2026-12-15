package app.termora.terminal

import org.slf4j.LoggerFactory
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class TerminalLineBuffer(
    private val terminal: Terminal,
    val isAlternateScreenBuffer: Boolean
) {
    /**
     * 当前可视区域的行
     */
    private val screen = ArrayDeque<TerminalLine>()

    // AlternateScreenBuffer 模式没有历史
    // history lines
    private val buffer = HistoryBuffer()

    private val cursorModel get() = terminal.getCursorModel()
    private val terminalModel get() = terminal.getTerminalModel()
    private val currentTextStyle get() = terminalModel.getData(DataKey.TextStyle)
    private val scrollingModel get() = terminal.getScrollingModel()
    private var resizing = false

    /** xenl 延迟换行标记：写入最后一列时停留在 cols 并置位，下一可打印字符才真正换行 */
    internal var pendingWrap: Boolean = false
        set(value) {
            field = value
            // 光标移动和擦除都会取消行尾状态。
            wroteLastColumnWithoutWrap = false
            pendingEmoji = null
        }
    private var wroteLastColumnWithoutWrap = false
    private var lastGraphicText: String = ""

    /** 只有批末的双列 Emoji 可能被下一批的 VS15 改成单列。 */
    private class PendingEmoji(
        val before: TerminalLine,
        val start: Int,
        val end: Int,
        val position: Position,
        val wrapped: Boolean,
        val scrolledOut: TerminalLine?,
        val style: TextStyle,
        val underlineColor: Int,
        val hyperlink: String,
    )

    private var pendingEmoji: PendingEmoji? = null
        set(value) {
            val previous = field
            field = value
            if (previous?.scrolledOut != null) buffer.finishEviction()
        }

    companion object {
        private val log = LoggerFactory.getLogger(TerminalLineBuffer::class.java)

        private fun isPureAscii(text: String): Boolean {
            for (i in 0 until text.length) {
                if (text[i].code >= 0x80) return false
            }
            return true
        }
    }

    internal fun getLastGraphicText(): String = lastGraphicText

    internal fun getHistoryLineCount(): Int = buffer.size

    internal fun resetTransientState() {
        pendingWrap = false
        lastGraphicText = ""
    }

    private inner class HistoryBuffer {
        private val deque = ArrayDeque<TerminalLine>()
        private var provisionalScroll = false
        private var displaced: TerminalLine? = null

        fun wrapEmoji(wrap: () -> Unit) {
            provisionalScroll = true
            try {
                wrap()
            } finally {
                provisionalScroll = false
            }
        }

        // VS15 可能撤销这次滚屏。确认淘汰后才移动选区、提示符和高亮位置。
        fun finishEviction(undo: Boolean = false) {
            val oldest = displaced ?: return
            displaced = null
            if (undo) deque.addFirst(oldest) else notifyOverflow(1)
        }

        val size: Int get() = deque.size

        operator fun get(index: Int): TerminalLine = deque[index]

        fun clear() {
            deque.clear()
        }

        fun removeLast(): TerminalLine = deque.removeLast()

        fun add(element: TerminalLine) {
            if (isAlternateScreenBuffer) return
            deque.addLast(element)
            trimOverflow()
        }

        fun addAll(elements: Collection<TerminalLine>) {
            if (isAlternateScreenBuffer || elements.isEmpty()) return
            deque.addAll(elements)
            trimOverflow()
        }

        private fun trimOverflow() {
            if (resizing) return
            val maxRows = terminalModel.getMaxRows()
            val overflow = deque.size - maxRows
            if (provisionalScroll && overflow == 1) {
                displaced = deque.removeFirst()
                return
            }
            if (overflow > 0) {
                repeat(overflow) {
                    deque.removeFirst()
                }
                notifyOverflow(overflow)
            }
        }

        private fun notifyOverflow(overflow: Int) {
            if (!isAlternateScreenBuffer && terminalModel.hasData(DataKey.SemanticPrompts)) {
                terminalModel.getData(DataKey.SemanticPrompts).shiftLines(overflow)
            }
            terminalModel.setData(DocumentImpl.OverflowLines, overflow)
        }
    }

    private val currentTerminalLine: TerminalLine
        get() {
            val y = cursorModel.getPosition().y - 1
            while (y >= screen.size) {
                grow(screen)
            }
            return screen[y]
        }

    fun getText(): String {
        val sb = StringBuilder()
        val count = getLineCount()
        for (i in 0 until count) {
            sb.append(getLineAt(i).getText())
            if (i != count - 1) {
                sb.append(ControlCharacters.LF)
            }
        }
        return sb.toString()
    }

    fun eraseInDisplay(n: Int) {
        pendingWrap = false
        val position = cursorModel.getPosition()
        val cols = terminalModel.getCols()
        val attr = terminalModel.getData(DataKey.TextStyle).copyOnlyColors()

        when (n) {
            // 清除从光标开始到屏幕结尾的数据
            0 -> {
                for (i in position.y..max(screen.size, position.y)) {
                    val line = getScreenLineAt(i - 1, attr)
                    if (i == position.y) {
                        line.eraseChars(position.x - 1, cols - (position.x - 1), attr)
                    } else {
                        line.eraseChars(0, cols, attr)
                    }
                    // 行尾已被擦除，不再与下一行构成同一逻辑行，否则之后重排/复制会把无关行拼接
                    line.wrapped = false
                }
            }
            //  清除从光标位置到行头
            1 -> {
                for (i in 1..position.y) {
                    val line = getScreenLineAt(i - 1)
                    val c = Pair(Char.Space, attr)
                    if (i == position.y) {
                        line.eraseChars(0, position.x, c)
                    } else {
                        line.eraseChars(0, cols, c)
                        // 整行已擦除，不再接续到下一行
                        line.wrapped = false
                    }
                }
            }

            // 清除当前屏幕
            2 -> {

                // 删除最下面的空行，不然会把空行也添加到了历史
                while (screen.isNotEmpty()) {
                    if (screen.last().actualCount() < 1 && !screen.last().hasImages()) {
                        screen.removeLast()
                    } else {
                        break
                    }
                }

                buffer.addAll(screen)
                screen.clear()

                // 重新渲染屏幕
                for (i in 0 until terminalModel.getRows()) {
                    grow(screen, attr)
                }

                if (terminal.getScrollingModel().isStick()) {
                    terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)
                }
            }

            // CSI 3 J：仅清空回滚历史缓冲区，保留当前屏幕内容与光标位置
            3 -> {
                val clearedHistory = buffer.size
                buffer.clear()
                if (!isAlternateScreenBuffer && clearedHistory > 0 && terminalModel.hasData(DataKey.SemanticPrompts)) {
                    terminalModel.getData(DataKey.SemanticPrompts).shiftLines(clearedHistory)
                }
                terminal.getScrollingModel().scrollTo(0)
                terminal.getSelectionModel().clearSelection()
                terminal.getMarkupModel().removeAllHighlighters()
            }
        }

    }


    private fun grow(lines: MutableList<TerminalLine>, attr: TextStyle = TextStyle.Default) {
        lines.add(newline(attr))
    }

    private fun newline(attr: TextStyle = TextStyle.Default): TerminalLine {
        return TerminalLine.createBlank(terminalModel.getCols(), attr)
    }

    private fun consumePendingWrapIfNeeded() {
        val cols = terminalModel.getCols()
        val margin = terminalModel.getHorizontalMargin()
        val x = cursorModel.getPosition().x
        val rightLimit = if (x <= margin.right) margin.right else cols
        val wrapCol = if (x in margin.left..margin.right) margin.left else 1
        if (!pendingWrap) {
            if (x <= rightLimit) return
            pendingWrap = true
        }
        pendingWrap = false
        if (terminalModel.getData(DataKey.AutoWrapMode, true)) {
            if (rightLimit == cols && wrapCol == 1) {
                currentTerminalLine.wrapped = true
            }
            terminal.getDocument().newline()
            cursorModel.move(row = cursorModel.getPosition().y, col = wrapCol)
        } else {
            cursorModel.move(row = cursorModel.getPosition().y, col = rightLimit)
        }
    }

    private fun overwriteLastColumnInNoWrapMode(tail: CharBuffer, srcOffset: Int, srcLength: Int, cols: Int) {
        val y = cursorModel.getPosition().y
        val available = min(srcLength, tail.size - srcOffset)
        if (available > 0 && srcOffset >= 0 && cols > 0) {
            val lastIdx = srcOffset + available - 1
            if (tail.chars[lastIdx].isSoftHyphen) {
                currentTerminalLine.eraseChars(cols - 1, 1, Char.Space, tail.style)
            } else {
                currentTerminalLine.write(cols - 1, tail, lastIdx, 1)
            }
        }
        cursorModel.move(row = y, col = max(1, cols))
        wroteLastColumnWithoutWrap = true
    }

    /** 行尾的空位不属于正文。只在完整屏宽折行时用 Null 标记，重排时保留用户输入的空格。 */
    private fun wrapWideCell(rightLimit: Int, margin: HorizontalMargin) {
        val x = cursorModel.getPosition().x
        val fullWidth = rightLimit == terminalModel.getCols() && margin.left == 1
        currentTerminalLine.eraseChars(rightLimit - 1, 1, if (fullWidth) Char.Null else Char.Space, currentTextStyle)
        if (fullWidth) currentTerminalLine.wrapped = true
        terminal.getDocument().newline()
        cursorModel.move(row = cursorModel.getPosition().y, col = if (x in margin.left..margin.right) margin.left else 1)
    }

    private fun appendToPreviousGrapheme(text: String, margin: HorizontalMargin): Int {
        val position = cursorModel.getPosition()
        val line = currentTerminalLine
        var start = position.x - if (pendingWrap || wroteLastColumnWithoutWrap) 1 else 2
        if (start !in 0 until line.size()) return 0
        if (line.charAt(start).isSoftHyphen) start--
        if (start < 0) return 0
        val base = line.cellTextAt(start)
        if (base.isEmpty()) return 0
        val consumed = CharBuffer.continuationLength(base, text)
        if (consumed == 0) return 0

        val combined = Normalizer.normalize(base + text.substring(0, consumed), Normalizer.Form.NFC)
        val cell = CharBuffer(combined, line.styleAt(start), line.underlineColorAt(start), line.hyperlinkAt(start).orEmpty())
        val oldWidth = if (start + 1 < line.size() && line.charAt(start + 1).isSoftHyphen) 2 else 1
        val right = if (position.x <= margin.right) margin.right else terminalModel.getCols()
        val autoWrap = terminalModel.getData(DataKey.AutoWrapMode, true)
        lastGraphicText = combined
        if (start + cell.size > right) {
            if (autoWrap) {
                wrapWideCell(right, margin)
                writeTerminalLineChar(cell)
            } else {
                line.eraseChars(start, 1, Char.Space, cell.style)
            }
            return consumed
        }

        // 基字符已占据原来的列，插入模式只移动宽度变化所需的列。
        if (terminalModel.getData(DataKey.InsertMode, false)) {
            if (cell.size > oldWidth) {
                line.insertCharsInRange(start + oldWidth, right, cell, oldWidth, cell.size - oldWidth)
            } else if (cell.size < oldWidth) {
                line.deleteCharsInRange(start + cell.size, right, oldWidth - cell.size, Char.Null to cell.style)
            }
        }
        line.write(start, cell)
        if (cell.size != oldWidth) {
            moveAfterWrite(position.y, start + cell.size + 1, right)
        }
        return consumed
    }

    private fun writeTrailingEmoji(buffer: CharBuffer, margin: HorizontalMargin, autoWrap: Boolean) {
        consumePendingWrapIfNeeded()
        val position = cursorModel.getPosition()
        val x = position.x
        val right = if (x <= margin.right) margin.right else terminalModel.getCols()
        val wrap = x == right && autoWrap
        val region = terminalModel.getScrollingRegion()
        val scrolledOut = if (wrap && position.y == region.bottom) {
            val top = getScreenLineAt(region.top - 1)
            if (margin.left == 1 && margin.right == terminalModel.getCols()) top else top.slice(0, margin.right)
        } else null
        if (wrap) this.buffer.wrapEmoji { wrapWideCell(right, margin) }

        // 保留可能被覆写的单元格。插入模式还需恢复从右边距被挤出的文字。
        val line = currentTerminalLine
        val start = cursorModel.getPosition().x - 1
        val insert = terminalModel.getData(DataKey.InsertMode, false)
        val end = if (insert) right else min(right, start + 2)
        val from = if (start in 1 until line.size() && line.charAt(start).isSoftHyphen) start - 1 else start
        val to = if (end < line.size() && line.charAt(end).isSoftHyphen) end + 1 else end
        val before = line.slice(0, to)
        if (x == right && !autoWrap) {
            overwriteLastColumnInNoWrapMode(buffer, buffer.size - 2, 2, right)
        } else {
            writeTerminalLineChar(buffer, buffer.size - 2, 2)
        }
        pendingEmoji = PendingEmoji(
            before, from, to, position, wrap, scrolledOut, buffer.style, buffer.underlineColor, buffer.hyperlink
        )
    }

    private fun narrowTrailingEmoji(emoji: PendingEmoji, text: String): Int {
        val consumed = CharBuffer.continuationLength(lastGraphicText, text)
        if (emoji.scrolledOut != null) {
            // 在滚动区最后一行提前折行时，还原刚移出的首行与历史位置。
            val region = terminalModel.getScrollingRegion()
            val margin = terminalModel.getHorizontalMargin()
            if (margin.left == 1 && margin.right == terminalModel.getCols()) {
                screen.removeAt(region.bottom - 1)
                screen.add(region.top - 1, emoji.scrolledOut)
                buffer.finishEviction(undo = true)
                if (buffer.size > 0 && buffer[buffer.size - 1] === emoji.scrolledOut) {
                    buffer.removeLast()
                    if (scrollingModel.isStick()) scrollingModel.scrollTo(Int.MAX_VALUE)
                }
            } else {
                insertLines(region.top, region.bottom, 1)
                screen[region.top - 1].copyRangeFrom(emoji.scrolledOut, margin.left - 1, margin.right)
            }
        } else {
            currentTerminalLine.copyRangeFrom(emoji.before, emoji.start, emoji.end)
        }
        cursorModel.move(row = emoji.position.y, col = emoji.position.x)
        if (emoji.wrapped) currentTerminalLine.wrapped = false
        lastGraphicText += text.substring(0, consumed)
        writeTerminalLineChar(CharBuffer(lastGraphicText, emoji.style, emoji.underlineColor, emoji.hyperlink))
        return consumed
    }

    fun write(text: String) {
        if (text.isEmpty()) return

        // new line
        if (screen.isEmpty()) {
            grow(screen)
        }

        val cols = terminalModel.getCols()
        val autoWrap = terminalModel.getData(DataKey.AutoWrapMode, true)
        val margin = terminalModel.getHorizontalMargin()
        val emoji = pendingEmoji
        if (emoji != null && text.first() != '\uFE0E') pendingEmoji = null
        val consumed = when {
            text.first().code < 0x80 -> 0
            emoji != null && text.first() == '\uFE0E' -> narrowTrailingEmoji(emoji, text)
            else -> appendToPreviousGrapheme(text, margin)
        }
        if (consumed == text.length) return
        val remainingText = text.substring(consumed)
        val normalized = if (isPureAscii(remainingText)) remainingText else Normalizer.normalize(remainingText, Normalizer.Form.NFC)
        val ulColor = terminalModel.getData(DataKey.UnderlineColor, -1)
        val hyperlink = terminalModel.getData(DataKey.Hyperlink, "")
        val buffer = CharBuffer(normalized, currentTextStyle, ulColor, hyperlink)
        if (buffer.isEmpty()) return
        lastGraphicText = buffer.lastGrapheme
        val lastCodePoint = lastGraphicText.codePointAt(0)
        val mayNarrow = buffer.chars.last().isSoftHyphen && Character.isEmojiPresentation(lastCodePoint) &&
            lastGraphicText.length == Character.charCount(lastCodePoint)
        val end = if (mayNarrow) buffer.size - 2 else buffer.size
        if (end > 0) {
            writeCells(buffer, end, margin, cols, autoWrap)
        }
        if (mayNarrow) writeTrailingEmoji(buffer, margin, autoWrap)
    }

    private fun writeCells(buffer: CharBuffer, end: Int, margin: HorizontalMargin, cols: Int, autoWrap: Boolean) {
        consumePendingWrapIfNeeded()
        var pos = 0
        // 通过偏移量切片直接写入，避免对剩余文本重复分配副本
        while (pos < end) {
            val remaining = end - pos
            val curX = cursorModel.getPosition().x
            val rightLimit = if (curX <= margin.right) margin.right else cols
            if (remaining - 1 + curX <= rightLimit) break
            // 剩余空间
            val count = max(1, rightLimit - curX + 1)

            if (!autoWrap) {
                if (rightLimit >= 2 && count > 0 && count < remaining && buffer.chars[pos + count].isSoftHyphen) {
                    val fitCount = count - 1
                    if (fitCount > 0) {
                        writeTerminalLineChar(buffer, pos, fitCount)
                        pos += fitCount
                    }
                    currentTerminalLine.eraseChars(rightLimit - 1, 1, Char.Space, currentTextStyle)
                } else {
                    val take = min(count, remaining)
                    writeTerminalLineChar(buffer, pos, take)
                    pos += take
                }
                overwriteLastColumnInNoWrapMode(buffer, pos, end - pos, rightLimit)
                return
            }

            // 行尾仅剩 1 列且下一个要切在宽字符（其后紧跟 SoftHyphen）中间时，整字折到下一行
            if (rightLimit >= 2 && count > 0 && count < remaining && buffer.chars[pos + count].isSoftHyphen) {
                val fitCount = count - 1
                if (fitCount > 0) {
                    writeTerminalLineChar(buffer, pos, fitCount)
                    pos += fitCount
                }
                wrapWideCell(rightLimit, margin)
                continue
            }

            // 写入本行剩余列，并立即换行继续输出剩余内容
            writeTerminalLineChar(buffer, pos, count)
            consumePendingWrapIfNeeded()
            pos += count
        }

        // 写入字符
        if (pos < end) {
            writeTerminalLineChar(buffer, pos, end - pos)
        }
    }

    private fun writeTerminalLineChar(buffer: CharBuffer, srcOffset: Int = 0, srcLength: Int = buffer.size - srcOffset) {
        val count = min(srcLength, buffer.size - srcOffset)
        if (count <= 0 || srcOffset < 0 || srcOffset >= buffer.size) {
            return
        }

        val cols = terminalModel.getCols()
        val margin = terminalModel.getHorizontalMargin()
        val position = cursorModel.getPosition()
        val x = position.x
        val effectiveRight = if (x <= margin.right) margin.right else cols

        // 插入模式
        if (terminalModel.getData(DataKey.InsertMode, false)) {
            if (effectiveRight >= cols) {
                currentTerminalLine.insertChars(x - 1, cols, buffer, srcOffset, count)
            } else {
                currentTerminalLine.insertCharsInRange(x - 1, effectiveRight, buffer, srcOffset, count)
            }
        } else {
            currentTerminalLine.write(x - 1, buffer, srcOffset, count)
        }

        moveAfterWrite(position.y, x + count, effectiveRight)
    }

    private fun moveAfterWrite(row: Int, nextCol: Int, right: Int) {
        cursorModel.move(row = row, col = min(nextCol, right))
        if (nextCol > right) {
            pendingWrap = terminalModel.getData(DataKey.AutoWrapMode, true)
            wroteLastColumnWithoutWrap = !pendingWrap
        }
    }

    fun getLineAt(index: Int): TerminalLine {
        if (index < buffer.size) {
            return buffer[index]
        }
        return getScreenLineAt(index - buffer.size)
    }

    /**
     * 如果一旦超出，则扩容
     */
    fun getScreenLineAt(index: Int, attr: TextStyle = TextStyle.Default): TerminalLine {
        while (index >= screen.size) {
            grow(screen, attr = attr)
        }
        return screen[index]
    }

    fun eraseInLine(n: Int) {
        pendingWrap = false
        val x = cursorModel.getPosition().x - 1
        val y = cursorModel.getPosition().y
        val cols = terminal.getTerminalModel().getCols()
        val attr = terminalModel.getData(DataKey.TextStyle).copyOnlyColors()
        val line = getScreenLineAt(y - 1)

        when (n) {
            // 清除从光标位置到该行末尾的部分
            0 -> {
                line.eraseChars(x, cols - x, Pair(Char.Null, attr))
                line.wrapped = false
                if (log.isDebugEnabled) {
                    log.debug("Erase In Line 0. x:$x , y:$y cols:$cols")
                }
            }

            // 清除从光标位置到该行开头的部分
            1 -> {
                line.eraseChars(0, cursorModel.getPosition().x, attr = attr)
                if (log.isDebugEnabled) {
                    log.debug("Erase In Line 1. x:$x , y:$y , cols:$cols")
                }
            }

            // 清除整行。光标位置不变
            2 -> {
                line.eraseChars(0, cols, attr = attr)
                line.wrapped = false
                if (log.isDebugEnabled) {
                    log.debug("Erase In Line 2. x:$x , y:$y , cols:$cols")
                }
            }
        }
    }

    fun getLineCount(): Int {
        return screen.size + buffer.size
    }

    private fun getScreenSizeIgnoreNullLine(): Int {
        if (screen.isEmpty()) {
            return 0
        }

        for (i in screen.size - 1 downTo 0) {
            if (screen[i].actualCount() == 0 && !screen[i].hasImages()) {
                continue
            }
            return i + 1
        }

        return 0
    }


    /**
     * 添加行
     * @param top 固定头部的索引，从1开始。
     * @param bottom 固定底部的索引，从1开始。
     * @param count 添加多少行，从 top - 1 开始加，然后在 [bottom] 位置开始删。因为总量要保持不变
     */
    fun insertLines(top: Int, bottom: Int, count: Int) {
        pendingWrap = false
        if (count <= 0) return

        val cols = terminalModel.getCols()
        val margin = terminalModel.getHorizontalMargin()
        if (terminalModel.isLeftRightMarginMode() && (margin.left > 1 || margin.right < cols)) {
            val clampedBottom = min(bottom, terminalModel.getRows())
            val clampedTop = top.coerceIn(1, clampedBottom)
            if (clampedTop > clampedBottom) return
            while (screen.size < clampedBottom) {
                grow(screen)
            }
            val actualCount = min(count, clampedBottom - clampedTop + 1)
            val attr = terminalModel.getData(DataKey.TextStyle).copyOnlyColors()
            val leftIdx = margin.left - 1
            val rightExcl = margin.right
            for (rowIdx in clampedBottom - 1 downTo clampedTop - 1 + actualCount) {
                screen[rowIdx].copyRangeFrom(screen[rowIdx - actualCount], leftIdx, rightExcl)
            }
            for (rowIdx in clampedTop - 1 until clampedTop - 1 + actualCount) {
                screen[rowIdx].eraseChars(leftIdx, rightExcl - leftIdx, Char.Space, attr)
            }
            return
        }

        if (top == 1 && bottom >= screen.size) {
            val attr = terminalModel.getData(DataKey.TextStyle)
            repeat(count) {
                screen.addFirst(newline(attr))
            }
            repeat(count) {
                screen.removeLast()
            }
            return
        }

        // screen 按需增长，光标所在行可能超出当前 screen 长度（新屏幕或刚调整大小）；
        // 先补齐到区域底部，否则下方 removeFirst 会抛异常并丢失已移出的行
        while (screen.size < min(bottom, terminalModel.getRows())) {
            grow(screen)
        }

        val tail = mutableListOf<TerminalLine>()
        for (i in 0 until screen.size - bottom) {
            tail.addFirst(screen.removeLast())
        }

        val head = mutableListOf<TerminalLine>()
        for (i in 1 until top) {
            if (screen.isEmpty()) break
            head.addLast(screen.removeFirst())
        }

        val attr = terminalModel.getData(DataKey.TextStyle)
        for (i in 0 until count) {
            screen.addFirst(newline(attr))
        }

        for (i in 0 until count) {
            screen.removeLast()
        }

        screen.addAll(0, head)
        screen.addAll(tail)

    }

    /**
     * 删除行
     * @param top 固定头部的索引，从1开始。
     * @param bottom 固定底部的索引，从1开始。
     * @param count 删除多少行，从 top - 1 开始删，然后在 [bottom] 位置补回来
     */
    fun deleteLines(top: Int, bottom: Int, count: Int) {
        pendingWrap = false
        if (count <= 0) return

        val cols = terminalModel.getCols()
        val margin = terminalModel.getHorizontalMargin()
        if (terminalModel.isLeftRightMarginMode() && (margin.left > 1 || margin.right < cols)) {
            val clampedBottom = min(bottom, terminalModel.getRows())
            val clampedTop = top.coerceIn(1, clampedBottom)
            if (clampedTop > clampedBottom) return
            while (screen.size < clampedBottom) {
                grow(screen)
            }
            val actualCount = min(count, clampedBottom - clampedTop + 1)
            val attr = terminalModel.getData(DataKey.TextStyle).copyOnlyColors()
            val leftIdx = margin.left - 1
            val rightExcl = margin.right
            for (rowIdx in clampedTop - 1 until clampedBottom - actualCount) {
                screen[rowIdx].copyRangeFrom(screen[rowIdx + actualCount], leftIdx, rightExcl)
            }
            for (rowIdx in clampedBottom - actualCount until clampedBottom) {
                screen[rowIdx].eraseChars(leftIdx, rightExcl - leftIdx, Char.Space, attr)
            }
            return
        }

        if (top == 1 && bottom >= screen.size) {
            val attr = terminalModel.getData(DataKey.TextStyle)
            val removeCount = min(count, screen.size)
            if (isAlternateScreenBuffer) {
                repeat(removeCount) { screen.removeFirst() }
                repeat(count) { screen.addLast(newline(attr)) }
            } else if (removeCount == 1 && count == 1) {
                val line = screen.removeFirst()
                screen.addLast(newline(attr))
                buffer.add(line)
            } else {
                val removed = ArrayList<TerminalLine>(removeCount)
                repeat(removeCount) { removed.add(screen.removeFirst()) }
                repeat(count) { screen.addLast(newline(attr)) }
                buffer.addAll(removed)
            }
            return
        }

        val tail = mutableListOf<TerminalLine>()
        for (i in 0 until screen.size - bottom) {
            if (screen.isEmpty()) break
            tail.addFirst(screen.removeLast())
        }

        val head = mutableListOf<TerminalLine>()
        for (i in 1 until top) {
            if (screen.isEmpty()) break
            head.addLast(screen.removeFirst())
        }

        val removed = mutableListOf<TerminalLine>()
        for (i in 0 until count) {
            if (screen.isEmpty()) break
            removed.add(screen.removeFirst())
        }

        screen.addAll(0, head)
        val attr = terminalModel.getData(DataKey.TextStyle)
        for (i in 0 until count) {
            screen.add(newline(attr))
        }
        screen.addAll(tail)

        if (top != 1 || isAlternateScreenBuffer) {
            return
        }

        buffer.addAll(removed)

    }

    fun placeSixelImage(image: java.awt.image.BufferedImage) {
        if (image.width <= 0 || image.height <= 0) return
        pendingWrap = false
        val termImage = TerminalImage(nextTerminalImageId(), image)
        val cellSize = terminalModel.getData(DataKey.CellSize, TerminalSize(16, 8))
        val cellH = max(1, cellSize.rows)
        val cellW = max(1, cellSize.cols)
        val rowsNeeded = max(1, (image.height + cellH - 1) / cellH)
        val colsNeeded = max(1, (image.width + cellW - 1) / cellW)
        val displayMode = terminalModel.getData(DataKey.SixelDisplayMode, false)
        val leaveCursorRight = terminalModel.getData(DataKey.SixelScrollingLeavesCursorToRight, false)
        val region = terminalModel.getScrollingRegion()

        if (displayMode) {
            cursorModel.move(row = 1, col = 1)
        }

        val startCol = (cursorModel.getPosition().x - 1).coerceAtLeast(0)
        for (k in 0 until rowsNeeded) {
            if (k > 0) {
                if (displayMode) {
                    val curY = cursorModel.getPosition().y
                    if (curY >= region.bottom) break
                    cursorModel.move(row = curY + 1, col = cursorModel.getPosition().x)
                } else {
                    val savedCol = cursorModel.getPosition().x
                    terminal.getDocument().newline()
                    cursorModel.move(row = cursorModel.getPosition().y, col = savedCol)
                }
            }
            val curRowIdx = (cursorModel.getPosition().y - 1).coerceAtLeast(0)
            val line = getScreenLineAt(curRowIdx)
            val srcY = k * cellH
            val srcH = min(cellH, image.height - srcY)
            line.addImageSlice(
                TerminalImageSlice(
                    image = termImage,
                    startCol = startCol,
                    colCount = colsNeeded,
                    srcY = srcY,
                    srcHeight = srcH,
                    srcWidth = image.width,
                )
            )
        }

        if (leaveCursorRight) {
            val curY = cursorModel.getPosition().y
            val targetCol = min(terminalModel.getCols(), startCol + colsNeeded + 1)
            cursorModel.move(row = curY, col = max(1, targetCol))
        } else {
            val curY = cursorModel.getPosition().y
            if (!displayMode) {
                terminal.getDocument().newline()
                cursorModel.move(CursorMove.RowHome)
            } else if (curY < region.bottom) {
                cursorModel.move(row = curY + 1, col = terminalModel.getHorizontalMargin().left)
            } else {
                cursorModel.move(CursorMove.RowHome)
            }
        }
        if (terminal.getScrollingModel().isStick()) {
            terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)
        }
    }

    /**
     * 将 x y 转换成字符索引
     */
    private fun positionToCharIndex(lines: Iterator<TerminalLine>, positions: List<Position>): IntArray {
        val charIndexes = IntArray(positions.size, init = { -1 })
        val status = BooleanArray(positions.size, init = { false })
        positions.forEachIndexed { index, position -> status[index] = !position.isValid() }

        // 如果全都是非法坐标，那么直接返回
        if (status.all { it }) {
            return charIndexes
        }

        charIndexes.fill(0, 0, charIndexes.size)

        val iterator = object : Iterator<TerminalLine> {
            private val line = newline().apply {
                write(0, CharBuffer(CharArray(terminalModel.getCols()) { Char.Space }, TextStyle.Default))
            }

            override fun hasNext(): Boolean {
                return true
            }

            override fun next(): TerminalLine {
                return if (lines.hasNext()) lines.next() else line
            }

        }

        for ((i, line) in iterator.withIndex()) {
            var breakFlag = true

            for ((j, position) in positions.withIndex()) {
                if (status[j]) {
                    continue
                }
                if (i + 1 == position.y) {
                    charIndexes[j] = charIndexes[j] + position.x - 1
                    status[j] = true
                } else {
                    charIndexes[j] += line.actualCount()
                    if (breakFlag) {
                        breakFlag = false
                    }
                }
            }

            if (breakFlag) {
                break
            }

        }


        return charIndexes
    }


    /**
     * 将字符索引转化成 x y
     */
    private fun charIndexToPosition(lines: Iterator<TerminalLine>, charIndexes: IntArray): Array<Position> {
        val positions = Array(charIndexes.size, init = { Position.unknown })
        val indexes = IntArray(charIndexes.size, init = { 0 })
        val infinity = object : Iterator<TerminalLine> {
            private val line = TerminalLine(listOf())
            private var index = 0

            override fun hasNext(): Boolean {
                return index < terminalModel.getMaxRows()
            }

            override fun next(): TerminalLine {
                index++
                return if (lines.hasNext()) lines.next() else line
            }
        }

        for ((i, line) in infinity.withIndex()) {
            var breakFlag = true
            for ((j, charIndex) in charIndexes.withIndex()) {
                if (charIndex < 0 || positions[j] != Position.unknown) {
                    continue
                }
                if (line.actualCount() + indexes[j] >= charIndex) {
                    for (k in 0 until line.actualCount()) {
                        if (indexes[j] == charIndex) {
                            // 如果超出了列宽，那么就是下一行
                            if (k + 1 > terminalModel.getCols()) {
                                break
                            }
                            positions[j] = Position(y = i + 1, x = k + 1)
                            break
                        }
                        indexes[j]++
                    }
                    // 如果等于 unknown 表示还没有找到，继续找
                    breakFlag = positions[j] != Position.unknown
                } else {
                    indexes[j] += line.actualCount()
                    breakFlag = false
                }
            }
            if (breakFlag) {
                break
            }
        }

        return positions
    }

    private fun lineIterator(): Iterator<TerminalLine> {
        return object : Iterator<TerminalLine> {
            private var index = 0
            override fun hasNext(): Boolean {
                return index < getLineCount()
            }

            override fun next(): TerminalLine {
                return getLineAt(index++)
            }
        }
    }


    fun resize(oldSize: TerminalSize, newSize: TerminalSize) {
        pendingEmoji = null
        val lineCount = getLineCount()
        val preserveLastColumn = wroteLastColumnWithoutWrap && oldSize.cols == newSize.cols
        if (isAlternateScreenBuffer) {
            val altCursor = cursorModel.getAlternateScreenBufferCursorModel()
            val pos = altCursor.getPosition()
            // 备用屏保留应用程序的网格布局，仅将行尾的逻辑插入点映射到新宽度。
            val nextCol = if (pendingWrap) pos.x + 1 else pos.x
            val keepWrap = pendingWrap && pos.x == newSize.cols && pos.y <= newSize.rows
            altCursor.move(
                row = pos.y.coerceIn(1, max(1, newSize.rows)),
                col = nextCol.coerceIn(1, max(1, newSize.cols)),
            )
            pendingWrap = keepWrap
            wroteLastColumnWithoutWrap = preserveLastColumn && pos.y <= newSize.rows
            return
        }

        if (lineCount < 1) {
            val mainCursor = cursorModel.getNonAlternateScreenBufferCursorModel()
            val pos = mainCursor.getPosition()
            mainCursor.move(
                row = pos.y.coerceIn(1, max(1, newSize.rows)),
                col = pos.x.coerceIn(1, max(1, newSize.cols)),
            )
            pendingWrap = false
            return
        }

        val scrollingModel = scrollingModel.getNonAlternateScreenBufferScrollingModel()

        // 滚动条位置
        val verticalScrollOffset = scrollingModel.getVerticalScrollOffset()
        val maxVerticalScrollOffset = scrollingModel.getMaxVerticalScrollOffset()

        // 选择的位置
        var selectionStartPosition = terminal.getSelectionModel().getSelectionStartPosition()
        var selectionEndPosition = terminal.getSelectionModel().getSelectionEndPosition()

        // 如果是选中了整行，那么这里指定一下最后一行的字符数量。如果不指定字符索引可能会计算错误
        if (selectionEndPosition.isValid() && selectionEndPosition.y <= lineCount) {
            val charCount = getLineAt(selectionEndPosition.y - 1).actualCount()
            if (selectionEndPosition.x > charCount) {
                selectionEndPosition = selectionEndPosition.copy(x = charCount)
            }
        }

        // 如果开始坐标选中了空的地方，那么判断是否有下一行，如果有从下一行的第一列开始选。
        // 如果没有下一行，则从开始行的第一列开始选
        if (selectionStartPosition.isValid() && selectionStartPosition.y <= lineCount) {
            val charCount = getLineAt(selectionStartPosition.y - 1).actualCount()
            if (selectionStartPosition.x > charCount) {
                selectionStartPosition = if (selectionStartPosition.y + 1 <= lineCount) {
                    selectionStartPosition.copy(x = 1, y = selectionStartPosition.y + 1)
                } else {
                    selectionStartPosition.copy(x = 1)
                }
            }
        }

        // 坐标转字符索引
        val charIndexes = positionToCharIndex(lineIterator(), listOf(selectionStartPosition, selectionEndPosition))

        // resize
        val resizer = Resizer(oldSize, newSize)
        resizer.resize()
        wroteLastColumnWithoutWrap = preserveLastColumn && resizer.cursorLineVisible

        // 滚动位置不变
        scrollingModel.scrollTo(
            scrollingModel.getMaxVerticalScrollOffset()
                    - (maxVerticalScrollOffset - verticalScrollOffset)
        )

        // 字符索引转坐标
        val positions = charIndexToPosition(lineIterator(), charIndexes)
        if (positions[0].isValid() && positions[1].isValid()) {
            // 如果超过了行数，那么选择的就是空行，空行是不会换行的，所以保持原样
            if (selectionStartPosition.y > lineCount) {
                positions[0] = selectionStartPosition
            }
            if (selectionEndPosition.y > lineCount) {
                positions[1] = selectionEndPosition
            }
            terminal.getSelectionModel().setSelection(positions[0], positions[1])
        }

    }

    fun getBufferCount(): Int {
        return buffer.size
    }


    private inner class Resizer(val oldSize: TerminalSize, val newSize: TerminalSize) {
        private var myLines = ArrayList<TerminalLine>()
        val count get() = myLines.size
        private val oldScreenSize = getScreenSizeIgnoreNullLine()
        private val mainCursorModel = cursorModel.getNonAlternateScreenBufferCursorModel()
        private val oldCursor = mainCursorModel.getPosition()
        private val wasPendingWrap = pendingWrap
        private val autoWrap = terminalModel.getData(DataKey.AutoWrapMode, true)
        private val oldCursorAbsLine = buffer.size + oldCursor.y - 1
        private val oldCursorColOffset = if (wasPendingWrap) oldCursor.x else max(0, oldCursor.x - 1)
        private var newCursorMyLineIdx = -1
        private var newCursorCol = oldCursor.x
        private var newPendingWrap = false
        private var firstScreenMyLineIdx = 0
        val cursorLineVisible get() = newCursorMyLineIdx in firstScreenMyLineIdx until firstScreenMyLineIdx + newSize.rows

        // OSC 133 语义提示标记记录的是绝对行号，重排会改变行号，需要随之改写
        private val promptTracker = if (!isAlternateScreenBuffer && terminalModel.hasData(DataKey.SemanticPrompts))
            terminalModel.getData(DataKey.SemanticPrompts) else null
        private val promptMarkLines = promptTracker?.getMarks()?.mapTo(HashSet()) { it.line } ?: emptySet()

        /** 原始行号 -> (所在逻辑行的第一条新行索引, 该段在合并行中的偏移, 各切片起点) */
        private val promptLineMap = HashMap<Int, Triple<Int, Int, IntArray>>()
        private var rawLineTotal = 0

        private fun recordPromptLines(segmentStarts: List<Pair<Int, Int>>, firstOutIdx: Int, sliceStarts: IntArray) {
            if (promptMarkLines.isEmpty()) return
            for ((rawIdx, prefix) in segmentStarts) {
                if (rawIdx in promptMarkLines) promptLineMap[rawIdx] = Triple(firstOutIdx, prefix, sliceStarts)
            }
        }

        private fun remapPromptMarks() {
            val tracker = promptTracker ?: return
            if (promptMarkLines.isEmpty()) return
            tracker.remap { mark ->
                if (mark.line < 0) return@remap mark
                if (mark.line >= rawLineTotal) {
                    // 未参与重排的尾部空行，整体平移
                    return@remap mark.copy(line = mark.line - rawLineTotal + count)
                }
                val (firstOutIdx, prefix, sliceStarts) = promptLineMap[mark.line] ?: return@remap null
                val merged = prefix + max(0, mark.col - 1)
                var k = 0
                while (k + 1 < sliceStarts.size && sliceStarts[k + 1] <= merged) k++
                mark.copy(line = firstOutIdx + k, col = merged - sliceStarts[k] + 1)
            }
        }

        private fun addLines(iterator: Iterator<TerminalLine>): MutableList<TerminalLine> {
            val list = myLines
            val segments = mutableListOf<TerminalLine>()
            var count = 0
            val cols = newSize.cols
            var rawLineIdx = 0

            val segmentStarts = mutableListOf<Pair<Int, Int>>()
            while (iterator.hasNext()) {
                var cursorOffsetInMerged = -1
                var prefixLen = 0
                segmentStarts.clear()
                do {
                    val current = iterator.next()
                    val segLen = current.actualCount()
                    if (rawLineIdx == oldCursorAbsLine) {
                        cursorOffsetInMerged = prefixLen + oldCursorColOffset
                    }
                    segmentStarts.add(rawLineIdx to prefixLen)
                    prefixLen += segLen
                    segments.add(current)
                    count += segLen
                    rawLineIdx++
                } while (current.wrapped && iterator.hasNext())

                // 多行合并成一行（保留复杂字素、下划线颜色与 OSC 8 超链接）
                if (count <= cols) {
                    val line = if (segments.size == 1) {
                        segments[0].apply { wrapped = false }
                    } else {
                        TerminalLine().apply {
                            wrapped = false
                            for (segment in segments) {
                                appendFrom(segment, 0, segment.actualCount())
                            }
                        }
                    }
                    val targetIdx = list.size
                    recordPromptLines(segmentStarts, targetIdx, intArrayOf(0))
                    if (cursorOffsetInMerged >= 0) {
                        newCursorMyLineIdx = targetIdx
                        if (cursorOffsetInMerged >= cols) {
                            newCursorCol = max(1, cols)
                            newPendingWrap = autoWrap && count == cols && cursorOffsetInMerged == cols
                        } else {
                            newCursorCol = cursorOffsetInMerged + 1
                            newPendingWrap = false
                        }
                    }
                    list.add(line)
                } else { // 按字素边界拆分成多行，不劈断宽字符与组合序列
                    val merged = TerminalLine()
                    for (segment in segments) {
                        merged.appendFrom(segment, 0, segment.actualCount())
                    }
                    val mergedLen = merged.size()
                    val firstOutIdx = list.size
                    val sliceStarts = ArrayList<Int>()
                    var sliceStart = 0
                    while (sliceStart < mergedLen) {
                        var sliceEnd = min(sliceStart + cols, mergedLen)
                        if (sliceEnd < mergedLen && merged.charAt(sliceEnd).isSoftHyphen && sliceEnd - 1 > sliceStart) {
                            sliceEnd--
                        }
                        val isLast = sliceEnd >= mergedLen
                        sliceStarts.add(sliceStart)
                        val sliceLine = merged.slice(sliceStart, sliceEnd).apply { wrapped = !isLast }
                        val targetIdx = list.size
                        if (cursorOffsetInMerged >= 0 &&
                            newCursorMyLineIdx == -1 &&
                            (cursorOffsetInMerged < sliceEnd || isLast)
                        ) {
                            val rel = (cursorOffsetInMerged - sliceStart).coerceAtLeast(0)
                            newCursorMyLineIdx = targetIdx
                            if (rel >= cols) {
                                newCursorCol = max(1, cols)
                                newPendingWrap = isLast && autoWrap && sliceEnd - sliceStart == cols && rel == cols
                            } else {
                                newCursorCol = rel + 1
                                newPendingWrap = false
                            }
                        }
                        list.add(sliceLine)
                        sliceStart = sliceEnd
                    }
                    recordPromptLines(segmentStarts, firstOutIdx, sliceStarts.toIntArray())
                }

                count = 0
                segments.clear()
            }

            return list
        }

        fun sublist(offset: Int, count: Int): List<TerminalLine> {
            return myLines.subList(offset, offset + count)
        }

        fun resize() {
            resizing = true

            // 修改列，处理换行
            resizeCols()
            remapPromptMarks()

            // 修改行，处理可视区域并重新定位光标与 pendingWrap
            resizeRows()

            resizing = false
        }

        private fun resizeCols() {
            // 屏幕行开始的位置
            var lineStartIndex = -1
            val screenSize = oldScreenSize
            val totalCount = buffer.size + screenSize

            if (totalCount < 1) {
                return
            }

            // 开始处理换行
            addLines(object : Iterator<TerminalLine> {
                private var index = 0
                override fun hasNext(): Boolean {
                    return index < totalCount
                }

                override fun next(): TerminalLine {
                    val line = if (index < buffer.size) buffer[index]
                    else screen[index - buffer.size]

                    // 如果一旦超过历史缓冲区，那么就等于开始处理当前屏幕的了，也就是可视范围内的
                    if (lineStartIndex == -1 && index >= buffer.size) {
                        lineStartIndex = count
                    }


                    index++

                    return line
                }

            })

            rawLineTotal = totalCount
            if (lineStartIndex == -1) {
                lineStartIndex = count
            }

            // 清空历史缓冲区
            buffer.clear()

            val resizeLines = sublist(lineStartIndex, count - lineStartIndex)
            if (resizeLines.size > newSize.rows) {
                val overflow = resizeLines.size - newSize.rows
                buffer.addAll(sublist(0, lineStartIndex + overflow))
                screen.clear()
                screen.addAll(resizeLines.subList(overflow, resizeLines.size))
                firstScreenMyLineIdx = lineStartIndex + overflow
            } else {
                val shrink = (screenSize - resizeLines.size).coerceAtLeast(0)
                val pull = min(lineStartIndex, shrink)
                if (lineStartIndex - pull > 0) {
                    buffer.addAll(sublist(0, lineStartIndex - pull))
                }
                screen.clear()
                if (pull > 0) {
                    screen.addAll(myLines.subList(lineStartIndex - pull, lineStartIndex))
                }
                screen.addAll(resizeLines)
                firstScreenMyLineIdx = lineStartIndex - pull
            }
        }


        private fun resizeRows() {
            if (myLines.isEmpty()) {
                mainCursorModel.move(
                    row = oldCursor.y.coerceIn(1, max(1, newSize.rows)),
                    col = oldCursor.x.coerceIn(1, max(1, newSize.cols)),
                )
                pendingWrap = false
                return
            }

            val screenSize = getScreenSizeIgnoreNullLine()

            if (newSize.rows < oldSize.rows) {
                val overflow = screenSize - newSize.rows
                if (overflow > 0) {
                    for (i in 0 until overflow) {
                        if (screen.isEmpty()) break
                        buffer.add(screen.removeFirst())
                    }
                    firstScreenMyLineIdx += overflow
                }
            } else if (newSize.rows > oldSize.rows) {
                val pullCount = min(newSize.rows - screenSize, buffer.size)
                if (pullCount > 0) {
                    for (i in 0 until pullCount) {
                        screen.addFirst(buffer.removeLast())
                    }
                    firstScreenMyLineIdx = max(0, firstScreenMyLineIdx - pullCount)
                }
            }

            val targetRow: Int
            val targetCol: Int
            val targetPendingWrap: Boolean
            if (newCursorMyLineIdx >= 0) {
                targetRow = (newCursorMyLineIdx - firstScreenMyLineIdx + 1).coerceIn(1, max(1, newSize.rows))
                targetCol = newCursorCol.coerceIn(1, max(1, newSize.cols))
                targetPendingWrap = newPendingWrap && targetCol == newSize.cols
            } else {
                val emptyOffset = (oldCursor.y - oldScreenSize).coerceAtLeast(0)
                val curScreenRows = getScreenSizeIgnoreNullLine()
                targetRow = (curScreenRows + emptyOffset).coerceIn(1, max(1, newSize.rows))
                targetCol = oldCursor.x.coerceIn(1, max(1, newSize.cols))
                targetPendingWrap = false
            }

            mainCursorModel.move(row = targetRow, col = targetCol)
            pendingWrap = targetPendingWrap
        }
    }
}
