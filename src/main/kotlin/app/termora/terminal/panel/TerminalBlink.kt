package app.termora.terminal.panel

import app.termora.Disposable
import app.termora.database.DatabaseManager
import java.util.concurrent.atomic.AtomicBoolean
import app.termora.terminal.Terminal
import app.termora.terminal.VisualTerminal
import app.termora.terminal.DataKey
import app.termora.terminal.DataListener

class TerminalBlink private constructor(
    terminal: Terminal,
    private val cursorBlinkEnabled: () -> Boolean,
) : Disposable {

    constructor(terminal: Terminal) : this(
        terminal,
        { DatabaseManager.getInstance().terminal.cursorBlink },
    )

    companion object {
        @Volatile
        private var globalBlink = true

        internal fun toggleGlobalBlink() {
            globalBlink = !globalBlink
        }

        internal fun setGlobalBlinkForTest(value: Boolean) {
            globalBlink = value
        }

        internal fun createForTest(
            terminal: Terminal,
            cursorBlinkEnabled: () -> Boolean,
        ): TerminalBlink {
            return TerminalBlink(terminal, cursorBlinkEnabled)
        }
    }

    private val isDisposed = AtomicBoolean(false)

    @Volatile
    private var _cursorBlink = true

    @Volatile
    private var lastResetTimeNanos = System.nanoTime()

    /**
     * 返回 true 表示可以显示某些内容 [TextStyle.blink]
     */
    val blink get() = globalBlink

    /**
     * 这个与 [blink] 不同的是它是控制光标的
     */
    val cursorBlink: Boolean
        get() = if (cursorBlinkEnabled()) _cursorBlink else true

    init {
        reset()

        // 如果有写入，那么显示光标 N 秒
        terminal.getTerminalModel().addDataListener(object : DataListener {
            override fun onChanged(key: DataKey<*>, data: Any) {
                // 写入后，重置光标
                if (key == VisualTerminal.Written) {
                    reset()
                } else if (key == TerminalPanel.Focused) {
                    // 获取焦点的一瞬间则立即重置
                    if (data == true) {
                        reset()
                    }
                }
            }
        })
    }

    private fun reset() {
        if (isDisposed.get()) {
            return
        }
        _cursorBlink = true
        lastResetTimeNanos = System.nanoTime()
    }

    internal fun tickCursorBlink(nowNanos: Long): Boolean {
        if (isDisposed.get()) {
            return false
        }
        if (!cursorBlinkEnabled()) {
            val changed = !_cursorBlink
            _cursorBlink = true
            return changed
        }
        if (nowNanos - lastResetTimeNanos < 500_000_000L) {
            val changed = !_cursorBlink
            _cursorBlink = true
            return changed
        }
        _cursorBlink = !_cursorBlink
        return true
    }

    override fun dispose() {
        isDisposed.compareAndSet(false, true)
    }
}
