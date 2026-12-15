package app.termora.terminal.panel

import app.termora.Disposable
import app.termora.I18n
import javax.swing.Timer
import kotlin.reflect.cast
import app.termora.terminal.VisualTerminal
import app.termora.terminal.DataKey
import app.termora.terminal.DataListener
import app.termora.terminal.TerminalModel
import app.termora.terminal.ScrollingModel
import app.termora.terminal.SelectionModel

class TerminalPanelRepaintListener internal constructor(
    private val terminalPanel: TerminalPanel,
    private val onRepaint: () -> Unit,
) : DataListener, Disposable {

    constructor(terminalPanel: TerminalPanel) : this(terminalPanel, { terminalPanel.repaintImmediate() })

    companion object {
        private val immediateKeys = setOf(
            TerminalPanel.Debug,
            SelectionModel.Selection,
            TerminalModel.Resize,
            DataKey.Progress,
        )
        private val syncDeferredKeys = setOf(
            VisualTerminal.Written,
            DataKey.CursorStyle,
            ScrollingModel.Scroll,
            DataKey.PaletteChanged,
        )
        private const val SYNC_OUTPUT_TIMEOUT_MS = 100
    }

    @Volatile
    private var synchronizedOutput = false

    @Volatile
    private var deferredRepaint = false

    private val safetyTimer = Timer(SYNC_OUTPUT_TIMEOUT_MS) {
        synchronizedOutput = false
        if (deferredRepaint) {
            deferredRepaint = false
            onRepaint()
        }
    }.apply {
        isRepeats = false
    }

    override fun onChanged(key: DataKey<*>, data: Any) {
        if (key == DataKey.SynchronizedOutput) {
            val enabled = data as Boolean
            synchronizedOutput = enabled
            if (enabled) {
                safetyTimer.restart()
            } else {
                safetyTimer.stop()
                if (deferredRepaint) {
                    deferredRepaint = false
                    onRepaint()
                }
            }
            return
        }

        if (immediateKeys.contains(key)) {
            onRepaint()
        } else if (syncDeferredKeys.contains(key)) {
            if (synchronizedOutput) {
                deferredRepaint = true
                if (!safetyTimer.isRunning) {
                    safetyTimer.restart()
                }
            } else {
                onRepaint()
            }
        }

        if (key == TerminalModel.Resize) {
            if (terminalPanel.resizeToast) {
                val size = TerminalModel.Resize.clazz.cast(data).newSize
                terminalPanel.toast(I18n.getString("termora.terminal.size", size.cols, size.rows))
            }
        }
    }

    override fun dispose() {
        safetyTimer.stop()
    }
}
