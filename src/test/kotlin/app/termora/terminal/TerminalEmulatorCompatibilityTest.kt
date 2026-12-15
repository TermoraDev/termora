package app.termora.terminal

import app.termora.Disposer
import app.termora.Host
import app.termora.Options
import app.termora.PtyConnectorFactory
import app.termora.plugin.internal.ssh.SshClients
import app.termora.terminal.panel.TerminalBlink
import app.termora.terminal.panel.TerminalDisplay
import app.termora.terminal.panel.TerminalFontConfig
import app.termora.terminal.panel.TerminalPanel
import app.termora.terminal.panel.TerminalPanelMouseTrackingAdapter
import app.termora.terminal.panel.TerminalPanelRepaintListener
import app.termora.terminal.panel.TerminalWriter
import com.formdev.flatlaf.FlatLightLaf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.awt.Color
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.util.Base64
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalEmulatorCompatibilityTest {

    private class RecordingWriter : TerminalWriter {
        val writes = mutableListOf<ByteArray>()

        override fun onMounted(c: JComponent) {}

        override fun write(request: TerminalWriter.WriteRequest) {
            writes.add(request.buffer)
        }

        override fun resize(rows: Int, cols: Int) {}

        fun writtenStrings(charset: java.nio.charset.Charset = Charsets.UTF_8): List<String> {
            return writes.map { String(it, charset) }
        }
    }

    private class TestFontConfig : TerminalFontConfig {
        override val font: String = "Monospaced"
        override val fallbackFont: String = ""
        override val fontSize: Int = 14
    }

    companion object {
        @JvmStatic
        fun desktopAvailable(): Boolean = !GraphicsEnvironment.isHeadless()
    }

    private fun setupDesktopAndDb() {
        if (System.getProperty("termora.base-data-dir").isNullOrBlank()) {
            System.setProperty(
                "termora.base-data-dir",
                Files.createTempDirectory("termora-compat-test-").toString()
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

    @Test
    @DisplayName("局部覆写 CJK 宽字符后清理孤立占位符并保持列对齐")
    fun testPartialCjkOverwriteKeepsSeparatorAligned() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 30)

        // 列 1-2: "中"，列 3-4: "文"，列 5: " "，列 6: "|"
        terminal.write("中文 |")
        // Ratatui 差分：用空格覆盖第 1 列（宽字符前半格），然后跳过第 2 列直接定位到第 3 列写 "A"，再定位第 6 列写 "|"
        terminal.write("\r \u001b[1;3HA\u001b[1;6H|")

        val line = terminal.getDocument().getScreenLine(1)
        val cells = line.renderedCells()
        val totalWidthBeforePipe = cells.takeWhile { it.text != "|" }.sumOf { it.width }
        assertEquals(5, totalWidthBeforePipe)
        assertEquals(listOf(" ", " ", "A", " ", " ", "|"), cells.take(6).map { it.text })

        // 覆盖右半格（列 2）也会把左半格（列 1）清为空格
        terminal.write("\r中文|\u001b[1;2HX")
        val line2 = terminal.getDocument().getScreenLine(1)
        val cells2 = line2.renderedCells()
        assertEquals(listOf(" ", "X", "文", "|"), cells2.take(4).map { it.text })
        assertEquals(4, cells2.takeWhile { it.text != "|" }.sumOf { it.width })

        // 用新宽字符重迭覆盖前一个宽字符的右半格（从第 2 列写 "汉"，占第 2-3 列，应清掉第 1 列与第 4 列）
        terminal.write("\r中文|\u001b[1;2H汉")
        val line3 = terminal.getDocument().getScreenLine(1)
        val cells3 = line3.renderedCells()
        assertEquals(listOf(" ", "汉", " ", "|"), cells3.take(4).map { it.text })
        assertEquals(listOf(1, 2, 1, 1), cells3.take(4).map { it.width })
    }

    @Test
    @DisplayName("宽字符擦除、删除、插入与行尾换行保持网格完整")
    fun testWideCharEraseDeleteInsertAndWrapIntegrity() {
        val line = TerminalLine()
        line.write(0, CharBuffer("中文|", TextStyle.Default))
        // EL/ECH 从第 1 列擦除 1 个单位：切到 "中" 的后半格，应连同后半格清为空格而非破坏对齐
        line.eraseChars(0, 1, TextStyle.Default)
        assertEquals(listOf(" ", " ", "文", "|"), line.renderedCells().take(4).map { it.text })

        // ECH 在行中间擦除不能写入 Null 截断 getText()
        val midLine = TerminalLine()
        midLine.write(0, CharBuffer("abcde", TextStyle.Default))
        midLine.eraseChars(1, 2, TextStyle.Default)
        assertEquals("a  de", midLine.getText())

        // DCH 删除到宽字符右半格时应保留对齐
        val delLine = TerminalLine()
        delLine.write(0, CharBuffer("中文|", TextStyle.Default))
        delLine.deleteChars(1, 1, Pair(Char.Null, TextStyle.Default))
        assertEquals(listOf(" ", "文", "|"), delLine.renderedCells().take(3).map { it.text })

        // ICH 将宽字符左半格挤到最后一列而右半格溢出时，应清空最后一列
        val insLine = TerminalLine()
        insLine.write(0, CharBuffer("A中", TextStyle.Default)) // [A, 中, SH] len=3
        insLine.insertChars(0, 3, CharBuffer("B", TextStyle.Default)) // [B, A, 中] -> 最后一个不能留孤立宽字符
        assertEquals(listOf("B", "A", " "), insLine.renderedCells().take(3).map { it.text })

        // 防御性测试：即便外部注入孤立 SoftHyphen，renderedCells 也不向左折叠
        val badLine = TerminalLine()
        badLine.addChar(Pair(' ', TextStyle.Default))
        badLine.addChar(Pair(Char.SoftHyphen, TextStyle.Default))
        badLine.addChar(Pair('|', TextStyle.Default))
        val badCells = badLine.renderedCells()
        assertEquals(2, badCells.takeWhile { it.text != "|" }.sumOf { it.width })

        // TerminalLineBuffer 自动换行不能把宽字符和它的 SoftHyphen 劈到两行
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 10)
        terminal.write("123456789中文")
        val row1 = terminal.getDocument().getScreenLine(1)
        val row2 = terminal.getDocument().getScreenLine(2)
        assertEquals("123456789", row1.getText().trimEnd())
        assertFalse(row1.renderedCells().any { it.text == "中" })
        assertEquals(listOf("中", "文"), row2.renderedCells().take(2).map { it.text })
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("离屏渲染在局部覆写 CJK 后保持右列像素对齐")
    fun testOffscreenCjkOverwriteAlignment() {
        setupDesktopAndDb()
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 20)

        terminal.write("中文  |OK\r\n")
        terminal.write("123456|OK")
        // Ratatui 差分擦除第 1 行第 1 列宽字符前半格后在同行第 10 列重绘
        terminal.write("\u001b[1;1H \u001b[1;3HAA")

        lateinit var img: BufferedImage
        var col7X = 0
        var lineH = 0
        SwingUtilities.invokeAndWait {
            val panel = TerminalPanel(null, terminal, RecordingWriter(), fitTerminalToPanel = false)
            val blink = TerminalBlink.createForTest(terminal) { false }
            val display = TerminalDisplay.createForTest(panel, terminal, blink, TestFontConfig())
            val w = display.getAverageCharWidth() * 20
            lineH = display.getLineHeight()
            col7X = display.getAverageCharWidth() * 6
            val charW = display.getAverageCharWidth()
            img = BufferedImage(w, lineH * 5, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics() as Graphics2D
            display.renderOffscreen(g, img.width, img.height)
            g.dispose()

            // 验证第 1 行与第 2 行的第 7-9 列 ("|OK") 像素完全相同
            for (y in 0 until lineH) {
                for (dx in 0 until charW * 3) {
                    val x = col7X + dx
                    assertEquals(
                        img.getRGB(x, y + lineH),
                        img.getRGB(x, y),
                        "Mismatch at x=$x y=$y after partial CJK overwrite"
                    )
                }
            }
            blink.dispose()
            Disposer.dispose(panel)
        }
    }

    @Test
    @DisplayName("互斥鼠标模式不误关当前模式且 RIS 重置鼠标状态")
    fun testMutuallyExclusiveMouseModesAndRisReset() {
        val terminal = VisualTerminal()
        val model = terminal.getTerminalModel()

        // 1000 ON -> 1002 ON -> 1003 OFF：应当保留 1002
        terminal.write("\u001b[?1000h\u001b[?1002h\u001b[?1003l")
        assertEquals(MouseMode.MOUSE_REPORTING_BUTTON_MOTION, model.getData(DataKey.MouseMode))

        // 1000 ON -> 1003 OFF：应当保留 1000
        terminal.write("\u001b[?1000h\u001b[?1003l")
        assertEquals(MouseMode.MOUSE_REPORTING_NORMAL, model.getData(DataKey.MouseMode))

        // 1002 OFF (当前是 1000)：仍保持 1000；再发 1000 OFF 才回到 NONE
        terminal.write("\u001b[?1002l")
        assertEquals(MouseMode.MOUSE_REPORTING_NORMAL, model.getData(DataKey.MouseMode))
        terminal.write("\u001b[?1000l")
        assertEquals(MouseMode.MOUSE_REPORTING_NONE, model.getData(DataKey.MouseMode))

        // 1005/1015/1006 与 1007 开关及 ESC c (RIS) 复位
        terminal.write("\u001b[?1002;1005;1015;1006h\u001b[?1007l")
        assertEquals(MouseMode.MOUSE_REPORTING_BUTTON_MOTION, model.getData(DataKey.MouseMode))
        assertTrue(model.getData(DataKey.UTF8MouseMode, false))
        assertTrue(model.getData(DataKey.urxvtMouseMode, false))
        assertTrue(model.getData(DataKey.SGRMouseMode, false))
        assertFalse(model.getData(DataKey.AlternateScrollMode, true))

        terminal.write("\u001bc")
        assertEquals(MouseMode.MOUSE_REPORTING_NONE, model.getData(DataKey.MouseMode))
        assertFalse(model.getData(DataKey.UTF8MouseMode, false))
        assertFalse(model.getData(DataKey.urxvtMouseMode, false))
        assertFalse(model.getData(DataKey.SGRMouseMode, false))
        assertTrue(model.getData(DataKey.AlternateScrollMode, true))
    }

    @Test
    @DisplayName("鼠标追踪适配器正确上报 SGR 点击、滚轮、拖拽、移动与备用滚动")
    fun testMouseTrackingSgrWheelDragAndAltScroll() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(24, 80)
        val writer = RecordingWriter()
        val dummy = JPanel()
        val adapter = TerminalPanelMouseTrackingAdapter(terminal, writer) { pt ->
            Position(x = (pt.x / 10) + 1, y = (pt.y / 20) + 1)
        }

        // 验证 Position.equals 不会把 null 或非 Position 判为相等
        val samplePos: Any? = Position(y = 1, x = 1)
        val nullPos: Position? = null
        assertFalse(samplePos == nullPos)
        assertFalse(Position(y = 1, x = 1) == Position(y = 1, x = 2))

        // 同时开启 1002 + 1005 + 1015 + 1006：优先使用 SGR 1006
        terminal.write("\u001b[?1002;1005;1015;1006h")

        // 左键点击与释放（确认没有多余修饰位）
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK, 45, 65, 1, false, MouseEvent.BUTTON1))
        adapter.mouseReleased(MouseEvent(dummy, MouseEvent.MOUSE_RELEASED, 0L, 0, 45, 65, 1, false, MouseEvent.BUTTON1))

        // 中键、右键点击与释放（旧 isMetaDown/isAltDown 会误把中右击当作 Meta/Alt）
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON2_DOWN_MASK, 10, 20, 1, false, MouseEvent.BUTTON2))
        adapter.mouseReleased(MouseEvent(dummy, MouseEvent.MOUSE_RELEASED, 0L, 0, 10, 20, 1, false, MouseEvent.BUTTON2))
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON3_DOWN_MASK, 20, 40, 1, false, MouseEvent.BUTTON3))
        adapter.mouseReleased(MouseEvent(dummy, MouseEvent.MOUSE_RELEASED, 0L, 0, 20, 40, 1, false, MouseEvent.BUTTON3))

        // 滚轮向上 / 向下 / Ctrl+滚轮（在 SGR 下应上报 64 / 65 / 80，而不是 VK_UP/VK_DOWN）
        adapter.mouseWheelMoved(MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, 0, 45, 65, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, -1))
        adapter.mouseWheelMoved(MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, 0, 45, 65, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1))
        adapter.mouseWheelMoved(MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, InputEvent.CTRL_DOWN_MASK, 45, 65, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, -1))

        // Alt + 左键应为 bit 8（而不是过去的 ALT_MASK=32）
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK or InputEvent.ALT_DOWN_MASK, 0, 0, 1, false, MouseEvent.BUTTON1))

        // 1002 模式下左键拖拽，同格去重、跨格才上报 cb=32
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK, 5, 5, 1, false, MouseEvent.BUTTON1))
        adapter.mouseDragged(MouseEvent(dummy, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK, 6, 6, 0, false))
        adapter.mouseDragged(MouseEvent(dummy, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK, 15, 25, 0, false))
        adapter.mouseReleased(MouseEvent(dummy, MouseEvent.MOUSE_RELEASED, 0L, 0, 15, 25, 1, false, MouseEvent.BUTTON1))

        assertEquals(
            listOf(
                "\u001b[<0;5;4M",
                "\u001b[<0;5;4m",
                "\u001b[<1;2;2M",
                "\u001b[<1;2;2m",
                "\u001b[<2;3;3M",
                "\u001b[<2;3;3m",
                "\u001b[<64;5;4M",
                "\u001b[<65;5;4M",
                "\u001b[<80;5;4M",
                "\u001b[<8;1;1M",
                "\u001b[<0;1;1M",
                "\u001b[<32;2;2M",
                "\u001b[<0;2;2m"
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // 1003 全移动模式：纯 mouseMoved 应发送 35
        terminal.write("\u001b[?1003h")
        adapter.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 95, 105, 0, false))
        adapter.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 96, 106, 0, false))
        assertEquals(listOf("\u001b[<35;10;6M"), writer.writtenStrings())
        writer.writes.clear()

        // Shift 按下时旁路鼠标追踪（不发给对端）
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK, 10, 10, 1, false, MouseEvent.BUTTON1))
        adapter.mouseDragged(MouseEvent(dummy, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK, 20, 20, 0, false))
        adapter.mouseReleased(MouseEvent(dummy, MouseEvent.MOUSE_RELEASED, 0L, InputEvent.SHIFT_DOWN_MASK, 20, 20, 1, false, MouseEvent.BUTTON1))
        adapter.mouseWheelMoved(MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, InputEvent.SHIFT_DOWN_MASK, 10, 10, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1))
        assertTrue(writer.writes.isEmpty())

        // urxvt 1015 编码验证（带分号）
        terminal.write("\u001b[?1006l\u001b[?1015h")
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK, 95, 85, 1, false, MouseEvent.BUTTON1))
        assertEquals(listOf("\u001b[32;10;5M"), writer.writtenStrings())
        writer.writes.clear()

        // 默认 X10/Normal 编码验证（必须是精确 6 字节，不能像旧代码多拼一个 x）
        terminal.write("\u001b[?1015l\u001b[?1005l")
        adapter.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK, 95, 85, 1, false, MouseEvent.BUTTON1))
        assertEquals(1, writer.writes.size)
        val raw = writer.writes[0]
        assertEquals(6, raw.size)
        assertEquals(byteArrayOf(0x1b, '['.code.toByte(), 'M'.code.toByte(), 32, 42, 37).toList(), raw.toList())
        writer.writes.clear()

        // 备用屏关闭鼠标追踪后：默认 1007 开启应退回方向键；关闭 ?1007l 后不再发送
        terminal.write("\u001b[?1003l\u001b[?1049h")
        adapter.mouseWheelMoved(MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, 0, 10, 10, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 2, -1))
        assertEquals(listOf("\u001b[A", "\u001b[A"), writer.writtenStrings())
        writer.writes.clear()

        terminal.write("\u001b[?1007l")
        adapter.mouseWheelMoved(MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, 0, 10, 10, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 2, -1))
        assertTrue(writer.writes.isEmpty())
    }

    @Test
    @DisplayName("CSI 省略参数、CUP/CUU/CUD 边界、2026 同步输出与 SGR RGB 解析")
    fun testCsiOmittedParamsCupCuuCudSyncAndSgrRgb() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(24, 80)

        // CSI ;25H 与 CSI 10;H 省略参数应按默认值 1 处理
        terminal.write("\u001b[;25H")
        assertEquals(Position(x = 25, y = 1), terminal.getCursorModel().getPosition())
        terminal.write("\u001b[10;H")
        assertEquals(Position(x = 1, y = 10), terminal.getCursorModel().getPosition())

        // 非 OriginMode 下，设置了滚动区 [5;20] 仍允许 CUP 移动到滚动区外（例如第 22 行状态栏）
        terminal.write("\u001b[5;20r\u001b[22;10H")
        assertEquals(Position(x = 10, y = 22), terminal.getCursorModel().getPosition())

        // 光标原本就在滚动区下方 (22)，CUU 向上 1 行停在 21（不该直接跳到 20 或 5）
        terminal.write("\u001b[1A")
        assertEquals(Position(x = 10, y = 21), terminal.getCursorModel().getPosition())
        // 在第 21 行 CUD 向下 10 行应钳位到屏幕底 24
        terminal.write("\u001b[10B")
        assertEquals(Position(x = 10, y = 24), terminal.getCursorModel().getPosition())
        // 光标在滚动区内 (10) CUD 向下 50 行应停在 bottom (20)
        terminal.write("\u001b[10;1H\u001b[50B")
        assertEquals(Position(x = 1, y = 20), terminal.getCursorModel().getPosition())

        // OriginMode 开启时，CUP 受滚动区限制且相对 top
        terminal.write("\u001b[?6h\u001b[2;3H")
        assertEquals(Position(x = 3, y = 6), terminal.getCursorModel().getPosition())
        terminal.write("\u001b[?6l")

        // Synchronized Output (?2026h/l) 与带省略分量的 RGB SGR (38;2;;128;255m)
        terminal.write("\u001b[?2026h\u001b[38;2;;128;255mX\u001b[?2026l")
        val style = terminal.getTerminalModel().getData(DataKey.TextStyle)
        assertEquals((0 shl 16) or (128 shl 8) or 255, style.foreground)
    }

    @Test
    @DisplayName("OSC 10/11/12 查询按请求终止符回复基础色与光标色")
    fun testOsc10To12ThemeColorQueries() {
        val customTheme = object : ColorTheme {
            override fun getColor(color: TerminalColor): Int {
                return when (color) {
                    TerminalColor.Basic.FOREGROUND -> 0x123456
                    TerminalColor.Basic.BACKGROUND -> 0x010203
                    TerminalColor.Cursor.BACKGROUND -> 0xabcdef
                    TerminalColor.Normal.WHITE -> 0xffffff
                    TerminalColor.Normal.BLACK -> 0x000000
                    else -> Int.MAX_VALUE
                }
            }
        }
        val writer = RecordingWriter()
        val terminal = object : VisualTerminal() {
            private val self = this
            private val palette = object : ColorPaletteImpl(this) {
                override fun getTheme(): ColorTheme = customTheme
            }
            private val customModel = object : TerminalModelImpl(self) {
                override fun getColorPalette(): ColorPalette = palette
            }

            override fun getTerminalModel(): TerminalModel = customModel
        }
        terminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)

        // 1. 单次查询分别覆盖 BEL (\u0007)、7-bit ST (ESC \)、8-bit ST (\u009c) 与真实颜色通道
        terminal.write("\u001b]10;?\u0007")
        terminal.write("\u001b]11;?\u001b\\")
        terminal.write("\u001b]12;?\u009c")

        // 2. 链式查询 OSC 10;?;?;?;? 依次返回 10/11/12 并在 12 之后截断，沿用 7-bit ST 终止符
        terminal.write("\u001b]10;?;?;?;?\u001b\\")

        assertEquals(
            listOf(
                "\u001b]10;rgb:1212/3434/5656\u0007",
                "\u001b]11;rgb:0101/0202/0303\u001b\\",
                "\u001b]12;rgb:abab/cdcd/efef\u009c",
                "\u001b]10;rgb:1212/3434/5656\u001b\\",
                "\u001b]11;rgb:0101/0202/0303\u001b\\",
                "\u001b]12;rgb:abab/cdcd/efef\u001b\\"
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // 3. 非 "?" 参数（如设色）不回包
        terminal.write("\u001b]10;rgb:ff/00/00\u0007\u001b]11;#000000\u001b\\")
        assertTrue(writer.writes.isEmpty())

        // 4. 颜色未命中 (Int.MAX_VALUE) 或缺少 TerminalWriter 时安全跳过无异常
        val noColorTheme = object : ColorTheme {
            override fun getColor(color: TerminalColor): Int = Int.MAX_VALUE
        }
        val unmappedTerminal = object : VisualTerminal() {
            private val self = this
            private val palette = object : ColorPaletteImpl(this) {
                override fun getTheme(): ColorTheme = noColorTheme
            }
            private val customModel = object : TerminalModelImpl(self) {
                override fun getColorPalette(): ColorPalette = palette
            }

            override fun getTerminalModel(): TerminalModel = customModel
        }
        unmappedTerminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)
        unmappedTerminal.write("\u001b]10;?;?\u0007")
        assertTrue(writer.writes.isEmpty())

        val noWriterTerminal = VisualTerminal()
        noWriterTerminal.write("\u001b]10;?\u0007\u001b]11;?\u001b\\")
    }

    @Test
    @DisplayName("本地 PTY 与 SSH 会话默认注入可被覆盖的 COLORTERM=truecolor")
    fun testDefaultColortermTruecolorInjection() {
        val defaultPtyEnv = PtyConnectorFactory.buildPtyEnvironment(baseEnv = mapOf("COLORTERM" to "rxvt"))
        assertEquals("xterm-256color", defaultPtyEnv["TERM"])
        assertEquals("truecolor", defaultPtyEnv["COLORTERM"])

        val overriddenPtyEnv = PtyConnectorFactory.buildPtyEnvironment(
            baseEnv = emptyMap(),
            customEnv = mapOf("COLORTERM" to "24bit", "TERM" to "xterm")
        )
        assertEquals("xterm", overriddenPtyEnv["TERM"])
        assertEquals("24bit", overriddenPtyEnv["COLORTERM"])

        val defaultHost = Host(id = "h1", name = "default", protocol = "SSH")
        val defaultSshEnv = SshClients.buildShellEnvironment("xterm-256color", defaultHost)
        assertEquals("xterm-256color", defaultSshEnv["TERM"])
        assertEquals("truecolor", defaultSshEnv["COLORTERM"])

        val customHost = Host(
            id = "h2",
            name = "custom",
            protocol = "SSH",
            options = Options(env = "COLORTERM=ansi\nTERM=screen-256color")
        )
        val overriddenSshEnv = SshClients.buildShellEnvironment("xterm-256color", customHost)
        assertEquals("screen-256color", overriddenSshEnv["TERM"])
        assertEquals("ansi", overriddenSshEnv["COLORTERM"])
    }

    @Test
    @DisplayName("真彩低值 RGB(0,0,0..16) 与 38;5;16 不与默认色或 ANSI 调色板冲突")
    fun testTrueColorLowRgbDoesNotCollideWithAnsiPalette() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 40)

        for (b in 0..16) {
            terminal.write("\u001b[38;2;0;0;${b};48;2;200;200;200m#")
        }
        terminal.write("\u001b[38;5;16mA\u001b[38;5;0mB\u001b[38;5;15mC\u001b[0m")

        val line = terminal.getDocument().getScreenLine(1)
        for (b in 0..16) {
            val s = line.styleAt(b)
            assertTrue(s.fgRgb, "b=$b should mark fgRgb")
            assertTrue(s.bgRgb, "b=$b should mark bgRgb")
            assertEquals(b, s.foreground)
            assertEquals(0xC8C8C8, s.background)
        }

        val s256Black = line.styleAt(17)
        assertTrue(s256Black.fgRgb)
        assertEquals(0x000000, s256Black.foreground)

        val sAnsiBlack = line.styleAt(18)
        assertFalse(sAnsiBlack.fgRgb)
        assertEquals(1, sAnsiBlack.foreground)

        val sAnsiBrightWhite = line.styleAt(19)
        assertFalse(sAnsiBrightWhite.fgRgb)
        assertEquals(16, sAnsiBrightWhite.foreground)
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("离屏渲染将浅灰底上的真彩 RGB(0,0,0..16) 绘制为近黑色")
    fun testOffscreenTrueColorLowRgbRendering() {
        setupDesktopAndDb()
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 30)
        terminal.getTerminalModel().setData(DataKey.ShowCursor, false)
        for (b in 0..16) {
            terminal.write("\u001b[38;2;0;0;${b};48;2;210;210;210m#")
        }

        SwingUtilities.invokeAndWait {
            val panel = TerminalPanel(null, terminal, RecordingWriter(), fitTerminalToPanel = false)
            val blink = TerminalBlink.createForTest(terminal) { false }
            val display = TerminalDisplay.createForTest(panel, terminal, blink, TestFontConfig())
            val charW = display.getAverageCharWidth()
            val lineH = display.getLineHeight()
            val img = BufferedImage(charW * 20, lineH * 2, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics() as Graphics2D
            display.renderOffscreen(g, img.width, img.height)
            g.dispose()

            // 每个单元格内部都应只含灰底 (210,210,210) 与接近黑色的前景 (R=0..255 绝非红色/白色/亮蓝)
            for (b in 0..16) {
                var darkestLuma = 255
                for (y in 0 until lineH) {
                    for (dx in 0 until charW) {
                        val rgb = img.getRGB(b * charW + dx, y)
                        val r = (rgb shr 16) and 0xFF
                        val gr = (rgb shr 8) and 0xFF
                        val bl = rgb and 0xFF
                        val luma = (r + gr + bl) / 3
                        if (luma < darkestLuma) darkestLuma = luma
                        // 不允许出现亮白色前景 (>215) 或高亮 ANSI 红/绿/蓝
                        assertTrue(r <= 215 && gr <= 215 && bl <= 215, "Unexpected bright color at col=$b: rgb=${rgb.toUInt().toString(16)}")
                    }
                }
                assertTrue(darkestLuma < 80, "Expected dark glyph pixels for b=$b, darkestLuma=$darkestLuma")
            }

            blink.dispose()
            Disposer.dispose(panel)
        }
    }

    @Test
    @DisplayName("REP、HPA、HPR、VPR、SCOSC/SCORC 与 DECSTR 符合 xterm 行为")
    fun testRepHpaHprVprScoscScorcAndDecstr() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(10, 40)

        terminal.write("A\u001b[9b|\r\n")
        terminal.write("\u001b[5`X\u001b[3aY|\r\n")
        terminal.write("LEFT\u001b[s    TAIL\u001b[u-MID\r\n")
        terminal.write("\u001b[2;6r\u001b[2;3H\u001b[2eZ")

        val doc = terminal.getDocument()
        assertEquals("AAAAAAAAAA|", doc.getScreenLine(1).getText())
        assertEquals("    X   Y|", doc.getScreenLine(2).getText())
        assertEquals("LEFT-MIDTAIL", doc.getScreenLine(3).getText())
        assertEquals("  Z", doc.getScreenLine(4).getText())

        // DECSTR 重置样式与滚动区等瞬态模式，但保留屏幕与光标
        terminal.write("\u001b[1;31;58:2::10:20:30m\u001b[4h\u001b[?6h\u001b[!p")
        val model = terminal.getTerminalModel()
        assertEquals(TextStyle.Default, model.getData(DataKey.TextStyle))
        assertEquals(-1, model.getData(DataKey.UnderlineColor, -1))
        assertEquals(ScrollingRegion(1, 10), model.getScrollingRegion())
        assertFalse(model.getData(DataKey.InsertMode, false))
        assertFalse(model.isOriginMode())
        assertTrue(model.getData(DataKey.AutoWrapMode, true))
        assertEquals("AAAAAAAAAA|", doc.getScreenLine(1).getText())
        assertEquals(Position(x = 4, y = 4), terminal.getCursorModel().getPosition())
    }

    @Test
    @DisplayName("DECRQM、DECRQSS、XTVERSION、XTGETTCAP、XTWINOPS 与键盘查询应答")
    fun testCapabilityQueriesDecrqmDecrqssXtversionXtgettcapXtwinops() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(24, 80)
        terminal.getTerminalModel().setData(DataKey.CellSize, TerminalSize(rows = 18, cols = 9))
        val writer = RecordingWriter()
        terminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)

        // DECRQM
        terminal.write("\u001b[?1004h\u001b[4h")
        terminal.write("\u001b[?2026\$p\u001b[?2027\$p\u001b[?1004\$p\u001b[?1006\$p\u001b[?2004\$p\u001b[?9999\$p\u001b[4\$p")
        assertEquals(
            listOf(
                "\u001b[?2026;2\$y",
                "\u001b[?2027;3\$y",
                "\u001b[?1004;1\$y",
                "\u001b[?1006;2\$y",
                "\u001b[?2004;2\$y",
                "\u001b[?9999;0\$y",
                "\u001b[4;1\$y",
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // DECRQSS
        terminal.write("\u001bP\$qm\u001b\\")
        terminal.write("\u001b[1;4:3;58:2::10:20:30m\u001bP\$qm\u001b\\")
        terminal.write("\u001b[3;20r\u001bP\$qr\u001b\\")
        terminal.write("\u001b[5 q\u001bP\$q q\u001b\\")
        terminal.write("\u001bP\$qz\u001b\\")
        assertEquals(
            listOf(
                "\u001bP1\$r0m\u001b\\",
                "\u001bP1\$r0;1;4:3;58:2::10:20:30m\u001b\\",
                "\u001bP1\$r3;20r\u001b\\",
                "\u001bP1\$r5 q\u001b\\",
                "\u001bP0\$r\u001b\\",
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // XTVERSION + XTGETTCAP + XTWINOPS + modifyOtherKeys/Kitty queries
        terminal.write("\u001b[>q")
        val xtversion = writer.writtenStrings().single()
        assertTrue(xtversion.startsWith("\u001bP>|Termora(") && xtversion.endsWith("\u001b\\"))
        writer.writes.clear()

        terminal.write("\u001bP+q524742;544e;4e4f5045\u001b\\") // RGB;TN;NOPE
        assertEquals(
            listOf(
                "\u001bP1+r524742=382F382F38\u001b\\",
                "\u001bP1+r544e=787465726D2D323536636F6C6F72\u001b\\",
                "\u001bP0+r4e4f5045\u001b\\",
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // 非法十六进位名称不得回显（防止 CR/^C 注入 shell 输入）
        terminal.write("\u001bP+qzz\u0003touch /tmp/pwned\r;4e4\u001b\\")
        assertEquals(
            listOf(
                "\u001bP0+r\u001b\\",
                "\u001bP0+r\u001b\\",
            ),
            writer.writtenStrings()
        )
        assertTrue(writer.writtenStrings().none { it.contains('\r') || it.contains('\u0003') || it.contains("pwned") })
        writer.writes.clear()

        // 全角数字不是 ASCII 十六进位：不得被当作合法名称回显非 ASCII 原文
        terminal.write("\u001bP+q４５６７\u001b\\")
        assertEquals(listOf("\u001bP0+r\u001b\\"), writer.writtenStrings())
        writer.writes.clear()

        terminal.write("\u001b[18t\u001b[16t\u001b[14t\u001b[>4;2m\u001b[?4m\u001b[>3u\u001b[?u")
        assertEquals(
            listOf(
                "\u001b[8;24;80t",
                "\u001b[6;18;9t",
                "\u001b[4;432;720t",
                "\u001b[>4;2m",
                "\u001b[?1u",
            ),
            writer.writtenStrings()
        )
    }

    @Test
    @DisplayName("现代 Emoji、VS16、ZWJ、旗帜与组合字符宽度对齐及选区缩放")
    fun testUnicodeEmojiVs16ZwjFlagCombiningWidths() {
        assertEquals(2, graphemeDisplayWidth("✅"))
        assertEquals(2, graphemeDisplayWidth("⚡"))
        assertEquals(2, graphemeDisplayWidth("✨"))
        assertEquals(2, graphemeDisplayWidth("⏳"))
        assertEquals(2, graphemeDisplayWidth("🚀"))
        assertEquals(2, graphemeDisplayWidth("⚠️"))
        assertEquals(1, graphemeDisplayWidth("⚠"))
        assertEquals(2, graphemeDisplayWidth("👨\u200D💻"))
        assertEquals(2, graphemeDisplayWidth("🇨🇳"))
        assertEquals(1, graphemeDisplayWidth("e\u0301"))
        assertEquals(1, graphemeDisplayWidth("x\u0300"))
        assertEquals(1, graphemeDisplayWidth("✅\uFE0E"))
        assertEquals(1, graphemeDisplayWidth("\uD83C\uDDE8"))

        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(15, 40)
        val lines = listOf(
            "12345678901234|",
            "中文测试      |",
            "✅⚡✨⏳      |",
            "🚀🔥🎉🧠      |",
            "⚠️            |",
            "⚠             |",
            "👨\u200D💻            |",
            "🇨🇳            |",
            "e\u0301             |",
            "x\u0300             |",
        )
        terminal.write(lines.joinToString("\r\n"))

        val doc = terminal.getDocument()
        for (i in lines.indices) {
            val line = doc.getScreenLine(i + 1)
            val cells = line.renderedCells()
            val widthBeforePipe = cells.takeWhile { it.text != "|" }.sumOf { it.width }
            assertEquals(14, widthBeforePipe, "Row ${i + 1} pipe misaligned: '${line.getText()}'")
        }

        // 选区复制完整还原 Emoji / ZWJ / 旗帜，绝不泄漏占位符 \uFFFC
        terminal.getSelectionModel().setSelection(Position(7, 1), Position(7, 2))
        assertEquals("👨\u200D💻", terminal.getSelectionModel().getSelectedText())
        terminal.getSelectionModel().setSelection(Position(8, 1), Position(8, 2))
        assertEquals("🇨🇳", terminal.getSelectionModel().getSelectedText())

        // 验证包含 Emoji 与 OSC 8 / 下划线颜色的换行与 resize 重排保留全部内容
        val resizeTerm = VisualTerminal()
        resizeTerm.getTerminalModel().resize(10, 20)
        resizeTerm.write("\u001b]8;;https://termora.app\u001b\\\u001b[4:3;58:2::255:0:0m🚀👨\u200D💻AB\u001b]8;;\u001b\\")
        assertEquals("🚀👨\u200D💻AB", resizeTerm.getDocument().getScreenLine(1).getText())
        resizeTerm.getTerminalModel().resize(10, 6)
        assertTrue(resizeTerm.getDocument().getText().contains("🚀👨\u200D💻AB"))
    }

    @Test
    @DisplayName("备用屏 ?1049 光标恢复、RIS 自动换行与 CSI 3 J 仅清回滚历史")
    fun testAltScreen1049CursorRestoreRisAutoWrapAndCsi3J() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 20)

        // ?1049h/l 先切普通屏再恢复主屏光标，且进入与退出均清空备用屏
        terminal.write("BEFORE\u001b[?1049h\u001b[3;5HALT_TEXT\u001b[?1049l:AFTER")
        assertEquals("BEFORE:AFTER", terminal.getDocument().getScreenLine(1).getText())
        assertEquals("", terminal.getDocument().getScreenTerminalLineBuffer().getScreenLineAt(2).getText())

        // RIS (ESC c) 默认开启 AutoWrapMode = true
        terminal.write("\u001b[?7l\u001bc")
        assertTrue(terminal.getTerminalModel().getData(DataKey.AutoWrapMode, false))
        terminal.write("A".repeat(25))
        assertEquals("AAAAA", terminal.getDocument().getScreenLine(2).getText())

        // CSI 3 J 仅清历史回滚缓冲区，保留当前屏幕文本与光标位置
        val sbTerm = object : VisualTerminal() {
            private val self = this
            private val model = object : TerminalModelImpl(self) {
                override fun getMaxRows(): Int = 100
            }

            override fun getTerminalModel(): TerminalModel = model
        }
        sbTerm.getTerminalModel().resize(5, 20)
        for (i in 1..10) {
            sbTerm.write("line-$i\r\n")
        }
        sbTerm.write("\u001b[2;4HKEEP")
        val beforeScreenPos = sbTerm.getCursorModel().getPosition()
        assertTrue(sbTerm.getDocument().getCurrentTerminalLineBuffer().getBufferCount() > 0)

        sbTerm.write("\u001b[3J")
        assertEquals(0, sbTerm.getDocument().getCurrentTerminalLineBuffer().getBufferCount())
        assertEquals(beforeScreenPos, sbTerm.getCursorModel().getPosition())
        assertTrue(sbTerm.getDocument().getScreenLine(2).getText().contains("KEEP"))
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("启用 ?1004 焦点上报模式时才发送 CSI I 与 CSI O")
    fun testFocusEventsMode1004() {
        setupDesktopAndDb()
        val terminal = VisualTerminal()
        val writer = RecordingWriter()

        SwingUtilities.invokeAndWait {
            val panel = TerminalPanel(null, terminal, writer, fitTerminalToPanel = false)
            try {
                // 未启用 ?1004h 不应发送
                panel.focusListeners.forEach {
                    it.focusGained(FocusEvent(panel, FocusEvent.FOCUS_GAINED, false))
                    it.focusLost(FocusEvent(panel, FocusEvent.FOCUS_LOST, false))
                }
                assertTrue(writer.writes.isEmpty())

                // 启用 ?1004h：窗口失活/激活 (isTemporary=true) 与应用内切页 (isTemporary=false) 均发送 CSI I / CSI O
                terminal.write("\u001b[?1004h")
                panel.focusListeners.forEach {
                    it.focusGained(FocusEvent(panel, FocusEvent.FOCUS_GAINED, true))
                    it.focusLost(FocusEvent(panel, FocusEvent.FOCUS_LOST, true))
                    it.focusGained(FocusEvent(panel, FocusEvent.FOCUS_GAINED, false))
                    it.focusLost(FocusEvent(panel, FocusEvent.FOCUS_LOST, false))
                }
                assertEquals(listOf("\u001b[I", "\u001b[O", "\u001b[I", "\u001b[O"), writer.writtenStrings())
                writer.writes.clear()

                // 关闭 ?1004l 不再发送
                terminal.write("\u001b[?1004l")
                panel.focusListeners.forEach {
                    it.focusGained(FocusEvent(panel, FocusEvent.FOCUS_GAINED, false))
                }
                assertTrue(writer.writes.isEmpty())
            } finally {
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    @DisplayName("冒号 SGR、下划线样式与配色、隐藏、上划线及 OSC 8 超链接解析")
    fun testColonSgrUnderlineStylesHiddenOverlineAndOsc8() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(6, 60)

        terminal.write("\u001b[38:2::255:165:0mO\u001b[38:5:45mC\u001b[4:3;58:2::255:0:0mW\u001b[8mH\u001b[28;53mV\u001b[55;59;0m ")
        terminal.write("\u001b]8;id=1;https://termora.app/docs\u001b\\Link\u001b]8;;\u001b\\End")

        val line = terminal.getDocument().getScreenLine(1)
        val oStyle = line.styleAt(0)
        assertTrue(oStyle.fgRgb)
        assertEquals(0xFFA500, oStyle.foreground)

        val cStyle = line.styleAt(1)
        assertTrue(cStyle.fgRgb)
        assertEquals(terminal.getTerminalModel().getColorPalette().getXTerm256Color(46), cStyle.foreground)

        val wStyle = line.styleAt(2)
        assertEquals(TextStyle.UNDERLINE_CURLY, wStyle.effectiveUnderlineStyle)
        assertEquals(0xFF0000, line.underlineColorAt(2))

        val hStyle = line.styleAt(3)
        assertTrue(hStyle.hidden)

        val vStyle = line.styleAt(4)
        assertFalse(vStyle.hidden)
        assertTrue(vStyle.overline)

        val spaceStyle = line.styleAt(5)
        assertFalse(spaceStyle.overline)
        assertEquals(-1, line.underlineColorAt(5))

        assertEquals("https://termora.app/docs", line.hyperlinkAt(6))
        assertEquals("https://termora.app/docs", line.hyperlinkAt(9))
        assertNull(line.hyperlinkAt(10))
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("离屏渲染隐藏 SGR 8 文本并合批绘制上划线与五种下划线样式")
    fun testOffscreenSgrDecorationsAndHiddenBatchConsistency() {
        setupDesktopAndDb()
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(6, 60)
        terminal.getTerminalModel().setData(DataKey.ShowCursor, false)
        terminal.write("L\u001b[8mHIDE\u001b[28mR\r\n")
        terminal.write("\u001b[4:1mS\u001b[4:2mD\u001b[4:3;58:2::255:0:0mC\u001b[4:4;58:2::0:255:0mO\u001b[4:5;59;53mA\u001b[0m")

        SwingUtilities.invokeAndWait {
            val panel = TerminalPanel(null, terminal, RecordingWriter(), fitTerminalToPanel = false)
            val blink = TerminalBlink.createForTest(terminal) { false }
            val display = TerminalDisplay.createForTest(panel, terminal, blink, TestFontConfig())
            val cw = display.getAverageCharWidth()
            val lh = display.getLineHeight()
            val w = cw * 30
            val h = lh * 3

            display.disableAsciiRunBatching = false
            val batched = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
                val g = img.createGraphics() as Graphics2D
                display.renderOffscreen(g, w, h)
                g.dispose()
            }
            display.disableAsciiRunBatching = true
            val single = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
                val g = img.createGraphics() as Graphics2D
                display.renderOffscreen(g, w, h)
                g.dispose()
            }

            for (y in 0 until h) {
                for (x in 0 until w) {
                    assertEquals(single.getRGB(x, y), batched.getRGB(x, y), "Pixel diff at ($x,$y)")
                }
            }

            // 第 1 行第 2-5 列 (SGR 8 HIDE) 必须完全等于背景色 (0x000000)
            val bgRgb = terminal.getTerminalModel().getColorPalette().getColor(TerminalColor.Basic.BACKGROUND) and 0xFFFFFF
            for (y in 0 until lh) {
                for (x in cw until cw * 5) {
                    assertEquals(bgRgb, batched.getRGB(x, y) and 0xFFFFFF, "Hidden cell leaked glyph at ($x,$y)")
                }
            }

            // 第 2 行包含红色 SGR 58 卷曲下划线
            var hasRed = false
            for (y in lh until lh * 2) {
                for (x in cw * 2 until cw * 3) {
                    if ((batched.getRGB(x, y) and 0xFFFFFF) == 0xFF0000) {
                        hasRed = true
                    }
                }
            }
            assertTrue(hasRed, "Expected SGR 58 curly underline red pixels")

            blink.dispose()
            Disposer.dispose(panel)
        }
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("同步输出模式 ?2026 期间延后重绘并在关闭后立即刷新")
    fun testSynchronizedOutputMode2026DefersRepaints() {
        setupDesktopAndDb()
        val terminal = VisualTerminal()
        SwingUtilities.invokeAndWait {
            val panel = TerminalPanel(null, terminal, RecordingWriter(), fitTerminalToPanel = false)
            var repaintCount = 0
            val listener = TerminalPanelRepaintListener(panel) { repaintCount++ }
            terminal.getTerminalModel().addDataListener(listener)
            try {
                terminal.write("normal")
                val baseline = repaintCount
                assertTrue(baseline >= 1)

                terminal.write("\u001b[?2026hframe-part1")
                terminal.write("frame-part2")
                assertEquals(baseline, repaintCount)

                // 关闭 2026 时应立即冲刷一次延迟重绘
                terminal.getTerminalModel().setData(DataKey.SynchronizedOutput, false)
                assertEquals(baseline + 1, repaintCount)

                // 帧内通过 CSI ? 2026 l 结束也会在退出同步输出后恢复正常重绘
                terminal.write("\u001b[?2026hchunk1")
                assertEquals(baseline + 1, repaintCount)
                terminal.write("chunk2\u001b[?2026l")
                assertTrue(repaintCount > baseline + 1)
            } finally {
                terminal.getTerminalModel().removeDataListener(listener)
                listener.dispose()
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    @DisplayName("KeyEncoderImpl 支持 Alt/Ctrl 组合键、modifyOtherKeys 与 Kitty 键盘栈")
    fun testKeyEncoderAltCtrlModifyOtherKeysAndKittyStack() {
        val terminal = VisualTerminal()
        val encoder = terminal.getKeyEncoder()

        // Alt + Up/Down/Home/End 不再前置额外 ESC
        assertEquals("\u001b[1;3A", encoder.encode(TerminalKeyEvent(KeyEvent.VK_UP, TerminalEvent.ALT_MASK)))
        assertEquals("\u001b[1;3B", encoder.encode(TerminalKeyEvent(KeyEvent.VK_DOWN, TerminalEvent.ALT_MASK)))
        assertEquals("\u001b[1;3H", encoder.encode(TerminalKeyEvent(KeyEvent.VK_HOME, TerminalEvent.ALT_MASK)))
        assertEquals("\u001b[1;3F", encoder.encode(TerminalKeyEvent(KeyEvent.VK_END, TerminalEvent.ALT_MASK)))

        // Ctrl+Backspace / Ctrl+Space / Alt+Enter / Ctrl+Enter / Shift+Enter
        assertEquals("\u0008", encoder.encode(TerminalKeyEvent(KeyEvent.VK_BACK_SPACE, TerminalEvent.CTRL_MASK)))
        assertEquals("\u0000", encoder.encode(TerminalKeyEvent(KeyEvent.VK_SPACE, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b\r", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ENTER, TerminalEvent.ALT_MASK)))
        assertEquals("\n", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ENTER, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[13;2u", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ENTER, TerminalEvent.SHIFT_MASK)))

        // modifyOtherKeys level 1 & 2
        terminal.write("\u001b[>4;1m")
        assertEquals("\u001b[27;5;13~", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ENTER, TerminalEvent.CTRL_MASK)))
        assertEquals("", encoder.encode(TerminalKeyEvent(KeyEvent.VK_C, TerminalEvent.CTRL_MASK)))
        assertEquals(
            "\u001b[27;6;67~",
            encoder.encode(TerminalKeyEvent(KeyEvent.VK_C, TerminalEvent.CTRL_MASK or TerminalEvent.SHIFT_MASK))
        )

        terminal.write("\u001b[>4;2m")
        assertEquals("\u001b[27;5;99~", encoder.encode(TerminalKeyEvent(KeyEvent.VK_C, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[27;5;27~", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ESCAPE, TerminalEvent.CTRL_MASK)))
        // AltGraph 不被 modifyOtherKeys/Kitty 抢走
        assertEquals(
            "",
            encoder.encode(TerminalKeyEvent(KeyEvent.VK_2, TerminalEvent.CTRL_MASK or TerminalEvent.ALT_MASK or TerminalEvent.ALT_GRAPH_MASK, '@'))
        )

        // Kitty 协议双缓冲区栈与 CSI-u 编码
        terminal.write("\u001b[>1u")
        assertEquals("\u001b[27u", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ESCAPE, 0)))
        assertEquals("\u001b[99;5u", encoder.encode(TerminalKeyEvent(KeyEvent.VK_C, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[127;5u", encoder.encode(TerminalKeyEvent(KeyEvent.VK_BACK_SPACE, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[32;5u", encoder.encode(TerminalKeyEvent(KeyEvent.VK_SPACE, TerminalEvent.CTRL_MASK)))

        // 切入备用屏拥有独立栈，退出主屏仍保留
        terminal.write("\u001b[?1049h")
        assertEquals(0, terminal.getTerminalModel().getData(DataKey.KittyKeyboardFlags, 0))
        terminal.write("\u001b[=1;2u")
        assertEquals("\u001b[27u", encoder.encode(TerminalKeyEvent(KeyEvent.VK_ESCAPE, 0)))
        terminal.write("\u001b[<1u\u001b[?1049l")
        assertEquals(1, terminal.getTerminalModel().getData(DataKey.KittyKeyboardFlags, 0))
        terminal.write("\u001b[<1u")
        assertEquals(0, terminal.getTerminalModel().getData(DataKey.KittyKeyboardFlags, 0))
    }

    @Test
    @DisplayName("延迟换行 xenl、?45h 反向换行与 ?7l 关闭自动换行行为")
    fun testDelayedWrapXenlReverseWraparoundAndNoWrap() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 10)

        // 写满最后一列紧跟 CRLF：不产生空行，Line 1 不标记 wrapped
        terminal.write("#".repeat(10) + "\r\nNEXT\r\n")
        val doc = terminal.getDocument()
        assertEquals("#".repeat(10), doc.getScreenLine(1).getText())
        assertFalse(doc.getScreenLine(1).wrapped)
        assertEquals("NEXT", doc.getScreenLine(2).getText())

        // 写满最后一列后 BS + C：覆写倒数第二列为 C，保留最后一列 B
        terminal.write(".".repeat(8) + "AB\bC")
        assertEquals("........CB", doc.getScreenLine(3).getText())
        assertEquals(Position(x = 10, y = 3), terminal.getCursorModel().getPosition())
        assertFalse(doc.getScreenLine(3).wrapped)

        // ?45h 反向换行：跨入下一行第 1 列后再 BS 回到上一行末尾
        terminal.write("\u001b[?45h")
        terminal.write("\u001b[4;1H1234567890X")
        assertEquals(Position(x = 2, y = 5), terminal.getCursorModel().getPosition())
        terminal.write("\b\bY")
        assertEquals("123456789Y", doc.getScreenLine(4).getText())

        // ?7l 关闭自动换行：溢出部分在最后一列原地覆写，不产生新行
        terminal.write("\u001bc\u001b[?7l1234567890XYZ")
        assertEquals("123456789Z", doc.getScreenLine(1).getText())
        assertFalse(doc.getScreenLine(1).wrapped)
        assertEquals(Position(x = 10, y = 1), terminal.getCursorModel().getPosition())
    }

    @Test
    @DisplayName("C1 8-bit 控制字符与 APC/PM/SOS 控制串静默吞并")
    fun testC1EightBitControlsAndIgnoreStrings() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(6, 30)
        val writer = RecordingWriter()
        terminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)

        // 8-bit CSI / OSC / DCS
        terminal.write("\u009b31mRED\u009b0m")
        assertEquals("RED", terminal.getDocument().getScreenLine(1).getText())
        assertEquals(2, terminal.getDocument().getScreenLine(1).styleAt(0).foreground)

        terminal.write("\u009d0;C1Title\u009c")
        assertEquals("C1Title", terminal.getTerminalModel().getData(DataKey.WindowTitle, ""))

        terminal.write("\u0090\$qm\u009c")
        assertEquals(listOf("\u001bP1\$r0m\u001b\\"), writer.writtenStrings())
        writer.writes.clear()

        // 8-bit IND (0x84), NEL (0x85), RI (0x8d), HTS (0x88)
        terminal.write("\u001b[2;5H\u0084")
        assertEquals(Position(x = 5, y = 3), terminal.getCursorModel().getPosition())
        terminal.write("\u0085")
        assertEquals(Position(x = 1, y = 4), terminal.getCursorModel().getPosition())
        terminal.write("\u008d")
        assertEquals(Position(x = 1, y = 3), terminal.getCursorModel().getPosition())

        terminal.write("\u001b[2J\u001b[3g\u001b[1;6H\u0088\u001b[1;1H\t")
        assertEquals(6, terminal.getCursorModel().getPosition().x)

        // 7-bit 与 8-bit APC / PM / SOS 静默吞并，未处理 C1 字节 (0x80/0x91) 不写入文档
        terminal.write("\u001b[2J\u001b[1;1HA")
        terminal.write("\u001b_Ga=T,f=32;AAAA\u001b\\B")
        terminal.write("\u001b^secret\u001b\\C")
        terminal.write("\u001bXpayload\u009cD")
        terminal.write("\u009fignored\u009cE")
        terminal.write("\u0080\u0091F")
        assertEquals("ABCDEF", terminal.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("OSC 4/104 动态调色板与 OSC 10..12/110..112 动态色彩及 RIS 重置")
    fun testDynamicPaletteAndBasicColorsWithRisReset() {
        val terminal = VisualTerminal()
        val model = terminal.getTerminalModel()
        val palette = model.getColorPalette()
        val writer = RecordingWriter()
        model.setData(DataKey.TerminalWriter, writer)

        var paletteEvents = 0
        model.addDataListener(object : DataListener {
            override fun onChanged(key: DataKey<*>, data: Any) {
                if (key == DataKey.PaletteChanged) paletteEvents++
            }
        })

        val origRed = palette.getColor(TerminalColor.Normal.RED)
        val orig200 = palette.getPaletteColor(200)
        val origFg = palette.getColor(TerminalColor.Basic.FOREGROUND)
        val origBg = palette.getColor(TerminalColor.Basic.BACKGROUND)
        val origCursor = palette.getColor(TerminalColor.Cursor.BACKGROUND)

        // OSC 4 设置 ANSI index 1 与 256色 index 200
        terminal.write("\u001b]4;1;rgb:11/22/33\u0007\u001b]4;200;#aabbcc\u001b\\")
        assertEquals(0x112233, palette.getPaletteColor(1))
        assertEquals(0x112233, palette.getColor(TerminalColor.Normal.RED))
        assertEquals(0x112233, palette.getXTerm256Color(2))
        assertEquals(0xaabbcc, palette.getPaletteColor(200))
        assertTrue(paletteEvents >= 2)

        terminal.write("\u001b]4;1;?;200;?\u001b\\")
        assertEquals(
            listOf(
                "\u001b]4;1;rgb:1111/2222/3333\u001b\\",
                "\u001b]4;200;rgb:aaaa/bbbb/cccc\u001b\\",
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // OSC 104;1 仅重置 1，无分号 OSC 104 重置全部 256 调色板
        terminal.write("\u001b]104;1\u0007")
        assertEquals(origRed, palette.getColor(TerminalColor.Normal.RED))
        assertEquals(0xaabbcc, palette.getPaletteColor(200))

        terminal.write("\u001b]104\u001b\\")
        assertEquals(orig200, palette.getPaletteColor(200))

        // OSC 10 / 11 / 12 设色、查询、无分号 OSC 110 / 111 / 112 逐项重置
        terminal.write("\u001b]10;#123456\u001b\\\u001b]11;rgb:0a/0b/0c\u0007\u001b]12;rgb:f/0/f\u001b\\")
        assertEquals(0x123456, palette.getColor(TerminalColor.Basic.FOREGROUND))
        assertEquals(0x0a0b0c, palette.getColor(TerminalColor.Basic.BACKGROUND))
        assertEquals(0xff00ff, palette.getColor(TerminalColor.Cursor.BACKGROUND))

        terminal.write("\u001b]10;?;?;?\u001b\\")
        assertEquals(
            listOf(
                "\u001b]10;rgb:1212/3434/5656\u001b\\",
                "\u001b]11;rgb:0a0a/0b0b/0c0c\u001b\\",
                "\u001b]12;rgb:ffff/0000/ffff\u001b\\",
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        terminal.write("\u001b]110\u0007")
        assertEquals(origFg, palette.getColor(TerminalColor.Basic.FOREGROUND))
        assertEquals(0x0a0b0c, palette.getColor(TerminalColor.Basic.BACKGROUND))

        terminal.write("\u001b]111\u001b\\")
        assertEquals(origBg, palette.getColor(TerminalColor.Basic.BACKGROUND))
        assertEquals(0xff00ff, palette.getColor(TerminalColor.Cursor.BACKGROUND))

        terminal.write("\u001b]112\u0007")
        assertEquals(origCursor, palette.getColor(TerminalColor.Cursor.BACKGROUND))

        // RIS 重置所有动态色与调色板
        terminal.write("\u001b]4;2;#224466\u0007\u001b]10;#654321\u0007")
        terminal.write("\u001bc")
        assertEquals(origFg, palette.getColor(TerminalColor.Basic.FOREGROUND))
        assertNotEquals(0x224466, palette.getPaletteColor(2))
    }

    @Test
    @DisplayName("OSC 52 剪贴板写入、空载荷清空与门控只读查询")
    fun testOsc52WriteClearAndGatedClipboardRead() {
        val terminal = VisualTerminal()
        val model = terminal.getTerminalModel()
        val writer = RecordingWriter()
        model.setData(DataKey.TerminalWriter, writer)

        var fakeClip: String? = "initial"
        model.setData(OperatingSystemCommandProcessor.ClipboardAccessorKey, object : ClipboardAccessor {
            override fun getText(): String? = fakeClip
            override fun setText(text: String) {
                fakeClip = text
            }
        })

        fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

        // 52;c;<base64> 与空选择目标 52;;<base64>
        terminal.write("\u001b]52;c;${b64("hello 世界")}\u0007")
        assertEquals("hello 世界", fakeClip)

        terminal.write("\u001b]52;;${b64("second")}\u001b\\")
        assertEquals("second", fakeClip)

        // 52;c; 清空剪贴板
        terminal.write("\u001b]52;c;\u0007")
        assertEquals("", fakeClip)

        // AllowClipboardWrite = false 阻止写入与清空
        fakeClip = "kept"
        model.setData(DataKey.AllowClipboardWrite, false)
        terminal.write("\u001b]52;c;${b64("blocked")}\u0007\u001b]52;c;\u0007")
        assertEquals("kept", fakeClip)

        // AllowClipboardRead 默认关闭不回包
        terminal.write("\u001b]52;c;?\u0007")
        assertTrue(writer.writes.isEmpty())

        // AllowClipboardRead = true 允许回包且保留终止符
        model.setData(DataKey.AllowClipboardRead, true)
        terminal.write("\u001b]52;c;?\u0007")
        assertEquals(listOf("\u001b]52;c;${b64("kept")}\u0007"), writer.writtenStrings())
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("OSC 133 语义提示符追踪与 OSC 9;4 顶部进度条离屏渲染")
    fun testOsc133SemanticPromptsAndOsc9ProgressBar() {
        setupDesktopAndDb()
        val terminal = object : VisualTerminal() {
            private val self = this
            private val model = object : TerminalModelImpl(self) {
                override fun getMaxRows(): Int = 100
            }

            override fun getTerminalModel(): TerminalModel = model
        }
        val model = terminal.getTerminalModel()
        model.resize(5, 30)

        // OSC 133;A/B/C/D;42 追踪
        terminal.write("\u001b]133;A\u0007$ \u001b]133;B\u0007echo hi\u001b]133;C\u0007\r\nhi\r\n\u001b]133;D;42\u001b\\")
        val tracker = model.getData(DataKey.SemanticPrompts)
        assertEquals(
            listOf(
                SemanticPromptStage.PROMPT_START,
                SemanticPromptStage.COMMAND_INPUT,
                SemanticPromptStage.COMMAND_START,
                SemanticPromptStage.COMMAND_FINISHED,
            ),
            tracker.getMarks().map { it.stage }
        )
        assertEquals(42, tracker.lastMark.exitCode)
        assertEquals(tracker.lastMark, model.getData(DataKey.LastSemanticPromptMark))

        // 滚出屏幕进入回滚区后执行 CSI 3 J 清理历史标记、保留当前屏标记
        for (i in 1..6) {
            terminal.write("out-$i\r\n")
        }
        terminal.write("\u001b]133;A\u0007new")
        val beforeClearCount = tracker.getMarks().size
        terminal.write("\u001b[3J")
        assertTrue(tracker.getMarks().size < beforeClearCount)
        assertTrue(tracker.getMarks().isNotEmpty())
        val expectedLine = terminal.getCursorModel().getPosition().y - 1
        assertEquals(0, terminal.getDocument().getTerminalLineBuffer().getHistoryLineCount())
        assertEquals(expectedLine, tracker.getMarks().last().line)

        // RIS 清空全部语义标记
        terminal.write("\u001bc")
        assertTrue(tracker.getMarks().isEmpty())
        assertEquals(SemanticPromptMark.None, model.getData(DataKey.LastSemanticPromptMark))

        // OSC 9;4 状态机与 DECSTR 重置
        terminal.write("\u001b]9;4;1;50\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.NORMAL, 50), model.getData(DataKey.Progress))
        terminal.write("\u001b]9;4;2;80\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.ERROR, 80), model.getData(DataKey.Progress))
        terminal.write("\u001b]9;4;3\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.INDETERMINATE, 0), model.getData(DataKey.Progress))
        terminal.write("\u001b]9;4;4;30\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.PAUSED, 30), model.getData(DataKey.Progress))
        terminal.write("\u001b[!p")
        assertEquals(TerminalProgress.None, model.getData(DataKey.Progress))

        // 离屏像素验证：顶部 3px 绿色进度条左半边亮绿，9;4;0 隐藏后消失
        SwingUtilities.invokeAndWait {
            model.setData(DataKey.ShowCursor, false)
            val panel = TerminalPanel(null, terminal, RecordingWriter(), fitTerminalToPanel = false)
            val blink = TerminalBlink.createForTest(terminal) { false }
            val display = TerminalDisplay.createForTest(panel, terminal, blink, TestFontConfig())
            try {
                val cw = display.getAverageCharWidth()
                val lh = display.getLineHeight()
                val w = cw * 30
                val h = lh * 5

                terminal.write("\u001b]9;4;1;50\u0007")
                val withBar = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
                    val g = img.createGraphics() as Graphics2D
                    display.renderOffscreen(g, w, h)
                    g.dispose()
                }
                val leftRgb = withBar.getRGB(w / 4, 1)
                val leftG = (leftRgb shr 8) and 0xFF
                val leftR = (leftRgb shr 16) and 0xFF
                assertTrue(leftG > 120 && leftG > leftR, "Expected green progress bar pixel at x=${w / 4}, got=${leftRgb.toUInt().toString(16)}")

                terminal.write("\u001b]9;4;0\u0007")
                val cleared = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
                    val g = img.createGraphics() as Graphics2D
                    display.renderOffscreen(g, w, h)
                    g.dispose()
                }
                val bgRgb = model.getColorPalette().getColor(TerminalColor.Basic.BACKGROUND) and 0xFFFFFF
                assertEquals(bgRgb, cleared.getRGB(w / 4, 1) and 0xFFFFFF)
            } finally {
                blink.dispose()
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    @DisplayName("DECLRMM (?69) 与 DECSLRM 左右边距编辑、滚动与查询")
    fun testDeclrmmAndDecslrmHorizontalMargins() {
        val terminal = VisualTerminal()
        val model = terminal.getTerminalModel()
        val writer = RecordingWriter()
        model.resize(5, 10)
        model.setData(DataKey.TerminalWriter, writer)

        // 未启用 ?69 时，CSI s 是 SCOSC（保存光标），DECRQM ?69 -> 2，DECRQSS $qs -> 0$r
        terminal.write("\u001b[2;4H\u001b[s\u001b[5;1H\u001b[u")
        assertEquals(Position(x = 4, y = 2), terminal.getCursorModel().getPosition())
        terminal.write("\u001b[?69\$p\u001bP\$qs\u001b\\")
        assertEquals(listOf("\u001b[?69;2\$y", "\u001bP0\$r\u001b\\"), writer.writtenStrings())
        writer.writes.clear()

        // 在第 1..2 列和第 9..10 列画固定侧边栏
        terminal.write("\u001b[2J")
        for (r in 1..4) {
            terminal.write("\u001b[${r};1HLL      RR")
        }

        // 启用 DECLRMM ?69h 与 DECSLRM 3..8，验证 DECRQM / DECRQSS
        terminal.write("\u001b[?69h\u001b[3;8s")
        assertEquals(Position(x = 1, y = 1), terminal.getCursorModel().getPosition())
        assertEquals(HorizontalMargin(3, 8), model.getHorizontalMargin())
        terminal.write("\u001b[?69\$p\u001bP\$qs\u001b\\")
        assertEquals(listOf("\u001b[?69;1\$y", "\u001bP1\$r3;8s\u001b\\"), writer.writtenStrings())
        writer.writes.clear()

        // 边距内换行、CR、CUF / CUB 边界
        terminal.write("\u001b[1;3HABCDEFGH")
        val doc = terminal.getDocument()
        assertEquals("LLABCDEF", doc.getScreenLine(1).getText().substring(0, 8))
        assertEquals("RR", doc.getScreenLine(1).getText().substring(8, 10))
        assertEquals("LLGH    RR", doc.getScreenLine(2).getText())

        terminal.write("\r")
        assertEquals(3, terminal.getCursorModel().getPosition().x)
        terminal.write("\u001b[99C")
        assertEquals(8, terminal.getCursorModel().getPosition().x)
        terminal.write("\u001b[99D")
        assertEquals(3, terminal.getCursorModel().getPosition().x)

        // 边距内 ICH / DCH 不破坏右侧 RR 侧栏
        terminal.write("\u001b[2;3H\u001b[1@X")
        assertEquals("LLXGH   RR", doc.getScreenLine(2).getText())
        terminal.write("\u001b[2;3H\u001b[1P")
        assertEquals("LLGH    RR", doc.getScreenLine(2).getText())

        // 边距内 SU / IL / DL 仅在 3..8 列内滚动，侧边栏保持完整
        terminal.write("\u001b[1;4r\u001b[3;3HLINE03\u001b[4;3HLINE04")
        terminal.write("\u001b[1;3H\u001b[1S")
        assertEquals("LLGH    RR", doc.getScreenLine(1).getText())
        assertEquals("LLLINE03RR", doc.getScreenLine(2).getText())
        assertEquals("LLLINE04RR", doc.getScreenLine(3).getText())
        assertEquals("LL      RR", doc.getScreenLine(4).getText())

        terminal.write("\u001b[2;3H\u001b[1L")
        assertEquals("LL      RR", doc.getScreenLine(2).getText())
        assertEquals("LLLINE03RR", doc.getScreenLine(3).getText())
        terminal.write("\u001b[2;3H\u001b[1M")
        assertEquals("LLLINE03RR", doc.getScreenLine(2).getText())

        // DECOM (?6h) + CUP 相对于滚动区与左右边距
        terminal.write("\u001b[?6h\u001b[2;2H")
        assertEquals(Position(x = 4, y = 2), terminal.getCursorModel().getPosition())
        terminal.write("\u001b[1;99H")
        assertEquals(Position(x = 8, y = 1), terminal.getCursorModel().getPosition())

        // 关闭 ?69l 与 DECSTR 重置边距
        terminal.write("\u001b[?69l")
        assertFalse(model.isLeftRightMarginMode())
        assertEquals(HorizontalMargin(1, 10), model.getHorizontalMargin())
        terminal.write("\u001b[?69h\u001b[2;5s\u001b[!p")
        assertFalse(model.isLeftRightMarginMode())
    }

    @Test
    @EnabledIf("desktopAvailable")
    @DisplayName("Sixel 解码、能力查询、切片放置、覆写清理、回滚保留与离屏渲染")
    fun testSixelDecodingQueriesPlacementScrollbackAndRendering() {
        setupDesktopAndDb()
        val terminal = object : VisualTerminal() {
            private val self = this
            private val model = object : TerminalModelImpl(self) {
                override fun getMaxRows(): Int = 100
            }

            override fun getTerminalModel(): TerminalModel = model
        }
        val model = terminal.getTerminalModel()
        model.resize(6, 20)
        model.setData(DataKey.CellSize, TerminalSize(rows = 16, cols = 8))
        val writer = RecordingWriter()
        model.setData(DataKey.TerminalWriter, writer)

        // 1. 能力查询：DA1 (?62;4c), XTSMGRAPHICS (?1/?2), XTWINOPS 14;2t, DECRQM ?80/?8452
        terminal.write("\u001b[c\u001b[?1;1;0S\u001b[?2;1;0S\u001b[14;2t\u001b[?80\$p\u001b[?8452\$p")
        assertEquals(
            listOf(
                "\u001b[?62;4c",
                "\u001b[?1;0;1024S",
                "\u001b[?2;0;160;96S",
                "\u001b[4;96;160t",
                "\u001b[?80;2\$y",
                "\u001b[?8452;2\$y",
            ),
            writer.writtenStrings()
        )
        writer.writes.clear()

        // 2. SixelDecoder 直接单元测试（RGB+RLE+$+-、VT340 HLS、精确光栅高度、P2 透明与不透明）
        val multiBand = SixelDecoder.decode("0;1;0", "#1;2;100;0;0!4~-\$#2;2;0;100;0~~")
        assertNotNull(multiBand)
        assertEquals(4, multiBand.width)
        assertEquals(12, multiBand.height)
        assertEquals(0xFF0000, multiBand.getRGB(0, 0) and 0xFFFFFF)
        assertEquals(0x00FF00, multiBand.getRGB(0, 6) and 0xFFFFFF)

        val hls = SixelDecoder.decode("0;1;0", "#1;1;120;50;100~#2;1;240;50;100~#3;1;0;50;100~")
        assertNotNull(hls)
        assertEquals(0xFF0000, hls.getRGB(0, 0) and 0xFFFFFF)
        assertEquals(0x00FF00, hls.getRGB(1, 0) and 0xFFFFFF)
        assertEquals(0x0000FF, hls.getRGB(2, 0) and 0xFFFFFF)

        val transparentRaster = SixelDecoder.decode("0;1;0", "\"1;1;12;10#1;2;100;0;0!6@")
        assertNotNull(transparentRaster)
        assertEquals(12, transparentRaster.width)
        assertEquals(10, transparentRaster.height)
        assertEquals(0xFFFF0000.toInt(), transparentRaster.getRGB(0, 0))
        assertEquals(0, (transparentRaster.getRGB(11, 9) ushr 24) and 0xFF)

        val opaque = SixelDecoder.decode("0;0;0", "#0;2;0;50;100#1;2;100;0;0@")
        assertNotNull(opaque)
        assertEquals(255, (opaque.getRGB(0, 5) ushr 24) and 0xFF)
        assertEquals(0x0080FF, opaque.getRGB(0, 5) and 0xFFFFFF)

        // 3. 终端放置、?8452 光标模式、局部覆写清理与回滚保留
        val sixel18px = "\u001bP0;1;0q#1;2;100;0;0!16~-!16~-!16~\u001b\\"
        terminal.write(sixel18px)
        val doc = terminal.getDocument()
        assertTrue(doc.getScreenLine(1).hasImages())
        assertTrue(doc.getScreenLine(2).hasImages())
        assertEquals(Position(x = 1, y = 3), terminal.getCursorModel().getPosition())

        // ?8452h：光标留在最后一行图像右侧
        terminal.write("\u001b[?8452h\u001b[4;1H")
        terminal.write("\u001bP0;1;0q#1;2;100;0;0!16~\u001b\\")
        assertTrue(doc.getScreenLine(4).hasImages())
        assertEquals(Position(x = 3, y = 4), terminal.getCursorModel().getPosition())

        // 文本覆写第 1 行清除该行切片，不影响第 2 行切片
        terminal.write("\u001b[1;1HHI")
        assertFalse(doc.getScreenLine(1).hasImages())
        assertTrue(doc.getScreenLine(2).hasImages())

        // 从底行换行推入回滚缓冲区保留图像（避免覆写第 2/4 行），CSI 3 J 清空回滚
        terminal.write("\u001b[6;1H")
        for (i in 1..8) {
            terminal.write("\r\nscroll-$i")
        }
        val lineBuffer = doc.getCurrentTerminalLineBuffer()
        val historyCount = lineBuffer.getHistoryLineCount()
        assertTrue(historyCount > 0)
        var historyHasImage = false
        for (idx in 0 until historyCount) {
            if (lineBuffer.getLineAt(idx).hasImages()) {
                historyHasImage = true
                break
            }
        }
        assertTrue(historyHasImage)
        terminal.write("\u001b[3J")
        assertEquals(0, lineBuffer.getHistoryLineCount())

        // 4. 离屏像素级渲染验证：红/蓝 Sixel 直接绘入 TerminalDisplay
        SwingUtilities.invokeAndWait {
            val renderTerm = VisualTerminal()
            renderTerm.getTerminalModel().resize(6, 20)
            renderTerm.getTerminalModel().setData(DataKey.ShowCursor, false)
            val panel = TerminalPanel(null, renderTerm, RecordingWriter(), fitTerminalToPanel = false)
            val blink = TerminalBlink.createForTest(renderTerm) { false }
            val display = TerminalDisplay.createForTest(panel, renderTerm, blink, TestFontConfig())
            try {
                val cw = display.getAverageCharWidth()
                val lh = display.getLineHeight()
                val w = cw * 20
                val h = lh * 6

                // 先渲染一次以同步真实 CellSize
                BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
                    val g = img.createGraphics() as Graphics2D
                    display.renderOffscreen(g, w, h)
                    g.dispose()
                }

                renderTerm.write("\u001bP0;1;0q#1;2;100;0;0!10~-#2;2;0;0;100!10~\u001b\\")
                val rendered = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
                    val g = img.createGraphics() as Graphics2D
                    display.renderOffscreen(g, w, h)
                    g.dispose()
                }
                assertEquals(0xFF0000, rendered.getRGB(2, 2) and 0xFFFFFF)
                assertEquals(0x0000FF, rendered.getRGB(2, 8) and 0xFFFFFF)
            } finally {
                blink.dispose()
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    @DisplayName("清屏动作同时清除屏幕内容、回滚历史并复位光标")
    fun testClearScreenClearsScreenHistoryAndHomesCursor() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 30)
        for (i in 1..7) {
            terminal.write("连接提示第 $i 行\r\n")
        }
        assertTrue(terminal.getDocument().getCurrentTerminalLineBuffer().getBufferCount() > 0)
        assertNotEquals(Position(1, 1), terminal.getCursorModel().getPosition())

        terminal.clearScreenAndHistory()

        assertEquals(0, terminal.getDocument().getCurrentTerminalLineBuffer().getBufferCount())
        assertEquals(Position(1, 1), terminal.getCursorModel().getPosition())
        for (row in 1..5) {
            assertEquals("", terminal.getDocument().getScreenLine(row).getText())
        }
    }

    @Test
    @DisplayName("跨 PTY 分包边界的 Unicode 组合字符、VS16 与 ZWJ 不丢失")
    fun testCrossChunkCombiningMarksVs16AndZwj() {
        // 1. ❤️X 分两次写入与单次写入完全一致
        val singleHeart = VisualTerminal()
        singleHeart.getTerminalModel().resize(5, 20)
        singleHeart.write("❤️X")

        val splitHeart = VisualTerminal()
        splitHeart.getTerminalModel().resize(5, 20)
        splitHeart.write("❤")
        splitHeart.write("\uFE0FX")
        assertEquals(Position(x = 4, y = 1), singleHeart.getCursorModel().getPosition())
        assertEquals(singleHeart.getCursorModel().getPosition(), splitHeart.getCursorModel().getPosition())
        assertEquals(
            singleHeart.getDocument().getScreenLine(1).getText(),
            splitHeart.getDocument().getScreenLine(1).getText()
        )

        // 2. 分批写入 e + \u0301 合并为单个组合字符
        val accentTerm = VisualTerminal()
        accentTerm.getTerminalModel().resize(5, 20)
        accentTerm.write("e")
        accentTerm.write("\u0301")
        assertEquals("é", accentTerm.getDocument().getScreenLine(1).getText())
        assertEquals(Position(x = 2, y = 1), accentTerm.getCursorModel().getPosition())

        // 3. 10 列写满后单独抵达组合符不提前触发换行
        val edgeTerm = VisualTerminal()
        edgeTerm.getTerminalModel().resize(5, 10)
        edgeTerm.write("1234567890")
        edgeTerm.write("\u0301")
        assertEquals(Position(x = 10, y = 1), edgeTerm.getCursorModel().getPosition())
        assertTrue(edgeTerm.getDocument().getCurrentTerminalLineBuffer().pendingWrap)
        assertEquals("1234567890\u0301", edgeTerm.getDocument().getScreenLine(1).getText())
        edgeTerm.write("A")
        assertEquals("A", edgeTerm.getDocument().getScreenLine(2).getText())

        // 4. 分批抵达的 ZWJ 序列保持完整
        val zwjTerm = VisualTerminal()
        zwjTerm.getTerminalModel().resize(5, 20)
        zwjTerm.write("👨")
        zwjTerm.write("\u200D💻A")
        assertEquals(Position(x = 4, y = 1), zwjTerm.getCursorModel().getPosition())
        assertEquals("👨‍💻A", zwjTerm.getDocument().getScreenLine(1).getText())

        val zwjSplitTerm = VisualTerminal()
        zwjSplitTerm.getTerminalModel().resize(5, 20)
        zwjSplitTerm.write("👨\u200D")
        zwjSplitTerm.write("💻B")
        assertEquals(Position(x = 4, y = 1), zwjSplitTerm.getCursorModel().getPosition())
        assertEquals("👨‍💻B", zwjSplitTerm.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("窗口缩放后重算延迟换行 pendingWrap 并保持宽字符完整")
    fun testResizeRecalculatesPendingWrapAndPreservesWideChars() {
        // 场景 1：10 列写满扩到 12 列后继续写入留在第一行
        val widenTerm = VisualTerminal()
        widenTerm.getTerminalModel().resize(5, 10)
        widenTerm.write("1234567890")
        widenTerm.getTerminalModel().resize(5, 12)
        widenTerm.write("X")
        assertEquals("1234567890X", widenTerm.getDocument().getScreenLine(1).getText())
        assertEquals("", widenTerm.getDocument().getScreenLine(2).getText())

        // 场景 2：12 列末含宽字符缩到 10 列后，宽字符整字折至第二行且光标与后续写入对齐
        val narrowTerm = VisualTerminal()
        narrowTerm.getTerminalModel().resize(5, 12)
        narrowTerm.write("123456789中Z")
        narrowTerm.getTerminalModel().resize(5, 10)
        val doc = narrowTerm.getDocument()
        assertEquals("123456789", doc.getScreenLine(1).getText())
        assertTrue(doc.getScreenLine(1).wrapped)
        assertEquals("中Z", doc.getScreenLine(2).getText())
        assertFalse(doc.getScreenLine(2).wrapped)
        assertEquals(Position(x = 4, y = 2), narrowTerm.getCursorModel().getPosition())
        narrowTerm.write("Q")
        assertEquals("中ZQ", doc.getScreenLine(2).getText())
        assertEquals("", doc.getScreenLine(3).getText())
    }

    @Test
    @DisplayName("在宽字符右半格插入字符后关闭插入覆写不误删新输入字符")
    fun testInsertAtWideCharRightHalfPreservesInsertedText() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 20)
        terminal.write("中ABC")
        terminal.write("\u001b[1;2H\u001b[4hX\u001b[4lY")
        assertEquals(" XYABC", terminal.getDocument().getScreenLine(1).getText())

        // 开启左右边距 (DECSLRM 1..6) 时，第 6 列 D 被推出右边界，边界外第 7 列 E 保持不变
        terminal.write("\u001b[2J\u001b[1;1H中ABCDE")
        terminal.write("\u001b[?69h\u001b[1;6s\u001b[1;2H\u001b[4hX\u001b[4lY")
        assertEquals(" XYABCE", terminal.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("插入模式-字素扩宽时保留后续文字并遵守右边距")
    fun testInsertExpandingGrapheme() {
        for (chunks in listOf(listOf("❤️"), listOf("❤", "\uFE0F"))) {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(5, 10)
            terminal.write("ABC\r\u001b[4h")
            chunks.forEach(terminal::write)
            assertEquals("❤️ABC", terminal.getDocument().getScreenLine(1).getText())
            assertEquals(Position(x = 3, y = 1), terminal.getCursorModel().getPosition())
        }
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 10)
        terminal.write("ABCDEFG\r\u001b[?69h\u001b[1;6s\u001b[4h❤")
        terminal.write("\uFE0F")
        assertEquals("❤️ABCDG", terminal.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("终端字素-在各 UTF-16 边界分包和单次写入保持相同的单元格与光标")
    fun testGraphemeAcrossBoundaries() {
        for (grapheme in listOf("👋🏻", "🇨🇳", "❤️‍🔥", "👨‍👩‍👧‍👦", "1️⃣", "e\u0301", "✅\uFE0E")) {
            for (prefix in listOf("", "12345678", "123456789")) {
                val single = VisualTerminal()
                single.getTerminalModel().resize(5, 10)
                single.write(prefix + grapheme + "X")
                for (i in 1 until grapheme.length) {
                    val split = VisualTerminal()
                    split.getTerminalModel().resize(5, 10)
                    split.write(prefix + grapheme.substring(0, i))
                    split.write(grapheme.substring(i) + "X")
                    val context = "输入 $prefix$grapheme 分包位置 $i"
                    assertEquals(single.getCursorModel().getPosition(), split.getCursorModel().getPosition(), context)
                    for (row in 1..2) {
                        val expected = single.getDocument().getScreenLine(row)
                        val actual = split.getDocument().getScreenLine(row)
                        assertEquals(expected.getText(), actual.getText(), context)
                        assertEquals(
                            expected.renderedCells().map { it.text to it.width },
                            actual.renderedCells().map { it.text to it.width },
                            context
                        )
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("终端字素-行首孤立连接符不吞掉后续文字")
    fun testLeadingJoiner() {
        val terminal = VisualTerminal()
        terminal.write("\u200DABC")
        assertEquals("ABC", terminal.getDocument().getScreenLine(1).getText())
        assertEquals(Position(x = 4, y = 1), terminal.getCursorModel().getPosition())
    }

    @Test
    @DisplayName("禁止自动换行-区分刚到末列和刚写完末列")
    fun testCombiningAtNoWrapEdge() {
        val cases = listOf("12345678e" to "12345678é", "12345678ae" to "12345678aé", "12345678abe" to "12345678aé")
        for ((text, expected) in cases) {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(5, 10)
            terminal.write("\u001b[?7l$text")
            terminal.write("\u0301")
            assertEquals(expected, terminal.getDocument().getScreenLine(1).getText())
            assertEquals(Position(x = 10, y = 1), terminal.getCursorModel().getPosition())
        }
    }

    @Test
    @DisplayName("禁止自动换行-仅改变高度时主屏和备用屏保留末列组合位置")
    fun testNoWrapCombiningAfterHeightChange() {
        for (screen in listOf("", "\u001b[?1049h")) {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(5, 10)
            terminal.write(screen + "\u001b[?7l12345678ae")
            terminal.getTerminalModel().resize(6, 10)
            terminal.write("\u0301")
            assertEquals("12345678aé", terminal.getDocument().getScreenLine(1).getText())
        }
    }

    @Test
    @DisplayName("终端字素-VS15 分包缩窄时恢复被挤出的文字和行尾位置")
    fun testNarrowGraphemeAfterSplit() {
        for (mode in listOf("", "\u001b[4h", "\u001b[?7l")) {
            for (col in listOf(1, 9, 10)) {
                val setup = "ABCDEFGHIJ\r\nabcdef\r\u001b[1;" + col + "H" + mode
                val single = VisualTerminal()
                val split = VisualTerminal()
                for (terminal in listOf(single, split)) {
                    terminal.getTerminalModel().resize(5, 10)
                    terminal.write(setup)
                }
                single.write("✅\uFE0E")
                split.write("✅")
                split.write("\uFE0E")
                assertEquals(single.getDocument().getText(), split.getDocument().getText())
                assertEquals(single.getCursorModel().getPosition(), split.getCursorModel().getPosition())
            }
        }
    }

    @Test
    @DisplayName("终端字素-VS15 在滚动区末行抵达时保留首行与回滚历史")
    fun testNarrowGraphemeAtBottom() {
        for (screen in listOf("", "\u001b[?1049h")) {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(5, 10)
            terminal.write(screen + "abc\u001b[5;1H123456789✅")
            terminal.write("\uFE0E")
            val document = terminal.getDocument()
            assertEquals("abc", document.getScreenLine(1).getText())
            assertEquals("123456789✅\uFE0E", document.getScreenLine(5).getText())
            assertEquals(0, document.getCurrentTerminalLineBuffer().getBufferCount())
            assertEquals(Position(x = 10, y = 5), terminal.getCursorModel().getPosition())
        }
    }

    @Test
    @DisplayName("终端字素-历史已满时只对最终确认的滚屏发布溢出事件")
    fun testNarrowGraphemeWithFullHistory() {
        for (narrow in listOf(true, false)) {
            val terminal = object : VisualTerminal() {
                private val self = this
                private val model = object : TerminalModelImpl(self) {
                    override fun getMaxRows(): Int = 2
                }
                override fun getTerminalModel(): TerminalModel = model
            }
            var overflow = 0
            terminal.getTerminalModel().resize(5, 10)
            terminal.getTerminalModel().addDataListener(object : DataListener {
                override fun onChanged(key: DataKey<*>, data: Any) {
                    if (key == DocumentImpl.OverflowLines) overflow += data as Int
                }
            })
            terminal.write("A\r\nB\r\nC\r\nD\r\nE\r\nF\r\n123456789✅")
            terminal.write(if (narrow) "\uFE0E" else "X")
            val doc = terminal.getDocument()
            assertEquals(2, doc.getCurrentTerminalLineBuffer().getBufferCount())
            assertEquals(if (narrow) "A" else "B", doc.getLine(1).getText())
            assertEquals(if (narrow) 0 else 1, overflow)
        }
    }

    @Test
    @DisplayName("窗口缩放-备用屏扩宽后继续写入并在缩小时限制行列")
    fun testAlternateBufferResize() {
        val terminal = VisualTerminal()
        val model = terminal.getTerminalModel()
        model.resize(6, 10)
        terminal.write("\u001b[?1049h1234567890")
        model.resize(6, 12)
        terminal.write("X")
        assertEquals("1234567890X", terminal.getDocument().getScreenLine(1).getText())
        terminal.write("\u001b[6;12H")
        model.resize(5, 10)
        assertEquals(Position(x = 10, y = 5), terminal.getCursorModel().getPosition())
        terminal.write("Q")
        assertEquals('Q', terminal.getDocument().getScreenLine(5).charAt(9))
    }

    @Test
    @DisplayName("窗口缩放-整字折行的空位不进入正文且保留显式空格")
    fun testWideWrapPadding() {
        for (text in listOf("123456789中Z", "123456789 中Z", "123456789❤️Z")) {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(5, 10)
            terminal.write(text)
            terminal.getTerminalModel().resize(5, if (' ' in text) 13 else 12)
            assertEquals(text, terminal.getDocument().getScreenLine(1).getText())
            assertEquals("", terminal.getDocument().getScreenLine(2).getText())
        }
    }

    @Test
    @DisplayName("窗口缩放-定位到空白列不触发延迟换行，写满新列宽仍换行")
    fun testResizeCursorInBlankColumns() {
        for (col in 10..12) {
            val terminal = VisualTerminal()
            terminal.getTerminalModel().resize(5, 12)
            terminal.write("abc\u001b[1;" + col + "H")
            terminal.getTerminalModel().resize(5, 10)
            terminal.write("X")
            assertEquals("abc      X", terminal.getDocument().getScreenLine(1).getText())
        }
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 12)
        terminal.write("1234567890")
        terminal.getTerminalModel().resize(5, 10)
        terminal.write("X")
        assertEquals("X", terminal.getDocument().getScreenLine(2).getText())
    }

    @Test
    @DisplayName("Kitty 键盘协议仅存储并上报已实现的 disambiguate 能力位")
    fun testKittyKeyboardOnlyReportsSupportedFlags() {
        val terminal = VisualTerminal()
        val writer = RecordingWriter()
        terminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)

        terminal.write("\u001b[>8u\u001b[?u")
        terminal.write("\u001b[>31u\u001b[?u")
        terminal.write("\u001b[=15;2u\u001b[?u")
        assertEquals(
            listOf(
                "\u001b[?0u",
                "\u001b[?1u",
                "\u001b[?1u",
            ),
            writer.writtenStrings()
        )
    }
}
