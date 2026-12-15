package app.termora.highlight

import app.termora.*
import app.termora.account.Account
import app.termora.account.AccountExtension
import app.termora.account.AccountManager
import app.termora.database.DataType
import app.termora.database.DatabaseChangedExtension
import app.termora.plugin.internal.extension.DynamicExtensionHandler
import app.termora.terminal.panel.TerminalDisplay
import app.termora.terminal.panel.TerminalPaintListener
import app.termora.terminal.panel.TerminalPanel
import org.slf4j.LoggerFactory
import java.awt.Graphics
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import app.termora.terminal.Terminal
import app.termora.terminal.Position
import app.termora.terminal.Document
import app.termora.terminal.TerminalLine
import app.termora.terminal.TextStyle
import app.termora.terminal.HighlighterRange
import app.termora.terminal.TagHighlighter
import app.termora.terminal.MarkupModel
import app.termora.terminal.MarkupModelImpl
import app.termora.terminal.FindKind
import app.termora.terminal.CharArraySubstr
import app.termora.terminal.SubstrFinder
import app.termora.terminal.isNull
import app.termora.terminal.isSoftHyphen
import app.termora.terminal.isComplexCell
import app.termora.terminal.isAlternateScreenBuffer

internal class KeywordHighlightPaintListener private constructor(
    private val highlightsLoader: (() -> List<KeywordHighlight>)? = null,
) : TerminalPaintListener, Disposable {

    companion object {
        fun getInstance(): KeywordHighlightPaintListener {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(KeywordHighlightPaintListener::class) { KeywordHighlightPaintListener() }
        }

        internal fun createForTest(highlightsLoader: () -> List<KeywordHighlight>): KeywordHighlightPaintListener {
            return KeywordHighlightPaintListener(highlightsLoader)
        }

        private val tag = Random.nextInt()
        private val log = LoggerFactory.getLogger(KeywordHighlightPaintListener::class.java)
    }

    private class CompiledRule(
        val highlight: KeywordHighlight,
        val regex: Regex?,
        val substr: CharArraySubstr?,
    )

    private class ScanCache(
        var rulesVersion: Long = -1L,
        var setId: String = "",
        var startLine: Int = -1,
        var endLine: Int = -1,
        var cols: Int = -1,
        var markupClearRevision: Long = -1L,
        var lines: Array<TerminalLine?> = emptyArray(),
        var versions: LongArray = LongArray(0),
        var lineSlots: Int = 0,
        var hasHighlighters: Boolean = false,
    )

    private val keywordHighlightManager get() = KeywordHighlightManager.getInstance()
    private var compiledRulesBySet: Map<String, List<CompiledRule>> = emptyMap()
    private var rulesVersion = 0L
    private val isFirst = AtomicBoolean(true)
    private val caches = WeakHashMap<Terminal, ScanCache>()

    init {
        if (highlightsLoader == null) {
            // 数据变更时刷新
            DynamicExtensionHandler.getInstance().register(DatabaseChangedExtension::class.java, object :
                DatabaseChangedExtension {
                override fun onDataChanged(
                    id: String,
                    type: String,
                    action: DatabaseChangedExtension.Action,
                    source: DatabaseChangedExtension.Source
                ) {
                    if (type == DataType.KeywordHighlight.name || (id.isBlank() && type.isBlank())) {
                        reload()
                    }
                }
            }).let { Disposer.register(this, it) }


            // 账户变更时
            DynamicExtensionHandler.getInstance().register(AccountExtension::class.java, object :
                AccountExtension {
                override fun onAccountChanged(oldAccount: Account, newAccount: Account) {
                    reload()
                }
            }).let { Disposer.register(this, it) }
        }
    }

    internal fun reload() {
        assertEventDispatchThread()
        val raw = if (highlightsLoader != null) {
            highlightsLoader.invoke()
        } else {
            val list = mutableListOf<KeywordHighlight>()
            for (ownerId in AccountManager.getInstance().getOwnerIds()) {
                list.addAll(keywordHighlightManager.getKeywordHighlights(ownerId))
            }
            list
        }

        val grouped = HashMap<String, MutableList<CompiledRule>>()
        for (highlight in raw) {
            if (!highlight.enabled || highlight.type != KeywordHighlightType.Highlight) continue
            val compiled = if (highlight.regex) {
                val r = try {
                    if (highlight.matchCase) highlight.keyword.toRegex()
                    else highlight.keyword.toRegex(RegexOption.IGNORE_CASE)
                } catch (e: Exception) {
                    if (log.isDebugEnabled) {
                        log.error(e.message, e)
                    }
                    null
                }
                if (r == null) continue
                CompiledRule(highlight, regex = r, substr = null)
            } else {
                CompiledRule(highlight, regex = null, substr = CharArraySubstr(highlight.keyword.toCharArray()))
            }
            grouped.getOrPut(highlight.parentId) { mutableListOf() }.add(compiled)
        }

        compiledRulesBySet = grouped
        rulesVersion++
    }

    private fun isCacheValid(
        cache: ScanCache,
        document: Document,
        setId: String,
        startLine: Int,
        endLine: Int,
        cols: Int,
        clearRev: Long,
    ): Boolean {
        val len = endLine - startLine + 1
        if (cache.rulesVersion != rulesVersion ||
            cache.setId != setId ||
            cache.startLine != startLine ||
            cache.endLine != endLine ||
            cache.cols != cols ||
            cache.markupClearRevision != clearRev ||
            cache.lineSlots < len
        ) {
            return false
        }
        for (k in 0 until len) {
            val line = document.getLine(startLine + k)
            if (cache.lines[k] !== line || cache.versions[k] != line.version) {
                return false
            }
        }
        return true
    }

    private fun updateCache(
        cache: ScanCache,
        document: Document,
        setId: String,
        startLine: Int,
        endLine: Int,
        cols: Int,
        clearRev: Long,
        hasHighlighters: Boolean,
    ) {
        val len = endLine - startLine + 1
        if (cache.lines.size < len) {
            cache.lines = arrayOfNulls(len)
            cache.versions = LongArray(len)
        }
        for (k in 0 until len) {
            val line = document.getLine(startLine + k)
            cache.lines[k] = line
            cache.versions[k] = line.version
        }
        for (k in len until cache.lineSlots) {
            cache.lines[k] = null
        }
        cache.rulesVersion = rulesVersion
        cache.setId = setId
        cache.startLine = startLine
        cache.endLine = endLine
        cache.cols = cols
        cache.markupClearRevision = clearRev
        cache.lineSlots = len
        cache.hasHighlighters = hasHighlighters
    }

    private fun clearHighlighters(markupModel: MarkupModel, cache: ScanCache) {
        if (cache.hasHighlighters) {
            markupModel.removeAllHighlighters(tag)
            cache.hasHighlighters = false
        }
        cache.startLine = -1
        cache.endLine = -1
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
        val terminalModel = terminal.getTerminalModel()

        // 如果是全屏模式，那么不激活关键词高亮
        if (terminalModel.isAlternateScreenBuffer()) {
            clearHighlighters(markupModel, cache)
            return
        }

        if (isFirst.get() && isFirst.compareAndSet(true, false)) {
            // 立即刷新
            reload()
        }

        // 默认情况是：默认集
        var keywordHighlightSetId = "0"
        if (terminalModel.hasData(HostTerminalTab.Host)) {
            val host = terminalModel.getData(HostTerminalTab.Host)
            keywordHighlightSetId = host.options.extras["keywordHighlightSetId"] ?: keywordHighlightSetId
        }

        // -1 表示不使用高亮集
        if (keywordHighlightSetId == "-1") {
            clearHighlighters(markupModel, cache)
            return
        }

        val rules = compiledRulesBySet[keywordHighlightSetId]
        if (rules.isNullOrEmpty()) {
            clearHighlighters(markupModel, cache)
            return
        }

        val document = terminal.getDocument()
        val lineCount = document.getLineCount()
        val startLine = offset + 1
        val endLine = min(startLine + count, lineCount)
        if (endLine < startLine || count <= 0) {
            clearHighlighters(markupModel, cache)
            return
        }

        val cols = terminalModel.getCols()
        val clearRev = (markupModel as? MarkupModelImpl)?.clearRevision ?: -1L
        if (isCacheValid(cache, document, keywordHighlightSetId, startLine, endLine, cols, clearRev)) {
            return
        }

        if (cache.hasHighlighters) {
            markupModel.removeAllHighlighters(tag)
        }

        var addedAny = false
        try {
            addedAny = doFind(offset, startLine, endLine, terminal, markupModel, rules)
        } catch (e: Exception) {
            if (log.isDebugEnabled) {
                log.debug(e.message, e)
            }
        }

        updateCache(cache, document, keywordHighlightSetId, startLine, endLine, cols, clearRev, addedAny)
    }

    private fun doFind(
        offset: Int,
        startLine: Int,
        endLine: Int,
        terminal: Terminal,
        markupModel: MarkupModel,
        rules: List<CompiledRule>,
    ): Boolean {
        val document = terminal.getDocument()
        var addedAny = false

        for (rule in rules) {
            val highlight = rule.highlight
            val iterator = object : Iterator<TerminalLine> {
                private var index = startLine
                override fun hasNext(): Boolean {
                    return index <= endLine
                }

                override fun next(): TerminalLine {
                    return document.getLine(index++)
                }
            }

            val kinds = if (rule.regex != null) {
                try {
                    RegexFinder(rule.regex, iterator).find()
                } catch (e: Exception) {
                    if (log.isDebugEnabled) {
                        log.error(e.message, e)
                    }
                    emptyList()
                }
            } else {
                SubstrFinder(iterator, rule.substr!!).find(!highlight.matchCase)
            }

            for (kind in kinds) {
                markupModel.addHighlighter(
                    KeywordHighlightHighlighter(
                        HighlighterRange(
                            kind.startPosition.copy(y = kind.startPosition.y + offset),
                            kind.endPosition.copy(y = kind.endPosition.y + offset)
                        ),
                        terminal = terminal,
                        keywordHighlight = highlight,
                    )
                )
                addedAny = true
            }
        }

        return addedAny
    }

    override fun after(
        offset: Int,
        count: Int,
        g: Graphics,
        terminalPanel: TerminalPanel,
        terminalDisplay: TerminalDisplay,
        terminal: Terminal
    ) {
        // 缓存在 before() 内按行版本和规则版本增量失效，此处不再每帧清空高亮器
    }

    private class RegexFinder(
        private val regex: Regex,
        private val iterator: Iterator<TerminalLine>
    ) {
        private val flatChars = StringBuilder(256)
        private var rowCoords = IntArray(256)
        private var colCoords = IntArray(256)
        private var coordCount = 0

        private fun appendCoord(row: Int, col: Int) {
            if (coordCount >= rowCoords.size) {
                val newCap = max(rowCoords.size shl 1, coordCount + 1)
                rowCoords = rowCoords.copyOf(newCap)
                colCoords = colCoords.copyOf(newCap)
            }
            rowCoords[coordCount] = row
            colCoords[coordCount] = col
            coordCount++
        }

        private fun emitMatches(kinds: MutableList<FindKind>) {
            if (flatChars.isEmpty()) return
            for (match in regex.findAll(flatChars.toString())) {
                val first = match.range.first
                val last = match.range.last
                if (first <= last && last < coordCount) {
                    kinds.add(
                        FindKind(
                            startPosition = Position(rowCoords[first], colCoords[first]),
                            endPosition = Position(rowCoords[last], colCoords[last])
                        )
                    )
                }
            }
        }

        fun find(): List<FindKind> {
            val kinds = mutableListOf<FindKind>()
            var relRow = 0

            while (iterator.hasNext()) {
                val line = iterator.next()
                val len = line.size()
                for (j in 0 until len) {
                    val ch = line.charAt(j)
                    if (ch.isNull) break
                    if (ch.isSoftHyphen) continue
                    if (ch.isComplexCell) {
                        val text = line.cellTextAt(j)
                        for (k in 0 until text.length) {
                            flatChars.append(text[k])
                            appendCoord(relRow + 1, j + 1)
                        }
                    } else {
                        flatChars.append(ch)
                        appendCoord(relRow + 1, j + 1)
                    }
                }
                relRow++

                if (!line.wrapped) {
                    emitMatches(kinds)
                    flatChars.setLength(0)
                    coordCount = 0
                }
            }

            if (flatChars.isNotEmpty()) {
                emitMatches(kinds)
                flatChars.setLength(0)
                coordCount = 0
            }

            return kinds
        }
    }


    private class KeywordHighlightHighlighter(
        range: HighlighterRange, terminal: Terminal,
        val keywordHighlight: KeywordHighlight
    ) : TagHighlighter(range, terminal, tag) {
        override fun getTextStyle(position: Position, textStyle: TextStyle): TextStyle {
            return textStyle.copy(
                foreground = keywordHighlight.textColor,
                background = keywordHighlight.backgroundColor,
                bold = keywordHighlight.bold,
                italic = keywordHighlight.italic,
                underline = keywordHighlight.underline,
                lineThrough = keywordHighlight.lineThrough,
                fgRgb = false,
                bgRgb = false,
            )
        }
    }
}
