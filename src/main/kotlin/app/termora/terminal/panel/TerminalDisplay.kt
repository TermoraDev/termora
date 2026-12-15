package app.termora.terminal.panel

import app.termora.DynamicColor
import app.termora.assertEventDispatchThread
import app.termora.database.DatabaseManager
import app.termora.swingCoroutineScope
import com.formdev.flatlaf.util.SystemInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import java.awt.*
import java.awt.font.FontRenderContext
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.lang.reflect.Method
import java.text.AttributedString
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent
import javax.swing.UIManager
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import app.termora.terminal.Terminal
import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.TerminalColor
import app.termora.terminal.TerminalLine
import app.termora.terminal.TextStyle
import app.termora.terminal.TerminalSize
import app.termora.terminal.CursorStyle
import app.termora.terminal.SelectionModelImpl
import app.termora.terminal.Highlighter
import app.termora.terminal.TerminalProgressState
import app.termora.terminal.TerminalProgress
import app.termora.terminal.Null
import app.termora.terminal.Space
import app.termora.terminal.SoftHyphen
import app.termora.terminal.isAlternateScreenBuffer

internal fun wrapToast(text: String, metrics: FontMetrics, maxWidth: Int): List<String> {
    if (metrics.stringWidth(text) <= maxWidth) return listOf(text)
    val attributed = AttributedString(text)
    attributed.addAttribute(TextAttribute.FONT, metrics.font)
    val measurer = LineBreakMeasurer(attributed.iterator, metrics.fontRenderContext)
    return buildList {
        while (measurer.position < text.length) {
            val start = measurer.position
            measurer.nextLayout(maxWidth.toFloat())
            add(text.substring(start, measurer.position))
        }
    }
}

internal interface TerminalFontConfig {
    val font: String
    val fallbackFont: String
    val fontSize: Int
}

private object DatabaseTerminalFontConfig : TerminalFontConfig {
    override val font: String get() = DatabaseManager.getInstance().terminal.font
    override val fallbackFont: String get() = DatabaseManager.getInstance().terminal.fallbackFont
    override val fontSize: Int get() = DatabaseManager.getInstance().terminal.fontSize
}

