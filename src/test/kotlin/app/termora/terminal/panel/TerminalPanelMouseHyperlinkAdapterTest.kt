package app.termora.terminal.panel

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@DisplayName("终端 / OSC 8 超链接打开白名单")
class TerminalPanelMouseHyperlinkAdapterTest {

    @Test
    @DisplayName("放行 http、https 与 mailto 链接")
    fun testAllowsWebAndMailtoSchemes() {
        assertEquals("https://github.com/x", TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("https://github.com/x")?.toString())
        assertEquals("http://example.com", TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("http://example.com")?.toString())
        assertEquals("HTTPS://example.com", TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("HTTPS://example.com")?.toString())
        assertEquals("mailto:a@example.com", TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("mailto:a@example.com")?.toString())
        // java.net.URI 对下划线主机名与 IDN 域名返回 host == null，仍应放行
        assertEquals("http://my_service:8080/", TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("http://my_service:8080/")?.toString())
        assertEquals("https://例え.jp/", TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("https://例え.jp/")?.toString())
    }

    @Test
    @DisplayName("拒绝 file、UNC、脚本类及无主机链接")
    fun testRejectsLocalAndDangerousSchemes() {
        listOf(
            "file://attacker.example/share/x.lnk",
            "file:///Applications/Calculator.app",
            "FILE:///C:/Windows/System32/calc.exe",
            "javascript:alert(1)",
            "smb://attacker/share",
            "ms-msdt:/id",
            "http:///no-host",
            "https:relative",
            "not a uri",
            "",
        ).forEach { assertNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri(it), it) }
    }
}
