package app.termora.terminal

import app.termora.terminal.panel.TerminalWriter
import org.slf4j.LoggerFactory

class DeviceControlStringProcessor(terminal: Terminal, reader: TerminalReader) : AbstractProcessor(terminal, reader) {

    companion object {
        private val log = LoggerFactory.getLogger(DeviceControlStringProcessor::class.java)

        private fun encodeHex(text: String): String {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(Character.forDigit(v ushr 4, 16).uppercaseChar())
                sb.append(Character.forDigit(v and 0x0F, 16).uppercaseChar())
            }
            return sb.toString()
        }

        /** 仅接受 ASCII 十六进位；Character.digit 会接受全角/其他 Unicode 数字，导致非 ASCII 原文被回显 */
        private fun asciiHexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private fun decodeHex(hex: String): String? {
            if (hex.isEmpty() || (hex.length and 1) != 0) return null
            val bytes = ByteArray(hex.length / 2)
            for (i in bytes.indices) {
                val hi = asciiHexValue(hex[i * 2])
                val lo = asciiHexValue(hex[i * 2 + 1])
                if (hi == -1 || lo == -1) return null
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    private val terminalModel get() = terminal.getTerminalModel()
    private val systemCommandSequence = SystemCommandSequence()

    override fun process(ch: Char): ProcessorState {
        // 回退回去，然后重新读取出来
        reader.addFirst(ch)

        do {

            if (systemCommandSequence.process(reader.read())) {
                break
            }

            // 如果没有检测到结束，那么退出重新来
            if (reader.isEmpty()) {
                return TerminalState.DCS
            }

        } while (reader.isNotEmpty())

        // 处理过程中抛出的异常不得让解析器停留在 DCS 状态，否则后续所有输出都会被吞掉
        try {
            processCommand(systemCommandSequence.getCommand())
        } catch (e: Exception) {
            if (log.isWarnEnabled) {
                log.warn("Failed to process DCS", e)
            }
        } finally {
            systemCommandSequence.reset()
        }

        return TerminalState.READY
    }

    private fun reply(text: String) {
        if (!terminalModel.hasData(DataKey.TerminalWriter)) {
            return
        }
        val writer = terminalModel.getData(DataKey.TerminalWriter)
        writer.write(TerminalWriter.WriteRequest.fromReply(text.toByteArray(writer.getCharset())))
    }

    private fun processCommand(command: String) {
        if (command.isEmpty()) {
            return
        }
        if (command.startsWith("\$q")) {
            handleDecrqss(command.substring(2))
            return
        }
        if (command.startsWith("+q")) {
            handleXtgettcap(command.substring(2))
            return
        }
        val sixelIdx = findSixelIntroducerIndex(command)
        if (sixelIdx >= 0) {
            val params = command.substring(0, sixelIdx)
            val payload = command.substring(sixelIdx + 1)
            val image = SixelDecoder.decode(params, payload)
            if (image != null) {
                terminal.getDocument().getCurrentTerminalLineBuffer().placeSixelImage(image)
            }
            return
        }
        if (log.isWarnEnabled) {
            log.warn("Cannot process command: {}", command)
        }
    }

    private fun findSixelIntroducerIndex(command: String): Int {
        for (i in 0 until command.length) {
            val c = command[i]
            if (c == 'q') return i
            if (c !in '0'..'9' && c != ';') return -1
        }
        return -1
    }

    private fun handleDecrqss(pt: String) {
        val body = when (pt) {
            "m" -> formatCurrentSgr() + "m"
            "r" -> {
                val region = terminalModel.getScrollingRegion()
                "${region.top};${region.bottom}r"
            }

            "s" -> {
                if (terminalModel.isLeftRightMarginMode()) {
                    val margin = terminalModel.getHorizontalMargin()
                    "${margin.left};${margin.right}s"
                } else {
                    reply("${ControlCharacters.ESC}P0\$r${ControlCharacters.ESC}\\")
                    return
                }
            }

            " q" -> {
                val defaultCode = when (terminalModel.getData(DataKey.CursorStyle, CursorStyle.Block)) {
                    CursorStyle.Underline -> 4
                    CursorStyle.Bar -> 6
                    CursorStyle.Block -> 2
                }
                val code = terminalModel.getData(DataKey.CursorStyleCode, defaultCode)
                "$code q"
            }

            else -> {
                reply("${ControlCharacters.ESC}P0\$r${ControlCharacters.ESC}\\")
                return
            }
        }
        reply("${ControlCharacters.ESC}P1\$r${body}${ControlCharacters.ESC}\\")
    }

    private fun formatCurrentSgr(): String {
        val style = terminalModel.getData(DataKey.TextStyle, TextStyle.Default)
        val ulColor = terminalModel.getData(DataKey.UnderlineColor, -1)
        val parts = mutableListOf("0")

        if (style.bold) parts.add("1")
        if (style.dim) parts.add("2")
        if (style.italic) parts.add("3")
        when (style.effectiveUnderlineStyle) {
            TextStyle.UNDERLINE_SINGLE -> parts.add("4")
            TextStyle.UNDERLINE_DOUBLE -> parts.add("21")
            TextStyle.UNDERLINE_CURLY -> parts.add("4:3")
            TextStyle.UNDERLINE_DOTTED -> parts.add("4:4")
            TextStyle.UNDERLINE_DASHED -> parts.add("4:5")
        }
        if (style.blink) parts.add("5")
        if (style.inverse) parts.add("7")
        if (style.hidden) parts.add("8")
        if (style.lineThrough) parts.add("9")
        if (style.overline) parts.add("53")

        val fg = style.foreground
        if (style.fgRgb) {
            parts.add("38:2::${(fg ushr 16) and 0xFF}:${(fg ushr 8) and 0xFF}:${fg and 0xFF}")
        } else if (fg in 1..8) {
            parts.add((29 + fg).toString())
        } else if (fg in 9..16) {
            parts.add((81 + fg).toString())
        }

        val bg = style.background
        if (style.bgRgb) {
            parts.add("48:2::${(bg ushr 16) and 0xFF}:${(bg ushr 8) and 0xFF}:${bg and 0xFF}")
        } else if (bg in 1..8) {
            parts.add((39 + bg).toString())
        } else if (bg in 9..16) {
            parts.add((91 + bg).toString())
        }

        if (ulColor >= 0) {
            parts.add("58:2::${(ulColor ushr 16) and 0xFF}:${(ulColor ushr 8) and 0xFF}:${ulColor and 0xFF}")
        }

        return parts.joinToString(";")
    }

    private fun handleXtgettcap(payload: String) {
        if (payload.isEmpty()) return
        for (entry in payload.split(';')) {
            if (entry.isEmpty()) continue
            val name = decodeHex(entry)
            if (name == null) {
                // 非法十六进位名称不得原样回显：entry 来自远端输出，可能夹带 CR/^C 等控制字符注入为 shell 输入
                reply("${ControlCharacters.ESC}P0+r${ControlCharacters.ESC}\\")
                continue
            }
            val capValue = when (name) {
                "RGB" -> "8/8/8"
                "TN" -> "xterm-256color"
                "colors" -> "256"
                "Tc" -> ""
                "Smulx" -> "\u001b[4:%p1%dm"
                "Setulc" -> "\u001b[58:2::%p1%{65536}%/%d:%p1%{256}%/%{255}%&%d:%p1%{255}%&%d%;m"
                else -> null
            }
            if (capValue == null) {
                reply("${ControlCharacters.ESC}P0+r${entry}${ControlCharacters.ESC}\\")
            } else if (capValue.isEmpty()) {
                reply("${ControlCharacters.ESC}P1+r${entry}${ControlCharacters.ESC}\\")
            } else {
                reply("${ControlCharacters.ESC}P1+r${entry}=${encodeHex(capValue)}${ControlCharacters.ESC}\\")
            }
        }
    }
}
