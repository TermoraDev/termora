package app.termora.terminal

import com.formdev.flatlaf.util.SystemInfo
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.Charset

/** 广播共用原文和发起端的编码设置，每次发送独立维护编码器状态。 */
internal class TerminalPaste(
    private val text: String,
    val charset: Charset,
    val bracketed: Boolean,
    private val windows: Boolean = SystemInfo.isWindows,
) {
    companion object {
        /** 达到该字符数的粘贴改为后台分块发送，期间锁定该标签页的用户输入（仅响应 Ctrl+C） */
        const val STREAM_THRESHOLD = 64 * 1024

        /**
         * Bracketed paste 模式下剔除除 TAB/CR/LF 以外的 C0、ESC 与 C1 控制字符（同 xterm allowPasteControls=false）。
         * 剪贴板内容常来自网页，内嵌的 `ESC[201~` 会提前结束粘贴模式，之后的内容会被 shell 当作键入的命令执行。
         */
        internal fun isFilteredControl(c: Char): Boolean {
            if (c == '\t' || c == '\r' || c == '\n') return false
            return c < ' ' || c in '\u0080'..'\u009f'
        }

        internal fun bracketEnd(charset: Charset): ByteArray = "${ControlCharacters.ESC}[201~".toByteArray(charset)
    }

    fun toByteArray(): ByteArray = ByteArrayOutputStream().also { writeTo(it) }.toByteArray()

    fun writeTo(output: OutputStream) {
        val writer = output.writer(charset)
        if (bracketed) writer.write("${ControlCharacters.ESC}[200~")
        val chars = CharArray(8192)
        var size = 0
        for (i in text.indices) {
            val c = text[i]
            if (bracketed && isFilteredControl(c)) continue
            if (!windows && c == '\n' && i > 0 && text[i - 1] == '\r') continue
            chars[size++] = if (c == '\n') '\r' else c
            if (size == chars.size) {
                writer.write(chars, 0, size)
                size = 0
            }
        }
        if (size > 0) writer.write(chars, 0, size)
        if (bracketed) writer.write("${ControlCharacters.ESC}[201~")
        writer.close()
    }
}

internal fun PtyConnector.submitPaste(paste: TerminalPaste) {
    if (this is PtyConnectorDelegate) writePaste(paste) else write(paste.toByteArray())
}
