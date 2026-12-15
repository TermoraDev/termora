package app.termora

import app.termora.actions.AnActionEvent
import app.termora.actions.DataProviders
import app.termora.actions.MultipleAction
import app.termora.highlight.KeywordHighlightPaintListener
import app.termora.macro.MacroRecorder
import app.termora.terminal.*
import app.termora.terminal.panel.TerminalBlink
import app.termora.terminal.panel.TerminalHyperlinkPaintListener
import app.termora.terminal.panel.TerminalPanel
import app.termora.terminal.panel.TerminalWriter
import kotlinx.coroutines.*
import org.apache.commons.lang3.StringUtils
import java.awt.event.ComponentEvent
import java.awt.event.ComponentListener
import java.nio.charset.Charset
import java.util.*
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.time.Duration.Companion.milliseconds

class TerminalPanelFactory : Disposable {
    private val terminalPanels = mutableListOf<TerminalPanel>()

    companion object {

        fun getInstance(): TerminalPanelFactory {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(TerminalPanelFactory::class) { TerminalPanelFactory() }
        }
    }

    init {
        // repaint
        Painter.getInstance()
    }


    fun createTerminalPanel(tab: TerminalTab?, terminal: Terminal, ptyConnector: PtyConnector): TerminalPanel {
        val writer = MyTerminalWriter(ptyConnector)
        val terminalPanel = TerminalPanel(tab, terminal, writer)

        // processDeviceStatusReport
        terminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)

        terminalPanel.addTerminalPaintListener(MultipleTerminalListener())
        terminalPanel.addTerminalPaintListener(KeywordHighlightPaintListener.getInstance())
        terminalPanel.addTerminalPaintListener(TerminalHyperlinkPaintListener.getInstance())

        Disposer.register(terminalPanel, object : Disposable {
            override fun dispose() {
                removeTerminalPanel(terminalPanel)
            }
        })

        addTerminalPanel(terminalPanel)
        return terminalPanel
    }

    fun getTerminalPanels(): Array<TerminalPanel> {
        return terminalPanels.toTypedArray()
    }

    fun repaintAll() {
        if (SwingUtilities.isEventDispatchThread()) {
            getTerminalPanels().forEach { it.repaintImmediate() }
        } else {
            SwingUtilities.invokeLater { repaintAll() }
        }
    }

    fun fireResize() {
        getTerminalPanels().forEach { c ->
            c.getListeners(ComponentListener::class.java).forEach {
                it.componentResized(ComponentEvent(c, ComponentEvent.COMPONENT_RESIZED))
            }
        }
    }

    private fun removeTerminalPanel(terminalPanel: TerminalPanel) {
        terminalPanels.remove(terminalPanel)
    }

    private fun addTerminalPanel(terminalPanel: TerminalPanel) {
        terminalPanels.add(terminalPanel)
    }

    private class Painter : Disposable {
        companion object {
            fun getInstance(): Painter {
                return ApplicationScope.forApplicationScope().getOrCreate(Painter::class) { Painter() }
            }
        }

        private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            coroutineScope.launch {
                while (coroutineScope.isActive) {
                    delay(500.milliseconds)
                    SwingUtilities.invokeLater {
                        TerminalBlink.toggleGlobalBlink()
                        val nowNanos = System.nanoTime()
                        TerminalPanelFactory.getInstance().getTerminalPanels().forEach {
                            it.tickBlink(nowNanos)
                        }
                    }
                }
            }
        }

        override fun dispose() {
            coroutineScope.cancel()
        }
    }

    internal class MyTerminalWriter(private val ptyConnector: PtyConnector) : TerminalWriter {
        private lateinit var evt: AnActionEvent
        private val queuedConnector by lazy { ptyConnector.findQueuedConnector() }

        override fun onMounted(c: JComponent) {
            evt = AnActionEvent(c, StringUtils.EMPTY, EventObject(c))
            val panel = c as? TerminalPanel ?: return
            queuedConnector?.pasteListener = { outcome ->
                val key = when (outcome) {
                    PasteOutcome.CANCELLED -> "termora.terminal.paste-cancelled"
                    PasteOutcome.SUSPENDED -> "termora.terminal.paste-suspended"
                    PasteOutcome.FAILED -> "termora.terminal.paste-failed"
                    PasteOutcome.COMPLETED -> null
                }
                if (key != null) {
                    SwingUtilities.invokeLater { panel.toast(I18n.getString(key), 3000.milliseconds) }
                }
            }
        }

        override fun write(request: TerminalWriter.WriteRequest) {

            // 协议应答只属于发起端 PTY；广播会把 A 标签页远端触发的应答注入到其他会话的 shell
            if (request.reply) {
                sendLocal(request)
                return
            }

            val windowScope = evt.getData(DataProviders.WindowScope)
            if (windowScope == null) {
                sendLocal(request)
                return
            }

            val multipleAction = MultipleAction.getInstance()
            if (multipleAction.isSelected(windowScope).not()) {
                sendLocal(request)
                return
            }

            val terminalTabbedManager = evt.getData(DataProviders.TerminalTabbedManager)
            if (terminalTabbedManager == null) {
                sendLocal(request)
                return
            }

            broadcastTo(terminalTabbedManager.getTerminalTabs(), request)

        }

        private fun sendLocal(request: TerminalWriter.WriteRequest) {
            try {
                send(request)
            } catch (e: PtyInputRejected) {
                (evt.source as TerminalPanel).inputRejected(e)
            }
        }

        private fun broadcastTo(tabs: Iterable<TerminalTab>, request: TerminalWriter.WriteRequest) {
            val rejected = mutableListOf<String>()
            var failure: PtyInputRejected? = null
            for (tab in tabs) {
                val writer = tab.getData(DataProviders.TerminalWriter) ?: continue
                if (writer is MyTerminalWriter) {
                    try {
                        writer.send(request)
                    } catch (e: PtyInputRejected) {
                        val manager = evt.getData(DataProviders.TerminalTabbedManager) as? TerminalTabbed
                        rejected.add(manager?.broadcastTargetName(tab) ?: tab.getTitle())
                        failure = e
                    }
                }
            }
            if (failure != null) (evt.source as TerminalPanel).inputRejected(failure, rejected)
        }

        internal fun send(request: TerminalWriter.WriteRequest) {
            // 大段粘贴期间锁定用户输入：仅 Ctrl+C 中止粘贴（之后按顺序发送该按键），其余输入拒收并提示；
            // 协议应答不受影响
            val queued = queuedConnector
            if (queued != null && !request.reply && queued.isPasting) {
                if (request.interrupt) {
                    queued.cancelPaste()
                } else {
                    throw PtyInputRejected(pasting = true)
                }
            }

            val paste = request.paste
            if (paste != null) {
                ptyConnector.submitPaste(paste)
            } else {
                ptyConnector.write(request.buffer)
            }
            // 宏只录制用户输入（键盘、粘贴、代码片段等），不录制协议应答及连接层的自动输入（密码、登录脚本）
            MacroRecorder.record(request)
        }

        override fun resize(rows: Int, cols: Int) {
            ptyConnector.resize(rows, cols)
        }

        override fun getCharset(): Charset {
            return ptyConnector.getCharset()
        }

    }

}