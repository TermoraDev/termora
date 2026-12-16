package app.termora.plugins.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * MCP Streamable HTTP 服务器（仅 POST /mcp，JSON 响应）
 *
 * 安全约束：只绑定 127.0.0.1；Bearer Token 鉴权；请求体大小限制
 */
class McpServer(
    private val port: Int,
    private val token: String,
    private val protocol: McpProtocol = McpProtocol(),
) {
    companion object {
        private val log = LoggerFactory.getLogger(McpServer::class.java)
        const val PATH = "/mcp"
        const val MAX_REQUEST_BYTES = 1048576L
    }

    private var httpServer: HttpServer? = null
    private var executor: ExecutorService? = null

    val boundPort: Int get() = httpServer?.address?.port ?: port

    fun start() {
        if (httpServer != null) return
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        val pool = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "MCP-Server").apply { isDaemon = true }
        }
        server.executor = pool
        server.createContext(PATH) { exchange -> handle(exchange) }
        server.start()
        httpServer = server
        executor = pool
        if (log.isInfoEnabled) {
            log.info("MCP server listening on http://127.0.0.1:{}{}", boundPort, PATH)
        }
    }

    fun stop() {
        val server = httpServer ?: return
        httpServer = null
        server.stop(0)
        executor?.shutdown()
        try {
            executor?.awaitTermination(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        executor = null
        if (log.isInfoEnabled) {
            log.info("MCP server stopped")
        }
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            try {
                if (exchange.requestMethod != "POST") {
                    exchange.responseHeaders.add("Allow", "POST")
                    sendEmpty(exchange, 405)
                    McpRequestLog.record(
                        McpRequestLog.Entry(method = "http", detail = exchange.requestMethod, ok = false, error = "405")
                    )
                    return
                }

                if (!authenticate(exchange)) {
                    sendText(exchange, 401, "{\"error\":\"unauthorized\"}")
                    McpRequestLog.record(
                        McpRequestLog.Entry(method = "http", detail = "auth", ok = false, error = "401 unauthorized")
                    )
                    return
                }

                val body = exchange.requestBody.use { input ->
                    input.readNBytes(MAX_REQUEST_BYTES.toInt() + 1)
                }
                if (body.size > MAX_REQUEST_BYTES) {
                    sendText(exchange, 413, JsonRpc.error(null, JsonRpcError.INVALID_REQUEST, "Request too large"))
                    McpRequestLog.record(
                        McpRequestLog.Entry(method = "http", detail = "body", ok = false, error = "413 too large")
                    )
                    return
                }

                val response = protocol.handleRaw(String(body, Charsets.UTF_8))
                if (response == null) {
                    // 通知：接受但无响应体
                    sendEmpty(exchange, 202)
                } else {
                    sendText(exchange, 200, response)
                }
            } catch (e: Exception) {
                if (log.isErrorEnabled) {
                    log.error(e.message, e)
                }
                McpRequestLog.record(
                    McpRequestLog.Entry(method = "http", ok = false, error = e.message)
                )
                runCatching {
                    sendText(exchange, 500, JsonRpc.error(null, JsonRpcError.INTERNAL_ERROR, "Internal error"))
                }
            }
        }
    }

    private fun authenticate(exchange: HttpExchange): Boolean {
        if (token.isEmpty()) return false
        val header = exchange.requestHeaders.getFirst("Authorization") ?: return false
        val prefix = "Bearer "
        if (!header.startsWith(prefix, ignoreCase = true)) return false
        val provided = header.substring(prefix.length).trim().toByteArray(Charsets.UTF_8)
        val expected = token.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expected, provided)
    }

    private fun sendText(exchange: HttpExchange, status: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendEmpty(exchange: HttpExchange, status: Int) {
        exchange.sendResponseHeaders(status, -1)
        exchange.close()
    }
}
