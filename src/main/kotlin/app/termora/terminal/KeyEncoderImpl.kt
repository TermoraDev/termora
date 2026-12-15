package app.termora.terminal

import com.formdev.flatlaf.util.SystemInfo
import org.apache.commons.lang3.StringUtils
import java.awt.event.KeyEvent

@Suppress("MemberVisibilityCanBePrivate")
open class KeyEncoderImpl(private val terminal: Terminal) : KeyEncoder, DataListener {

    private val mapping = mutableMapOf<TerminalKeyEvent, String>()
    private val nothing = StringUtils.EMPTY

    init {

        val terminalModel = terminal.getTerminalModel()
        if (terminalModel.getData(DataKey.ApplicationCursorKeys, false)) {
            arrowKeysApplicationSequences()
        } else {
            arrowKeysAnsiCursorSequences()
        }


        if (terminalModel.getData(DataKey.AlternateKeypad, false)) {
            keypadApplicationSequences()
        } else {
            keypadAnsiSequences()
        }

        configureLeftRight()

        // Backspace & common Ctrl/Alt combinations
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_BACK_SPACE), String(byteArrayOf(0x7F)))
        putCode(
            TerminalKeyEvent(keyCode = KeyEvent.VK_BACK_SPACE, modifiers = TerminalEvent.CTRL_MASK),
            "\u0008"
        )
        putCode(
            TerminalKeyEvent(
                keyCode = KeyEvent.VK_BACK_SPACE,
                modifiers = TerminalEvent.CTRL_MASK or TerminalEvent.ALT_MASK
            ),
            "${ControlCharacters.ESC}\u0008"
        )
        putCode(
            TerminalKeyEvent(keyCode = KeyEvent.VK_SPACE, modifiers = TerminalEvent.CTRL_MASK),
            "\u0000"
        )
        putCode(
            TerminalKeyEvent(keyCode = KeyEvent.VK_ENTER, modifiers = TerminalEvent.CTRL_MASK),
            "\n"
        )
        putCode(
            TerminalKeyEvent(keyCode = KeyEvent.VK_ENTER, modifiers = TerminalEvent.ALT_MASK),
            "${ControlCharacters.ESC}\r"
        )

        // Shift + Tab -> CBT (Cursor Backward Tabulation)
        putCode(
            TerminalKeyEvent(keyCode = KeyEvent.VK_TAB, modifiers = TerminalEvent.SHIFT_MASK),
            encode = "${ControlCharacters.ESC}[Z"
        )

        // Shift + Enter -> CSI-u modified Enter.
        putCode(
            TerminalKeyEvent(keyCode = KeyEvent.VK_ENTER, modifiers = TerminalEvent.SHIFT_MASK),
            encode = "${ControlCharacters.ESC}[13;2u"
        )

        // Enter
        if (terminalModel.getData(DataKey.AutoNewline, false)) {
            putCode(TerminalKeyEvent(keyCode = 10), encode = "\r\n")
        } else {
            putCode(TerminalKeyEvent(keyCode = 10), encode = "\r")
        }


        // Page Up
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_PAGE_UP), encode = "${ControlCharacters.ESC}[5~")
        // Page Down
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_PAGE_DOWN), encode = "${ControlCharacters.ESC}[6~")


        // Insert
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_INSERT), encode = "${ControlCharacters.ESC}[2~")
        // Delete
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_DELETE), encode = "${ControlCharacters.ESC}[3~")

        // Function Keys
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F1), encode = "${ControlCharacters.ESC}OP")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F2), encode = "${ControlCharacters.ESC}OQ")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F3), encode = "${ControlCharacters.ESC}OR")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F4), encode = "${ControlCharacters.ESC}OS")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F5), encode = "${ControlCharacters.ESC}[15~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F6), encode = "${ControlCharacters.ESC}[17~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F7), encode = "${ControlCharacters.ESC}[18~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F8), encode = "${ControlCharacters.ESC}[19~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F9), encode = "${ControlCharacters.ESC}[20~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F10), encode = "${ControlCharacters.ESC}[21~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F11), encode = "${ControlCharacters.ESC}[23~")
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_F12), encode = "${ControlCharacters.ESC}[24~")

        terminal.getTerminalModel().addDataListener(object : DataListener {
            override fun onChanged(key: DataKey<*>, data: Any) {
                this@KeyEncoderImpl.onChanged(key, data)
            }
        })

    }

    override fun encode(event: TerminalKeyEvent): String {
        val kittyFlags = terminal.getTerminalModel().getData(DataKey.KittyKeyboardFlags, 0)
        if ((kittyFlags and 1) != 0) {
            encodeKitty(event)?.let { return it }
        } else {
            val modifyOtherKeys = terminal.getTerminalModel().getData(DataKey.ModifyOtherKeys, 0)
            if (modifyOtherKeys >= 1) {
                encodeModifyOtherKeys(event, modifyOtherKeys)?.let { return it }
            }
        }

        if (mapping.containsKey(event)) {
            return mapping.getValue(event)
        }

        var bytes = (mapping[TerminalKeyEvent(event.keyCode, 0)] ?: return nothing).toByteArray()

        if (alwaysSendEsc(event.keyCode) && (event.modifiers and TerminalEvent.ALT_MASK) != 0) {
            bytes = insertCodeAt(bytes, makeCode(ControlCharacters.ESC.code), 0)
            return String(bytes)
        }

        if (alwaysSendEsc(event.keyCode) && (event.modifiers and TerminalEvent.META_MASK) != 0) {
            bytes = insertCodeAt(bytes, makeCode(ControlCharacters.ESC.code), 0)
            return String(bytes)
        }

        if (isCursorKey(event.keyCode) || isFunctionKey(event.keyCode)) {
            bytes = getCodeWithModifiers(bytes, event.modifiers)
            return String(bytes)
        }

        return String(bytes)
    }

    private fun effectiveModifiers(modifiers: Int): Int {
        return modifiers and (TerminalEvent.SHIFT_MASK or TerminalEvent.ALT_MASK or TerminalEvent.CTRL_MASK or TerminalEvent.META_MASK)
    }

    private fun resolveAsciiKeyCodePoint(event: TerminalKeyEvent, uppercaseLetters: Boolean): Int? {
        val kc = event.keyCode
        if (kc in KeyEvent.VK_A..KeyEvent.VK_Z) {
            val offset = kc - KeyEvent.VK_A
            return if (uppercaseLetters) 'A'.code + offset else 'a'.code + offset
        }
        if (kc in KeyEvent.VK_0..KeyEvent.VK_9) {
            return kc
        }
        val mapped = when (kc) {
            KeyEvent.VK_MINUS -> '-'.code
            KeyEvent.VK_EQUALS -> '='.code
            KeyEvent.VK_OPEN_BRACKET -> '['.code
            KeyEvent.VK_BACK_SLASH -> '\\'.code
            KeyEvent.VK_CLOSE_BRACKET -> ']'.code
            KeyEvent.VK_SEMICOLON -> ';'.code
            KeyEvent.VK_QUOTE -> '\''.code
            KeyEvent.VK_COMMA -> ','.code
            KeyEvent.VK_PERIOD -> '.'.code
            KeyEvent.VK_SLASH -> '/'.code
            KeyEvent.VK_BACK_QUOTE -> '`'.code
            KeyEvent.VK_SPACE -> ' '.code
            else -> -1
        }
        if (mapped >= 0) return mapped
        val ch = event.keyChar
        if (ch.code in 0x20..0x7E) {
            return if (uppercaseLetters) ch.code else Character.toLowerCase(ch).code
        }
        return null
    }

    private fun encodeKitty(event: TerminalKeyEvent): String? {
        if ((event.modifiers and TerminalEvent.ALT_GRAPH_MASK) != 0) {
            return null
        }
        val effMods = effectiveModifiers(event.modifiers)
        val modCode = modifiersToCode(effMods)

        when (event.keyCode) {
            KeyEvent.VK_ESCAPE -> {
                return if (modCode > 0) "${ControlCharacters.ESC}[27;${modCode}u" else "${ControlCharacters.ESC}[27u"
            }

            KeyEvent.VK_ENTER -> {
                if (modCode > 0) return "${ControlCharacters.ESC}[13;${modCode}u"
            }

            KeyEvent.VK_TAB -> {
                if (modCode > 0) return "${ControlCharacters.ESC}[9;${modCode}u"
            }

            KeyEvent.VK_BACK_SPACE -> {
                if (modCode > 0) return "${ControlCharacters.ESC}[127;${modCode}u"
            }

            KeyEvent.VK_SPACE -> {
                if ((effMods and (TerminalEvent.CTRL_MASK or TerminalEvent.ALT_MASK or TerminalEvent.META_MASK)) != 0) {
                    return "${ControlCharacters.ESC}[32;${modCode}u"
                }
            }

            else -> {
                if (isCursorKey(event.keyCode) || isFunctionKey(event.keyCode)) {
                    val base = mapping[TerminalKeyEvent(event.keyCode, 0)] ?: return null
                    return String(getCodeWithModifiers(base.toByteArray(), effMods))
                }
                if ((effMods and (TerminalEvent.CTRL_MASK or TerminalEvent.ALT_MASK or TerminalEvent.META_MASK)) != 0) {
                    val cp = resolveAsciiKeyCodePoint(event, uppercaseLetters = false) ?: return null
                    return "${ControlCharacters.ESC}[${cp};${modCode}u"
                }
            }
        }
        return null
    }

    private fun encodeModifyOtherKeys(event: TerminalKeyEvent, level: Int): String? {
        if ((event.modifiers and TerminalEvent.ALT_GRAPH_MASK) != 0) {
            return null
        }
        val effMods = effectiveModifiers(event.modifiers)
        val modCode = modifiersToCode(effMods)
        if (modCode == 0) return null

        return when (event.keyCode) {
            KeyEvent.VK_ENTER -> "${ControlCharacters.ESC}[27;${modCode};13~"
            KeyEvent.VK_TAB -> {
                if (effMods == TerminalEvent.SHIFT_MASK) "${ControlCharacters.ESC}[Z"
                else "${ControlCharacters.ESC}[27;${modCode};9~"
            }

            KeyEvent.VK_BACK_SPACE -> "${ControlCharacters.ESC}[27;${modCode};127~"
            KeyEvent.VK_ESCAPE -> "${ControlCharacters.ESC}[27;${modCode};27~"
            KeyEvent.VK_SPACE -> {
                val hasNonShift = (effMods and TerminalEvent.SHIFT_MASK.inv()) != 0
                if (hasNonShift || level >= 2) "${ControlCharacters.ESC}[27;${modCode};32~" else null
            }

            else -> {
                if (isCursorKey(event.keyCode) || isFunctionKey(event.keyCode)) return null
                val hasCtrlOrAltOrMeta =
                    (effMods and (TerminalEvent.CTRL_MASK or TerminalEvent.ALT_MASK or TerminalEvent.META_MASK)) != 0
                if (!hasCtrlOrAltOrMeta) return null
                val shift = (effMods and TerminalEvent.SHIFT_MASK) != 0
                val cp = resolveAsciiKeyCodePoint(event, uppercaseLetters = shift) ?: return null
                if (level >= 2) {
                    return "${ControlCharacters.ESC}[27;${modCode};${cp}~"
                }
                // level 1 仅编码传统 C0/ESC 无法唯一区分的组合（如带 Shift 或非字母 Ctrl 键）
                val ctrlOnly = effMods == TerminalEvent.CTRL_MASK
                val altOnly = effMods == TerminalEvent.ALT_MASK
                if (altOnly) return null
                if (ctrlOnly) {
                    val kc = event.keyCode
                    val hasLegacyCtrl = kc in KeyEvent.VK_A..KeyEvent.VK_Z ||
                        kc == KeyEvent.VK_OPEN_BRACKET ||
                        kc == KeyEvent.VK_BACK_SLASH ||
                        kc == KeyEvent.VK_CLOSE_BRACKET ||
                        kc == KeyEvent.VK_MINUS ||
                        kc == KeyEvent.VK_6
                    if (hasLegacyCtrl) return null
                }
                "${ControlCharacters.ESC}[27;${modCode};${cp}~"
            }
        }
    }

    private fun makeCode(vararg bytesAsInt: Int): ByteArray {
        val bytes = ByteArray(bytesAsInt.size)
        for ((i, byteAsInt) in bytesAsInt.withIndex()) {
            bytes[i] = byteAsInt.toByte()
        }
        return bytes
    }

    private fun alwaysSendEsc(key: Int): Boolean {
        return key == KeyEvent.VK_BACK_SPACE || key == KeyEvent.VK_ENTER
    }

    override fun getTerminal(): Terminal {
        return terminal
    }

    internal fun putCode(event: TerminalKeyEvent, encode: String) {
        mapping[event] = encode
    }


    /**
     * Refer to section PC-Style Function Keys in http://invisible-island.net/xterm/ctlseqs/ctlseqs.html
     */
    private fun getCodeWithModifiers(bytes: ByteArray, modifiers: Int): ByteArray {
        val code = modifiersToCode(modifiers)

        if (code > 0 && bytes.size > 2) {
            // SS3 needs to become CSI.
            if (bytes[0].toInt() == ControlCharacters.ESC.code && bytes[1] == 'O'.code.toByte()) {
                bytes[1] = '['.code.toByte()
            }
            // If the control sequence has no parameters, it needs a default parameter.
            // Either way it also needs a semicolon separator.
            val prefix = if (bytes.size == 3) "1;" else ";"
            return insertCodeAt(
                bytes,
                (prefix + code).toByteArray(),
                bytes.size - 1
            )
        }

        return bytes
    }

    private fun insertCodeAt(bytes: ByteArray, code: ByteArray, at: Int): ByteArray {
        val res = ByteArray(bytes.size + code.size)
        System.arraycopy(bytes, 0, res, 0, bytes.size)
        System.arraycopy(bytes, at, res, at + code.size, bytes.size - at)
        System.arraycopy(code, 0, res, at, code.size)
        return res
    }

    /**
     *
     * Code     Modifiers
     * ------+--------------------------
     * 2     | Shift
     * 3     | Alt
     * 4     | Shift + Alt
     * 5     | Control
     * 6     | Shift + Control
     * 7     | Alt + Control
     * 8     | Shift + Alt + Control
     * 9     | Meta
     * 10    | Meta + Shift
     * 11    | Meta + Alt
     * 12    | Meta + Alt + Shift
     * 13    | Meta + Ctrl
     * 14    | Meta + Ctrl + Shift
     * 15    | Meta + Ctrl + Alt
     * 16    | Meta + Ctrl + Alt + Shift
     * ------+--------------------------
     * @param modifiers
     * @return
     */
    private fun modifiersToCode(modifiers: Int): Int {
        var code = 0
        if ((modifiers and TerminalEvent.SHIFT_MASK) != 0) {
            code = code or 1
        }
        if ((modifiers and TerminalEvent.ALT_MASK) != 0) {
            code = code or 2
        }
        if ((modifiers and TerminalEvent.CTRL_MASK) != 0) {
            code = code or 4
        }
        if ((modifiers and TerminalEvent.META_MASK) != 0) {
            code = code or 8
        }
        return if (code != 0) code + 1 else 0
    }

    private fun isCursorKey(key: Int): Boolean {
        return key == KeyEvent.VK_DOWN || key == KeyEvent.VK_UP
                || key == KeyEvent.VK_LEFT || key == KeyEvent.VK_RIGHT
                || key == KeyEvent.VK_HOME || key == KeyEvent.VK_END
    }

    private fun isFunctionKey(key: Int): Boolean {
        return key >= KeyEvent.VK_F1 && key <= KeyEvent.VK_F12
                || key == KeyEvent.VK_INSERT || key == KeyEvent.VK_DELETE
                || key == KeyEvent.VK_PAGE_UP || key == KeyEvent.VK_PAGE_DOWN
    }

    private fun arrowKeysApplicationSequences() {
        // Up
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_UP), encode = "${ControlCharacters.ESC}OA")
        // Down
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_DOWN), encode = "${ControlCharacters.ESC}OB")
        // Left
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_LEFT), encode = "${ControlCharacters.ESC}OD")
        // Right
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_RIGHT), encode = "${ControlCharacters.ESC}OC")
    }

    private fun arrowKeysAnsiCursorSequences() {
        // Up
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_UP), encode = "${ControlCharacters.ESC}[A")
        // Down
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_DOWN), encode = "${ControlCharacters.ESC}[B")
        // Left
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_LEFT), encode = "${ControlCharacters.ESC}[D")
        // Right
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_RIGHT), encode = "${ControlCharacters.ESC}[C")
    }

    /**
     * Alt + Left/Right
     */
    private fun configureLeftRight() {
        if (SystemInfo.isMacOS) {
            putCode(
                TerminalKeyEvent(keyCode = KeyEvent.VK_LEFT, TerminalEvent.ALT_MASK),
                encode = "${ControlCharacters.ESC}b"
            )
            putCode(
                TerminalKeyEvent(keyCode = KeyEvent.VK_RIGHT, TerminalEvent.ALT_MASK),
                encode = "${ControlCharacters.ESC}f"
            )
        } else {
            // ^[[1;5D
            putCode(
                TerminalKeyEvent(keyCode = KeyEvent.VK_LEFT, TerminalEvent.CTRL_MASK),
                "${ControlCharacters.ESC}[1;5D"
            )
            // ^[[1;5C
            putCode(
                TerminalKeyEvent(keyCode = KeyEvent.VK_RIGHT, TerminalEvent.CTRL_MASK),
                "${ControlCharacters.ESC}[1;5C"
            )
            // ^[[1;3D
            putCode(
                TerminalKeyEvent(keyCode = KeyEvent.VK_LEFT, TerminalEvent.ALT_MASK),
                "${ControlCharacters.ESC}[1;3D"
            )
            // ^[[1;3C
            putCode(
                TerminalKeyEvent(keyCode = KeyEvent.VK_RIGHT, TerminalEvent.ALT_MASK),
                "${ControlCharacters.ESC}[1;3C"
            )
        }
    }


    private fun keypadApplicationSequences() {
        // Up
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_UP), encode = "${ControlCharacters.ESC}OA")
        // Down
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_DOWN), encode = "${ControlCharacters.ESC}OB")
        // Left
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_LEFT), encode = "${ControlCharacters.ESC}OD")
        // Right
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_RIGHT), encode = "${ControlCharacters.ESC}OC")
        // Home
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_HOME), encode = "${ControlCharacters.ESC}OH")
        // End
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_END), encode = "${ControlCharacters.ESC}OF")
    }

    private fun keypadAnsiSequences() {
        // Up
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_UP), encode = "${ControlCharacters.ESC}[A")
        // Down
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_DOWN), encode = "${ControlCharacters.ESC}[B")
        // Left
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_LEFT), encode = "${ControlCharacters.ESC}[D")
        // Right
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_KP_RIGHT), encode = "${ControlCharacters.ESC}[C")
        // Home
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_HOME), encode = "${ControlCharacters.ESC}[H")
        // End
        putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_END), encode = "${ControlCharacters.ESC}[F")
    }

    override fun onChanged(key: DataKey<*>, data: Any) {
        if (key == DataKey.ApplicationCursorKeys) {
            if (data as Boolean) {
                arrowKeysApplicationSequences()
            } else {
                arrowKeysAnsiCursorSequences()
            }
        } else if (key == DataKey.AlternateKeypad) {
            if (data as Boolean) {
                keypadApplicationSequences()
            } else {
                keypadAnsiSequences()
            }
        } else if (key == DataKey.AutoNewline) {
            if (data as Boolean) {
                putCode(TerminalKeyEvent(keyCode = 10), encode = "\r\n")
            } else {
                putCode(TerminalKeyEvent(keyCode = 10), encode = "\r")
            }
        }
    }


}
