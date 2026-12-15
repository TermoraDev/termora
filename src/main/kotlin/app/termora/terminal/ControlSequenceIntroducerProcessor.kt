package app.termora.terminal

import app.termora.Application
import app.termora.assertEventDispatchThread
import app.termora.terminal.panel.TerminalWriter
import org.slf4j.LoggerFactory
import kotlin.math.max
import kotlin.math.min

class ControlSequenceIntroducerProcessor(terminal: Terminal, reader: TerminalReader) :
    AbstractProcessor(terminal, reader) {
    private val terminalModel get() = terminal.getTerminalModel()
    private val document get() = terminal.getDocument()
    private val args = StringBuilder()

    companion object {
        private val log = LoggerFactory.getLogger(ControlSequenceIntroducerProcessor::class.java)
    }

    // 非法字符，需要重排序
    private val illegalChars = mutableListOf<Char>()


    override fun process(ch: Char): ProcessorState {
        var state = TerminalState.READY

        // 如果将要处理 CSI 时有非法字符，那么重排序。后则的判断是下面 when 的判断
        if (needReread(ch)) {
            return state
        }

        when (ch) {
            // CSI Pm m  Character Attributes (SGR)
            'm' -> {
                processCharacterAttributes()
            }

            // CSI Ps A  Cursor Up Ps Times (default = 1) (CUU)..
            'A' -> {
                val count = max(args.toInt(1), 1)
                var position = terminal.getCursorModel().getPosition()
                val top = terminalModel.getScrollingRegion().top
                val minRow = if (position.y >= top) top else 1

                position = position.copy(y = max(minRow, position.y - count))

                if (log.isDebugEnabled) {
                    log.debug("Cursor Up $count Times (CUU)")
                }

                terminal.getCursorModel().move(row = position.y, col = position.x)
            }

            // CSI Ps D  Cursor Backward Ps Times (default = 1) (CUB).
            'D' -> {
                val count = max(1, args.toInt(1))
                val position = terminal.getCursorModel().getPosition()
                val left = terminalModel.getHorizontalMargin().left
                val minCol = if (position.x >= left) left else 1
                terminal.getCursorModel().move(row = position.y, col = max(position.x - count, minCol))
                if (log.isDebugEnabled) {
                    log.debug("Cursor Backward $count Times (CUB).")
                }
            }

            //CSI Ps SP q Set cursor style (DECSCUSR) / CSI > q XTVERSION
            'q' -> {
                if (args.startsWithMoreMark()) {
                    reply("${ControlCharacters.ESC}P>|Termora(${Application.getVersion()})${ControlCharacters.ESC}\\")
                } else if (args.isEmpty() || args.endsWith(' ')) {
                    val code = args.toString().trim().toIntOrNull() ?: 0
                    val normalized = if (code == 0) 2 else code.coerceIn(1, 6)
                    when (normalized) {
                        1, 2 -> terminalModel.setData(DataKey.CursorStyle, CursorStyle.Block)
                        3, 4 -> terminalModel.setData(DataKey.CursorStyle, CursorStyle.Underline)
                        5, 6 -> terminalModel.setData(DataKey.CursorStyle, CursorStyle.Bar)
                    }
                    terminalModel.setData(DataKey.CursorStyleCode, normalized)
                    if (log.isDebugEnabled) {
                        log.debug("Set cursor style (DECSCUSR), VT520. code=$normalized")
                    }
                }
            }

            // CSI Ps B  Cursor Down Ps Times (default = 1) (CUD).
            'B' -> {
                val count = max(args.toInt(1), 1)
                var position = terminal.getCursorModel().getPosition()
                val bottom = terminalModel.getScrollingRegion().bottom
                val maxRow = if (position.y <= bottom) bottom else terminalModel.getRows()

                position = position.copy(y = min(maxRow, position.y + count))

                if (log.isDebugEnabled) {
                    log.debug("Cursor Down $count Times (CUD)")
                }

                terminal.getCursorModel().move(row = position.y, col = position.x)

            }

            // CSI Ps @  Insert Ps (Blank) Character(s) (default = 1) (ICH).
            '@' -> {
                val count = max(1, args.toInt(1))
                val position = terminal.getCursorModel().getPosition()
                val lineBuffer = terminal.getDocument().getCurrentTerminalLineBuffer()
                lineBuffer.pendingWrap = false
                val cols = terminalModel.getCols()
                val margin = terminalModel.getHorizontalMargin()
                if (!terminalModel.isLeftRightMarginMode() || position.x in margin.left..margin.right) {
                    val line = lineBuffer.getScreenLineAt(position.y - 1)
                    val buffer = CharBuffer(
                        chars = CharArray(count) { Char.Space },
                        style = terminalModel.getData(DataKey.TextStyle)
                    )
                    if (!terminalModel.isLeftRightMarginMode() || margin.right >= cols) {
                        line.insertChars(position.x - 1, cols, buffer)
                    } else {
                        line.insertCharsInRange(position.x - 1, margin.right, buffer)
                    }
                }
                if (log.isDebugEnabled) {
                    log.debug("Insert Ps (Blank) Character(s) (ICH). count:$count")
                }
            }

            // CSI Ps b  Repeat preceding graphic character Ps times (default = 1) (REP).
            'b' -> {
                val count = args.toInt(1).coerceIn(1, 65535)
                val last = terminal.getDocument().getCurrentTerminalLineBuffer().getLastGraphicText()
                if (last.isNotEmpty()) {
                    terminal.getDocument().write(last.repeat(count))
                }
            }

            // CSI Ps a  Horizontal Position Relative (default = 1) (HPR).
            'a' -> {
                val count = max(args.toInt(1), 1)
                val position = terminal.getCursorModel().getPosition()
                val right = terminalModel.getHorizontalMargin().right
                val maxCol = if (position.x <= right) right else terminalModel.getCols()
                terminal.getCursorModel().move(
                    row = position.y,
                    col = min(position.x + count, maxCol)
                )
            }

            // CSI Ps e  Vertical Position Relative (default = 1) (VPR).
            'e' -> {
                val count = max(args.toInt(1), 1)
                val position = terminal.getCursorModel().getPosition()
                val bottom = terminalModel.getScrollingRegion().bottom
                val maxRow = if (position.y <= bottom) bottom else terminalModel.getRows()
                terminal.getCursorModel().move(row = min(maxRow, position.y + count), col = position.x)
            }


            // CSI Ps F  Cursor Preceding Line Ps Times (default = 1) (CPL).
            'F' -> {
                val count = max(1, args.toInt(1))
                var position = terminal.getCursorModel().getPosition()
                val top = terminalModel.getScrollingRegion().top
                val minRow = if (position.y >= top) top else 1
                position = position.copy(y = max(minRow, position.y - count))
                val left = terminalModel.getHorizontalMargin().left

                terminal.getCursorModel().move(row = position.y, col = if (position.x < left) 1 else left)

                if (log.isDebugEnabled) {
                    log.debug("Cursor Preceding Line $count Times (default = 1) (CPL).")
                }
            }

            // CSI Ps E  Cursor Next Line Ps Times (default = 1) (CNL).
            'E' -> {
                val count = max(1, args.toInt(1))
                var position = terminal.getCursorModel().getPosition()
                val bottom = terminalModel.getScrollingRegion().bottom
                val maxRow = if (position.y <= bottom) bottom else terminalModel.getRows()
                val left = terminalModel.getHorizontalMargin().left

                position = position.copy(y = min(maxRow, position.y + count))

                terminal.getCursorModel().move(row = position.y, col = if (position.x < left) 1 else left)

                if (log.isDebugEnabled) {
                    log.debug("Cursor Next Line Ps Times $count Times (default = 1) (CNL).")
                }
            }

            // CSI Ps C  Cursor Forward Ps Times (default = 1) (CUF).
            'C' -> {
                val count = max(args.toInt(1), 1)
                val position = terminal.getCursorModel().getPosition()
                val right = terminalModel.getHorizontalMargin().right
                val maxCol = if (position.x <= right) right else terminalModel.getCols()
                terminal.getCursorModel().move(
                    row = position.y, col = min(
                        position.x + count,
                        maxCol
                    )
                )
                if (log.isDebugEnabled) {
                    log.debug("Cursor Forward $count Times (default = 1) (CUF).")
                }
            }

            // Device Status Report (DSR).
            'n' -> {
                processDeviceStatusReport()
            }

            // ECSI Ps J  Erase in Display (ED), VT100.
            'J' -> {
                // default 0
                if (args.isBlank()) {
                    args.append('0')
                }
                args.controlSequences().forEach {
                    terminal.getDocument().eraseInDisplay(it)
                }
            }

            // Erase in Line (EL) (DECSEL)
            'K' -> {
                terminal.getDocument().eraseInLine(args.toInt(0))
            }

            // CSI Ps ; Ps H    Cursor Position [row;column] (default = [1,1]) (CUP).
            'f', 'H' -> {

                var rows = 1
                var cols = 1

                if (args.isNotBlank()) {
                    val position = args.controlSequences()
                    rows = position.getOrElse(0) { 1 }.let { if (it <= 0) 1 else it }
                    cols = position.getOrElse(1) { 1 }.let { if (it <= 0) 1 else it }
                }

                if (terminalModel.isOriginMode()) {
                    val region = terminalModel.getScrollingRegion()
                    val margin = terminalModel.getHorizontalMargin()
                    // 源模式下减1是因为，1 就是 top / left
                    rows = min(rows + region.top - 1, region.bottom)
                    cols = min(cols + margin.left - 1, margin.right)
                } else {
                    rows = min(rows, terminalModel.getRows())
                    cols = min(cols, terminalModel.getCols())
                }

                terminal.getCursorModel().move(row = rows, col = cols)

                if (log.isDebugEnabled) {
                    log.debug("Cursor Position [$rows;$cols] (CUP)")
                }

            }

            // CSI Ps G / CSI Ps `  Cursor Character Absolute [column] (CHA / HPA).
            'G', '`' -> {
                val rawCol = max(1, args.toInt(1))
                val column = if (terminalModel.isOriginMode()) {
                    val margin = terminalModel.getHorizontalMargin()
                    min(rawCol + margin.left - 1, margin.right)
                } else {
                    rawCol.coerceIn(1, max(1, terminalModel.getCols()))
                }
                val row = terminal.getCursorModel().getPosition().y
                terminal.getCursorModel().move(row, column)

                if (log.isDebugEnabled) {
                    log.debug("Cursor Character Absolute [$column] (CHA/HPA)")
                }
            }

            // CSI Ps T  Scroll down Ps lines (default = 1) (SD), VT420.
            'T' -> {
                val count = args.toInt(1)
                // 反向滚动
                terminal.getDocument().scroll(TerminalMouseButton.ScrollUp, count)
                if (log.isDebugEnabled) {
                    log.debug("Scroll down Ps lines (default = 1) (SD): $count")
                }
            }

            // CSI Ps S  Scroll up Ps lines (SU) / CSI ? Pi ; Pa ; Pv S  XTSMGRAPHICS
            'S' -> {
                if (args.startsWithQuestionMark()) {
                    handleXtsmgraphics()
                } else {
                    val count = args.toInt(1)
                    for (i in 0 until count) {
                        terminal.getDocument().scroll(TerminalMouseButton.ScrollDown)
                    }
                    if (log.isDebugEnabled) {
                        log.debug("Scroll up Ps lines (default = 1) (SU): $count")
                    }
                }
            }

            // CSI Ps P  Delete Ps Character(s) (default = 1) (DCH).
            'P' -> {
                val position = terminal.getCursorModel().getPosition()
                val count = args.toInt(1)
                val offset = position.x - 1
                val lineBuffer = terminal.getDocument().getCurrentTerminalLineBuffer()
                lineBuffer.pendingWrap = false
                val line = lineBuffer.getScreenLineAt(position.y - 1)

                if (count > 0) {
                    val cols = terminalModel.getCols()
                    val margin = terminalModel.getHorizontalMargin()
                    val blank = Pair(Char.Null, terminalModel.getData(DataKey.TextStyle))
                    if (!terminalModel.isLeftRightMarginMode() || margin.right >= cols) {
                        line.deleteChars(offset, count, blank)
                    } else if (position.x in margin.left..margin.right) {
                        line.deleteCharsInRange(offset, margin.right, count, blank)
                    }
                }

                if (log.isDebugEnabled) {
                    log.debug("Line:${position.y} Delete Ps Character(s): $count")
                }
            }

            // CSI Ps d  Line Position Absolute  [row] (default = [1,column]) (VPA).
            'd' -> {
                val position = terminal.getCursorModel().getPosition()
                val row = args.toInt(1).coerceIn(1, terminalModel.getRows())
                terminal.getCursorModel().move(row = row, col = position.x)
                if (log.isDebugEnabled) {
                    log.debug("Line Position Absolute  [$row]")
                }
            }

            // Set Mode (SM).
            'h' -> {
                enableMode()
            }


            // Reset Mode (RM).
            'l' -> {
                enableMode(false)
            }

            // CSI Ps X  Erase Ps Character(s) (default = 1) (ECH).
            'X' -> {
                val count = args.toInt(1)
                val position = terminal.getCursorModel().getPosition()
                val offset = position.x - 1
                val lineBuffer = terminal.getDocument().getCurrentTerminalLineBuffer()
                lineBuffer.pendingWrap = false
                val line = lineBuffer.getScreenLineAt(position.y - 1)
                line.eraseChars(offset, count, terminalModel.getData(DataKey.TextStyle))
            }

            // CSI ! p (DECSTR) / CSI ? Pd $ p / CSI Pa $ p (DECRQM)
            'p' -> {
                if (args.toString() == "!") {
                    performSoftReset()
                } else if (args.endsWith('$')) {
                    handleDecrqm()
                }
            }

            // CSI s  Save Cursor (SCOSC) / Set Left and Right Margins (DECSLRM when ?69 is set)
            's' -> {
                if (args.startsWithQuestionMark()) {
                    return TerminalState.READY
                }
                if (terminalModel.isLeftRightMarginMode()) {
                    val cols = terminalModel.getCols().coerceAtLeast(1)
                    val parts = if (args.isEmpty()) emptyList() else args.toString().split(';')
                    val pLeft = parts.getOrNull(0)?.toIntOrNull()?.let { if (it <= 0) 1 else it } ?: 1
                    val pRight = parts.getOrNull(1)?.toIntOrNull()?.let { if (it <= 0) cols else it } ?: cols
                    val left = pLeft.coerceIn(1, cols)
                    val right = pRight.coerceIn(1, cols)
                    if (left < right) {
                        terminalModel.setData(DataKey.HorizontalMargin, HorizontalMargin(left, right))
                        val origin = terminalModel.isOriginMode()
                        val row = if (origin) terminalModel.getScrollingRegion().top else 1
                        val col = if (origin) left else 1
                        terminal.getCursorModel().move(row = row, col = col)
                    }
                } else if (args.isEmpty()) {
                    CursorStoreStores.store(terminal)
                }
            }

            // CSI u  Restore Cursor (SCORC) / Kitty Keyboard Protocol (CSI ? u, > flags u, < count u, = flags ; mode u)
            'u' -> {
                handleCsiU()
            }

            // CSI Ps L  Insert Ps Line(s) (default = 1) (IL).
            'L' -> {
                val count = args.toInt(1)
                val position = terminal.getCursorModel().getPosition()
                val margin = terminalModel.getHorizontalMargin()
                if (!terminalModel.isLeftRightMarginMode() || position.x in margin.left..margin.right) {
                    terminal.getDocument().getCurrentTerminalLineBuffer()
                        .insertLines(position.y, terminalModel.getScrollingRegion().bottom, count)
                }
                if (log.isDebugEnabled) {
                    log.debug("Insert Ps Line(s) $count (IL).")
                }
            }

            // CSI Ps ; Ps r   Set Scrolling Region [top;bottom] (default = full size of window) (DECSTBM)
            'r' -> {
                if (args.startsWithQuestionMark()) {
                    return TerminalState.READY
                }

                val sr = args.controlSequences()
                var top = sr.getOrElse(0) { 1 }.let { if (it <= 0) 1 else it }
                var bottom = sr.getOrElse(1) { terminalModel.getRows() }
                    .let { if (it <= 0) terminalModel.getRows() else it }

                // ";r" https://vt100.net/docs/vt510-rm/DECSTBM.html
                if (sr.size == 1 && args.startsWith(';')) {
                    bottom = top
                    top = 1
                }

                if (bottom <= top) {
                    if (log.isWarnEnabled) {
                        log.warn("Set Scrolling Region Error. top: $top , bottom: $bottom")
                    }
                }

                top = max(1, top)
                bottom = min(terminalModel.getRows(), bottom)


                // 设置滚动区域
                terminal.getTerminalModel().setData(
                    DataKey.ScrollingRegion,
                    ScrollingRegion(top, min(bottom, terminalModel.getRows()))
                )

                if (log.isDebugEnabled) {
                    log.debug("Set Scrolling Region [${top}; ${bottom}]")
                }

                // 光标移动到1:1，会相对于 Scrolling Region 与 DECSLRM
                val origin = terminalModel.isOriginMode()
                val col = if (origin) terminalModel.getHorizontalMargin().left else 1
                terminal.getCursorModel().move(row = if (origin) top else 1, col = col)

            }

            // Window manipulation (XTWINOPS)
            't' -> {
                if (!args.startsWithQuestionMark() && !args.startsWithMoreMark()) {
                    val params = args.controlSequences()
                    when (params.firstOrNull()) {
                        18 -> reply("${ControlCharacters.ESC}[8;${terminalModel.getRows()};${terminalModel.getCols()}t")
                        16 -> {
                            val cell = terminalModel.getData(DataKey.CellSize, TerminalSize(16, 8))
                            reply("${ControlCharacters.ESC}[6;${cell.rows};${cell.cols}t")
                        }

                        14 -> {
                            val sub = params.getOrNull(1)
                            if (sub == null || sub == 2) {
                                val cell = terminalModel.getData(DataKey.CellSize, TerminalSize(16, 8))
                                reply("${ControlCharacters.ESC}[4;${terminalModel.getRows() * cell.rows};${terminalModel.getCols() * cell.cols}t")
                            }
                        }

                        else -> {
                            if (log.isDebugEnabled) {
                                log.debug("Window manipulation (XTWINOPS) Ignore: $args")
                            }
                        }
                    }
                }
            }

            // Send Device Attributes (Primary DA).
            'c' -> {
                sendDeviceAttributes()
            }

            // CSI Ps M  Delete Ps Line(s) (default = 1) (DL).
            'M' -> {
                val count = args.toInt(1)
                val position = terminal.getCursorModel().getPosition()
                val margin = terminalModel.getHorizontalMargin()
                if (!terminalModel.isLeftRightMarginMode() || position.x in margin.left..margin.right) {
                    terminal.getDocument().getCurrentTerminalLineBuffer()
                        .deleteLines(
                            position.y,
                            terminalModel.getScrollingRegion().bottom,
                            count
                        )
                }
                if (log.isDebugEnabled) {
                    log.debug("Delete $count Line(s) (DL).")
                }
            }

            // Tab Clear (TBC)
            // Ps = 0  ⇒  Clear Current Column (default).
            // Ps = 3  ⇒  Clear All.
            'g' -> {
                val mode = args.toInt(0)
                if (mode == 0) {
                    val x = terminal.getCursorModel().getPosition().x
                    terminal.getTabulator().clearTabStop(x - 1)
                    if (log.isDebugEnabled) {
                        log.debug("Tab Clear (TBC). clearTabStop($x)")
                    }
                } else if (mode == 3) {
                    terminal.getTabulator().clearAllTabStops()
                    if (log.isDebugEnabled) {
                        log.debug("Tab Clear (TBC). clearAllTabStops")
                    }
                } else if (log.isWarnEnabled) {
                    log.warn("Tab Clear (TBC). TBC: $mode")
                }
            }

            // CSI Ps Z  Cursor Backward Tabulation Ps tab stops (default = 1) (CBT).
            'Z' -> {
                val count = args.toInt(1)
                val cursorModel = terminal.getCursorModel()
                for (i in 0 until count) {
                    val x = terminal.getTabulator().previousTab(cursorModel.getPosition().x - 1) + 1
                    terminal.getCursorModel().move(cursorModel.getPosition().y, x)
                }
            }

            // split
            ';' -> {
                args.append(ch)
                state = TerminalState.CSI
            }

            // illegal chars
            ControlCharacters.BS,
            ControlCharacters.TAB,
            ControlCharacters.FF,
            ControlCharacters.CR,
            ControlCharacters.LF,
            ControlCharacters.VT,
            ControlCharacters.ST,
                -> {
                illegalChars.add(ch)
                state = TerminalState.CSI
            }

            else -> {
                // 参数继续追加
                args.append(ch)
                // 如果是没有处理过的英文字符，那么警告一次
                if (ch in '@'..'~') {
                    if (log.isWarnEnabled) {
                        log.warn("Unknown CSI: $args")
                    }
                } else {
                    state = TerminalState.CSI
                }
            }
        }

        if (state == TerminalState.READY) {
            args.clear()
            illegalChars.clear()
        }

        return state

    }

    private fun reply(text: String) {
        if (!terminalModel.hasData(DataKey.TerminalWriter)) {
            return
        }
        val writer = terminalModel.getData(DataKey.TerminalWriter)
        writer.write(TerminalWriter.WriteRequest.fromReply(text.toByteArray(writer.getCharset())))
    }

    private fun kittyStack(): KittyKeyboardState {
        if (!terminalModel.hasData(DataKey.KittyKeyboardStack)) {
            terminalModel.setData(DataKey.KittyKeyboardStack, KittyKeyboardState())
        }
        return terminalModel.getData(DataKey.KittyKeyboardStack)
    }

    private fun syncKittyFlags() {
        val flags = kittyStack().current(terminalModel.isAlternateScreenBuffer())
        terminalModel.setData(DataKey.KittyKeyboardFlags, flags)
    }

    private fun handleCsiU() {
        if (args.isEmpty()) {
            CursorStoreStores.restore(terminal)
            return
        }
        val alt = terminalModel.isAlternateScreenBuffer()
        when (args[0]) {
            '?' -> {
                val flags = terminalModel.getData(DataKey.KittyKeyboardFlags, 0)
                reply("${ControlCharacters.ESC}[?${flags}u")
            }

            '>' -> {
                val flags = args.substring(1).toIntOrNull() ?: 0
                kittyStack().push(alt, flags)
                syncKittyFlags()
            }

            '<' -> {
                val count = max(1, args.substring(1).toIntOrNull() ?: 1)
                kittyStack().pop(alt, count)
                syncKittyFlags()
            }

            '=' -> {
                val parts = args.substring(1).split(';')
                val flags = parts.getOrNull(0)?.toIntOrNull() ?: 0
                val mode = parts.getOrNull(1)?.toIntOrNull() ?: 1
                kittyStack().set(alt, flags, mode)
                syncKittyFlags()
            }
        }
    }

    private fun performSoftReset() {
        terminalModel.setData(DataKey.ShowCursor, true)
        terminalModel.setData(DataKey.InsertMode, false)
        terminalModel.setData(DataKey.OriginMode, false)
        terminalModel.setData(DataKey.AutoWrapMode, true)
        terminalModel.setData(DataKey.ApplicationCursorKeys, false)
        terminalModel.setData(DataKey.AlternateKeypad, false)
        terminalModel.setData(DataKey.ScrollingRegion, ScrollingRegion(1, terminalModel.getRows()))
        terminalModel.setData(DataKey.LeftRightMarginMode, false)
        terminalModel.setData(DataKey.HorizontalMargin, HorizontalMargin(1, terminalModel.getCols()))
        terminalModel.setData(DataKey.SixelDisplayMode, false)
        terminalModel.setData(DataKey.SixelScrollingLeavesCursorToRight, false)
        terminalModel.setData(DataKey.TextStyle, TextStyle.Default)
        terminalModel.setData(DataKey.UnderlineColor, -1)
        terminalModel.setData(DataKey.Hyperlink, "")
        terminalModel.setData(DataKey.Progress, TerminalProgress.None)
        terminalModel.setData(DataKey.SynchronizedOutput, false)
        terminalModel.setData(DataKey.ModifyOtherKeys, 0)
        kittyStack().reset(terminalModel.isAlternateScreenBuffer())
        terminalModel.setData(DataKey.KittyKeyboardFlags, 0)
        terminalModel.setData(DataKey.GraphicCharacterSet, GraphicCharacterSet())
        CursorStoreStores.reset(terminalModel)
        document.getCurrentTerminalLineBuffer().resetTransientState()
    }

    private fun handleDecrqm() {
        val raw = args.substring(0, args.length - 1)
        if (raw.startsWith('?')) {
            val mode = raw.substring(1).toIntOrNull() ?: return
            val status = queryPrivateModeStatus(mode)
            reply("${ControlCharacters.ESC}[?${mode};${status}\$y")
        } else {
            val mode = raw.toIntOrNull() ?: return
            val status = when (mode) {
                4 -> if (terminalModel.getData(DataKey.InsertMode, false)) 1 else 2
                20 -> if (terminalModel.getData(DataKey.AutoNewline, false)) 1 else 2
                else -> 0
            }
            reply("${ControlCharacters.ESC}[${mode};${status}\$y")
        }
    }

    private fun queryPrivateModeStatus(mode: Int): Int {
        val mouseMode = terminalModel.getData(DataKey.MouseMode, MouseMode.MOUSE_REPORTING_NONE)
        val enabled: Boolean? = when (mode) {
            1 -> terminalModel.getData(DataKey.ApplicationCursorKeys, false)
            // DECANM 置位表示 ANSI 模式，复位才是 VT52 模式
            2 -> !terminalModel.getData(DataKey.VT52Mode, false)
            3 -> terminalModel.getData(DataKey.ColumnMode, false)
            4 -> terminalModel.getData(DataKey.SmoothScroll, false)
            5 -> terminalModel.getData(DataKey.ReverseVideo, false)
            6 -> terminalModel.getData(DataKey.OriginMode, false)
            7 -> terminalModel.getData(DataKey.AutoWrapMode, true)
            8 -> terminalModel.getData(DataKey.AutoRepeatKeys, true)
            12 -> terminalModel.getData(DataKey.StartBlinkingCursor, false)
            25 -> terminalModel.getData(DataKey.ShowCursor, true)
            40 -> terminalModel.getData(DataKey.Allow80_132, false)
            45 -> terminalModel.getData(DataKey.ReverseWraparoundMode, false)
            47, 1047, 1049 -> terminalModel.isAlternateScreenBuffer()
            69 -> terminalModel.getData(DataKey.LeftRightMarginMode, false)
            80 -> terminalModel.getData(DataKey.SixelDisplayMode, false)
            1000 -> mouseMode == MouseMode.MOUSE_REPORTING_NORMAL
            1001 -> mouseMode == MouseMode.MOUSE_REPORTING_HILITE
            1002 -> mouseMode == MouseMode.MOUSE_REPORTING_BUTTON_MOTION
            1003 -> mouseMode == MouseMode.MOUSE_REPORTING_ALL_MOTION
            1004 -> terminalModel.getData(DataKey.SendFocusInFocusOutEvents, false)
            1005 -> terminalModel.getData(DataKey.UTF8MouseMode, false)
            1006 -> terminalModel.getData(DataKey.SGRMouseMode, false)
            1007 -> terminalModel.getData(DataKey.AlternateScrollMode, true)
            1015 -> terminalModel.getData(DataKey.urxvtMouseMode, false)
            1034 -> terminalModel.getData(DataKey.EightBitInput, false)
            2004 -> terminalModel.getData(DataKey.BracketedPasteMode, false)
            2026 -> terminalModel.getData(DataKey.SynchronizedOutput, false)
            // Mode 2027 (Grapheme clustering) 永久启用
            2027 -> return 3
            8452 -> terminalModel.getData(DataKey.SixelScrollingLeavesCursorToRight, false)
            else -> null
        }
        return when (enabled) {
            true -> 1
            false -> 2
            null -> 0
        }
    }

    private fun needReread(ch: Char): Boolean {
        if (illegalChars.isNotEmpty() && ch.code in 0x40..0x7E) {

            val chars = mutableListOf<Char>()

            chars.addAll(illegalChars)
            chars.add(ControlCharacters.ESC)
            chars.add('[')
            chars.addAll(args.map { it })
            chars.add(ch)

            if (log.isDebugEnabled) {
                log.debug("Re-read: $chars")
            }
            reader.addFirst(chars)

            args.clear()
            illegalChars.clear()

            return true
        }

        return false
    }

    private fun processDeviceStatusReport() {

        assertEventDispatchThread()

        if (args.startsWithQuestionMark()) {
            if (log.isWarnEnabled) {
                log.warn("Don't support DEC-specific Device Report Status")
            }
            return
        }

        if (!terminalModel.hasData(DataKey.TerminalWriter)) {
            return
        }

        val writer = terminalModel.getData(DataKey.TerminalWriter)

        val m = args.first()
        if (m == '6') {
            val position = terminal.getCursorModel().getPosition()
            val bytes = "${ControlCharacters.ESC}[${position.y};${position.x}R".toByteArray(writer.getCharset())
            writer.write(TerminalWriter.WriteRequest.fromReply(bytes))
        } else if (m == '5') {
            val bytes = "${ControlCharacters.ESC}[0n".toByteArray(writer.getCharset())
            writer.write(TerminalWriter.WriteRequest.fromReply(bytes))
        }

    }

    private fun sendDeviceAttributes() {
        if (!terminalModel.hasData(DataKey.TerminalWriter)) {
            return
        }

        val writer = terminalModel.getData(DataKey.TerminalWriter)

        if (args.startsWith('>')) {
            val bytes = "${ControlCharacters.ESC}[>0;276;0c".toByteArray(writer.getCharset())
            writer.write(TerminalWriter.WriteRequest.fromReply(bytes))
        } else {
            val bytes = "${ControlCharacters.ESC}[?62;4c".toByteArray(writer.getCharset())
            writer.write(TerminalWriter.WriteRequest.fromReply(bytes))
        }

    }

    private fun handleXtsmgraphics() {
        val params = args.toString().removePrefix("?").split(';')
        val pi = params.getOrNull(0)?.toIntOrNull() ?: return
        val pa = params.getOrNull(1)?.toIntOrNull() ?: 1
        val pv = params.getOrNull(2)?.toIntOrNull()
        when (pi) {
            1 -> {
                val registers = when (pa) {
                    1, 2 -> SixelDecoder.MAX_REGISTERS
                    3 -> (pv ?: SixelDecoder.MAX_REGISTERS).coerceIn(2, SixelDecoder.MAX_REGISTERS)
                    else -> {
                        reply("${ControlCharacters.ESC}[?1;2;0S")
                        return
                    }
                }
                reply("${ControlCharacters.ESC}[?1;0;${registers}S")
            }

            2 -> {
                when (pa) {
                    1, 2 -> {
                        val cell = terminalModel.getData(DataKey.CellSize, TerminalSize(16, 8))
                        val w = (terminalModel.getCols() * max(1, cell.cols)).coerceIn(1, SixelDecoder.MAX_DIMENSION)
                        val h = (terminalModel.getRows() * max(1, cell.rows)).coerceIn(1, SixelDecoder.MAX_DIMENSION)
                        reply("${ControlCharacters.ESC}[?2;0;${w};${h}S")
                    }

                    3 -> reply("${ControlCharacters.ESC}[?2;3;0S")
                    else -> reply("${ControlCharacters.ESC}[?2;2;0S")
                }
            }

            else -> reply("${ControlCharacters.ESC}[?${pi};1;0S")
        }
    }

    /**
     * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Functions-using-CSI-_-ordered-by-the-final-character-lparen-s-rparen:CSI-?-Pm-h.1D0E
     */
    private fun enableMode(enable: Boolean = true) {
        if (args.startsWithQuestionMark()) {
            enablePrivateMode(enable)
            return
        }

        when (args.toString().toIntOrNull() ?: -1) {

            // Insert Mode (IRM).
            4 -> {
                terminalModel.setData(DataKey.InsertMode, enable)
                if (log.isDebugEnabled) {
                    log.debug("Insert Mode (IRM). $enable")
                }
            }

            // Automatic Newline (LNM).
            20 -> {
                terminalModel.setData(DataKey.AutoNewline, enable)
                if (log.isDebugEnabled) {
                    log.debug("Automatic Newline (LNM). $enable")
                }
            }

            else -> {
                if (log.isWarnEnabled) {
                    log.warn("Unknown Mode: $args")
                }
            }
        }
    }


    private fun setMouseMode(target: MouseMode, enable: Boolean) {
        if (enable) {
            terminalModel.setData(DataKey.MouseMode, target)
        } else if (terminalModel.getData(DataKey.MouseMode, MouseMode.MOUSE_REPORTING_NONE) == target) {
            terminalModel.setData(DataKey.MouseMode, MouseMode.MOUSE_REPORTING_NONE)
        }
    }

    private fun enablePrivateMode(enable: Boolean = true) {
        args.controlSequences().forEach {
            when (it) {

                // Application Cursor Keys (DECCKM)
                1 -> {
                    terminalModel.setData(DataKey.ApplicationCursorKeys, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Application Cursor Keys (DECCKM) $enable")
                    }
                }
                // Designate VT52 mode (DECANM), VT100.
                2 -> {
                    // DECSET ?2 选择 ANSI 模式，DECRST ?2 才进入 VT52 模式
                    terminalModel.setData(DataKey.VT52Mode, !enable)
                    if (log.isDebugEnabled) {
                        log.debug("VT52 mode (DECANM), VT100. $enable")
                    }
                }

                // Column Mode (DECCOLM)
                3 -> {
                    terminalModel.setData(DataKey.ColumnMode, enable)
                    // clear screen
                    document.eraseInDisplay(2)
                    // 设置窗口大小
                    terminalModel.setData(
                        DataKey.ScrollingRegion,
                        ScrollingRegion(top = 1, bottom = terminalModel.getRows())
                    )
                    terminalModel.setData(
                        DataKey.HorizontalMargin,
                        HorizontalMargin(1, terminalModel.getCols())
                    )
                    // move caret
                    terminal.getCursorModel().move(1, 1)
                    if (log.isDebugEnabled) {
                        log.debug("Column Mode (DECCOLM) $enable")
                    }
                }

                // Smooth (Slow) Scroll (DECSCLM)
                4 -> {
                    terminalModel.setData(DataKey.SmoothScroll, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Smooth (Slow) Scroll (DECSCLM) $enable")
                    }
                }

                // Reverse Video (DECSCNM)
                5 -> {
                    terminalModel.setData(DataKey.ReverseVideo, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Reverse Video (DECSCNM) (DECOM) $enable")
                    }
                }

                // Origin Mode (DECOM)
                6 -> {
                    terminalModel.setData(DataKey.OriginMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Origin Mode (DECOM) $enable")
                    }
                }

                // Auto-Wrap Mode (DECAWM)
                7 -> {
                    terminalModel.setData(DataKey.AutoWrapMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Auto-Wrap Mode (DECAWM) $enable")
                    }
                }

                // Auto-Repeat Keys (DECARM)
                8 -> {
                    terminalModel.setData(DataKey.AutoRepeatKeys, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Auto-Repeat Keys (DECARM) $enable")
                    }
                }

                // Hide cursor (DECTCEM), VT220.
                25 -> {
                    terminalModel.setData(DataKey.ShowCursor, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Hide cursor (DECTCEM) $enable")
                    }
                }

                // Allow 80 ⇒  132 mode, xterm.
                40 -> {
                    terminalModel.setData(DataKey.Allow80_132, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Allow 80 ⇒  132 mode $enable")
                    }
                }

                // Reverse-wraparound mode
                45 -> {
                    terminalModel.setData(DataKey.ReverseWraparoundMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Reverse-wraparound mode $enable")
                    }
                }

                // Left Right Margin Mode (DECLRMM)
                69 -> {
                    terminalModel.setData(DataKey.LeftRightMarginMode, enable)
                    if (!enable) {
                        terminalModel.setData(DataKey.HorizontalMargin, HorizontalMargin(1, terminalModel.getCols()))
                    }
                    if (log.isDebugEnabled) {
                        log.debug("Left Right Margin Mode (DECLRMM) $enable")
                    }
                }

                // Sixel Display Mode (DECSDM)
                80 -> {
                    terminalModel.setData(DataKey.SixelDisplayMode, enable)
                }

                // Sixel scrolling leaves cursor to right of graphic
                8452 -> {
                    terminalModel.setData(DataKey.SixelScrollingLeavesCursorToRight, enable)
                }


                // Ps = 1 0 0 0  ⇒  Send Mouse X & Y on button press and release.
                1000 -> {
                    setMouseMode(MouseMode.MOUSE_REPORTING_NORMAL, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Send Mouse X & Y on button press and release. $enable")
                    }
                }

                // Ps = 1 0 0 1  ⇒  Use Hilite Mouse Tracking, xterm.
                1001 -> {
                    setMouseMode(MouseMode.MOUSE_REPORTING_HILITE, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Use Hilite Mouse Tracking, xterm. $enable")
                    }
                }

                // Enable SGR Mouse Mode
                1006 -> {
                    terminalModel.setData(DataKey.SGRMouseMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("SGR Mouse Mode $enable")
                    }
                }

                // Alternate Scroll Mode
                1007 -> {
                    terminalModel.setData(DataKey.AlternateScrollMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Alternate Scroll Mode $enable")
                    }
                }

                // Ps = 1 0 1 5  ⇒  Enable urxvt Mouse Mode.
                1015 -> {
                    terminalModel.setData(DataKey.urxvtMouseMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Enable urxvt Mouse Mode. $enable")
                    }
                }

                // Send FocusIn/FocusOut events, xterm.
                1004 -> {
                    terminalModel.setData(DataKey.SendFocusInFocusOutEvents, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Send FocusIn/FocusOut events, xterm. $enable")
                    }
                }

                // https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Functions-using-CSI-_-ordered-by-the-final-character-lparen-s-rparen:CSI-?-Pm-h:Ps-=-1-0-3-4.1F7F
                1034 -> {
                    terminalModel.setData(DataKey.EightBitInput, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Eight Bit Input $enable")
                    }
                }

                // Alternate Screen Buffer
                47, 1047 -> {
                    if (it == 1047 && !enable && terminalModel.isAlternateScreenBuffer()) {
                        terminal.getDocument().eraseInDisplay(2)
                    }
                    // clear selection
                    terminal.getSelectionModel().clearSelection()
                    terminalModel.setData(DataKey.AlternateScreenBuffer, enable)
                    syncKittyFlags()
                }

                // Alternate Screen Buffer
                // https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h2-The-Alternate-Screen-Buffer
                1049 -> {
                    if (enable) {
                        if (!terminalModel.isAlternateScreenBuffer()) {
                            CursorStoreStores.store(terminal)
                        }
                        terminal.getSelectionModel().clearSelection()
                        terminalModel.setData(DataKey.AlternateScreenBuffer, true)
                        terminal.getDocument().eraseInDisplay(2)
                        terminal.getCursorModel().move(1, 1)
                        terminal.getScrollingModel().scrollTo(0)
                    } else {
                        if (terminalModel.isAlternateScreenBuffer()) {
                            terminal.getDocument().eraseInDisplay(2)
                        }
                        terminal.getSelectionModel().clearSelection()
                        terminalModel.setData(DataKey.AlternateScreenBuffer, false)
                        CursorStoreStores.restore(terminal)
                    }
                    syncKittyFlags()

                    if (log.isDebugEnabled) {
                        log.debug("Alternate Screen Buffer $enable")
                    }
                }

                // Set bracketed paste mode, xterm.
                2004 -> {
                    terminalModel.setData(DataKey.BracketedPasteMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Set bracketed paste mode $enable")
                    }
                }

                // Ps = 1 2  ⇒  Start blinking cursor (AT&T 610).
                12 -> {
                    terminalModel.setData(DataKey.StartBlinkingCursor, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Start blinking cursor (AT&T 610). $enable")
                    }
                }

                // Ps = 1 0 0 2  ⇒  Use Cell Motion Mouse Tracking, xterm.
                1002 -> {
                    setMouseMode(MouseMode.MOUSE_REPORTING_BUTTON_MOTION, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Use Cell Motion Mouse Tracking, xterm. $enable")
                    }
                }
                // Ps = 1 0 0 3  ⇒  Use All Motion Mouse Tracking, xterm.
                1003 -> {
                    setMouseMode(MouseMode.MOUSE_REPORTING_ALL_MOTION, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Use All Motion Mouse Tracking, xterm. $enable")
                    }
                }

                // 1 0 0 5  ⇒  Enable UTF-8 Mouse Mode, xterm.
                1005 -> {
                    terminalModel.setData(DataKey.UTF8MouseMode, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Enable UTF-8 Mouse Mode, xterm. $enable")
                    }
                }

                // Synchronized Output (Mode 2026)
                2026 -> {
                    terminalModel.setData(DataKey.SynchronizedOutput, enable)
                    if (log.isDebugEnabled) {
                        log.debug("Synchronized Output $enable")
                    }
                }


                // https://github.com/microsoft/terminal/blob/main/doc/specs/%234999%20-%20Improved%20keyboard%20handling%20in%20Conpty.md#requesting-win32-input-mode
                // win32-input-mode
                9001 -> {
                    if (log.isDebugEnabled) {
                        log.debug("win32-input-mode $enable")
                    }
                }

                else -> {
                    if (log.isWarnEnabled) {
                        log.warn("Unknown Private Mode: $args , enable: $enable")
                    }
                }
            }
        }
    }

    /**
     * CSI Pm m  Character Attributes (SGR) / modifyOtherKeys (CSI > 4 ; level m, CSI ? 4 m).
     */
    private fun processCharacterAttributes() {
        if (args.startsWithMoreMark()) {
            val parts = args.substring(1).split(';')
            val key = parts.getOrNull(0)?.toIntOrNull()
            if (args.length == 1 || key == 4) {
                val level = (parts.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, 2)
                terminalModel.setData(DataKey.ModifyOtherKeys, level)
            }
            return
        }
        if (args.startsWithQuestionMark()) {
            val first = args.substring(1).split(';').firstOrNull()?.toIntOrNull()
            if (first == 4) {
                val level = terminalModel.getData(DataKey.ModifyOtherKeys, 0)
                reply("${ControlCharacters.ESC}[>4;${level}m")
            } else if (log.isWarnEnabled) {
                log.warn("ignore SGR: {}", args)
            }
            return
        }

        val textStyle = terminal.getTerminalModel().getData(DataKey.TextStyle)
        var foreground = textStyle.foreground
        var background = textStyle.background
        var fgRgb = textStyle.fgRgb
        var bgRgb = textStyle.bgRgb
        var bold = textStyle.bold
        var dim = textStyle.dim
        var italic = textStyle.italic
        var underline = textStyle.underline
        var inverse = textStyle.inverse
        var lineThrough = textStyle.lineThrough
        var blink = textStyle.blink
        var doublyUnderline = textStyle.doublyUnderline
        var hidden = textStyle.hidden
        var overline = textStyle.overline
        var underlineStyle = textStyle.underlineStyle
        var underlineColor = terminalModel.getData(DataKey.UnderlineColor, -1)

        val tokens = if (args.isBlank()) listOf("0") else args.toString().split(';')
        var idx = 0
        while (idx < tokens.size) {
            val rawToken = tokens[idx++]
            val token = rawToken.ifEmpty { "0" }
            if (token.indexOf(':') >= 0) {
                val sub = token.split(':')
                val base = sub[0].toIntOrNull() ?: continue
                when (base) {
                    4 -> {
                        val ulStyle = sub.getOrNull(1)?.toIntOrNull() ?: 0
                        when (ulStyle) {
                            0 -> {
                                underline = false
                                doublyUnderline = false
                                underlineStyle = TextStyle.UNDERLINE_NONE
                            }

                            1 -> {
                                underline = true
                                doublyUnderline = false
                                underlineStyle = TextStyle.UNDERLINE_SINGLE
                            }

                            2 -> {
                                underline = false
                                doublyUnderline = true
                                underlineStyle = TextStyle.UNDERLINE_DOUBLE
                            }

                            3, 4, 5 -> {
                                underline = true
                                doublyUnderline = false
                                underlineStyle = ulStyle
                            }
                        }
                    }

                    38, 48, 58 -> {
                        val colorType = sub.getOrNull(1)?.toIntOrNull() ?: continue
                        if (colorType == 2) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (sub.size >= 6) {
                                r = (sub[3].toIntOrNull() ?: 0).coerceIn(0, 255)
                                g = (sub[4].toIntOrNull() ?: 0).coerceIn(0, 255)
                                b = (sub[5].toIntOrNull() ?: 0).coerceIn(0, 255)
                            } else if (sub.size == 5 && sub[2].isNotEmpty()) {
                                r = (sub[2].toIntOrNull() ?: 0).coerceIn(0, 255)
                                g = (sub[3].toIntOrNull() ?: 0).coerceIn(0, 255)
                                b = (sub[4].toIntOrNull() ?: 0).coerceIn(0, 255)
                            } else {
                                r = (sub.getOrNull(3)?.toIntOrNull() ?: 0).coerceIn(0, 255)
                                g = (sub.getOrNull(4)?.toIntOrNull() ?: 0).coerceIn(0, 255)
                                b = 0
                            }
                            val rgb = (r shl 16) or (g shl 8) or b
                            when (base) {
                                38 -> {
                                    foreground = rgb
                                    fgRgb = true
                                }

                                48 -> {
                                    background = rgb
                                    bgRgb = true
                                }

                                58 -> underlineColor = rgb
                            }
                        } else if (colorType == 5) {
                            val colorIdx = (sub.getOrNull(2)?.toIntOrNull() ?: 0).coerceIn(0, 255)
                            when (base) {
                                38 -> if (colorIdx < 16) {
                                    foreground = colorIdx + 1
                                    fgRgb = false
                                } else {
                                    foreground = terminalModel.getColorPalette().getXTerm256Color(colorIdx + 1) and 0xFFFFFF
                                    fgRgb = true
                                }

                                48 -> if (colorIdx < 16) {
                                    background = colorIdx + 1
                                    bgRgb = false
                                } else {
                                    background = terminalModel.getColorPalette().getXTerm256Color(colorIdx + 1) and 0xFFFFFF
                                    bgRgb = true
                                }

                                58 -> underlineColor = terminalModel.getColorPalette().getXTerm256Color(colorIdx + 1) and 0xFFFFFF
                            }
                        }
                    }
                }
                continue
            }

            val mode = token.toIntOrNull() ?: continue
            when (mode) {
                0 -> {
                    foreground = 0
                    background = 0
                    fgRgb = false
                    bgRgb = false
                    underline = false
                    bold = false
                    inverse = false
                    italic = false
                    doublyUnderline = false
                    blink = false
                    lineThrough = false
                    dim = false
                    hidden = false
                    overline = false
                    underlineStyle = TextStyle.UNDERLINE_NONE
                    underlineColor = -1
                }

                // Bold
                1 -> bold = true
                // DIM
                2 -> dim = true
                // italicized
                3 -> italic = true
                // Underlined
                4 -> {
                    underline = true
                    doublyUnderline = false
                    underlineStyle = TextStyle.UNDERLINE_SINGLE
                }
                // Blink
                5 -> blink = true
                // Inverse
                7 -> inverse = true
                // Hidden / Invisible
                8 -> hidden = true
                // Crossed-out characters
                9 -> lineThrough = true
                // Doubly-underlined
                21 -> {
                    underline = false
                    doublyUnderline = true
                    underlineStyle = TextStyle.UNDERLINE_DOUBLE
                }
                // Normal (neither bold nor faint)
                22 -> {
                    bold = false
                    dim = false
                }
                // Not italicized
                23 -> italic = false
                // Not underlined
                24 -> {
                    underline = false
                    doublyUnderline = false
                    underlineStyle = TextStyle.UNDERLINE_NONE
                }
                // not Blink
                25 -> blink = false
                // Not inverse
                27 -> inverse = false
                // Reveal (not hidden)
                28 -> hidden = false
                // not Crossed-out characters
                29 -> lineThrough = false
                // Overline
                53 -> overline = true
                // Not overline
                55 -> overline = false

                // foreground 30..37
                30, 31, 32, 33, 34, 35, 36, 37 -> {
                    foreground = mode - 30 + 1
                    fgRgb = false
                }

                // foreground default
                39 -> {
                    foreground = 0
                    fgRgb = false
                }

                // background 40..47
                40, 41, 42, 43, 44, 45, 46, 47 -> {
                    background = mode - 40 + 1
                    bgRgb = false
                }

                // background default
                49 -> {
                    background = 0
                    bgRgb = false
                }

                // underline default
                59 -> underlineColor = -1

                // extended 38 / 48 / 58
                38, 48, 58 -> {
                    if (idx < tokens.size) {
                        val code = tokens[idx++].ifEmpty { "0" }.toIntOrNull()
                        when (code) {
                            2 -> {
                                val r = (if (idx < tokens.size) tokens[idx++].ifEmpty { "0" }.toIntOrNull() ?: 0 else 0).coerceIn(0, 255)
                                val g = (if (idx < tokens.size) tokens[idx++].ifEmpty { "0" }.toIntOrNull() ?: 0 else 0).coerceIn(0, 255)
                                val b = (if (idx < tokens.size) tokens[idx++].ifEmpty { "0" }.toIntOrNull() ?: 0 else 0).coerceIn(0, 255)
                                val rgb = (r shl 16) or (g shl 8) or b
                                when (mode) {
                                    38 -> {
                                        foreground = rgb
                                        fgRgb = true
                                    }

                                    48 -> {
                                        background = rgb
                                        bgRgb = true
                                    }

                                    58 -> underlineColor = rgb
                                }
                            }

                            5 -> {
                                if (idx < tokens.size) {
                                    val colorIdx = (tokens[idx++].ifEmpty { "0" }.toIntOrNull() ?: 0).coerceIn(0, 255)
                                    when (mode) {
                                        38 -> if (colorIdx < 16) {
                                            foreground = colorIdx + 1
                                            fgRgb = false
                                        } else {
                                            foreground = terminalModel.getColorPalette().getXTerm256Color(colorIdx + 1) and 0xFFFFFF
                                            fgRgb = true
                                        }

                                        48 -> if (colorIdx < 16) {
                                            background = colorIdx + 1
                                            bgRgb = false
                                        } else {
                                            background = terminalModel.getColorPalette().getXTerm256Color(colorIdx + 1) and 0xFFFFFF
                                            bgRgb = true
                                        }

                                        58 -> underlineColor = terminalModel.getColorPalette().getXTerm256Color(colorIdx + 1) and 0xFFFFFF
                                    }
                                }
                            }

                            else -> {
                                if (log.isWarnEnabled) {
                                    log.warn("xterm-256 color ($mode), code: $code")
                                }
                            }
                        }
                    }
                }

                // bright foreground 90..97
                90, 91, 92, 93, 94, 95, 96, 97 -> {
                    foreground = mode - 82 + 1
                    fgRgb = false
                }

                // bright background 100..107
                100, 101, 102, 103, 104, 105, 106, 107 -> {
                    background = mode - 92 + 1
                    bgRgb = false
                }

                else -> {
                    if (log.isWarnEnabled) {
                        log.warn("Unknown SGR: $mode")
                    }
                }
            }
        }

        val style = TextStyle.Default.copy(
            foreground = foreground,
            background = background,
            underline = underline,
            italic = italic,
            bold = bold,
            inverse = inverse,
            lineThrough = lineThrough,
            blink = blink,
            dim = dim,
            doublyUnderline = doublyUnderline,
            fgRgb = fgRgb,
            bgRgb = bgRgb,
            hidden = hidden,
            overline = overline,
            underlineStyle = underlineStyle,
        )

        terminalModel.setData(DataKey.TextStyle, style)
        if (underlineColor != terminalModel.getData(DataKey.UnderlineColor, -1)) {
            terminalModel.setData(DataKey.UnderlineColor, underlineColor)
        }

        if (log.isDebugEnabled) {
            log.debug("SGR: $args")
        }
    }


    private fun StringBuilder.startsWithQuestionMark(): Boolean {
        return this.startsWith('?')
    }

    private fun StringBuilder.startsWithMoreMark(): Boolean {
        return this.startsWith('>')
    }

    private fun StringBuilder.toInt(defaultValue: Int): Int {
        if (isBlank()) {
            return defaultValue
        }
        return toString().toIntOrNull() ?: return defaultValue
    }

    private fun StringBuilder.controlSequences(): IntArray {
        val str = if (startsWithQuestionMark() || startsWithMoreMark()) substring(1) else this.toString()
        if (str.isBlank()) {
            return IntArray(0)
        }
        return str.split(";").mapNotNull {
            if (it.isBlank()) {
                return@mapNotNull 0
            }
            val t = it.toIntOrNull()
            if (t == null) {
                if (log.isErrorEnabled) {
                    log.error("$it is not a valid integer. args: $this")
                }
            }
            return@mapNotNull t
        }.toIntArray()
    }

}
