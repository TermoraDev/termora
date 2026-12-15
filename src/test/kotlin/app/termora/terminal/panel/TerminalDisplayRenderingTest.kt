package app.termora.terminal.panel

import app.termora.Disposer
import app.termora.highlight.KeywordHighlight
import app.termora.highlight.KeywordHighlightPaintListener
import com.formdev.flatlaf.FlatLightLaf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.awt.Color
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import app.termora.terminal.Terminal
import app.termora.terminal.VisualTerminal
import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.CharBuffer
import app.termora.terminal.TextStyle
import app.termora.terminal.CursorStyle

@EnabledIf("desktopAvailable")
class TerminalDisplayRenderingTest {

    companion object {
        @JvmStatic
        fun desktopAvailable(): Boolean = !GraphicsEnvironment.isHeadless()

        @JvmStatic
        @BeforeAll
        fun setupIsolation() {
            if (System.getProperty("termora.base-data-dir").isNullOrBlank()) {
                System.setProperty(
                    "termora.base-data-dir",
                    Files.createTempDirectory("termora-render-test-").toString()
                )
            }
            SwingUtilities.invokeAndWait {
                if (UIManager.getLookAndFeel() !is FlatLightLaf) {
                    FlatLightLaf.setup()
                }
                if (UIManager.getColor("textInactiveText") == null) {
                    UIManager.put("textInactiveText", Color.GRAY)
                }
            }
        }
    }

    private class TestFontConfig(
        override var font: String = "Monospaced",
        override var fallbackFont: String = "",
        override var fontSize: Int = 14,
    ) : TerminalFontConfig

    private object NoOpWriter : TerminalWriter {
        override fun onMounted(c: JComponent) {}
        override fun write(request: TerminalWriter.WriteRequest) {}
        override fun resize(rows: Int, cols: Int) {}
    }

