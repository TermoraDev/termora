package app.termora.terminal.panel

import app.termora.Application
import app.termora.terminal.ClickableHighlighter
import app.termora.terminal.Position
import app.termora.terminal.Terminal
import com.formdev.flatlaf.util.SystemInfo
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.URI
import javax.swing.SwingUtilities

/**
 * 超链接点击时
 */
class TerminalPanelMouseHyperlinkAdapter(
    private val terminalPanel: TerminalPanel,
    private val terminalDisplay: TerminalDisplay,
    private val terminal: Terminal,
) : MouseAdapter() {

    companion object {
        private val OPENABLE_SCHEMES = setOf("http", "https", "mailto")

        /**
         * OSC 8 链接目标完全由远端输出控制且可与显示文本不一致，仅放行 http/https/mailto；
         * 禁止 file: 等本地/UNC 目标，避免点击伪装链接打开远程 SMB 路径（泄露 NTLM 哈希）或启动本地程序。
         */
        internal fun parseOpenableOsc8Uri(uri: String): URI? {
            val parsed = runCatching { URI(uri) }.getOrNull() ?: return null
            val scheme = parsed.scheme?.lowercase() ?: return null
            if (scheme !in OPENABLE_SCHEMES) return null
            // 用 rawAuthority 而非 host：含下划线的主机名（docker-compose 服务名）与 IDN 域名在 java.net.URI 中 host 为 null
            if (scheme != "mailto" && parsed.rawAuthority.isNullOrBlank()) return null
            return parsed
        }
    }

    private fun getOsc8Uri(position: Position): String? {
        if (position.x <= 0 || position.y <= 0) return null
        val document = terminal.getDocument()
        if (position.y > document.getLineCount()) return null
        val line = document.getLine(position.y)
        val idx = position.x - 1
        if (idx >= line.size()) return null
        val uri = line.hyperlinkAt(idx)
        return if (uri.isNullOrEmpty()) null else uri
    }

    override fun mouseClicked(e: MouseEvent) {
        if (SwingUtilities.isLeftMouseButton(e).not()) {
            return
        }

        if (SystemInfo.isMacOS) {
            if (e.isMetaDown.not())
                return
        } else if (e.isControlDown.not()) {
            return
        }

        val position = terminalPanel.pointToPosition(e.point)
        val osc8 = getOsc8Uri(position)
        if (osc8 != null) {
            parseOpenableOsc8Uri(osc8)?.let { Application.browse(it) }
            return
        }

        for (highlighter in terminal.getMarkupModel().getHighlighters(position)) {
            if (highlighter is ClickableHighlighter) {
                highlighter.onClicked(position)
            }
        }
    }

    override fun mouseMoved(e: MouseEvent) {
        val position = terminalPanel.pointToPosition(e.point)
        var cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
        val osc8 = getOsc8Uri(position)
        if (osc8 != null) {
            // 与 mouseClicked 一致：OSC 8 单元格只在链接可打开时显示手形，被拒绝的链接不提示可点击
            if (parseOpenableOsc8Uri(osc8) != null) {
                cursor = if (SystemInfo.isMacOS) Cursor.getDefaultCursor()
                else Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }
        } else {
            for (highlighter in terminal.getMarkupModel().getHighlighters(position)) {
                if (highlighter is ClickableHighlighter) {
                    cursor = if (SystemInfo.isMacOS) Cursor.getDefaultCursor()
                    else Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    break
                }
            }
        }
        terminalDisplay.cursor = cursor
    }


}