class TerminalDisplay private constructor(
    private val terminalPanel: TerminalPanel,
    private val terminal: Terminal,
    private val terminalBlink: TerminalBlink,
    private val fontConfig: TerminalFontConfig,
) : JComponent() {

    constructor(
        terminalPanel: TerminalPanel,
        terminal: Terminal,
        terminalBlink: TerminalBlink,
    ) : this(terminalPanel, terminal, terminalBlink, DatabaseTerminalFontConfig)

    enum class RendererFont {
        Base,
        Monospaced,
        Fallback,
    }

    companion object {
        private const val FLAG_NEED_BG = 1 shl 0
        private const val FLAG_LINE_THROUGH = 1 shl 1
        private const val FLAG_OVERLINE = 1 shl 2
        private const val FLAG_DIM = 1 shl 3
        private const val FLAG_CARET = 1 shl 4
        private const val FLAG_HIDE_TEXT = 1 shl 5
        private const val FLAG_WHITESPACE = 1 shl 6
        private const val FLAG_ASCII_SINGLE = 1 shl 7
        private const val FLAG_HAS_UL_COLOR = 1 shl 8
        private const val UL_STYLE_SHIFT = 9
        private const val UL_STYLE_MASK = 0x7 shl UL_STYLE_SHIFT
        private const val DECO_MASK = UL_STYLE_MASK or FLAG_LINE_THROUGH or FLAG_OVERLINE

        private const val MASK_BOLD = 1L shl 0
        private const val MASK_ITALIC = 1L shl 1
        private const val MASK_UNDERLINE = 1L shl 2
        private const val MASK_INVERSE = 1L shl 3
        private const val MASK_LINE_THROUGH = 1L shl 4
        private const val MASK_BLINK = 1L shl 5
        private const val MASK_DIM = 1L shl 6
        private const val MASK_DOUBLY_UNDERLINE = 1L shl 7
        private const val MASK_FG_RGB = 1L shl 8
        private const val MASK_BG_RGB = 1L shl 9
        private const val MASK_HIDDEN = 1L shl 10
        private const val MASK_OVERLINE = 1L shl 11

        private val STROKE_DOTTED = BasicStroke(
            1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(1f, 2f), 0f
        )
        private val STROKE_DASHED = BasicStroke(
            1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 2f), 0f
        )

        private val ASCII_PRINTABLE = CharArray(95) { (0x20 + it).toChar() }.concatToString()

        internal fun createForTest(
            terminalPanel: TerminalPanel,
            terminal: Terminal,
            terminalBlink: TerminalBlink,
            fontConfig: TerminalFontConfig,
        ): TerminalDisplay {
            return TerminalDisplay(terminalPanel, terminal, terminalBlink, fontConfig)
        }
    }

    private val debug get() = terminalPanel.debug
    private val colorPalette get() = terminal.getTerminalModel().getColorPalette()
    private val toaster = Toaster()

    private var configuredFontName = fontConfig.font
    private var configuredFallbackFontName = fontConfig.fallbackFont
    private var configuredFontSize = fontConfig.fontSize

    private var font = createBaseFont()
    private var monospacedFont = Font(Font.MONOSPACED, font.style, font.size)
    private var boldFont = font.deriveFont(Font.BOLD)
    private var italicFont = font.deriveFont(Font.ITALIC)
    private var boldItalicFont = font.deriveFont(Font.ITALIC or Font.BOLD)
    private var fallbackFont = createFallbackFont()

    // 颜色对象缓存（EDT 独占）
    private val colorCache = HashMap<Int, Color>(64)
    private val dimColorCache = HashMap<Int, Color>(64)

    // 字体解析缓存（EDT 独占，字体变化时清空）
    private val asciiFontCache = Array(4) { ByteArray(128) }
    private val codePointFontCache = HashMap<Long, RendererFont>(512)
    private val graphemeFontCache = object : LinkedHashMap<String, RendererFont>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RendererFont>?): Boolean {
            return size > 2048
        }
    }
    private val gridAlignedAscii = BooleanArray(4)
    private var gridAlignedFrc: FontRenderContext? = null
    private var gridAlignedAvgWidth = -1

    // 单行复用工作区（EDT 独占）
    private var rowCap = 0
    private var cellX = IntArray(0)
    private var cellW = IntArray(0)
    private var cellFg = IntArray(0)
    private var cellBg = IntArray(0)
    private var cellUlColor = IntArray(0)
    private var cellFlags = IntArray(0)
    private var cellChars = CharArray(0)
    private var cellTexts = arrayOfNulls<String>(0)
    private var cellFonts = arrayOfNulls<Font>(0)
    private var cellFontGridAligned = BooleanArray(0)
    private var asciiRunBuf = CharArray(0)
    private var lastReportedCellWidth = 0
    private var lastReportedCellHeight = 0

    /** 仅用于测试验证批量绘制与单格绘制像素一致性 */
    internal var disableAsciiRunBatching = false

    /**
     * 正在输入的内容
     */
    var inputMethodData = TerminalInputMethodData.Default
        set(value) {
            field = value
            terminalPanel.repaintImmediate()
        }

    init {
        isOpaque = true
        terminalPanel.addTerminalPaintListener(toaster)
        putClientProperty(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

        cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
    }

    override fun paint(g: Graphics) {
        if (isShowing.not()) return

        if (g is Graphics2D) {
            renderOffscreen(g, width, height)
        }
    }

    internal fun renderOffscreen(g: Graphics2D, renderWidth: Int = width, renderHeight: Int = height) {
        if (width != renderWidth || height != renderHeight) {
            setSize(renderWidth, renderHeight)
        }
        setupAntialiasing(g)
        clear(g, renderWidth, renderHeight)

        // 渲染之前
        drawBefore(g)
        // 渲染字符
        drawCharacters(g)
        // 渲染基础线
        drawBaseline(g)
        // 渲染行号
        drawLineNumber(g)
        // 渲染之后
        drawAfter(g)
        // 渲染 OSC 9;4 顶部任务进度条
        drawProgressBar(g, renderWidth)
    }

    private fun drawProgressBar(g: Graphics2D, renderWidth: Int) {
        val progress = terminal.getTerminalModel().getData(DataKey.Progress, TerminalProgress.None)
        if (progress.state == TerminalProgressState.HIDDEN || renderWidth <= 0) {
            return
        }
        val barHeight = 3
        val color = when (progress.state) {
            TerminalProgressState.NORMAL -> Color(0x2E, 0xA0, 0x43)
            TerminalProgressState.ERROR -> Color(0xD7, 0x3A, 0x49)
            TerminalProgressState.PAUSED -> Color(0xD2, 0x99, 0x22)
            TerminalProgressState.INDETERMINATE -> Color(0x38, 0x8B, 0xFD)
            TerminalProgressState.HIDDEN -> return
        }
        val oldColor = g.color
        try {
            g.color = Color(color.red, color.green, color.blue, 48)
            g.fillRect(0, 0, renderWidth, barHeight)
            g.color = color
            if (progress.state == TerminalProgressState.INDETERMINATE) {
                val segmentWidth = max(16, renderWidth / 3).coerceAtMost(renderWidth)
                val x = (renderWidth - segmentWidth) / 2
                g.fillRect(x, 0, segmentWidth, barHeight)
            } else {
                val pct = progress.progress.coerceIn(0, 100)
                if (pct > 0) {
                    val fillWidth = max(2, (renderWidth * pct) / 100).coerceAtMost(renderWidth)
                    g.fillRect(0, 0, fillWidth, barHeight)
                }
            }
        } finally {
            g.color = oldColor
        }
    }

    private fun setupAntialiasing(graphics: Graphics) {
        if (graphics is Graphics2D) {
            graphics.setRenderingHints(
                RenderingHints(
                    RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON
                )
            )
        }
    }

    private fun drawBefore(g: Graphics) {
        val listeners = terminalPanel.getListeners(TerminalPaintListener::class.java)
        if (listeners.isEmpty()) return
        val offset = terminal.getScrollingModel().getVerticalScrollOffset()
        val rows = terminal.getTerminalModel().getRows()
        for (listener in listeners) {
            listener.before(offset, rows, g, terminalPanel, this, terminal)
        }
    }

    private fun drawAfter(g: Graphics) {
        val listeners = terminalPanel.getListeners(TerminalPaintListener::class.java)
        if (listeners.isEmpty()) return
        val offset = terminal.getScrollingModel().getVerticalScrollOffset()
        val rows = terminal.getTerminalModel().getRows()
        for (listener in listeners) {
            listener.after(offset, rows, g, terminalPanel, this, terminal)
        }
    }

    private fun drawBaseline(g: Graphics) {
        if (!debug) return

        val lineHeight = getLineHeight()
        val averageCharWidth = getAverageCharWidth()
        g.color = DynamicColor.BorderColor

        for (i in 1..height / lineHeight) {
            g.drawLine(0, i * lineHeight, width, i * lineHeight)
        }

        for (i in 1..width / averageCharWidth) {
            g.drawLine(i * averageCharWidth, 0, i * averageCharWidth, height)
        }
    }


    private fun clear(g: Graphics, w: Int = width, h: Int = height) {
        checkFont()
        g.font = font
        g.color = getAwtColor(colorPalette.getColor(TerminalColor.Basic.BACKGROUND))
        val clip = g.clipBounds
        if (clip != null) {
            g.fillRect(clip.x, clip.y, clip.width, clip.height)
        } else {
            g.fillRect(0, 0, w, h)
        }
    }

    private fun drawCursor(
        g: Graphics,
        y: Int,
        xOffset: Int,
        width: Int,
        lineHeight: Int,
        cursorStyle: CursorStyle,
        hasFocus: Boolean,
        cursorBgColor: Color,
    ) {
        val style = if (inputMethodData.isNoTyping) cursorStyle else CursorStyle.Bar

        // background
        g.color = cursorBgColor

        if (style == CursorStyle.Block) {
            if (hasFocus) {
                g.fillRect(xOffset, (y - 1) * lineHeight, width, lineHeight)
            } else {
                g.drawRect(xOffset, (y - 1) * lineHeight, width, lineHeight)
            }
        } else if (style == CursorStyle.Underline) {
            val h = ceil(lineHeight / 10.0).toInt()
            g.fillRect(xOffset, y * lineHeight - h / 2, width, h)
        } else if (style == CursorStyle.Bar) {
            if (inputMethodData.isTyping) {
                val w = ceil(width / 3.5).toInt()
                g.fillRect(xOffset, (y - 1) * lineHeight, w, lineHeight)
            } else {
                g.drawLine(xOffset, y * lineHeight - lineHeight, xOffset, y * lineHeight)
            }
        }
    }

    fun getAverageCharWidth(): Int {
        checkFont()
        return getFontMetrics().charWidth('W')
    }

    fun getLineHeight(): Int {
        checkFont()
        return getFontMetrics().height
    }

    fun getFontMetrics(): FontMetrics {
        return getFontMetrics(font)
    }

    private fun clearFontCaches() {
        for (table in asciiFontCache) {
            table.fill(0)
        }
        codePointFontCache.clear()
        graphemeFontCache.clear()
        gridAlignedFrc = null
    }

    private fun checkFont() {
        val cfgName = fontConfig.font
        val cfgFallback = fontConfig.fallbackFont
        val cfgSize = fontConfig.fontSize

        if (cfgFallback != configuredFallbackFontName || cfgSize != configuredFontSize) {
            configuredFallbackFontName = cfgFallback
            fallbackFont = if (cfgFallback.isBlank()) null else Font(cfgFallback, Font.PLAIN, cfgSize)
            clearFontCaches()
        }

        if (cfgName != configuredFontName || cfgSize != configuredFontSize) {
            configuredFontName = cfgName
            configuredFontSize = cfgSize
            font = Font(cfgName, Font.PLAIN, cfgSize)
            boldFont = font.deriveFont(Font.BOLD)
            italicFont = font.deriveFont(Font.ITALIC)
            boldItalicFont = font.deriveFont(Font.ITALIC or Font.BOLD)
            monospacedFont = Font(Font.MONOSPACED, font.style, font.size)
            clearFontCaches()
        }

        val fm = getFontMetrics(font)
        val cw = fm.charWidth('W')
        val ch = fm.height
        if (cw > 0 && ch > 0 && (cw != lastReportedCellWidth || ch != lastReportedCellHeight)) {
            lastReportedCellWidth = cw
            lastReportedCellHeight = ch
            terminal.getTerminalModel().setData(DataKey.CellSize, TerminalSize(rows = ch, cols = cw))
        }
    }

    /**
     * XY像素点转坐标点
     */
    fun pointToPosition(point: Point): Position {
        val pointY = point.y
        val pointX = point.x

        // 获取第几行
        val y = max(
            1, (ceil(1.0 * pointY / (getLineHeight())) + terminal.getScrollingModel()
                .getVerticalScrollOffset()).toInt()
        )

        var x = max(1, ceil(1.0 * pointX / (getAverageCharWidth())).toInt())

        if (y <= terminal.getDocument().getLineCount()) {
            val line = terminal.getDocument().getLine(y)
            if (x <= line.size()) {
                // 如果选择的是零宽字符，表示前面是中文
                if (line.charAt(x - 1) == Char.SoftHyphen) {
                    x--
                }
            }
        }


        // 行和列是从 1 开始的
        return Position(x = x, y = y)
    }

    /**
     * XY像素点转视口 1-based 网格坐标（用于 xterm 鼠标追踪上报）
     */
    fun pointToViewportPosition(point: Point): Position {
        val charWidth = max(1, getAverageCharWidth())
        val lineHeight = max(1, getLineHeight())
        val model = terminal.getTerminalModel()
        val cols = max(1, model.getCols())
        val rows = max(1, model.getRows())
        val col = (max(0, point.x) / charWidth + 1).coerceIn(1, cols)
        val row = (max(0, point.y) / lineHeight + 1).coerceIn(1, rows)
        return Position(x = col, y = row)
    }

    internal fun hasVisibleBlinkText(): Boolean {
        val lineBuffer = terminal.getDocument().getCurrentTerminalLineBuffer()
        val lineCount = lineBuffer.getLineCount()
        if (lineCount <= 0) return false
        val offset = terminal.getScrollingModel().getVerticalScrollOffset()
        val rows = terminal.getTerminalModel().getRows()
        val end = min(lineCount, offset + rows)
        for (row in offset until end) {
            if (lineBuffer.getLineAt(row).hasBlink()) {
                return true
            }
        }
        return false
    }

    private fun drawCharacters(g: Graphics2D) {
        drawCharacters(
            g = g,
            verticalScrollOffset = terminal.getScrollingModel().getVerticalScrollOffset(),
            rows = terminal.getTerminalModel().getRows(),
            overflowBreak = false,
        )
    }

    private fun ensureRowCapacity(cols: Int) {
        if (cols <= rowCap) return
        rowCap = cols
        cellX = IntArray(cols)
        cellW = IntArray(cols)
        cellFg = IntArray(cols)
        cellBg = IntArray(cols)
        cellUlColor = IntArray(cols)
        cellFlags = IntArray(cols)
        cellChars = CharArray(cols)
        cellTexts = arrayOfNulls(cols)
        cellFonts = arrayOfNulls(cols)
        cellFontGridAligned = BooleanArray(cols)
        asciiRunBuf = CharArray(cols)
    }

    private fun ensureGridAlignedCache(g: Graphics2D, averageCharWidth: Int) {
        val frc = g.fontRenderContext
        if (gridAlignedFrc == frc && gridAlignedAvgWidth == averageCharWidth) {
            return
        }
        gridAlignedFrc = frc
        gridAlignedAvgWidth = averageCharWidth
        for (styleIdx in 0..3) {
            val f = styleFontByIdx(styleIdx)
            gridAlignedAscii[styleIdx] = isFontGridAlignedForAscii(g, f, averageCharWidth)
        }
    }

    private fun isFontGridAlignedForAscii(g: Graphics2D, f: Font, averageCharWidth: Int): Boolean {
        if (FontCanDisplay.canDisplayUpTo(f, ASCII_PRINTABLE) != -1) {
            return false
        }
        val fm = g.getFontMetrics(f)
        for (c in 0x20..0x7E) {
            if (fm.charWidth(c) != averageCharWidth) {
                return false
            }
        }
        return fm.stringWidth(ASCII_PRINTABLE) == ASCII_PRINTABLE.length * averageCharWidth
    }

    internal fun drawCharacters(
        g: Graphics2D,
        verticalScrollOffset: Int,
        rows: Int,
        overflowBreak: Boolean,
    ) {
        checkFont()
        val baseMetrics = getFontMetrics()
        val averageCharWidth = baseMetrics.charWidth('W')
        val lineHeight = baseMetrics.height
        if (averageCharWidth <= 0 || lineHeight <= 0) return
        val baseGDescent = g.getFontMetrics(font).descent

        val clip = g.clipBounds
        if (clip != null && (clip.height <= 0 || clip.width <= 0)) return
        val startI = if (clip != null) max(1, clip.y / lineHeight) else 1
        val endI = if (clip != null) min(rows, (clip.y + clip.height - 1) / lineHeight + 2) else rows
        if (startI > endI) return

        ensureGridAlignedCache(g, averageCharWidth)

        val terminalModel = terminal.getTerminalModel()
        val cols = terminalModel.getCols()
        if (cols <= 0) return
        ensureRowCapacity(cols)

        val reverseVideo = terminalModel.getData(DataKey.ReverseVideo, false)
        val cursorPosition = terminal.getCursorModel().getPosition()
        val maxVerticalScrollOffset = terminal.getScrollingModel().getMaxVerticalScrollOffset()
        val selectionModel = terminal.getSelectionModel()
        val cursorStyle = terminalModel.getData(DataKey.CursorStyle)
        val showCursor = terminalModel.getData(DataKey.ShowCursor)
        val markupModel = terminal.getMarkupModel()
        val blink = terminalBlink.blink
        val cursorBlink = terminalBlink.cursorBlink
        val hasFocus = terminalModel.getData(TerminalPanel.Focused, false)
        val lineBuffer = terminal.getDocument().getCurrentTerminalLineBuffer()
        val lineCount = lineBuffer.getLineCount()

        val palette = colorPalette
        val defaultBg = palette.getColor(TerminalColor.Basic.BACKGROUND)
        val defaultFg = palette.getColor(TerminalColor.Basic.FOREGROUND)
        val selectionBg = palette.getColor(TerminalColor.Basic.SELECTION_BACKGROUND)
        val selectionFg = palette.getColor(TerminalColor.Basic.SELECTION_FOREGROUND)
        val cursorBgColor = getAwtColor(palette.getColor(TerminalColor.Cursor.BACKGROUND))
        val defaultBgColor = getAwtColor(defaultBg)
        val ansiColors = IntArray(17)
        for (idx in 1..16) {
            ansiColors[idx] = palette.getXTerm256Color(idx)
        }

        val focusMode = terminalModel.getData(TerminalPanel.FocusMode, false) &&
            terminalModel.isAlternateScreenBuffer().not()
        val inactiveFg = if (focusMode) UIManager.getColor("textInactiveText").rgb else 0

        val hasAnySelection = selectionModel.hasSelection()
        val selBlock = if (hasAnySelection) selectionModel.isBlockSelection() else false
        val selStart = if (hasAnySelection) selectionModel.getSelectionStartPosition() else Position.unknown
        val selEnd = if (hasAnySelection) selectionModel.getSelectionEndPosition() else Position.unknown
        val selTop = if (hasAnySelection) min(selStart.y, selEnd.y) else 0
        val selBottom = if (hasAnySelection) max(selStart.y, selEnd.y) else -1
        val selLeft = if (hasAnySelection && selBlock) min(selStart.x, selEnd.x) else 0
        val selRight = if (hasAnySelection && selBlock) max(selStart.x, selEnd.x) else 0

        val imeTyping = inputMethodData.isTyping
        val imeRow = if (imeTyping) cursorPosition.y + verticalScrollOffset - 1 else -1
        val strokeWidth = (g.stroke as? BasicStroke)?.lineWidth?.toInt() ?: 0
        val cursorCol = cursorPosition.x + inputMethodData.offset
        val batchAsciiEnabled = !disableAsciiRunBatching

        for (i in startI..endI) {
            val row = verticalScrollOffset + i - 1
            if (overflowBreak && row >= lineCount) break

            val row1Based = row + 1
            val isCursorLine = i == cursorPosition.y + (maxVerticalScrollOffset - verticalScrollOffset)
            val rowInSelection = hasAnySelection && row1Based in selTop..selBottom
            val rowHighlighters = markupModel.getHighlightersInLine(row1Based)
            val hasRowHighlighters = rowHighlighters.isNotEmpty()
            val dimRow = focusMode && !isCursorLine
            val needTrailingCells = reverseVideo || rowInSelection || hasRowHighlighters
            val maxTrailingCol = if (needTrailingCells) {
                cols
            } else if (isCursorLine && showCursor && cursorCol in 1..cols) {
                cursorCol
            } else {
                0
            }

            val line = lineBuffer.getLineAt(row)
            var cellCount = 0
            var xOffset = 0
            var j = 1
            var rowHasNonCaretDecorations = false

            if (!imeTyping || row != imeRow) {
                if (line.isAsciiOnly()) {
                    val effectiveLen = min(line.effectiveLength(), cols)
                    val hasUl = line.hasUnderlineColors()
                    val hasLinks = line.hasHyperlinks()
                    var idx = 0
                    while (j <= cols && idx < effectiveLen) {
                        val rawCh = line.charAt(idx)
                        val ch = if (rawCh == Char.Null) Char.Space else rawCh
                        val styleValue = line.styleValueAt(idx)
                        val ulColor = if (hasUl) line.underlineColorAt(idx) else -1
                        val hasOsc8 = hasLinks && line.hyperlinkAt(idx) != null
                        val flags = emitCell(
                            cellIndex = cellCount,
                            colJ = j,
                            length = 1,
                            xOffset = xOffset,
                            averageCharWidth = averageCharWidth,
                            styleValue = styleValue,
                            ulColor = ulColor,
                            hasOsc8Link = hasOsc8,
                            isAsciiSingle = true,
                            singleChar = ch,
                            cellText = null,
                            row1Based = row1Based,
                            cols = cols,
                            defaultBg = defaultBg,
                            defaultFg = defaultFg,
                            ansiColors = ansiColors,
                            reverseVideo = reverseVideo,
                            hasRowHighlighters = hasRowHighlighters,
                            rowHighlighters = rowHighlighters,
                            rowInSelection = rowInSelection,
                            selBlock = selBlock,
                            selStart = selStart,
                            selEnd = selEnd,
                            selLeft = selLeft,
                            selRight = selRight,
                            selectionFg = selectionFg,
                            selectionBg = selectionBg,
                            dimRow = dimRow,
                            inactiveFg = inactiveFg,
                            blink = blink,
                            showCursor = showCursor,
                            isCursorLine = isCursorLine,
                            cursorCol = cursorCol,
                            batchAsciiEnabled = batchAsciiEnabled,
                        )
                        if ((flags and FLAG_CARET) == 0 && (flags and FLAG_HIDE_TEXT) == 0 && (flags and DECO_MASK) != 0) {
                            rowHasNonCaretDecorations = true
                        }
                        cellCount++
                        xOffset += averageCharWidth
                        j++
                        idx++
                    }
                } else {
                    val cells = line.renderedCells()
                    var idx = 0
                    while (j <= cols && idx < cells.size) {
                        val cell = cells[idx]
                        val text = cell.text
                        val isAsciiSingle = text.length == 1 && text[0].code in 0x20..0x7E
                        val flags = emitCell(
                            cellIndex = cellCount,
                            colJ = j,
                            length = cell.width,
                            xOffset = xOffset,
                            averageCharWidth = averageCharWidth,
                            styleValue = cell.style.value,
                            ulColor = cell.underlineColor,
                            hasOsc8Link = cell.hasHyperlink,
                            isAsciiSingle = isAsciiSingle,
                            singleChar = if (isAsciiSingle) text[0] else Char.Null,
                            cellText = if (isAsciiSingle) null else text,
                            row1Based = row1Based,
                            cols = cols,
                            defaultBg = defaultBg,
                            defaultFg = defaultFg,
                            ansiColors = ansiColors,
                            reverseVideo = reverseVideo,
                            hasRowHighlighters = hasRowHighlighters,
                            rowHighlighters = rowHighlighters,
                            rowInSelection = rowInSelection,
                            selBlock = selBlock,
                            selStart = selStart,
                            selEnd = selEnd,
                            selLeft = selLeft,
                            selRight = selRight,
                            selectionFg = selectionFg,
                            selectionBg = selectionBg,
                            dimRow = dimRow,
                            inactiveFg = inactiveFg,
                            blink = blink,
                            showCursor = showCursor,
                            isCursorLine = isCursorLine,
                            cursorCol = cursorCol,
                            batchAsciiEnabled = batchAsciiEnabled,
                        )
                        if ((flags and FLAG_CARET) == 0 && (flags and FLAG_HIDE_TEXT) == 0 && (flags and DECO_MASK) != 0) {
                            rowHasNonCaretDecorations = true
                        }
                        cellCount++
                        xOffset += cell.width * averageCharWidth
                        j += cell.width
                        idx++
                    }
                }

                // 补齐行尾需要渲染的空白格（仅在反显/选区/高亮/光标覆盖时才需要）
                while (j <= maxTrailingCol) {
                    val flags = emitCell(
                        cellIndex = cellCount,
                        colJ = j,
                        length = 1,
                        xOffset = xOffset,
                        averageCharWidth = averageCharWidth,
                        styleValue = 0L,
                        ulColor = -1,
                        hasOsc8Link = false,
                        isAsciiSingle = true,
                        singleChar = Char.Space,
                        cellText = null,
                        row1Based = row1Based,
                        cols = cols,
                        defaultBg = defaultBg,
                        defaultFg = defaultFg,
                        ansiColors = ansiColors,
                        reverseVideo = reverseVideo,
                        hasRowHighlighters = hasRowHighlighters,
                        rowHighlighters = rowHighlighters,
                        rowInSelection = rowInSelection,
                        selBlock = selBlock,
                        selStart = selStart,
                        selEnd = selEnd,
                        selLeft = selLeft,
                        selRight = selRight,
                        selectionFg = selectionFg,
                        selectionBg = selectionBg,
                        dimRow = dimRow,
                        inactiveFg = inactiveFg,
                        blink = blink,
                        showCursor = showCursor,
                        isCursorLine = isCursorLine,
                        cursorCol = cursorCol,
                        batchAsciiEnabled = batchAsciiEnabled,
                    )
                    if ((flags and FLAG_CARET) == 0 && (flags and FLAG_HIDE_TEXT) == 0 && (flags and DECO_MASK) != 0) {
                        rowHasNonCaretDecorations = true
                    }
                    cellCount++
                    xOffset += averageCharWidth
                    j++
                }
            } else {
                // IME 正在输入的行
                val characters = smartCharacters(row)
                var idx = 0
                while (j <= cols) {
                    val text: String
                    val styleValue: Long
                    val length: Int
                    if (idx < characters.size) {
                        val t = characters[idx++]
                        text = t.first
                        styleValue = t.second.value
                        length = t.third
                    } else {
                        if (!needTrailingCells && !(isCursorLine && showCursor && j <= cursorCol)) {
                            break
                        }
                        text = " "
                        styleValue = 0L
                        length = 1
                    }
                    val isAsciiSingle = text.length == 1 && text[0].code in 0x20..0x7E
                    val flags = emitCell(
                        cellIndex = cellCount,
                        colJ = j,
                        length = length,
                        xOffset = xOffset,
                        averageCharWidth = averageCharWidth,
                        styleValue = styleValue,
                        ulColor = -1,
                        hasOsc8Link = false,
                        isAsciiSingle = isAsciiSingle,
                        singleChar = if (isAsciiSingle) text[0] else Char.Null,
                        cellText = if (isAsciiSingle) null else text,
                        row1Based = row1Based,
                        cols = cols,
                        defaultBg = defaultBg,
                        defaultFg = defaultFg,
                        ansiColors = ansiColors,
                        reverseVideo = reverseVideo,
                        hasRowHighlighters = hasRowHighlighters,
                        rowHighlighters = rowHighlighters,
                        rowInSelection = rowInSelection,
                        selBlock = selBlock,
                        selStart = selStart,
                        selEnd = selEnd,
                        selLeft = selLeft,
                        selRight = selRight,
                        selectionFg = selectionFg,
                        selectionBg = selectionBg,
                        dimRow = dimRow,
                        inactiveFg = inactiveFg,
                        blink = blink,
                        showCursor = showCursor,
                        isCursorLine = isCursorLine,
                        cursorCol = cursorCol,
                        batchAsciiEnabled = batchAsciiEnabled,
                    )
                    if ((flags and FLAG_CARET) == 0 && (flags and FLAG_HIDE_TEXT) == 0 && (flags and DECO_MASK) != 0) {
                        rowHasNonCaretDecorations = true
                    }
                    cellCount++
                    xOffset += length * averageCharWidth
                    j += length
                }
            }

            val lineHasImages = line.hasImages()
            if (cellCount == 0 && !lineHasImages) continue

            val rowTopY = (i - 1) * lineHeight
            val rowBottomY = i * lineHeight

            // Pass 1：背景合并填充
            var k = 0
            while (k < cellCount) {
                if ((cellFlags[k] and FLAG_NEED_BG) == 0) {
                    k++
                    continue
                }
                val bgRgb = cellBg[k]
                val startX = cellX[k]
                var endX = startX + cellW[k]
                k++
                while (k < cellCount && (cellFlags[k] and FLAG_NEED_BG) != 0 && cellBg[k] == bgRgb) {
                    endX += cellW[k]
                    k++
                }
                g.color = getAwtColor(bgRgb)
                g.fillRect(startX, rowTopY, endX - startX, lineHeight)
            }

            // Pass 1.5：渲染该行内嵌 Sixel 图像切片
            if (lineHasImages) {
                drawRowImages(g, line, rowTopY, averageCharWidth, lineHeight)
            }

            // Pass 2a：非光标格装饰线合并绘制
            if (rowHasNonCaretDecorations) {
                drawRowDecorations(
                    g = g,
                    cellCount = cellCount,
                    rowBottomY = rowBottomY,
                    lineHeight = lineHeight,
                    strokeWidth = strokeWidth,
                )
            }

            // Pass 2b：光标格 + 文本（ASCII 连续 run 合并 drawChars，其余 drawString）
            var activeFont: Font? = null
            var activeDescent = baseGDescent
            var activeColorRgb = 0
            var activeColorDim = false
            var hasActiveColor = false

            var runLen = 0
            var runStartX = 0
            var runFont: Font? = null
            var runDescent = 0
            var runFgRgb = 0
            var runDim = false
            var runAllSpaces = true

            for (c in 0 until cellCount) {
                val flags = cellFlags[c]
                val isCaret = (flags and FLAG_CARET) != 0
                val hideText = (flags and FLAG_HIDE_TEXT) != 0

                if (isCaret) {
                    // 先 flush 之前的 ASCII 文本 run
                    if (runLen > 0) {
                        if (!runAllSpaces) {
                            val rf = runFont!!
                            if (activeFont !== rf) {
                                g.font = rf
                                activeFont = rf
                                activeDescent = runDescent
                            }
                            if (!hasActiveColor || activeColorRgb != runFgRgb || activeColorDim != runDim) {
                                g.color = if (runDim) getDimAwtColor(runFgRgb) else getAwtColor(runFgRgb)
                                activeColorRgb = runFgRgb
                                activeColorDim = runDim
                                hasActiveColor = true
                            }
                            g.drawChars(asciiRunBuf, 0, runLen, runStartX, rowBottomY - activeDescent)
                        }
                        runLen = 0
                        runAllSpaces = true
                    }

                    // 保持与原有单格完全一致的光标/装饰/文字绘制顺序
                    val f = cellFonts[c]!!
                    if (activeFont !== f) {
                        g.font = f
                        activeFont = f
                        activeDescent = if (f === font) baseGDescent else g.getFontMetrics(f).descent
                    }

                    val fgRgb = cellFg[c]
                    val isDim = (flags and FLAG_DIM) != 0
                    val fgColor = if (isDim) getDimAwtColor(fgRgb) else getAwtColor(fgRgb)
                    g.color = fgColor
                    hasActiveColor = false

                    if (!hideText && (flags and DECO_MASK) != 0) {
                        drawCellDecorations(
                            g = g,
                            xOffset = cellX[c],
                            charWidth = cellW[c],
                            rowBottomY = rowBottomY,
                            lineHeight = lineHeight,
                            strokeWidth = strokeWidth,
                            flags = flags,
                            fgColor = fgColor,
                            ulColorRgb = cellUlColor[c],
                        )
                    }

                    if (imeTyping || cursorBlink || !hasFocus) {
                        drawCursor(
                            g = g,
                            y = i,
                            xOffset = cellX[c],
                            width = cellW[c],
                            lineHeight = lineHeight,
                            cursorStyle = cursorStyle,
                            hasFocus = hasFocus,
                            cursorBgColor = cursorBgColor,
                        )
                        if (hasFocus && cursorStyle == CursorStyle.Block && !imeTyping) {
                            g.color = defaultBgColor
                        } else {
                            g.color = getAwtColor(fgRgb)
                        }
                    }

                    if (!hideText && (flags and FLAG_WHITESPACE) == 0) {
                        val baselineY = rowBottomY - activeDescent
                        if ((flags and FLAG_ASCII_SINGLE) != 0) {
                            asciiRunBuf[0] = cellChars[c]
                            g.drawChars(asciiRunBuf, 0, 1, cellX[c], baselineY)
                        } else {
                            g.drawString(cellTexts[c]!!, cellX[c], baselineY)
                        }
                    }
                    continue
                }

                if (hideText) {
                    if (runLen > 0) {
                        if (!runAllSpaces) {
                            val rf = runFont!!
                            if (activeFont !== rf) {
                                g.font = rf
                                activeFont = rf
                                activeDescent = runDescent
                            }
                            if (!hasActiveColor || activeColorRgb != runFgRgb || activeColorDim != runDim) {
                                g.color = if (runDim) getDimAwtColor(runFgRgb) else getAwtColor(runFgRgb)
                                activeColorRgb = runFgRgb
                                activeColorDim = runDim
                                hasActiveColor = true
                            }
                            g.drawChars(asciiRunBuf, 0, runLen, runStartX, rowBottomY - activeDescent)
                        }
                        runLen = 0
                        runAllSpaces = true
                    }
                    continue
                }

                val isAsciiSingle = (flags and FLAG_ASCII_SINGLE) != 0
                val canBatch = isAsciiSingle && cellFontGridAligned[c]
                val f = cellFonts[c]!!
                val fgRgb = cellFg[c]
                val isDim = (flags and FLAG_DIM) != 0

                if (canBatch) {
                    val ch = cellChars[c]
                    if (runLen > 0 && (runFont !== f || runFgRgb != fgRgb || runDim != isDim)) {
                        if (!runAllSpaces) {
                            val rf = runFont!!
                            if (activeFont !== rf) {
                                g.font = rf
                                activeFont = rf
                                activeDescent = runDescent
                            }
                            if (!hasActiveColor || activeColorRgb != runFgRgb || activeColorDim != runDim) {
                                g.color = if (runDim) getDimAwtColor(runFgRgb) else getAwtColor(runFgRgb)
                                activeColorRgb = runFgRgb
                                activeColorDim = runDim
                                hasActiveColor = true
                            }
                            g.drawChars(asciiRunBuf, 0, runLen, runStartX, rowBottomY - activeDescent)
                        }
                        runLen = 0
                        runAllSpaces = true
                    }

                    if (runLen == 0) {
                        runStartX = cellX[c]
                        runFont = f
                        runDescent = if (f === font) baseGDescent else g.getFontMetrics(f).descent
                        runFgRgb = fgRgb
                        runDim = isDim
                        runAllSpaces = (ch == Char.Space)
                    } else if (ch != Char.Space) {
                        runAllSpaces = false
                    }
                    asciiRunBuf[runLen++] = ch
                } else {
                    if (runLen > 0) {
                        if (!runAllSpaces) {
                            val rf = runFont!!
                            if (activeFont !== rf) {
                                g.font = rf
                                activeFont = rf
                                activeDescent = runDescent
                            }
                            if (!hasActiveColor || activeColorRgb != runFgRgb || activeColorDim != runDim) {
                                g.color = if (runDim) getDimAwtColor(runFgRgb) else getAwtColor(runFgRgb)
                                activeColorRgb = runFgRgb
                                activeColorDim = runDim
                                hasActiveColor = true
                            }
                            g.drawChars(asciiRunBuf, 0, runLen, runStartX, rowBottomY - activeDescent)
                        }
                        runLen = 0
                        runAllSpaces = true
                    }

                    if ((flags and FLAG_WHITESPACE) == 0) {
                        if (activeFont !== f) {
                            g.font = f
                            activeFont = f
                            activeDescent = if (f === font) baseGDescent else g.getFontMetrics(f).descent
                        }
                        if (!hasActiveColor || activeColorRgb != fgRgb || activeColorDim != isDim) {
                            g.color = if (isDim) getDimAwtColor(fgRgb) else getAwtColor(fgRgb)
                            activeColorRgb = fgRgb
                            activeColorDim = isDim
                            hasActiveColor = true
                        }
                        val baselineY = rowBottomY - activeDescent
                        if (isAsciiSingle) {
                            asciiRunBuf[0] = cellChars[c]
                            g.drawChars(asciiRunBuf, 0, 1, cellX[c], baselineY)
                        } else {
                            g.drawString(cellTexts[c]!!, cellX[c], baselineY)
                        }
                    }
                }
            }

            if (runLen > 0 && !runAllSpaces) {
                val rf = runFont!!
                if (activeFont !== rf) {
                    g.font = rf
                    activeFont = rf
                    activeDescent = runDescent
                }
                if (!hasActiveColor || activeColorRgb != runFgRgb || activeColorDim != runDim) {
                    g.color = if (runDim) getDimAwtColor(runFgRgb) else getAwtColor(runFgRgb)
                }
                g.drawChars(asciiRunBuf, 0, runLen, runStartX, rowBottomY - activeDescent)
            }
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun emitCell(
        cellIndex: Int,
        colJ: Int,
        length: Int,
        xOffset: Int,
        averageCharWidth: Int,
        styleValue: Long,
        ulColor: Int,
        hasOsc8Link: Boolean,
        isAsciiSingle: Boolean,
        singleChar: Char,
        cellText: String?,
        row1Based: Int,
        cols: Int,
        defaultBg: Int,
        defaultFg: Int,
        ansiColors: IntArray,
        reverseVideo: Boolean,
        hasRowHighlighters: Boolean,
        rowHighlighters: List<Highlighter>,
        rowInSelection: Boolean,
        selBlock: Boolean,
        selStart: Position,
        selEnd: Position,
        selLeft: Int,
        selRight: Int,
        selectionFg: Int,
        selectionBg: Int,
        dimRow: Boolean,
        inactiveFg: Int,
        blink: Boolean,
        showCursor: Boolean,
        isCursorLine: Boolean,
        cursorCol: Int,
        batchAsciiEnabled: Boolean,
    ): Int {
        var effStyleValue = styleValue
        val rawBg = ((effStyleValue ushr 16) and 0xFFFFFFL).toInt()
        val rawFg = ((effStyleValue ushr 40) and 0xFFFFFFL).toInt()
        val isBgRgb = (effStyleValue and MASK_BG_RGB) != 0L
        val isFgRgb = (effStyleValue and MASK_FG_RGB) != 0L
        var bg = if (isBgRgb) rawBg else if (rawBg == 0) defaultBg else if (rawBg <= 16) ansiColors[rawBg] else rawBg
        var fg = if (isFgRgb) rawFg else if (rawFg == 0) defaultFg else if (rawFg <= 16) ansiColors[rawFg] else rawFg

        if (reverseVideo || (effStyleValue and MASK_INVERSE) != 0L) {
            val tmp = fg
            fg = bg
            bg = tmp
        }

        if (hasRowHighlighters) {
            var pos: Position? = null
            for (hIndex in 0 until rowHighlighters.size) {
                val h = rowHighlighters[hIndex]
                val r = h.getHighlighterRange()
                if (SelectionModelImpl.isPointInsideArea(r.start, r.end, colJ, row1Based, cols)) {
                    val p = pos ?: Position(row1Based, colJ).also { pos = it }
                    val hs = h.getTextStyle(p, TextStyle(effStyleValue))
                    effStyleValue = hs.value
                    val hFg = hs.foreground
                    val hBg = hs.background
                    val hFgRgb = (effStyleValue and MASK_FG_RGB) != 0L
                    val hBgRgb = (effStyleValue and MASK_BG_RGB) != 0L
                    fg = if (hFgRgb) hFg else if (hFg == 0) defaultFg else if (hFg <= 16) ansiColors[hFg] else hFg
                    bg = if (hBgRgb) hBg else if (hBg == 0) defaultBg else if (hBg <= 16) ansiColors[hBg] else hBg
                }
            }
        }

        val hasSelection = rowInSelection && if (selBlock) {
            colJ in selLeft..selRight
        } else {
            SelectionModelImpl.isPointInsideArea(selStart, selEnd, colJ, row1Based, cols)
        }

        if (hasSelection) {
            fg = selectionFg
            bg = selectionBg
        }

        if (dimRow && !hasSelection) {
            bg = defaultBg
            fg = inactiveFg
        }

        var flags = 0
        if ((effStyleValue and MASK_INVERSE) != 0L || bg != defaultBg) {
            flags = flags or FLAG_NEED_BG
        }
        val rawUlStyle = ((effStyleValue ushr 12) and 0x7L).toInt()
        var effUlStyle = when {
            rawUlStyle != TextStyle.UNDERLINE_NONE -> rawUlStyle
            (effStyleValue and MASK_DOUBLY_UNDERLINE) != 0L -> TextStyle.UNDERLINE_DOUBLE
            (effStyleValue and MASK_UNDERLINE) != 0L -> TextStyle.UNDERLINE_SINGLE
            else -> TextStyle.UNDERLINE_NONE
        }
        if (effUlStyle == TextStyle.UNDERLINE_NONE && hasOsc8Link) {
            effUlStyle = TextStyle.UNDERLINE_SINGLE
        }
        if (effUlStyle != TextStyle.UNDERLINE_NONE) {
            flags = flags or ((effUlStyle and 0x7) shl UL_STYLE_SHIFT)
        }
        if ((effStyleValue and MASK_LINE_THROUGH) != 0L) {
            flags = flags or FLAG_LINE_THROUGH
        }
        if ((effStyleValue and MASK_OVERLINE) != 0L) {
            flags = flags or FLAG_OVERLINE
        }
        if ((effStyleValue and MASK_DIM) != 0L) {
            flags = flags or FLAG_DIM
        }
        if ((effStyleValue and MASK_HIDDEN) != 0L || ((effStyleValue and MASK_BLINK) != 0L && !blink)) {
            flags = flags or FLAG_HIDE_TEXT
        }
        if (showCursor && isCursorLine && colJ == cursorCol) {
            flags = flags or FLAG_CARET
        }
        if (ulColor >= 0) {
            flags = flags or FLAG_HAS_UL_COLOR
            cellUlColor[cellIndex] = ulColor
        } else {
            cellUlColor[cellIndex] = -1
        }

        val styleBits = ((effStyleValue and MASK_BOLD).toInt()) or ((effStyleValue and MASK_ITALIC).toInt())
        if (isAsciiSingle) {
            flags = flags or FLAG_ASCII_SINGLE
            if (singleChar == Char.Space) {
                flags = flags or FLAG_WHITESPACE
            }
            val resolvedFont = resolveAsciiFont(singleChar, styleBits)
            cellChars[cellIndex] = singleChar
            cellTexts[cellIndex] = null
            cellFonts[cellIndex] = resolvedFont
            cellFontGridAligned[cellIndex] =
                batchAsciiEnabled && resolvedFont === styleFontByIdx(styleBits) && gridAlignedAscii[styleBits]
        } else {
            val txt = cellText!!
            if (txt == " ") {
                flags = flags or FLAG_WHITESPACE
            }
            cellTexts[cellIndex] = txt
            cellFonts[cellIndex] = getDisplayFont(txt, TextStyle(effStyleValue))
            cellFontGridAligned[cellIndex] = false
        }

        cellX[cellIndex] = xOffset
        cellW[cellIndex] = length * averageCharWidth
        cellFg[cellIndex] = fg
        cellBg[cellIndex] = bg
        cellFlags[cellIndex] = flags
        return flags
    }

    private fun drawRowDecorations(
        g: Graphics2D,
        cellCount: Int,
        rowBottomY: Int,
        lineHeight: Int,
        strokeWidth: Int,
    ) {
        var k = 0
        while (k < cellCount) {
            val f = cellFlags[k]
            if ((f and FLAG_CARET) != 0 || (f and FLAG_HIDE_TEXT) != 0 || (f and DECO_MASK) == 0) {
                k++
                continue
            }
            val fgRgb = cellFg[k]
            val isDim = (f and FLAG_DIM) != 0
            val deco = f and DECO_MASK
            val hasUlColor = (f and FLAG_HAS_UL_COLOR) != 0
            val ulColorRgb = cellUlColor[k]
            val startX = cellX[k]
            var endX = startX + cellW[k]
            k++
            while (k < cellCount) {
                val nf = cellFlags[k]
                if ((nf and FLAG_CARET) != 0 || (nf and FLAG_HIDE_TEXT) != 0) break
                val nHasUlColor = (nf and FLAG_HAS_UL_COLOR) != 0
                if ((nf and DECO_MASK) != deco ||
                    cellFg[k] != fgRgb ||
                    ((nf and FLAG_DIM) != 0) != isDim ||
                    nHasUlColor != hasUlColor ||
                    (hasUlColor && cellUlColor[k] != ulColorRgb)
                ) {
                    break
                }
                endX += cellW[k]
                k++
            }

            val fgColor = if (isDim) getDimAwtColor(fgRgb) else getAwtColor(fgRgb)
            drawDecorationsForSpan(g, startX, endX, rowBottomY, lineHeight, strokeWidth, f, fgColor, ulColorRgb)
        }
    }

    private fun drawCellDecorations(
        g: Graphics2D,
        xOffset: Int,
        charWidth: Int,
        rowBottomY: Int,
        lineHeight: Int,
        strokeWidth: Int,
        flags: Int,
        fgColor: Color,
        ulColorRgb: Int,
    ) {
        drawDecorationsForSpan(
            g = g,
            startX = xOffset,
            endX = xOffset + charWidth,
            rowBottomY = rowBottomY,
            lineHeight = lineHeight,
            strokeWidth = strokeWidth,
            flags = flags,
            fgColor = fgColor,
            ulColorRgb = ulColorRgb,
        )
    }

    private fun drawDecorationsForSpan(
        g: Graphics2D,
        startX: Int,
        endX: Int,
        rowBottomY: Int,
        lineHeight: Int,
        strokeWidth: Int,
        flags: Int,
        fgColor: Color,
        ulColorRgb: Int,
    ) {
        if (endX <= startX) return
        val ulStyle = (flags and UL_STYLE_MASK) ushr UL_STYLE_SHIFT
        val hasOverline = (flags and FLAG_OVERLINE) != 0
        val hasLineThrough = (flags and FLAG_LINE_THROUGH) != 0

        if (hasOverline || hasLineThrough) {
            g.color = fgColor
            if (hasOverline) {
                val overlineY = rowBottomY - lineHeight
                g.drawLine(startX, overlineY, endX, overlineY)
            }
            if (hasLineThrough) {
                val lineThroughY = rowBottomY - lineHeight / 2
                g.drawLine(startX, lineThroughY, endX, lineThroughY)
            }
        }

        if (ulStyle != TextStyle.UNDERLINE_NONE) {
            val ulColor = if ((flags and FLAG_HAS_UL_COLOR) != 0) getAwtColor(ulColorRgb) else fgColor
            g.color = ulColor
            when (ulStyle) {
                TextStyle.UNDERLINE_SINGLE -> {
                    val uy = rowBottomY - strokeWidth
                    g.drawLine(startX, uy, endX, uy)
                }

                TextStyle.UNDERLINE_DOUBLE -> {
                    val lowerY = rowBottomY - 1
                    val upperY = rowBottomY - 3
                    g.drawLine(startX, lowerY, endX, lowerY)
                    g.drawLine(startX, upperY, endX, upperY)
                }

                TextStyle.UNDERLINE_CURLY -> {
                    drawCurlyUnderline(g, startX, endX, rowBottomY)
                }

                TextStyle.UNDERLINE_DOTTED -> {
                    val uy = rowBottomY - strokeWidth
                    val oldStroke = g.stroke
                    g.stroke = STROKE_DOTTED
                    try {
                        g.drawLine(startX, uy, endX, uy)
                    } finally {
                        g.stroke = oldStroke
                    }
                }

                TextStyle.UNDERLINE_DASHED -> {
                    val uy = rowBottomY - strokeWidth
                    val oldStroke = g.stroke
                    g.stroke = STROKE_DASHED
                    try {
                        g.drawLine(startX, uy, endX, uy)
                    } finally {
                        g.stroke = oldStroke
                    }
                }
            }
        }
    }

    private fun drawCurlyUnderline(g: Graphics2D, startX: Int, endX: Int, rowBottomY: Int) {
        val highY = rowBottomY - 3
        val lowY = rowBottomY - 1
        var curX = startX
        var nextVertex = ((curX / 3) + 1) * 3
        while (curX < endX) {
            val segEnd = min(endX, nextVertex)
            val y1 = kotlin.math.round(curlyYAt(curX, highY, lowY)).toInt()
            val y2 = kotlin.math.round(curlyYAt(segEnd, highY, lowY)).toInt()
            g.drawLine(curX, y1, segEnd, y2)
            curX = segEnd
            nextVertex += 3
        }
    }

    private fun drawRowImages(
        g: Graphics2D,
        line: TerminalLine,
        rowTopY: Int,
        averageCharWidth: Int,
        lineHeight: Int,
    ) {
        val slices = line.imageSlices() ?: return
        for (slice in slices) {
            if (slice.srcHeight <= 0 || slice.srcWidth <= 0) continue
            val img = slice.image.image
            val dx1 = slice.startCol * averageCharWidth
            val dy1 = rowTopY
            val dh = slice.srcHeight.coerceAtMost(lineHeight)
            val sy2 = (slice.srcY + dh).coerceAtMost(img.height)
            if (sy2 <= slice.srcY) continue
            g.drawImage(
                img,
                dx1,
                dy1,
                dx1 + slice.srcWidth,
                dy1 + (sy2 - slice.srcY),
                0,
                slice.srcY,
                slice.srcWidth,
                sy2,
                null,
            )
        }
    }

    private fun curlyYAt(x: Int, highY: Int, lowY: Int): Double {
        val phase = ((x % 6) + 6) % 6
        return if (phase <= 3) {
            highY + (lowY - highY) * (phase / 3.0)
        } else {
            lowY - (lowY - highY) * ((phase - 3) / 3.0)
        }
    }

    private fun getAwtColor(rgb: Int): Color {
        var c = colorCache[rgb]
        if (c == null) {
            if (colorCache.size > 2048) {
                colorCache.clear()
            }
            c = Color(rgb)
            colorCache[rgb] = c
        }
        return c
    }

    private fun getDimAwtColor(rgb: Int): Color {
        var c = dimColorCache[rgb]
        if (c == null) {
            if (dimColorCache.size > 2048) {
                dimColorCache.clear()
            }
            c = getAwtColor(rgb).darker()
            dimColorCache[rgb] = c
        }
        return c
    }

    /**
     * 融合输入法
     */
    private fun smartCharacters(row: Int): List<Triple<String, TextStyle, Int>> {
        val buffer = terminal.getDocument().getCurrentTerminalLineBuffer()
        val line = buffer.getLineAt(row)
        val characters = line.characters()

        if (inputMethodData.isNoTyping) {
            return characters
        }

        val position = terminal.getCursorModel().getPosition()
        // 光标行也就是输入行
        if (position.y + terminal.getScrollingModel().getVerticalScrollOffset() - 1 == row) {
            val imeLine = TerminalLine()
            imeLine.write(0, inputMethodData.chars)
            var index = 0
            for (i in 0 until characters.size) {
                index += characters[i].third
                if (index >= position.x) {
                    characters.addAll(i, imeLine.characters())
                    break
                }
            }
        }

        return characters
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun styleFontByIdx(styleIdx: Int): Font {
        return when (styleIdx) {
            1 -> boldFont
            2 -> italicFont
            3 -> boldItalicFont
            else -> font
        }
    }

    private fun rendererFontToFont(rf: RendererFont, displayFont: Font): Font {
        return when (rf) {
            RendererFont.Base -> displayFont
            RendererFont.Fallback -> fallbackFont ?: monospacedFont
            RendererFont.Monospaced -> if (SystemInfo.isMacOS) displayFont else monospacedFont
        }
    }

    private fun computeRendererFont(displayFont: Font, text: String): RendererFont {
        if (FontCanDisplay.canDisplayUpTo(displayFont, text) == -1) {
            return RendererFont.Base
        }
        val fallbackTerminalFont = fallbackFont ?: monospacedFont
        return if (fallbackTerminalFont.fontName == monospacedFont.fontName) {
            RendererFont.Monospaced
        } else if (FontCanDisplay.canDisplayUpTo(fallbackTerminalFont, text) != -1) {
            RendererFont.Monospaced
        } else {
            RendererFont.Fallback
        }
    }

    private fun resolveAsciiFont(ch: Char, styleBits: Int): Font {
        val displayFont = styleFontByIdx(styleBits)
        val code = ch.code
        val table = asciiFontCache[styleBits]
        val cached = table[code].toInt()
        if (cached != 0) {
            val rf = when (cached) {
                1 -> RendererFont.Base
                2 -> RendererFont.Monospaced
                else -> RendererFont.Fallback
            }
            return rendererFontToFont(rf, displayFont)
        }
        val rf = computeRendererFont(displayFont, ch.toString())
        table[code] = when (rf) {
            RendererFont.Base -> 1
            RendererFont.Monospaced -> 2
            RendererFont.Fallback -> 3
        }
        return rendererFontToFont(rf, displayFont)
    }

    fun getDisplayFont(text: String, style: TextStyle): Font {
        assertEventDispatchThread()

        val styleBits = (if (style.bold) 1 else 0) or (if (style.italic) 2 else 0)
        val displayFont = styleFontByIdx(styleBits)

        if (text.length == 1) {
            val code = text[0].code
            if (code < 128) {
                return resolveAsciiFont(text[0], styleBits)
            }
            val cpKey = (styleBits.toLong() shl 32) or (code.toLong() and 0xFFFFFFFFL)
            var rf = codePointFontCache[cpKey]
            if (rf == null) {
                if (codePointFontCache.size > 4096) {
                    codePointFontCache.clear()
                }
                rf = computeRendererFont(displayFont, text)
                codePointFontCache[cpKey] = rf
            }
            return rendererFontToFont(rf, displayFont)
        }

        if (text.length == 2 && Character.isSurrogatePair(text[0], text[1])) {
            val cp = Character.toCodePoint(text[0], text[1])
            val cpKey = (styleBits.toLong() shl 32) or (cp.toLong() and 0xFFFFFFFFL)
            var rf = codePointFontCache[cpKey]
            if (rf == null) {
                if (codePointFontCache.size > 4096) {
                    codePointFontCache.clear()
                }
                rf = computeRendererFont(displayFont, text)
                codePointFontCache[cpKey] = rf
            }
            return rendererFontToFont(rf, displayFont)
        }

        val key = "${styleBits}:${text}"
        var rf = graphemeFontCache[key]
        if (rf == null) {
            rf = computeRendererFont(displayFont, text)
            graphemeFontCache[key] = rf
        }
        return rendererFontToFont(rf, displayFont)
    }

    private fun drawLineNumber(g: Graphics) {
        if (!debug) return

        g.color = DynamicColor("Component.warning.focusedBorderColor")
        val fontMetrics = getFontMetrics()
        val lineHeight = getLineHeight()
        val verticalScrollOffset = terminal.getScrollingModel().getVerticalScrollOffset()


        for (i in 1..height / lineHeight) {
            val text = "${verticalScrollOffset + i}"
            val w = fontMetrics.stringWidth(text)
            g.drawString(text, width - w, i * lineHeight - fontMetrics.descent)
        }
    }


    private fun createBaseFont(): Font {
        return Font(fontConfig.font, Font.PLAIN, fontConfig.fontSize)
    }

    private fun createFallbackFont(): Font? {
        val name = fontConfig.fallbackFont
        return if (name.isBlank()) {
            null
        } else {
            Font(name, Font.PLAIN, fontConfig.fontSize)
        }
    }

    fun toast(text: String, duration: Duration) {
        toaster.toast(text, duration)
    }

    fun hideToast() {
        toaster.hideToast()
    }

    private data class Toast(val text: String)
    private inner class Toaster : TerminalPaintListener {
        private val toasts = mutableListOf<Toast>()

        override fun after(
            offset: Int,
            count: Int,
            g: Graphics,
            terminalPanel: TerminalPanel,
            terminalDisplay: TerminalDisplay,
            terminal: Terminal
        ) {
            if (toasts.isEmpty()) return
            val toast = toasts.last()
            val font = g.font

            g.font = getDisplayFont(toast.text, TextStyle.Default)

            val fontMetrics = g.fontMetrics
            val lineHeight = fontMetrics.height
            val padding = getAverageCharWidth()
            val maxWidth = (terminalDisplay.width - padding * 2).coerceAtLeast(1)
            val lines = wrapToast(toast.text, fontMetrics, maxWidth)
            val width = lines.maxOf { fontMetrics.stringWidth(it) } + padding * 2
            val height = lineHeight * lines.size + lineHeight / 2
            val x = terminalDisplay.width / 2 - width / 2
            val y = terminalDisplay.height / 2 - height / 2

            g.color = getAwtColor(colorPalette.getColor(TerminalColor.Basic.FOREGROUND))
            g.fillRect(x, y, width, height)

            g.color = getAwtColor(colorPalette.getColor(TerminalColor.Basic.BACKGROUND))
            lines.forEachIndexed { index, line ->
                g.drawString(line, x + padding, y + (index + 1) * lineHeight)
            }

            g.font = font
        }

        fun toast(text: String, duration: Duration) {
            if (!terminalPanel.showToast) {
                return
            }

            val toast = Toast(text)
            swingCoroutineScope.launch(Dispatchers.Swing) {
                delay(duration)
                toasts.remove(toast)
                terminalPanel.repaintImmediate()
            }
            toasts.add(toast)
            terminalPanel.repaintImmediate()
        }

        fun hideToast() {
            toasts.clear()
            terminalPanel.repaintImmediate()
        }
    }


    private object FontCanDisplay {
        private val getFont2DMethod: Method? = runCatching {
            Font::class.java.getDeclaredMethod("getFont2D").apply { isAccessible = true }
        }.getOrNull()

        private val getMapperMethods = ConcurrentHashMap<Class<*>, Method>()
        private val charToGlyphCharMethods = ConcurrentHashMap<Class<*>, Method>()
        private val charToGlyphIntMethods = ConcurrentHashMap<Class<*>, Method?>()

        @Volatile
        private var reflectionFailed = (getFont2DMethod == null)

        private fun findMethod(cls: Class<*>, name: String, paramType: Class<*>): Method? {
            var c: Class<*>? = cls
            while (c != null) {
                val m = runCatching {
                    c.getDeclaredMethod(name, paramType).apply { isAccessible = true }
                }.getOrNull()
                if (m != null) return m
                c = c.superclass
            }
            return null
        }

        private fun findNoArgMethod(cls: Class<*>, name: String): Method? {
            var c: Class<*>? = cls
            while (c != null) {
                val m = runCatching {
                    c.getDeclaredMethod(name).apply { isAccessible = true }
                }.getOrNull()
                if (m != null) return m
                c = c.superclass
            }
            return null
        }

        fun canDisplayUpTo(font: Font, str: String): Int {
            if (SystemInfo.isWindows || SystemInfo.isLinux || reflectionFailed) {
                return font.canDisplayUpTo(str)
            }

            return try {
                val font2d = getFont2DMethod?.invoke(font) ?: return font.canDisplayUpTo(str)
                val getMapper = getMapperMethods.computeIfAbsent(font2d.javaClass) { cls ->
                    findNoArgMethod(cls, "getMapper")
                        ?: throw NoSuchMethodException("getMapper")
                }
                val mapper = getMapper.invoke(font2d) ?: return font.canDisplayUpTo(str)
                val mapperClass = mapper.javaClass
                val charToGlyphChar = charToGlyphCharMethods.computeIfAbsent(mapperClass) { cls ->
                    findMethod(cls, "charToGlyph", Char::class.javaPrimitiveType!!)
                        ?: throw NoSuchMethodException("charToGlyph(char)")
                }
                val charToGlyphInt = charToGlyphIntMethods.computeIfAbsent(mapperClass) { cls ->
                    findMethod(cls, "charToGlyph", Int::class.javaPrimitiveType!!)
                }

                val len = str.length
                var i = 0
                while (i < len) {
                    val c = str[i]
                    val glyph = charToGlyphChar.invoke(mapper, c) as Int
                    if (glyph >= 0) {
                        i++
                        continue
                    }
                    if (!Character.isHighSurrogate(c) || i + 1 >= len) {
                        return i
                    }
                    val cp = str.codePointAt(i)
                    val cpGlyph = if (charToGlyphInt != null) {
                        charToGlyphInt.invoke(mapper, cp) as Int
                    } else {
                        if (font.canDisplay(cp)) 0 else -1
                    }
                    if (cpGlyph < 0) {
                        return i
                    }
                    i += 2
                }
                -1
            } catch (_: Throwable) {
                reflectionFailed = true
                font.canDisplayUpTo(str)
            }
        }
    }

}
