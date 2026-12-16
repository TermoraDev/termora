package app.termora.plugins.mcp

import app.termora.Icons
import app.termora.OptionsPane
import app.termora.OutlineTextField
import com.jgoodies.forms.builder.FormBuilder
import com.jgoodies.forms.layout.FormLayout
import java.awt.BorderLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.*

/**
 * MCP 设置页
 */
class McpOption : JPanel(BorderLayout()), OptionsPane.PluginOption {

    private val properties get() = McpProperties.getInstance()
    private val service get() = McpService.getInstance()
    private val formMargin = "7dlu"

    private val enableCheckBox = JCheckBox(McpI18n.getString("termora.settings.mcp.enable"))
    private val readOnlyCheckBox = JCheckBox(McpI18n.getString("termora.settings.mcp.readOnly"))
    private val portTextField = OutlineTextField(5)
    private val tokenTextField = OutlineTextField(255)
    private val regenerateButton = JButton(McpI18n.getString("termora.settings.mcp.regenerate"))
    private val copyTokenButton = JButton(McpI18n.getString("termora.settings.mcp.copy"))
    private val configTextArea = JTextArea(5, 40)
    private val copyConfigButton = JButton(McpI18n.getString("termora.settings.mcp.copy"))
    private val statusLabel = JLabel()
    private val diagnosticsLabel = JLabel()
    private val logTextArea = JTextArea(8, 40)
    private val refreshLogButton = JButton(McpI18n.getString("termora.settings.mcp.refresh"))
    private val clearLogButton = JButton(McpI18n.getString("termora.settings.mcp.clear"))
    private val copyDiagnosticsButton = JButton(McpI18n.getString("termora.settings.mcp.copyDiagnostics"))

    init {
        initView()
        initEvents()
        refresh()
    }

    private fun initView() {
        tokenTextField.isEditable = false
        configTextArea.isEditable = false
        configTextArea.lineWrap = true
        configTextArea.font = tokenTextField.font

        logTextArea.isEditable = false
        logTextArea.lineWrap = true
        logTextArea.font = java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, logTextArea.font.size)

        val tokenBox = Box.createHorizontalBox()
        tokenBox.add(tokenTextField)
        tokenBox.add(Box.createHorizontalStrut(4))
        tokenBox.add(regenerateButton)
        tokenBox.add(Box.createHorizontalStrut(4))
        tokenBox.add(copyTokenButton)

        val configPanel = JPanel(BorderLayout())
        configPanel.add(JScrollPane(configTextArea), BorderLayout.CENTER)
        val configBox = Box.createHorizontalBox()
        configBox.add(configPanel)
        configBox.add(Box.createHorizontalStrut(4))
        configBox.add(copyConfigButton)

        val logButtons = Box.createHorizontalBox()
        logButtons.add(refreshLogButton)
        logButtons.add(Box.createHorizontalStrut(4))
        logButtons.add(clearLogButton)
        logButtons.add(Box.createHorizontalStrut(4))
        logButtons.add(copyDiagnosticsButton)
        logButtons.add(Box.createHorizontalGlue())

        val logPanel = JPanel(BorderLayout())
        logPanel.add(JScrollPane(logTextArea), BorderLayout.CENTER)
        val logBox = Box.createVerticalBox()
        logBox.add(logPanel)
        logBox.add(Box.createVerticalStrut(4))
        logBox.add(logButtons)

        val layout = FormLayout(
            "left:pref, $formMargin, default:grow",
            "pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref"
        )

        val builder = FormBuilder.create().layout(layout).debug(false)
        var rows = 1
        val step = 2

