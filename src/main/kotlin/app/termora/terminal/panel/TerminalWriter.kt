package app.termora.terminal.panel

import app.termora.terminal.TerminalPaste
import java.nio.ByteBuffer
import java.nio.charset.Charset
import javax.swing.JComponent

interface TerminalWriter {

    /**
     * 挂载
     */
    fun onMounted(c: JComponent)

    /**
     * 将数据写入
     */
    fun write(request: WriteRequest)

    /**
     * 重置大小
     */
    fun resize(rows: Int, cols: Int)

    /**
     * 字符集
     */
    fun getCharset(): Charset = Charsets.UTF_8

    /** 写入请求的来源，决定是否广播、是否录制宏，以及大段粘贴期间是否放行 */
    enum class InputSource {
        /** 键盘输入（含输入法提交） */
        KEYBOARD,

        /** 用户粘贴 */
        PASTE,

        /** 用户发起的其他输入：代码片段、命令历史等 */
        COMMAND,

        /**
         * 终端协议应答（DA/DSR/OSC/DCS 查询应答、焦点报告、鼠标报告等），
         * 只对发起该模式/查询的这一个 PTY 有意义：不广播、不录制宏、粘贴期间照常放行。
         */
        REPLY,
    }

    class WriteRequest private constructor(
        private val bytes: ByteArray?,
        val source: InputSource,
        internal val paste: TerminalPaste? = null,
        /** 中断键（Ctrl+C）：大段粘贴进行中时先中止粘贴，再按顺序发送该按键 */
        val interrupt: Boolean = false,
    ) {
        val buffer: ByteArray get() = bytes ?: checkNotNull(paste).toByteArray()
        val keyboardInput: Boolean get() = source == InputSource.KEYBOARD
        val reply: Boolean get() = source == InputSource.REPLY

        companion object {
            internal fun fromPaste(text: String, charset: Charset, bracketed: Boolean): WriteRequest {
                val paste = TerminalPaste(text, charset, bracketed)
                return if (text.length >= TerminalPaste.STREAM_THRESHOLD) WriteRequest(null, InputSource.PASTE, paste)
                else WriteRequest(paste.toByteArray(), InputSource.PASTE)
            }

            /** 终端协议应答，仅写入当前 PTY，不参与广播 */
            fun fromReply(bytes: ByteArray): WriteRequest {
                return WriteRequest(bytes, InputSource.REPLY)
            }

            fun fromKeyboard(bytes: ByteArray, interrupt: Boolean = false): WriteRequest {
                return WriteRequest(bytes, InputSource.KEYBOARD, interrupt = interrupt)
            }

            fun fromBytes(bytes: ByteArray): WriteRequest {
                return WriteRequest(bytes, InputSource.COMMAND)
            }

            fun fromBytes(buffer: ByteArray, offset: Int, len: Int): WriteRequest {
                return WriteRequest(buffer.copyOfRange(offset, offset + len), InputSource.COMMAND)
            }

            fun fromInt(buffer: Int): WriteRequest {
                return fromBytes(ByteBuffer.allocate(Integer.BYTES).putInt(buffer).flip().array())
            }

        }
    }
}
