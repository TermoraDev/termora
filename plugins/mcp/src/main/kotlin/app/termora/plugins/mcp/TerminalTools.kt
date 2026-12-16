package app.termora.plugins.mcp

import app.termora.HostTerminalTab
import app.termora.PtyHostTerminalTab
import app.termora.TerminalTab
import app.termora.actions.DataProvider
import app.termora.protocol.GenericProtocolProvider
import app.termora.protocol.ProtocolProvider
import app.termora.terminal.DataKey
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.apache.commons.lang3.StringUtils
import javax.swing.SwingUtilities

/**
 * 在 EDT 上执行并返回结果
 */
internal fun <T> onEdt(block: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) {
        return block()
    }
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(block) }
    return result!!.getOrThrow()
}

private val NoDataProvider = DataProvider.EMPTY

/**
 * 列出所有打开的终端标签
 */
internal class ListTerminalTabsTool : McpTool {
    override fun name() = "list_terminal_tabs"

    override fun isReadOnly() = true

    override fun description(): String {
        return "List all open terminal tabs across all Termora windows. " +
                "Returns tabId, title and the connected host for each tab."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.empty()
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val items = mutableListOf<JsonObject>()
        onEdt {
            for ((_, tabs) in McpTools.allTabs()) {
                for (tab in tabs) {
                    items.add(tabInfo(tab))
                }
            }
        }
        return McpToolResult(McpTools.jsonOf(items))
    }

    private fun tabInfo(tab: TerminalTab): JsonObject {
        return buildJsonObject {
            put("tabId", TabIds.idOf(tab))
            put("title", tab.getTitle())
            if (tab is HostTerminalTab) {
                put("hostId", tab.host.id)
                put("hostName", tab.host.name)
                put("protocol", tab.host.protocol)
            }
        }
    }
}

/**
 * 在窗口中打开一个主机的终端标签
 */
internal class OpenTerminalTool : McpTool {
    override fun name() = "open_terminal"

    // 只是打开查看窗口，不修改远端；只读模式下允许
    override fun isReadOnly() = true

    override fun description(): String {
        return "Open a terminal tab for a host in the focused (or first) Termora window. " +
                "Returns the new tabId. The host is resolved by id or name."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            required = listOf("host"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = McpTools.resolveHost(arguments.stringArgOrThrow("host"))

        return onEdt {
            val allTabs = McpTools.allTabs()
            if (allTabs.isEmpty()) {
                throw IllegalStateException("No Termora window is open")
            }
            val (frame, _) = allTabs.first()
            val windowScope = app.termora.ApplicationScope.forWindowScope(frame)
            val manager = windowScope.get(app.termora.TerminalTabbedManager::class)

            val provider = ProtocolProvider.providers
                .filterIsInstance<GenericProtocolProvider>()
                .firstOrNull { StringUtils.equalsIgnoreCase(it.getProtocol(), host.protocol) }
                ?: throw IllegalArgumentException("Protocol not supported: ${host.protocol}")

            if (!provider.canCreateTerminalTab(NoDataProvider, windowScope, host)) {
                throw IllegalArgumentException("Cannot create terminal tab for host: ${host.name}")
            }

            val tab = provider.createTerminalTab(NoDataProvider, windowScope, host)
            manager.addTerminalTab(tab)
            if (tab is PtyHostTerminalTab) {
                tab.start()
            }

            McpToolResult(
                buildJsonObject {
                    put("tabId", TabIds.idOf(tab))
                    put("title", tab.getTitle())
                    put("hostId", host.id)
                }.toString()
            )
        }
    }
}

/**
 * 读取终端标签的屏幕内容
 */
internal class ReadTerminalTool : McpTool {
    override fun name() = "read_terminal"

    override fun isReadOnly() = true

    override fun description(): String {
        return "Read the text content of an open terminal tab (including scrollback). " +
                "Returns the last N lines of the terminal buffer."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "tabId" to McpSchemas.string("Terminal tab id from list_terminal_tabs"),
            "lines" to McpSchemas.integer("How many trailing lines to return", DEFAULT_LINES),
            required = listOf("tabId"),
        )
    }

    companion object {
        const val DEFAULT_LINES = 200
        const val MAX_CHARS = 262144
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val tabId = arguments.stringArgOrThrow("tabId")
        val lines = arguments.intArg("lines", DEFAULT_LINES).coerceIn(1, 5000)

        return onEdt {
            val (tab, terminal) = McpTools.findTab(tabId)
                ?: throw IllegalArgumentException("Terminal tab not found: $tabId")
            val text = terminal.getDocument().getText()
            val allLines = text.split('\n')
            val tail = allLines.takeLast(lines).joinToString("\n")
            McpToolResult(
                buildJsonObject {
                    put("title", tab.getTitle())
                    put("text", McpTools.truncate(tail, MAX_CHARS))
                }.toString()
            )
        }
    }
}

/**
 * 向终端标签注入按键（驱动交互式程序）
 */
internal class WriteStdinTool : McpTool {
    override fun name() = "write_stdin"

    override fun description(): String {
        return "Send keystrokes to an open terminal tab. " +
                "Set enter=true to append Enter. " +
                "Control keys: \\u0003 = Ctrl+C, \\u0004 = Ctrl+D, \\u001b = Escape, \\t = Tab. " +
                "Use read_terminal to observe the effect."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "tabId" to McpSchemas.string("Terminal tab id from list_terminal_tabs"),
            "input" to McpSchemas.string("Text/keystrokes to send (may contain control characters)"),
            "enter" to McpSchemas.boolean("Append Enter (carriage return) after input (default false)", false),
            required = listOf("tabId", "input"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val tabId = arguments.stringArgOrThrow("tabId")
        val input = arguments.stringArg("input") ?: ""
        val enter = arguments.boolArg("enter", false)

        return onEdt {
            val (tab, _) = McpTools.findTab(tabId)
                ?: throw IllegalArgumentException("Terminal tab not found: $tabId")
            val writer = tab.getData(app.termora.actions.DataProviders.TerminalWriter)
                ?: throw IllegalStateException("Tab cannot receive input: ${tab.getTitle()}")

            val text = if (enter) "$input\r" else input
            val bytes = text.toByteArray(writer.getCharset())
            writer.write(app.termora.terminal.panel.TerminalWriter.WriteRequest.fromBytes(bytes))

            McpToolResult(
                buildJsonObject {
                    put("tabId", tabId)
                    put("title", tab.getTitle())
                    put("writtenBytes", bytes.size)
                }.toString()
            )
        }
    }
}
