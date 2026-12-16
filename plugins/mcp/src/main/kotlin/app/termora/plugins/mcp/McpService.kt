package app.termora.plugins.mcp

import app.termora.ApplicationRunnerExtension
import app.termora.ApplicationScope
import app.termora.Disposable
import org.slf4j.LoggerFactory

/**
 * MCP 服务：负责 HTTP 服务器的启停
 */
class McpService private constructor() : ApplicationRunnerExtension, Disposable {

    companion object {
        private val log = LoggerFactory.getLogger(McpService::class.java)

        fun getInstance(): McpService {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(McpService::class) { McpService() }
        }
    }

    private val properties get() = McpProperties.getInstance()
    private var server: McpServer? = null

    @Synchronized
    fun isRunning(): Boolean {
        return server != null
    }

    @Synchronized
    fun getServerPort(): Int {
        return server?.boundPort ?: properties.port
    }

    /**
     * 启动服务器（如果尚未启动）
     */
    @Synchronized
    fun startServer() {
        if (server != null) return
        properties.ensureToken()
        val s = McpServer(
            properties.port,
            properties.token,
            McpProtocol(readOnlyMode = { McpProperties.getInstance().readOnly }),
        )
        s.start()
        server = s
    }

    /**
     * 停止服务器
     */
    @Synchronized
    fun stopServer() {
        val s = server ?: return
        server = null
        s.stop()
    }

    /**
     * 重启服务器（配置变更后调用）
     */
    @Synchronized
    fun restartServer() {
        stopServer()
        if (properties.enabled) {
            try {
                startServer()
            } catch (e: Exception) {
                if (log.isErrorEnabled) {
                    log.error(e.message, e)
                }
            }
        }
    }

    override fun ready() {
        // BGT 线程
        if (properties.enabled) {
            try {
                startServer()
            } catch (e: Exception) {
                if (log.isErrorEnabled) {
                    log.error(e.message, e)
                }
            }
        }
    }

    override fun dispose() {
        AsyncCommands.closeAll()
        McpSshSessions.close()
        stopServer()
    }
}