    private fun runOnEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) {
            block()
        } else {
            SwingUtilities.invokeAndWait(block)
        }
    }

    private fun newTestDisplay(
        terminal: Terminal,
        fontConfig: TestFontConfig = TestFontConfig(),
        cursorBlinkEnabled: () -> Boolean = { false },
        hyperlinkEnabled: (() -> Boolean)? = null,
        keywordListener: KeywordHighlightPaintListener? = null,
    ): Triple<TerminalPanel, TerminalDisplay, TerminalBlink> {
        val panel = TerminalPanel(null, terminal, NoOpWriter, fitTerminalToPanel = false)
        if (hyperlinkEnabled != null) {
            panel.addTerminalPaintListener(TerminalHyperlinkPaintListener.createForTest(hyperlinkEnabled))
        }
        if (keywordListener != null) {
            panel.addTerminalPaintListener(keywordListener)
        }
        val blink = TerminalBlink.createForTest(terminal, cursorBlinkEnabled)
        val display = TerminalDisplay.createForTest(panel, terminal, blink, fontConfig)
        display.setSize(1000, 700)
        return Triple(panel, display, blink)
    }

    private fun renderToImage(
        display: TerminalDisplay,
        width: Int = 1000,
        height: Int = 700,
        clip: Rectangle? = null,
    ): BufferedImage {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            if (clip != null) {
                g.clip = clip
            }
            display.renderOffscreen(g, width, height)
        } finally {
            g.dispose()
        }
        return img
    }

    private fun assertImagesEqual(expected: BufferedImage, actual: BufferedImage, label: String) {
        assertEquals(expected.width, actual.width, "$label width mismatch")
        assertEquals(expected.height, actual.height, "$label height mismatch")
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                val e = expected.getRGB(x, y)
                val a = actual.getRGB(x, y)
                if (e != a) {
                    throw AssertionError(
                        "$label pixel mismatch at ($x, $y): expected=0x${e.toUInt().toString(16)} " +
                            "actual=0x${a.toUInt().toString(16)}"
                    )
                }
            }
        }
    }

    private fun buildRichTerminal(): VisualTerminal {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(28, 90)
        terminal.write(
            buildString {
                append("Plain ASCII line: 0123456789 !@#$%^&*()_+ []{}|;':\",./<>?\r\n")
                append("\u001b[31mRed \u001b[1mBoldRed \u001b[3mBoldItalicRed \u001b[0m\u001b[3mItalic\u001b[0m\r\n")
                append("\u001b[4mUnderline\u001b[24m \u001b[21mDoubly\u001b[0m \u001b[9mStrike\u001b[29m \u001b[2mDimText\u001b[0m\r\n")
                append("\u001b[7mInverseBlock\u001b[27m \u001b[38;5;208;48;5;236m256Color\u001b[0m ")
                append("\u001b[38;2;30;210;150;48;2;25;35;60mTrueColor\u001b[0m\r\n")
                append("\u001b[44mErased bg tail\u001b[K\u001b[0m\r\n")
                append("CJK中文测试：你好世界 12345 ABC\r\n")
                append("Emoji & combining: ⌚️哈哈😂123🀄️ cafe\u0301 na\u00efve\r\n")
                append("Box: ┌──────┬──────┐ │ A │ B │ └──────┴──────┘\r\n")
                append("ERROR happened at http://example.com:8080/api/v1?x=1&y=2 WARN-42 tail\r\n")
                append("Long wrapped URL: https://github.com/TermoraDev/termora/issues/1471/very/long/path/segment/end")
            }
        )
        return terminal
    }

    @Test
    @DisplayName("纯 ASCII 合批渲染在多种字体与模式下与单格渲染像素一致")
    fun testAsciiBatchedRenderingMatchesSingleCell() {
        runOnEdt {
            TerminalBlink.setGlobalBlinkForTest(true)
            val highlights = listOf(
                KeywordHighlight(
                    keyword = "ERROR",
                    textColor = 0xFFFFFF,
                    backgroundColor = 0xAA0000,
                    bold = true,
                    underline = true,
                ),
                KeywordHighlight(
                    keyword = "WARN-\\d+",
                    regex = true,
                    textColor = 0x111111,
                    backgroundColor = 0xFFCC00,
                    italic = true,
                ),
            )

            for (fontName in listOf("Monospaced", "JetBrains Mono", "Dialog")) {
                val terminal = buildRichTerminal()
                val kwListener = KeywordHighlightPaintListener.createForTest { highlights }
                val (panel, display, blink) = newTestDisplay(
                    terminal = terminal,
                    fontConfig = TestFontConfig(font = fontName, fontSize = 14),
                    hyperlinkEnabled = { true },
                    keywordListener = kwListener,
                )

                try {
                    for (cursorStyle in CursorStyle.entries) {
                        for (focused in listOf(true, false)) {
                            for (reverseVideo in listOf(false, true)) {
                                terminal.getTerminalModel().setData(DataKey.CursorStyle, cursorStyle)
                                terminal.getTerminalModel().setData(TerminalPanel.Focused, focused)
                                terminal.getTerminalModel().setData(DataKey.ReverseVideo, reverseVideo)
                                terminal.getCursorModel().move(2, 12)

                                // 普通选区
                                terminal.getSelectionModel().setBlockSelection(false)
                                terminal.getSelectionModel().setSelection(Position(1, 5), Position(3, 12))

                                display.disableAsciiRunBatching = true
                                val singleCellImg = renderToImage(display)
                                display.disableAsciiRunBatching = false
                                val batchedImg = renderToImage(display)
                                assertImagesEqual(
                                    singleCellImg,
                                    batchedImg,
                                    "$fontName-$cursorStyle-focused=$focused-rev=$reverseVideo-normalSel"
                                )

                                // 块选区 + 行尾光标
                                terminal.getSelectionModel().setBlockSelection(true)
                                terminal.getSelectionModel().setSelection(Position(4, 3), Position(6, 15))
                                terminal.getCursorModel().move(5, 30)

                                display.disableAsciiRunBatching = true
                                val singleBlockImg = renderToImage(display)
                                display.disableAsciiRunBatching = false
                                val batchedBlockImg = renderToImage(display)
                                assertImagesEqual(
                                    singleBlockImg,
                                    batchedBlockImg,
                                    "$fontName-$cursorStyle-focused=$focused-rev=$reverseVideo-blockSel"
                                )
                            }
                        }
                    }

                    // IME 输入中行测试
                    terminal.getSelectionModel().clearSelection()
                    terminal.getTerminalModel().setData(DataKey.ReverseVideo, false)
                    terminal.getTerminalModel().setData(TerminalPanel.Focused, true)
                    terminal.getCursorModel().move(1, 7)
                    display.inputMethodData = TerminalInputMethodData.Default.copy(
                        chars = CharBuffer("中文abc", TextStyle.Default.underline(true)),
                        offset = 4,
                    )
                    display.disableAsciiRunBatching = true
                    val imeSingle = renderToImage(display)
                    display.disableAsciiRunBatching = false
                    val imeBatched = renderToImage(display)
                    assertImagesEqual(imeSingle, imeBatched, "$fontName-ime")
                } finally {
                    Disposer.dispose(blink)
                    Disposer.dispose(panel)
                    Disposer.dispose(kwListener)
                }
            }
        }
    }

    @Test
    @DisplayName("局部裁剪区重绘在裁剪区域内与整帧渲染像素一致")
    fun testPartialClipRepaintMatchesFullFrame() {
        runOnEdt {
            TerminalBlink.setGlobalBlinkForTest(true)
            val terminal = buildRichTerminal()
            terminal.getTerminalModel().setData(TerminalPanel.Focused, true)
            terminal.getCursorModel().move(4, 10)
            val (panel, display, blink) = newTestDisplay(terminal)
            try {
                val full = renderToImage(display, 1000, 700)
                val clip = Rectangle(25, 33, 380, 115)
                val partial = renderToImage(display, 1000, 700, clip = clip)
                for (y in clip.y until clip.y + clip.height) {
                    for (x in clip.x until clip.x + clip.width) {
                        assertEquals(
                            full.getRGB(x, y),
                            partial.getRGB(x, y),
                            "clip pixel mismatch at ($x, $y)"
                        )
                    }
                }
            } finally {
                Disposer.dispose(blink)
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    @DisplayName("闪烁隐藏单元格正常推进横坐标不导致后续文本偏移")
    fun testHiddenBlinkCellPreservesFollowingXPosition() {
        runOnEdt {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(10, 40)
            terminal.getTerminalModel().setData(DataKey.ShowCursor, false)
            terminal.write("LEFT\u001b[5mBLINK\u001b[25mRIGHT")
            val (panel, display, blink) = newTestDisplay(terminal)
            try {
                TerminalBlink.setGlobalBlinkForTest(true)
                val shown = renderToImage(display, 600, 200)
                TerminalBlink.setGlobalBlinkForTest(false)
                val hidden = renderToImage(display, 600, 200)

                val cw = display.getAverageCharWidth()
                val lh = display.getLineHeight()

                // LEFT (cols 0..3) and RIGHT (cols 9..13) must remain pixel-identical
                for (y in 0 until lh) {
                    for (x in 0 until 4 * cw) {
                        assertEquals(shown.getRGB(x, y), hidden.getRGB(x, y), "LEFT shifted at ($x,$y)")
                    }
                    for (x in 9 * cw until 14 * cw) {
                        assertEquals(shown.getRGB(x, y), hidden.getRGB(x, y), "RIGHT shifted at ($x,$y)")
                    }
                }

                // BLINK region (cols 4..8) must differ when blink flips
                var diffCount = 0
                for (y in 0 until lh) {
                    for (x in 4 * cw until 9 * cw) {
                        if (shown.getRGB(x, y) != hidden.getRGB(x, y)) {
                            diffCount++
                        }
                    }
                }
                assertTrue(diffCount > 0, "Expected BLINK cells to change visibility")
            } finally {
                TerminalBlink.setGlobalBlinkForTest(true)
                Disposer.dispose(blink)
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    @DisplayName("超链接与关键词高亮缓存按行版本复用并在变更时失效")
    fun testHyperlinkAndKeywordHighlightCacheReuseAndInvalidation() {
        runOnEdt {
            var hyperlinkEnabled = true
            var dynamicRules = listOf(
                KeywordHighlight(keyword = "ERR", textColor = 0xFF0000, bold = true)
            )
            val hyperlinkListener = TerminalHyperlinkPaintListener.createForTest { hyperlinkEnabled }
            val keywordListener = KeywordHighlightPaintListener.createForTest { dynamicRules }

            val t1 = VisualTerminal()
            t1.getTerminalModel().resize(10, 80)
            t1.write("ERR https://termora.app/docs")

            val t2 = VisualTerminal()
            t2.getTerminalModel().resize(10, 80)
            t2.write("ERR http://other.local/path")

            val (p1, d1, b1) = newTestDisplay(t1)
            p1.addTerminalPaintListener(hyperlinkListener)
            p1.addTerminalPaintListener(keywordListener)

            val (p2, d2, b2) = newTestDisplay(t2)
            p2.addTerminalPaintListener(hyperlinkListener)
            p2.addTerminalPaintListener(keywordListener)

            try {
                // 首帧渲染会按屏幕行数初始化空行，随后再渲染应稳定命中缓存
                renderToImage(d1, 800, 300)
                renderToImage(d1, 800, 300)
                renderToImage(d2, 800, 300)
                renderToImage(d2, 800, 300)

                val h1First = t1.getMarkupModel().getHighlighters(Position(1, 6)).first()
                val k1First = t1.getMarkupModel().getHighlighters(Position(1, 2)).first()
                val h2First = t2.getMarkupModel().getHighlighters(Position(1, 6)).first()

                // 再次渲染内容未变，必须命中缓存（同一实例未被销毁重建）
                renderToImage(d1, 800, 300)
                renderToImage(d2, 800, 300)
                assertSame(h1First, t1.getMarkupModel().getHighlighters(Position(1, 6)).first())
                assertSame(k1First, t1.getMarkupModel().getHighlighters(Position(1, 2)).first())
                assertSame(h2First, t2.getMarkupModel().getHighlighters(Position(1, 6)).first())

                // eraseInDisplay(3) 清空回滚与 MarkupModel 后，下次绘制必须重建高亮
                t1.getDocument().eraseInDisplay(2)
                t1.getDocument().eraseInDisplay(3)
                t1.getCursorModel().move(1, 1)
                t1.write("ERR https://termora.app/new")
                renderToImage(d1, 800, 300)
                renderToImage(d1, 800, 300)
                val h1Rebuilt = t1.getMarkupModel().getHighlighters(Position(1, 6)).first()
                assertNotEquals(h1First, h1Rebuilt)

                // 切入全屏缓冲区，关键词高亮应清理；退出恢复
                t1.getTerminalModel().setData(DataKey.AlternateScreenBuffer, true)
                renderToImage(d1, 800, 300)
                assertTrue(t1.getMarkupModel().getHighlighters(Position(1, 2)).isEmpty())
                t1.getTerminalModel().setData(DataKey.AlternateScreenBuffer, false)
                renderToImage(d1, 800, 300)
                assertFalse(t1.getMarkupModel().getHighlighters(Position(1, 2)).isEmpty())

                // 规则变化后刷新应识别新规则
                dynamicRules = listOf(KeywordHighlight(keyword = "new", textColor = 0x00FF00))
                keywordListener.reload()
                renderToImage(d1, 800, 300)
                assertTrue(t1.getMarkupModel().getHighlighters(Position(1, 2)).isEmpty())
                assertFalse(t1.getMarkupModel().getHighlighters(Position(1, 26)).isEmpty())

                // 关闭超链接开关，应清除超链接高亮
                hyperlinkEnabled = false
                renderToImage(d1, 800, 300)
                assertTrue(t1.getMarkupModel().getHighlighters(Position(1, 6)).isEmpty())
            } finally {
                Disposer.dispose(b1)
                Disposer.dispose(p1)
                Disposer.dispose(b2)
                Disposer.dispose(p2)
                Disposer.dispose(keywordListener)
            }
        }
    }

    @Test
    @DisplayName("字体缓存返回一致字体并在配置变更后刷新")
    fun testFontCacheConsistencyAndConfigChangeUpdate() {
        runOnEdt {
            val terminal = VisualTerminal()
            val cfg = TestFontConfig(font = "Monospaced", fallbackFont = "", fontSize = 14)
            val (panel, display, blink) = newTestDisplay(terminal, cfg)
            try {
                val f1 = display.getDisplayFont("A", TextStyle.Default)
                val f2 = display.getDisplayFont("A", TextStyle.Default)
                assertSame(f1, f2)

                val b1 = display.getDisplayFont("B", TextStyle.Default.bold(true))
                assertTrue(b1.isBold)

                val cjk1 = display.getDisplayFont("中", TextStyle.Default)
                val cjk2 = display.getDisplayFont("中", TextStyle.Default)
                assertSame(cjk1, cjk2)

                val emoji1 = display.getDisplayFont("😂", TextStyle.Default)
                val emoji2 = display.getDisplayFont("😂", TextStyle.Default)
                assertSame(emoji1, emoji2)

                cfg.fontSize = 18
                assertEquals(18, display.getDisplayFont("A", TextStyle.Default).let {
                    display.getAverageCharWidth() // triggers checkFont
                    display.getDisplayFont("A", TextStyle.Default).size
                })
            } finally {
                Disposer.dispose(blink)
                Disposer.dispose(panel)
            }
        }
    }
}