        builder.add(enableCheckBox).xyw(1, rows, 3).apply { rows += step }
        builder.add(readOnlyCheckBox).xyw(1, rows, 3).apply { rows += step }
        builder.add("${McpI18n.getString("termora.settings.mcp.port")}:").xy(1, rows)
            .add(portTextField).xy(3, rows).apply { rows += step }
        builder.add("${McpI18n.getString("termora.settings.mcp.token")}:").xy(1, rows)
            .add(tokenBox).xy(3, rows).apply { rows += step }
        builder.add("${McpI18n.getString("termora.settings.mcp.client-config")}:").xy(1, rows)
            .add(configBox).xy(3, rows).apply { rows += step }
        builder.add(statusLabel).xyw(1, rows, 3).apply { rows += step }
        builder.add(diagnosticsLabel).xyw(1, rows, 3).apply { rows += step }
        builder.add("${McpI18n.getString("termora.settings.mcp.log")}:").xyw(1, rows, 3).apply { rows += step }
        builder.add(logBox).xyw(1, rows, 3)

        val center = builder.build()
        val wrapper = JPanel(BorderLayout())
        wrapper.add(center, BorderLayout.NORTH)
        add(wrapper, BorderLayout.CENTER)
    }

    private fun initEvents() {
        enableCheckBox.addActionListener { e: ActionEvent? ->
            properties.enabled = enableCheckBox.isSelected
            service.restartServer()
            refreshStatus()
        }

        readOnlyCheckBox.addActionListener {
            properties.readOnly = readOnlyCheckBox.isSelected
        }

        regenerateButton.addActionListener {
            properties.token = McpProperties.generateToken()
            service.restartServer()
            refresh()
        }

        copyTokenButton.addActionListener {
            copyToClipboard(properties.token)
        }

        copyConfigButton.addActionListener {
            copyToClipboard(configTextArea.text)
        }

        refreshLogButton.addActionListener {
            refreshLog()
        }

        clearLogButton.addActionListener {
            McpRequestLog.clear()
            refreshLog()
        }

        copyDiagnosticsButton.addActionListener {
            copyToClipboard(buildDiagnosticsReport())
        }
    }

    private fun refresh() {
        enableCheckBox.isSelected = properties.enabled
        readOnlyCheckBox.isSelected = properties.readOnly
        properties.ensureToken()
        portTextField.text = properties.port.toString()
        tokenTextField.text = properties.token
        configTextArea.text = clientConfigSnippet()
        refreshStatus()
        refreshLog()
    }

    private fun refreshStatus() {
        val running = service.isRunning()
        statusLabel.text = if (running) {
            McpI18n.getString("termora.settings.mcp.status.running", service.getServerPort())
        } else {
            McpI18n.getString("termora.settings.mcp.status.stopped")
        }
    }

    private fun refreshLog() {
        diagnosticsLabel.text = McpI18n.getString(
            "termora.settings.mcp.diagnostics",
            McpSshSessions.count(),
            AsyncCommands.runningCount(),
            McpRequestLog.size(),
        )
        logTextArea.text = McpRequestLog.format()
        logTextArea.caretPosition = logTextArea.document.length
    }

    private fun buildDiagnosticsReport(): String {
        return buildString {
            appendLine("Termora MCP diagnostics")
            appendLine("time: ${java.util.Date()}")
            appendLine("enabled: ${properties.enabled}  readOnly: ${properties.readOnly}")
            appendLine("server: ${if (service.isRunning()) "running@${service.getServerPort()}" else "stopped"}")
            appendLine("sessions: ${McpSshSessions.count()}  runningCommands: ${AsyncCommands.runningCount()}  logEntries: ${McpRequestLog.size()}")
            appendLine("---- recent requests ----")
            appendLine(McpRequestLog.format())
        }
    }

    private fun clientConfigSnippet(): String {
        val port = properties.port
        val token = properties.token
        return """{"mcpServers": {"termora": {"type": "http", "url": "http://127.0.0.1:$port${McpServer.PATH}", "headers": {"Authorization": "Bearer $token"}}}}"""
    }

    private fun copyToClipboard(text: String) {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        clipboard.setContents(StringSelection(text), null)
    }

    override fun getIcon(isSelected: Boolean): Icon {
        return Icons.plugin
    }

    override fun getTitle(): String {
        return McpI18n.getString("termora.settings.mcp")
    }

    override fun getJComponent(): JComponent {
        return this
    }

    override fun onSelected() {
        refresh()
    }
}
