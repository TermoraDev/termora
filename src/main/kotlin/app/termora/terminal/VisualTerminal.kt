package app.termora.terminal

import org.slf4j.LoggerFactory
import kotlin.math.max

open class VisualTerminal : Terminal {

    private val terminalModel by lazy { TerminalModelImpl(this) }
    private val document by lazy { DocumentImpl(this) }
    private val selectionModel by lazy { SelectionModelImpl(this) }
    private val cursorModel by lazy { CursorModelImpl(this) }
    private val scrollingModel by lazy { ScrollingModelImpl(this) }
    private val markupModel by lazy { MarkupModelImpl(this) }
    private val keyEncoder by lazy { KeyEncoderImpl(this) }
    private val findModel by lazy { FindModelImpl(this) }
    private val tabulator by lazy { TabulatorImpl(this) }

    private var listeners = listOf<TerminalListener>()

    /**
     * 读取器
     */
    private val reader = TerminalReader()
    private var trailingHighSurrogate: Char? = null

    /**
     * 处理器
     */
    @get:JvmName("get_processor")
    private val processor by lazy { TerminalStreamProcessor(this, reader) }


    companion object {

        private val log = LoggerFactory.getLogger(VisualTerminal::class.java)
        val Written = DataKey(String::class)

    }

    override fun write(text: String) {
        // Reader 可以恰好在代理对中间返回。等到下一批再把完整码点交给解析器。
        if (text.isNotEmpty()) {
            trailingHighSurrogate?.let { reader.addLast(it) }
            trailingHighSurrogate = text.last().takeIf { it.isHighSurrogate() }
            reader.addLast(if (trailingHighSurrogate == null) text else text.dropLast(1))
        }
        scrollingModel.beginBatch()
        try {
            while (reader.isNotEmpty()) {
                try {
                    val c = reader.read()
                    getProcessor().process(c)
                } catch (e: Exception) {
                    if (log.isWarnEnabled) {
                        log.warn(e.message ?: e.toString(), e)
                    }
                    continue
                }
            }
        } finally {
            scrollingModel.endBatch()
        }
        getTerminalModel().setData(Written, text)
    }

    private fun getProcessor(): TerminalStreamProcessor {
        return processor
    }


    override fun getTabulator(): Tabulator {
        return tabulator
    }

    override fun getDocument(): Document {
        return document
    }

    override fun getFindModel(): FindModel {
        return findModel
    }


    override fun getTerminalModel(): TerminalModel {
        return terminalModel
    }

    override fun getSelectionModel(): SelectionModel {
        return selectionModel
    }

    override fun getCursorModel(): CursorModel {
        return cursorModel
    }

    override fun getMarkupModel(): MarkupModel {
        return markupModel
    }

    override fun getScrollingModel(): ScrollingModel {
        return scrollingModel
    }


    override fun getKeyEncoder(): KeyEncoder {
        return keyEncoder
    }

    override fun close() {
        getTerminalListeners().forEach { it.onClose(this) }
    }


    override fun addTerminalListener(listener: TerminalListener) {
        listeners = listeners.toMutableList()
            .apply { add(listener) }.toList()
    }

    override fun getTerminalListeners(): List<TerminalListener> {
        return listeners
    }

    override fun removeTerminalListener(listener: TerminalListener) {
        listeners = listeners.toMutableList()
            .apply { remove(listener) }.toList()
    }


}

internal class TerminalStreamProcessor(private val terminal: Terminal, reader: TerminalReader) {
    private var state: ProcessorState = TerminalState.READY
    private val document get() = terminal.getDocument()
    private val cursorModel get() = terminal.getCursorModel()
    private val terminalModel get() = terminal.getTerminalModel()

    companion object {
        private val log = LoggerFactory.getLogger(TerminalStreamProcessor::class.java)
    }

    val processors = mutableMapOf<ProcessorState, Processor>(
        TerminalState.EscapeSequence to EscapeSequenceProcessor(terminal, reader),
        TerminalState.CSI to ControlSequenceIntroducerProcessor(terminal, reader),
        TerminalState.OSC to OperatingSystemCommandProcessor(terminal, reader),
        TerminalState.ESC_LPAREN to EscapeDesignateCharacterSetProcessor(terminal, reader),
        TerminalState.DCS to DeviceControlStringProcessor(terminal, reader),
        TerminalState.IGNORE_STRING to IgnoreStringProcessor(),
        TerminalState.Text to TextProcessor(terminal, reader),
    )

