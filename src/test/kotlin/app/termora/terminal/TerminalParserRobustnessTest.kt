package app.termora.terminal

import app.termora.terminal.panel.TerminalWriter
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import javax.swing.JComponent
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 解析器健壮性与滚动区/保存光标/重排等 xterm 语义的回归测试 */
class TerminalParserRobustnessTest {

    private class RecordingWriter : TerminalWriter {
        val writes = mutableListOf<TerminalWriter.WriteRequest>()
        override fun onMounted(c: JComponent) {}
        override fun write(request: TerminalWriter.WriteRequest) {
            writes.add(request)
        }

        override fun resize(rows: Int, cols: Int) {}
        fun strings() = writes.map { String(it.buffer, Charsets.UTF_8) }
    }

    private fun newTerminal(rows: Int = 24, cols: Int = 80): VisualTerminal {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(rows, cols)
        return terminal
    }

    private fun VisualTerminal.line(row: Int) = getDocument().getScreenLine(row)
    private fun VisualTerminal.cursor() = getCursorModel().getPosition()

    @Test
    @DisplayName("OSC/DCS 处理抛出异常后解析器恢复，后续输出仍可显示")
    fun testParserRecoversAfterFailingOscAndDcs() {
        val terminal = newTerminal()
        // Properties.load 对非法 \\u 转义抛出 IllegalArgumentException
        terminal.write("\u001b]1337;\\uZZ\u0007hello")
        assertEquals("hello", terminal.line(1).getText())

        terminal.write("\r\n\u001b]1337;CurrentDir=\\u\u001b\\world")
        assertEquals("world", terminal.line(2).getText())
    }

    @Test
    @DisplayName("OSC 52 查询的 selection 含非法字符时拒绝，不回显到 PTY")
    fun testOsc52RejectsSelectionWithInjectedCharacters() {
        val terminal = newTerminal()
        val model = terminal.getTerminalModel()
        val writer = RecordingWriter()
        model.setData(DataKey.TerminalWriter, writer)
        model.setData(DataKey.AllowClipboardRead, true)

        terminal.write("\u001b]52;c\rtouch /tmp/pwned\r;?\u0007")
        assertTrue(writer.writes.isEmpty())
    }

    @Test
    @DisplayName("DECANM：?2h 为 ANSI 模式、?2l 进入 VT52，DECRQM 默认回报已置位")
    fun testDecanmPolarityAndDecrqm() {
        val terminal = newTerminal()
        val model = terminal.getTerminalModel()
        val writer = RecordingWriter()
        model.setData(DataKey.TerminalWriter, writer)

        terminal.write("\u001b[?2\$p")
        assertEquals(listOf("\u001b[?2;1\$y"), writer.strings())
        assertTrue(writer.writes.all { it.reply })

        terminal.write("\u001b[?2h")
        assertFalse(model.getData(DataKey.VT52Mode, false))
        terminal.write("\u001b[?2l")
        assertTrue(model.getData(DataKey.VT52Mode, false))
        terminal.write("\u001b<")
        assertFalse(model.getData(DataKey.VT52Mode, false))
    }

    @Test
    @DisplayName("ESC # 8 跨读取边界仍执行 DECALN，ESC # 后接非数字不影响后续字符")
    fun testTwoCharEscapeSequenceSplitAcrossReads() {
        val terminal = newTerminal(5, 10)
        terminal.write("\u001b#")
        terminal.write("8")
        assertEquals("E".repeat(10), terminal.line(1).getText())
        assertEquals("E".repeat(10), terminal.line(5).getText())

        val other = newTerminal(5, 10)
        other.write("\u001b#Aok")
        assertEquals("ok", other.line(1).getText())
    }

    @Test
    @DisplayName("备用屏幕内的 DECSC 不覆盖 ?1049h 保存的主屏幕光标，DECRC 恢复的字符集与后续修改隔离")
    fun testAlternateScreenHasSeparateSavedCursor() {
        val terminal = newTerminal()
        terminal.write("\u001b[20;5H\u001b[?1049h\u001b[3;1H\u001b7\u001b[?1049l")
        assertEquals(Position(x = 5, y = 20), terminal.cursor())

        val model = terminal.getTerminalModel()
        terminal.write("\u001b7\u001b8\u001b(0\u001b8")
        val charset = model.getData(DataKey.GraphicCharacterSet)
        assertEquals(
            app.termora.terminal.CharacterSet.USASCII,
            charset.characterSets[app.termora.terminal.Graphic.G0]
        )
    }

