package app.termora.plugins.mcp

import app.termora.ApplicationScope
import app.termora.Host
import app.termora.HostManager
import app.termora.TerminalTab
import app.termora.TerminalTabbedManager
import app.termora.TermoraFrame
import app.termora.TermoraFrameManager
import app.termora.protocol.PathHandler
import app.termora.protocol.PathHandlerRequest
import app.termora.protocol.TransferProtocolProvider
import app.termora.terminal.Terminal
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import java.util.*

/**
 * 工具实现的公共助手
 */
internal object McpTools {

    /**
     * 通过 ID 或名称解析主机
     */
    fun resolveHost(nameOrId: String): Host {
        val hostManager = HostManager.getInstance()
        val host = hostManager.getHost(nameOrId)
            ?: hostManager.hosts().firstOrNull { it.name.equals(nameOrId, true) }
            ?: throw IllegalArgumentException("Host not found: $nameOrId")
        if (host.isFolder) {
            throw IllegalArgumentException("Host is a folder: $nameOrId")
        }
        return host
    }

    /**
     * 所有窗口中的终端标签（frame, tabs）
     */
    fun allTabs(): List<Pair<TermoraFrame, List<TerminalTab>>> {
        val result = mutableListOf<Pair<TermoraFrame, List<TerminalTab>>>()
        for (frame in TermoraFrameManager.getInstance().getWindows()) {
            val manager = runCatching {
                ApplicationScope.forWindowScope(frame).get(TerminalTabbedManager::class)
            }.getOrNull() ?: continue
            result.add(frame to manager.getTerminalTabs())
        }
        return result
    }

    fun findTab(tabId: String): Pair<TerminalTab, Terminal>? {
        for ((_, tabs) in allTabs()) {
            for (tab in tabs) {
                if (TabIds.idOf(tab) == tabId) {
                    return tab to terminalOf(tab)
                }
            }
        }
        return null
    }

    fun terminalOf(tab: TerminalTab): Terminal {
        return tab.getData(app.termora.actions.DataProviders.Terminal)
            ?: throw IllegalStateException("Tab has no terminal: ${tab.getTitle()}")
    }

    fun <R> withPathHandler(host: Host, block: (PathHandler) -> R): R {
        val provider = TransferProtocolProvider.valueOf("sftp")
            ?: throw IllegalStateException("SFTP provider not found")
        // 复用池化 SSH 会话（close_session 或空闲 5 分钟后回收）
        val (_, session) = McpSshSessions.borrow(host, reuse = true)
        val fileSystem = org.apache.sshd.sftp.client.SftpClientFactory.instance().createSftpFileSystem(session)
        val path = if (host.options.sftpDefaultDirectory.isNotBlank()) {
            fileSystem.getPath(host.options.sftpDefaultDirectory)
        } else {
            fileSystem.defaultDir
        }
        val handler = PathHandler(fileSystem, path)
        try {
            return block(handler)
        } finally {
            handler.dispose()
        }
    }

    /**
     * 解析 SFTP 路径，相对路径基于 handler 的默认目录
     */
    fun resolvePath(handler: PathHandler, path: String?): java.nio.file.Path {
        val p = path?.takeIf { it.isNotBlank() } ?: return handler.path
        val fs = handler.fileSystem
        return if (p.startsWith("/")) fs.getPath(p) else handler.path.resolve(p)
    }

    fun truncate(text: String, maxBytes: Int): String {
        if (text.length <= maxBytes) return text
        return text.substring(0, maxBytes) + "\n...[truncated]"
    }

    fun jsonOf(items: List<JsonObject>): String {
        return buildJsonArray { items.forEach { add(it) } }.toString()
    }
}

/**
 * 终端标签的稳定标识
 */
internal object TabIds {
    private val ids = Collections.synchronizedMap(WeakHashMap<TerminalTab, String>())

    fun idOf(tab: TerminalTab): String {
        return ids.getOrPut(tab) { UUID.randomUUID().toString() }
    }
}
