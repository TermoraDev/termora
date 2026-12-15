package app.termora.terminal.panel

import app.termora.Application
import app.termora.ApplicationScope
import app.termora.database.DatabaseManager
import java.awt.Graphics
import java.net.URI
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import app.termora.terminal.Terminal
import app.termora.terminal.Position
import app.termora.terminal.Document
import app.termora.terminal.TerminalLine
import app.termora.terminal.HighlighterRange
import app.termora.terminal.Highlighter
import app.termora.terminal.HyperlinkHighlighter
import app.termora.terminal.MarkupModel
import app.termora.terminal.MarkupModelImpl
import app.termora.terminal.Null
import app.termora.terminal.SoftHyphen
import app.termora.terminal.ComplexCell
import app.termora.terminal.isAlternateScreenBuffer

class TerminalHyperlinkPaintListener private constructor(
    private val hyperlinkEnabled: () -> Boolean,
) : TerminalPaintListener {
    companion object {
        fun getInstance(): TerminalHyperlinkPaintListener {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(TerminalHyperlinkPaintListener::class) {
                    TerminalHyperlinkPaintListener { DatabaseManager.getInstance().terminal.hyperlink }
                }
        }

        internal fun createForTest(hyperlinkEnabled: () -> Boolean): TerminalHyperlinkPaintListener {
            return TerminalHyperlinkPaintListener(hyperlinkEnabled)
        }
    }

    private class ScanCache(
        var alternateScreen: Boolean = false,
        var startOffset: Int = -1,
        var endOffset: Int = -1,
        var cols: Int = -1,
        var markupClearRevision: Long = -1L,
        var lines: Array<TerminalLine?> = emptyArray(),
        var versions: LongArray = LongArray(0),
        var lineSlots: Int = 0,
        var hasHighlighters: Boolean = false,
    )

    private val regex = Regex("https?://\\S*[^.\\s'\",()<>\\[\\]]")
    private val caches = WeakHashMap<Terminal, ScanCache>()
    private val lineSb = StringBuilder(256)
    private var rowBuf = IntArray(256)
    private var colBuf = IntArray(256)

    private fun ensureCoordCapacity(size: Int) {
        if (size <= rowBuf.size) return
        val newCap = max(rowBuf.size shl 1, size)
        rowBuf = rowBuf.copyOf(newCap)
        colBuf = colBuf.copyOf(newCap)
    }

    private fun isCacheValid(
        cache: ScanCache,
        document: Document,
        alternateScreen: Boolean,
        startOffset: Int,
        endOffset: Int,
        cols: Int,
        clearRev: Long,
    ): Boolean {
        val len = endOffset - startOffset
        if (cache.alternateScreen != alternateScreen ||
            cache.startOffset != startOffset ||
            cache.endOffset != endOffset ||
            cache.cols != cols ||
            cache.markupClearRevision != clearRev ||
            cache.lineSlots < len
        ) {
            return false
        }
        for (k in 0 until len) {
            val line = document.getLine(startOffset + k + 1)
            if (cache.lines[k] !== line || cache.versions[k] != line.version) {
                return false
            }
        }
        return true
    }

    private fun updateCache(
        cache: ScanCache,
        document: Document,
        alternateScreen: Boolean,
        startOffset: Int,
        endOffset: Int,
        cols: Int,
        clearRev: Long,
        hasHighlighters: Boolean,
    ) {
        val len = endOffset - startOffset
        if (cache.lines.size < len) {
            cache.lines = arrayOfNulls(len)
            cache.versions = LongArray(len)
        }
        for (k in 0 until len) {
            val line = document.getLine(startOffset + k + 1)
            cache.lines[k] = line
            cache.versions[k] = line.version
        }
        // 清理多余旧引用避免内存滞留
        for (k in len until cache.lineSlots) {
            cache.lines[k] = null
        }
        cache.alternateScreen = alternateScreen
        cache.startOffset = startOffset
        cache.endOffset = endOffset
        cache.cols = cols
        cache.markupClearRevision = clearRev
        cache.lineSlots = len
        cache.hasHighlighters = hasHighlighters
    }

    private fun clearHighlighters(markupModel: MarkupModel, cache: ScanCache) {
        if (cache.hasHighlighters) {
            markupModel.removeAllHighlighters(Highlighter.HYPERLINK)
            cache.hasHighlighters = false
        }
        cache.startOffset = -1
        cache.endOffset = -1
        for (k in 0 until cache.lineSlots) {
            cache.lines[k] = null
        }
        cache.lineSlots = 0
    }

    override fun before(
        offset: Int,
        count: Int,
        g: Graphics,
        terminalPanel: TerminalPanel,
        terminalDisplay: TerminalDisplay,
        terminal: Terminal
    ) {
        val cache = caches.getOrPut(terminal) { ScanCache() }
        val markupModel = terminal.getMarkupModel()

        if (!hyperlinkEnabled()) {
            clearHighlighters(markupModel, cache)
            return
        }

        val document = terminal.getDocument()
        val lineCount = document.getLineCount()
        if (lineCount <= 0 || count <= 0) {
            clearHighlighters(markupModel, cache)
            return
        }

        var startOffset = min(max(offset, 0), lineCount)
        var endOffset = min(startOffset + count, lineCount)

        // 获取开始行
        while (startOffset > 0) {
            if (document.getLine(startOffset).wrapped) {
                startOffset--
            } else {
                break
            }
        }

        // 获取结束行
        while (endOffset < lineCount) {
            if (document.getLine(endOffset).wrapped) {
                endOffset++
            } else {
                break
            }
        }

        if (startOffset >= endOffset) {
            clearHighlighters(markupModel, cache)
            return
        }

        val terminalModel = terminal.getTerminalModel()
        val alternateScreen = terminalModel.isAlternateScreenBuffer()
        val cols = terminalModel.getCols()
        val clearRev = (markupModel as? MarkupModelImpl)?.clearRevision ?: -1L

        if (isCacheValid(cache, document, alternateScreen, startOffset, endOffset, cols, clearRev)) {
            return
        }

        // 删除之前的
        if (cache.hasHighlighters) {
            markupModel.removeAllHighlighters(Highlighter.HYPERLINK)
        }

        var addedAny = false
        var charCount = 0
        lineSb.setLength(0)

        for (i in startOffset until endOffset) {
            val line = document.getLine(i + 1)
            val lineLen = line.size()
            val row1Based = i + 1
            for (j in 0 until lineLen) {
                val c = line.charAt(j)
                if (c == Char.SoftHyphen) {
                    continue
                } else if (c == Char.Null) {
                    break
                }
                if (c == Char.ComplexCell) {
                    val text = line.cellTextAt(j)
                    if (text.isEmpty()) continue
                    ensureCoordCapacity(charCount + text.length)
                    for (k in 0 until text.length) {
                        rowBuf[charCount] = row1Based
                        colBuf[charCount] = j + 1
                        charCount++
                        lineSb.append(text[k])
                    }
                } else {
                    ensureCoordCapacity(charCount + 1)
                    rowBuf[charCount] = row1Based
                    colBuf[charCount] = j + 1
                    charCount++
                    lineSb.append(c)
                }
            }

            if (line.wrapped && i + 1 < endOffset) {
                continue
            }

            if (charCount > 0 && lineSb.indexOf("http") >= 0) {
                val text = lineSb.toString()
                for (match in regex.findAll(text)) {
                    val firstIdx = match.range.first
                    val lastIdx = match.range.last
                    markupModel.addHighlighter(
                        HyperlinkHighlighter(
                            HighlighterRange(
                                Position(rowBuf[firstIdx], colBuf[firstIdx]),
                                Position(rowBuf[lastIdx], colBuf[lastIdx])
                            ),
                            terminal,
                            match.value
                        ) { _, url ->
                            Application.browse(URI.create(url))
                        }
                    )
                    addedAny = true
                }
            }

            lineSb.setLength(0)
            charCount = 0
        }

        updateCache(cache, document, alternateScreen, startOffset, endOffset, cols, clearRev, addedAny)
    }

    override fun after(
        offset: Int,
        count: Int,
        g: Graphics,
        terminalPanel: TerminalPanel,
        terminalDisplay: TerminalDisplay,
        terminal: Terminal
    ) {
        if (!hyperlinkEnabled()) {
            val cache = caches[terminal]
            if (cache == null || cache.hasHighlighters) {
                terminal.getMarkupModel().removeAllHighlighters(Highlighter.HYPERLINK)
                if (cache != null) {
                    clearHighlighters(terminal.getMarkupModel(), cache)
                }
            }
        }
    }

}