    fun process(ch: Char) {
        if (log.isTraceEnabled) {
            val position = cursorModel.getPosition()
            log.trace("process [${printChar(ch)}]  , state: $state , position: $position")
        }


        val processor = processors[state]
        if (processor != null) {
            state = processor.process(ch)
            return
        }


        state = when (ch) {
            ControlCharacters.ESC -> TerminalState.EscapeSequence
            ControlCharacters.BEL -> {
                terminal.getTerminalModel().bell()
                TerminalState.READY
            }

            ControlCharacters.CR -> {
                cursorModel.move(CursorMove.RowHome)
                TerminalState.READY
            }

            ControlCharacters.TAB -> {
                val cols = terminalModel.getCols()
                val margin = terminalModel.getHorizontalMargin()
                val position = cursorModel.getPosition()
                val rightLimit = if (position.x <= margin.right) margin.right else cols
                // Next tab + 1，如果当前 x = 11，那么下一个就是 16，因为在 TerminalLineBuffer#writeTerminalLineChar 的时候会 - 1 会导致错乱一位
                val nextTab = terminal.getTabulator().nextTab(position.x - 1) + 1
                val length = if (terminalModel.isAlternateScreenBuffer()) {
                    document.getCurrentTerminalLineBuffer()
                        .getLineAt(position.y - 1).getText().length
                } else {
                    document.getCurrentTerminalLineBuffer()
                        .getScreenLineAt(position.y - 1)
                        .getText().length
                }

                val x = max(position.x - 1, length)
                val targetCol = if (x < nextTab) {
                    (position.x - 1) + (nextTab - x)
                } else {
                    nextTab
                }
                cursorModel.move(row = position.y, col = targetCol.coerceAtMost(rightLimit))
                TerminalState.READY
            }

            ControlCharacters.LF,
            ControlCharacters.VT,
            ControlCharacters.FF -> {
                terminal.getDocument().newline()
                TerminalState.READY
            }

            ControlCharacters.BS -> {
                val lineBuffer = document.getCurrentTerminalLineBuffer()
                val reverseWrap = terminalModel.getData(DataKey.ReverseWraparoundMode, false)
                val pos = cursorModel.getPosition()
                if (reverseWrap && lineBuffer.pendingWrap) {
                    lineBuffer.pendingWrap = false
                } else if (reverseWrap && pos.x == 1 && pos.y > 1 && lineBuffer.getScreenLineAt(pos.y - 2).wrapped) {
                    cursorModel.move(row = pos.y - 1, col = terminalModel.getCols())
                } else {
                    cursorModel.move(CursorMove.Left)
                }
                TerminalState.READY
            }

            ControlCharacters.SI -> {
                terminalModel.getData(DataKey.GraphicCharacterSet).use(Graphic.G0)
                if (log.isDebugEnabled) {
                    log.debug("Use Graphic.G0")
                }
                TerminalState.READY
            }

            ControlCharacters.SO -> {
                terminalModel.getData(DataKey.GraphicCharacterSet).use(Graphic.G1)
                if (log.isDebugEnabled) {
                    log.debug("Use Graphic.G1")
                }
                TerminalState.READY
            }

            ControlCharacters.IND -> {
                val doc = terminal.getDocument()
                doc.getCurrentTerminalLineBuffer().pendingWrap = false
                // IND 与 LF 规则相同（不受 LNM 影响）：区域底行滚动，其余下移但不越过屏幕底部
                val pos = cursorModel.getPosition()
                if (pos.y == terminalModel.getScrollingRegion().bottom) {
                    doc.newline()
                } else if (pos.y < terminalModel.getRows()) {
                    cursorModel.move(CursorMove.Down)
                }
                TerminalState.READY
            }

            ControlCharacters.NEL -> {
                val doc = terminal.getDocument()
                doc.getCurrentTerminalLineBuffer().pendingWrap = false
                doc.newline()
                cursorModel.move(CursorMove.RowHome)
                TerminalState.READY
            }

            ControlCharacters.HTS -> {
                val x = cursorModel.getPosition().x
                terminal.getTabulator().setTabStop(x - 1)
                TerminalState.READY
            }

            ControlCharacters.RI -> {
                val doc = terminal.getDocument()
                doc.getCurrentTerminalLineBuffer().pendingWrap = false
                val pos = cursorModel.getPosition()
                if (pos.y == terminalModel.getScrollingRegion().top) {
                    doc.scroll(TerminalMouseButton.ScrollUp)
                } else {
                    cursorModel.move(CursorMove.Up)
                }
                TerminalState.READY
            }

            ControlCharacters.SS2 -> {
                terminalModel.getData(DataKey.GraphicCharacterSet).useOnce(Graphic.G2)
                TerminalState.READY
            }

            ControlCharacters.SS3 -> {
                terminalModel.getData(DataKey.GraphicCharacterSet).useOnce(Graphic.G3)
                TerminalState.READY
            }

            ControlCharacters.DCS -> TerminalState.DCS
            ControlCharacters.CSI -> TerminalState.CSI
            ControlCharacters.ST -> TerminalState.READY
            ControlCharacters.OSC -> TerminalState.OSC
            ControlCharacters.SOS,
            ControlCharacters.PM,
            ControlCharacters.APC -> TerminalState.IGNORE_STRING

            else -> {
                if (ch.code in 0x80..0x9F) {
                    TerminalState.READY
                } else {
                    processors.getValue(TerminalState.Text).process(ch)
                }
            }
        }

//        log.info("{}", terminal.getDocument().getText())


    }


}

private fun printChar(ch: Char): String {
    when (ch) {
        ControlCharacters.ESC -> {
            return "ESC"
        }

        ControlCharacters.BEL -> {
            return "BEL"
        }

        '\u0000' -> {
            return "\\u0000"
        }

        ControlCharacters.CR -> {
            return "\\r"
        }

        ControlCharacters.LF -> {
            return "\\n"
        }

        ControlCharacters.BS -> {
            return "\\b"
        }

        ControlCharacters.SP -> {
            return "SPACE"
        }

        '\uFE0F' -> {
            return "\\uFE0F"
        }

        ControlCharacters.TAB -> {
            return "\\t"
        }

        else -> return ch.toString()
    }
}
