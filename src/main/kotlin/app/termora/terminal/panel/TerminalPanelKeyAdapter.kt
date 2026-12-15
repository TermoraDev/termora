package app.termora.terminal.panel

import app.termora.actions.TerminalCopyAction
import app.termora.keymap.KeyShortcut
import app.termora.keymap.KeymapManager
import app.termora.plugin.internal.AltKeyModifier
import app.termora.terminal.ControlCharacters
import app.termora.terminal.DataKey
import app.termora.terminal.Terminal
import com.formdev.flatlaf.util.SystemInfo
import org.slf4j.LoggerFactory
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

class TerminalPanelKeyAdapter(
    private val terminalPanel: TerminalPanel,
    private val terminal: Terminal,
    private val writer: TerminalWriter
) : KeyAdapter() {

    companion object {
        private const val ASCII_ESC = 27.toChar()
        private val log = LoggerFactory.getLogger(TerminalPanelKeyAdapter::class.java)
    }

    private val activeKeymap get() = KeymapManager.getInstance().getActiveKeymap()
    private var isIgnoreKeyTyped = false

    override fun keyTyped(e: KeyEvent) {
        // 如果忽略并且不是正常字符
        if (isIgnoreKeyTyped || Character.isISOControl(e.keyChar)) {
            return
        }

        terminal.getSelectionModel().clearSelection()
        writer.write(TerminalWriter.WriteRequest.fromKeyboard("${e.keyChar}".toByteArray(writer.getCharset())))
        terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)

    }

    override fun keyPressed(e: KeyEvent) {
        // 重置
        isIgnoreKeyTyped = false

        try {
            // 处理
            doKeyPressed(e)
        } catch (e: Exception) {
            if (log.isErrorEnabled) {
                log.error(e.message, e)
            }
            // https://github.com/TermoraDev/termora/issues/388
            terminal.getSelectionModel().clearSelection()
            terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)
            return
        }

        // 如果已经处理，那么忽略 keyTyped 事件
        if (e.isConsumed) {
            isIgnoreKeyTyped = true
        }
    }

    private fun doKeyPressed(e: KeyEvent) {
        if (e.isConsumed) return

        // remove all toast
        if (e.keyCode == KeyEvent.VK_ESCAPE) {
            terminalPanel.hideToast()
        }

        val keyStroke = KeyStroke.getKeyStrokeForEvent(e)
        val keymapActions = activeKeymap.getActionIds(KeyShortcut(keyStroke))
        for (action in terminalPanel.getTerminalActions()) {
            if (action.test(keyStroke, e)) {
                action.actionPerformed(e)
                return
            }
        }

        // https://github.com/TermoraDev/termora/issues/52
        if (SystemInfo.isWindows && e.keyCode == KeyEvent.VK_TAB && isCtrlPressedOnly(e)) {
            return
        }

        // 如果命中了全局快捷键，那么不交由 KeyEncoder/Kitty/modifyOtherKeys 处理
        val copyShortcutWithoutSelection =
            keymapActions.contains(TerminalCopyAction.COPY) && terminal.getSelectionModel().hasSelection().not()
        if (keyStroke.modifiers != 0 && keymapActions.isNotEmpty() && !copyShortcutWithoutSelection) {
            return
        }

        // 按按键事件识别 Ctrl+C，而不是比对 0x03：Kitty/modifyOtherKeys 下它会被编码成 CSI 序列
        val interrupt = isInterruptKey(e)
        val encode = terminal.getKeyEncoder().encode(AWTTerminalKeyEvent(e))
        if (encode.isNotEmpty()) {
            terminal.getSelectionModel().clearSelection()
            writer.write(TerminalWriter.WriteRequest.fromKeyboard(encode.toByteArray(writer.getCharset()), interrupt))
            // scroll to bottom
            terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)
            e.consume()
            return
        }

        // https://github.com/TermoraDev/termora/issues/865
        val modifier = terminal.getTerminalModel().getData(DataKey.AltModifier, AltKeyModifier.EightBit)
        // https://github.com/TermoraDev/termora/issues/331
        if (isAltPressedOnly(e) && Character.isDefined(e.keyChar) && modifier == AltKeyModifier.CharactersPrecededByESC) {
            val c = String(charArrayOf(ASCII_ESC, simpleMapKeyCodeToChar(e)))
            writer.write(TerminalWriter.WriteRequest.fromKeyboard(c.toByteArray(writer.getCharset())))
            // scroll to bottom
            terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)
            e.consume()
            return
        }

        val keyChar = mapKeyChar(e)
        if (Character.isISOControl(keyChar)) {
            terminal.getSelectionModel().clearSelection()
            writer.write(TerminalWriter.WriteRequest.fromKeyboard("$keyChar".toByteArray(writer.getCharset()), interrupt))
            e.consume()
            terminal.getScrollingModel().scrollTo(Int.MAX_VALUE)
        }

    }

    /** 仅 Ctrl+C（不含 Shift/Alt/Meta/AltGr），用于中止进行中的大段粘贴 */
    private fun isInterruptKey(e: KeyEvent): Boolean {
        val mask = KeyEvent.CTRL_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK or KeyEvent.ALT_DOWN_MASK or
                KeyEvent.META_DOWN_MASK or KeyEvent.ALT_GRAPH_DOWN_MASK
        return e.keyCode == KeyEvent.VK_C && (e.modifiersEx and mask) == KeyEvent.CTRL_DOWN_MASK
    }

    private fun mapKeyChar(e: KeyEvent): Char {
        if (Character.isISOControl(e.keyChar)) {
            return e.keyChar
        }

        val isCtrlPressedOnly = isCtrlPressedOnly(e)

        // https://github.com/TermoraDev/termora/issues/478
        if (isCtrlPressedOnly && e.keyCode == KeyEvent.VK_OPEN_BRACKET) {
            return ControlCharacters.ESC
        }

        return e.keyChar
    }

    private fun isCtrlPressedOnly(e: KeyEvent): Boolean {
        val modifiersEx = e.modifiersEx
        return (modifiersEx and InputEvent.ALT_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.ALT_GRAPH_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.CTRL_DOWN_MASK) != 0
                && (modifiersEx and InputEvent.SHIFT_DOWN_MASK) == 0
    }

    private fun isAltPressedOnly(e: KeyEvent): Boolean {
        val modifiersEx = e.modifiersEx
        return (modifiersEx and InputEvent.ALT_DOWN_MASK) != 0
                && (modifiersEx and InputEvent.ALT_GRAPH_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.CTRL_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.SHIFT_DOWN_MASK) == 0
    }


    private fun simpleMapKeyCodeToChar(e: KeyEvent): Char {
        // zsh requires proper case of letter
        if (e.isShiftDown) return Character.toUpperCase(e.keyCode.toChar())
        return Character.toLowerCase(e.keyCode.toChar())
    }

}
