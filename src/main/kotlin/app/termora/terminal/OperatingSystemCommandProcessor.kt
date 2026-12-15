package app.termora.terminal

import app.termora.terminal.panel.TerminalWriter
import org.apache.commons.codec.binary.Base64
import org.slf4j.LoggerFactory
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.StringReader
import java.util.*

internal interface ClipboardAccessor {
    fun getText(): String?
    fun setText(text: String)
}

private object ToolkitClipboardAccessor : ClipboardAccessor {
    override fun getText(): String? {
        return try {
            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
            if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                clipboard.getData(DataFlavor.stringFlavor) as? String
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun setText(text: String) {
        try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        } catch (_: Exception) {
        }
    }
}

class OperatingSystemCommandProcessor internal constructor(
    terminal: Terminal,
    reader: TerminalReader,
    private val clipboardAccessor: ClipboardAccessor,
) : AbstractProcessor(terminal, reader) {

    constructor(terminal: Terminal, reader: TerminalReader) : this(terminal, reader, ToolkitClipboardAccessor)

    private val systemCommandSequence = SystemCommandSequence()
    private val terminalModel get() = terminal.getTerminalModel()
    private val colorPalette get() = terminalModel.getColorPalette()

    companion object {
        private val log = LoggerFactory.getLogger(OperatingSystemCommandProcessor::class.java)
        internal val ClipboardAccessorKey = DataKey(ClipboardAccessor::class)
    }

    override fun process(ch: Char): ProcessorState {
        // 回退回去，然后重新读取出来
        reader.addFirst(ch)

        do {

            if (systemCommandSequence.process(reader.read())) {
                break
            }

            // 如果没有检测到结束，那么退出重新来
            if (reader.isEmpty()) {
                return TerminalState.OSC
            }

        } while (reader.isNotEmpty())


        // 处理过程中抛出的异常不得让解析器停留在 OSC 状态，否则后续所有输出都会被吞掉
        try {
            processOperatingSystemCommandProcessor()
        } catch (e: Exception) {
            if (log.isWarnEnabled) {
                log.warn("Failed to process OSC", e)
            }
        } finally {
            systemCommandSequence.reset()
        }

        return TerminalState.READY
    }

    /**
     * Operating System Command (OSC  is 0x9d).
     * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h3-Operating-System-Commands
     */
    private fun processOperatingSystemCommandProcessor() {
        val args = systemCommandSequence.getCommand()
        val idx = args.indexOf(';')
        val prefix = if (idx == -1) args else args.substring(0, idx)
        val suffix = if (idx == -1) "" else args.substring(idx + 1)
        when (val mode = prefix.toIntOrNull() ?: -1) {
            // window title
            0,
            2 -> {
                if (idx == -1) return
                terminal.getTerminalModel().setData(DataKey.WindowTitle, suffix)
                if (log.isDebugEnabled) {
                    log.debug("Window Title: $suffix")
                }
            }

            // icon title
            1 -> {
                if (idx == -1) return
                terminal.getTerminalModel().setData(DataKey.IconTitle, suffix)
                if (log.isDebugEnabled) {
                    log.debug("Icon Title: $suffix")
                }
            }

            // 动态修改 / 查询 256 调色板颜色：OSC 4 ; c ; spec [; c ; spec ...] ST
            4 -> {
                if (idx == -1) return
                handlePaletteColorCommand(suffix)
            }

            // workdir
            7 -> {
                if (idx == -1) return
                terminal.getTerminalModel().setData(DataKey.Workdir, suffix)
                if (log.isDebugEnabled) {
                    log.debug("Workdir: $suffix")
                }
            }

            // hyperlink https://gist.github.com/egmontkob/eb114294efbcd5adb1944c9f3cb5feda
            8 -> {
                if (idx == -1) return
                val semi = suffix.indexOf(';')
                val uri = if (semi >= 0) suffix.substring(semi + 1) else ""
                terminalModel.setData(DataKey.Hyperlink, uri)
                if (log.isDebugEnabled) {
                    log.debug("OSC 8 Hyperlink: $uri")
                }
            }

            // Windows Terminal / ConEmu 任务进度条：OSC 9 ; 4 ; state [; progress] ST
            9 -> {
                if (idx == -1) return
                handleOsc9(suffix)
            }

            // 10: foreground color
            // 11: background color
            // 12: cursor color
            10, 11, 12 -> {
                if (idx == -1) return
                handleColorCommand(mode, suffix)
            }

            // Ps = 5 2  ⇒  Manipulate Selection Data.
            52 -> {
                if (idx == -1) return
                handleOsc52(suffix)
            }

            // 重置 256 调色板颜色：OSC 104 [; c1;c2...] ST
            104 -> {
                handleResetPalette(suffix)
            }

            // 重置动态前景色 / 背景色 / 光标色：OSC 110 / 111 / 112 ST
            110 -> colorPalette.resetDynamicColor(TerminalColor.Basic.FOREGROUND)
            111 -> colorPalette.resetDynamicColor(TerminalColor.Basic.BACKGROUND)
            112 -> colorPalette.resetDynamicColor(TerminalColor.Cursor.BACKGROUND)

            // FinalTerm / VS Code / WezTerm Shell 语义提示符协议：OSC 133 ; A|B|C|D [;exitCode] ST
            133 -> {
                if (idx == -1) return
                handleOsc133(suffix)
            }

            // https://iterm2.com/documentation-escape-codes.html
            1337 -> {
                if (idx == -1) return
                val properties = Properties()
                properties.load(StringReader(suffix))
                if (properties.containsKey("CurrentDir")) {
                    val currentDir = properties.getProperty("CurrentDir")
                    terminal.getTerminalModel().setData(DataKey.CurrentDir, currentDir)
                    if (log.isDebugEnabled) {
                        log.debug("CurrentDir: $currentDir")
                    }
                }
            }

            else -> {
                if (log.isWarnEnabled) {
                    log.warn("Unknown OSC: $prefix")
                }
            }
        }
    }

    private fun handlePaletteColorCommand(suffix: String) {
        val parts = suffix.split(';')
        var i = 0
        while (i + 1 < parts.size) {
            val colorIdx = parts[i].toIntOrNull()
            val spec = parts[i + 1]
            i += 2
            if (colorIdx == null || colorIdx !in 0..255) continue
            if (spec == "?") {
                val rgb = colorPalette.getPaletteColor(colorIdx)
                if (rgb != Int.MAX_VALUE) {
                    replyXColor("4;$colorIdx", rgb)
                }
            } else {
                parseXColor(spec)?.let { rgb ->
                    colorPalette.setPaletteColor(colorIdx, rgb)
                }
            }
        }
    }

    private fun handleResetPalette(suffix: String) {
        if (suffix.isEmpty()) {
            colorPalette.resetAllPaletteColors()
            return
        }
        val parts = suffix.split(';')
        var any = false
        for (part in parts) {
            if (part.isEmpty()) continue
            any = true
            val idx = part.toIntOrNull() ?: continue
            if (idx in 0..255) {
                colorPalette.resetPaletteColor(idx)
            }
        }
        if (!any) {
            colorPalette.resetAllPaletteColors()
        }
    }

    private fun handleColorCommand(startMode: Int, suffix: String) {
        val params = suffix.split(';')
        for ((idx, param) in params.withIndex()) {
            val targetMode = startMode + idx
            if (targetMode > 12) break
            val terminalColor = when (targetMode) {
                10 -> TerminalColor.Basic.FOREGROUND
                11 -> TerminalColor.Basic.BACKGROUND
                12 -> TerminalColor.Cursor.BACKGROUND
                else -> continue
            }
            if (param == "?") {
                val rgb = colorPalette.getColor(terminalColor)
                if (rgb != Int.MAX_VALUE) {
                    replyXColor(targetMode.toString(), rgb)
                }
            } else if (param.isNotEmpty()) {
                parseXColor(param)?.let { rgb ->
                    colorPalette.setDynamicColor(terminalColor, rgb)
                }
            }
        }
    }

    private fun replyXColor(modePrefix: String, color: Int) {
        if (!terminalModel.hasData(DataKey.TerminalWriter)) {
            return
        }

        val red = "%04x".format(((color shr 16) and 0xFF) * 0x101)
        val green = "%04x".format(((color shr 8) and 0xFF) * 0x101)
        val blue = "%04x".format((color and 0xFF) * 0x101)
        val buffer = "${ControlCharacters.ESC}]${modePrefix};rgb:${red}/${green}/${blue}${systemCommandSequence.getTerminator()}"

        val writer = terminalModel.getData(DataKey.TerminalWriter)
        writer.write(TerminalWriter.WriteRequest.fromReply(buffer.toByteArray(writer.getCharset())))

        if (log.isDebugEnabled) {
            log.debug("OSC reply color: $buffer")
        }
    }

    private fun handleOsc52(suffix: String) {
        val parts = suffix.split(';', limit = 2)
        if (parts.size < 2) return
        val selection = parts[0]
        val payload = parts[1]
        // 查询应答会原样带回 selection，必须逐字符校验，避免把远端注入的控制字符写回 PTY
        val validSelection = selection.isEmpty() || selection.all { it in "cpsq01234567" }
        if (!validSelection) {
            if (log.isWarnEnabled) {
                log.warn("Manipulate Selection Data. Unknown selection: {}", selection)
            }
            return
        }

        val accessor = if (terminalModel.hasData(ClipboardAccessorKey)) {
            terminalModel.getData(ClipboardAccessorKey)
        } else {
            clipboardAccessor
        }

        if (payload == "?") {
            if (!terminalModel.getData(DataKey.AllowClipboardRead, false)) return
            if (!terminalModel.hasData(DataKey.TerminalWriter)) return
            val text = accessor.getText() ?: ""
            val writer = terminalModel.getData(DataKey.TerminalWriter)
            val encoded = Base64.encodeBase64String(text.toByteArray(writer.getCharset()))
            val replySelection = if (selection.isEmpty()) "c" else selection
            val buffer = "${ControlCharacters.ESC}]52;${replySelection};${encoded}${systemCommandSequence.getTerminator()}"
            writer.write(TerminalWriter.WriteRequest.fromReply(buffer.toByteArray(writer.getCharset())))
            return
        }

        if (!terminalModel.getData(DataKey.AllowClipboardWrite, true)) return
        if (payload.isEmpty()) {
            accessor.setText("")
            if (log.isDebugEnabled) {
                log.debug("Cleared clipboard via OSC 52")
            }
            return
        }

        val text = String(Base64.decodeBase64(payload), Charsets.UTF_8)
        accessor.setText(text)
        if (log.isDebugEnabled) {
            log.debug("Copy {} to clipboard", text)
        }
    }

    private fun handleOsc9(suffix: String) {
        if (!suffix.startsWith("4;")) return
        val parts = suffix.substring(2).split(';')
        val stateCode = parts.getOrNull(0)?.toIntOrNull() ?: return
        val state = when (stateCode) {
            0 -> TerminalProgressState.HIDDEN
            1 -> TerminalProgressState.NORMAL
            2 -> TerminalProgressState.ERROR
            3 -> TerminalProgressState.INDETERMINATE
            4 -> TerminalProgressState.PAUSED
            else -> return
        }
        val progress = if (state == TerminalProgressState.HIDDEN) {
            0
        } else {
            (parts.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, 100)
        }
        terminalModel.setData(DataKey.Progress, TerminalProgress(state, progress))
    }

    private fun handleOsc133(suffix: String) {
        val parts = suffix.split(';')
        val kind = parts.firstOrNull()?.firstOrNull() ?: return
        val stage = when (kind) {
            'A' -> SemanticPromptStage.PROMPT_START
            'B' -> SemanticPromptStage.COMMAND_INPUT
            'C' -> SemanticPromptStage.COMMAND_START
            'D' -> SemanticPromptStage.COMMAND_FINISHED
            else -> return
        }
        val exitCode = if (stage == SemanticPromptStage.COMMAND_FINISHED) {
            parts.getOrNull(1)?.toIntOrNull()
        } else {
            null
        }
        val pos = terminal.getCursorModel().getPosition()
        val historyLines = if (terminalModel.isAlternateScreenBuffer()) {
            0
        } else {
            terminal.getDocument().getTerminalLineBuffer().getHistoryLineCount()
        }
        val mark = SemanticPromptMark(stage, historyLines + pos.y - 1, pos.x, exitCode)
        val tracker = if (terminalModel.hasData(DataKey.SemanticPrompts)) {
            terminalModel.getData(DataKey.SemanticPrompts)
        } else {
            SemanticPromptTracker().also { terminalModel.setData(DataKey.SemanticPrompts, it) }
        }
        tracker.record(mark)
        terminalModel.setData(DataKey.LastSemanticPromptMark, mark)
    }

    private fun parseXColor(raw: String): Int? {
        val spec = raw.trim()
        if (spec.startsWith("rgb:", ignoreCase = true)) {
            val parts = spec.substring(4).split('/')
            if (parts.size != 3) return null
            val r = parseHexComponent(parts[0]) ?: return null
            val g = parseHexComponent(parts[1]) ?: return null
            val b = parseHexComponent(parts[2]) ?: return null
            return (r shl 16) or (g shl 8) or b
        }
        if (spec.startsWith('#')) {
            val hex = spec.substring(1)
            val compLen = when (hex.length) {
                3 -> 1
                6 -> 2
                9 -> 3
                12 -> 4
                else -> return null
            }
            val r = parseHexComponent(hex.substring(0, compLen)) ?: return null
            val g = parseHexComponent(hex.substring(compLen, compLen * 2)) ?: return null
            val b = parseHexComponent(hex.substring(compLen * 2, compLen * 3)) ?: return null
            return (r shl 16) or (g shl 8) or b
        }
        return null
    }

    private fun parseHexComponent(hex: String): Int? {
        if (hex.isEmpty() || hex.length > 4) return null
        val value = hex.toIntOrNull(16) ?: return null
        return when (hex.length) {
            1 -> value * 0x11
            2 -> value
            3 -> value shr 4
            4 -> value shr 8
            else -> null
        }
    }

}