    @Test
    @DisplayName("光标在滚动区外时 LF/IND 只下移且不越过屏幕底部，不滚动区域")
    fun testLineFeedOutsideScrollingRegion() {
        val terminal = newTerminal(24, 20)
        terminal.write("top\u001b[1;20r\u001b[23;1H")
        terminal.write("\n")
        assertEquals(24, terminal.cursor().y)
        terminal.write("\n\u001bD\u0084")
        assertEquals(24, terminal.cursor().y)
        assertEquals("top", terminal.line(1).getText())

        // 区域底行仍正常滚动
        terminal.write("\u001b[20;1H\n")
        assertEquals(20, terminal.cursor().y)
        assertEquals("", terminal.line(1).getText())
    }

    @Test
    @DisplayName("光标位于未增长的屏幕行时 IL 不抛异常也不丢失已有行")
    fun testInsertLinesBelowLazilyGrownScreen() {
        val terminal = newTerminal(24, 20)
        terminal.write("a\r\nb\r\nc")
        terminal.write("\u001b[10;1H\u001b[L")
        assertEquals("a", terminal.line(1).getText())
        assertEquals("b", terminal.line(2).getText())
        assertEquals("c", terminal.line(3).getText())
    }

    @Test
    @DisplayName("ED 0/1、EL 2 清除换行标记，避免重排时拼接无关行")
    fun testEraseClearsWrappedFlag() {
        val terminal = newTerminal(5, 10)
        terminal.write("x".repeat(25))
        assertTrue(terminal.line(1).wrapped)
        terminal.write("\u001b[1;1H\u001b[J")
        assertFalse(terminal.line(1).wrapped)
        assertFalse(terminal.line(2).wrapped)

        terminal.write("\u001b[1;1H" + "y".repeat(15))
        assertTrue(terminal.line(1).wrapped)
        terminal.write("\u001b[1;1H\u001b[2K")
        assertFalse(terminal.line(1).wrapped)
    }

    @Test
    @DisplayName("首格为空但后面有文字时 getText 仍返回文本")
    fun testGetTextWithLeadingNullCell() {
        val line = TerminalLine(listOf(Char.Null to TextStyle.Default, 'a' to TextStyle.Default))
        assertEquals(" a", line.getText())
        assertEquals("", TerminalLine.createBlank(5).getText())
    }

    @Test
    @DisplayName("重排合并/切分行时保留 Sixel 图像切片并平移到新列")
    fun testAppendFromKeepsImageSlices() {
        val image = app.termora.terminal.TerminalImage(1, java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_ARGB))
        val src = TerminalLine(List(4) { 'a' to TextStyle.Default })
        src.addImageSlice(app.termora.terminal.TerminalImageSlice(image, 1, 2, 0, 8, 8))
        val merged = TerminalLine(List(3) { 'b' to TextStyle.Default })
        merged.appendFrom(src, 0, 4)
        val slice = merged.imageSlices()!!.single()
        assertEquals(4, slice.startCol)
        assertEquals(2, slice.colCount)
    }

    @Test
    @DisplayName("调整列数重排后 OSC 133 提示标记仍指向提示符所在行")
    fun testSemanticPromptMarksRemappedOnReflow() {
        val terminal = newTerminal(10, 10)
        terminal.write("x".repeat(25) + "\r\n\u001b]133;A\u0007$ ")
        val tracker = terminal.getTerminalModel().getData(DataKey.SemanticPrompts)
        assertEquals(3, tracker.lastMark.line)

        terminal.getTerminalModel().resize(10, 30)
        val mark = tracker.lastMark
        assertEquals(1, mark.line)
        assertEquals(1, mark.col)
        assertTrue(terminal.getDocument().getLine(mark.line + 1).getText().startsWith("$"))
    }
}
