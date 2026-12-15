package app.termora.macro

import app.termora.Actions
import app.termora.terminal.panel.TerminalWriter
import org.jdesktop.swingx.action.ActionManager
import java.io.ByteArrayOutputStream

/**
 * 宏录制缓冲区（所有标签页共用）。只在终端写入层按来源录制用户输入（键盘、粘贴、代码片段与命令历史），
 * 不录制终端协议应答，也不录制连接层自动发送的内容（SFTP 密码、登录脚本、启动命令），避免把密码等明文存进宏。
 */
object MacroRecorder {
    private val entries = ArrayDeque<(ByteArrayOutputStream) -> Unit>()

    val isRecording: Boolean get() = ActionManager.getInstance().isSelected(Actions.MACRO)

    internal fun record(request: TerminalWriter.WriteRequest) {
        if (request.reply || !isRecording) return
        val paste = request.paste
        if (paste != null) {
            // 录制时保留已接收的原文，停止录制生成宏时再编码
            synchronized(entries) { entries.add(paste::writeTo) }
        } else {
            record(request.buffer)
        }
    }

    fun record(bytes: ByteArray) {
        if (!isRecording) return
        val copy = bytes.copyOf()
        synchronized(entries) { entries.add { it.write(copy) } }
    }

    fun takeRecording(): ByteArray {
        val recording = synchronized(entries) { entries.toList().also { entries.clear() } }
        val output = ByteArrayOutputStream()
        recording.forEach { it(output) }
        return output.toByteArray()
    }
}
