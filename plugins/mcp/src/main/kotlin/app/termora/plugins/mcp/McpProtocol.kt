package app.termora.plugins.mcp

import app.termora.Application.ohMyJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * MCP 协议分发：initialize / ping / tools/list / tools/call
 */
class McpProtocol(
    private val tools: List<McpTool> = defaultTools(),
    private val serverName: String = "termora",
    private val serverVersion: String = "0.0.1",
    private val readOnlyMode: () -> Boolean = { false },
) {
    companion object {
        private val log = LoggerFactory.getLogger(McpProtocol::class.java)

        /**
         * 支持的 MCP 协议版本，最新在前
         */
        val SUPPORTED_PROTOCOL_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")

        fun defaultTools(): List<McpTool> {
            return listOf(
                ListHostsTool(),
                ExecCommandTool(),
                StartCommandTool(),
                GetCommandOutputTool(),
                StopCommandTool(),
                CloseSessionTool(),
                ListTerminalTabsTool(),
                OpenTerminalTool(),
                ReadTerminalTool(),
                WriteStdinTool(),
                SftpListTool(),
                SftpGetTool(),
                SftpPutTool(),
                SftpMkdirTool(),
                SftpDeleteTool(),
                SftpRenameTool(),
                SftpChmodTool(),
            )
        }
    }

    /**
     * 处理一个请求。通知（无 id）返回 null
     */
    fun handle(request: JsonRpcRequest): String? {
        try {
            return when (request.method) {
                "initialize" -> initialize(request)
                "ping" -> JsonRpc.result(request.id, buildJsonObject {})
                "tools/list" -> toolsList(request)
                "tools/call" -> toolsCall(request)
                "notifications/initialized", "notifications/cancelled" -> null
                else -> {
                    if (request.isNotification) null
                    else JsonRpc.error(request.id, JsonRpcError.METHOD_NOT_FOUND, "Method not found: ${request.method}")
                }
            }
        } catch (e: JsonRpcException) {
            McpRequestLog.record(
                McpRequestLog.Entry(
                    method = request.method, ok = false, durationMs = 0, error = e.message,
                )
            )
            return JsonRpc.error(request.id ?: e.id, e.code, e.message, e.data)
        } catch (e: Exception) {
            if (log.isErrorEnabled) {
                log.error(e.message, e)
            }
            McpRequestLog.record(
                McpRequestLog.Entry(
                    method = request.method, ok = false, durationMs = 0, error = e.message,
                )
            )
            return JsonRpc.error(request.id, JsonRpcError.INTERNAL_ERROR, e.message ?: "Internal error")
        }
    }

    private fun initialize(request: JsonRpcRequest): String {
        val requested = (request.params["protocolVersion"] as? JsonPrimitive)?.content
        val version = if (requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested)) {
            requested
        } else {
            SUPPORTED_PROTOCOL_VERSIONS.first()
        }

        val result = buildJsonObject {
            put("protocolVersion", version)
            put("capabilities", buildJsonObject {
                put("tools", buildJsonObject {})
            })
            put("serverInfo", buildJsonObject {
                put("name", serverName)
                put("version", serverVersion)
            })
            put(
                "instructions",
                "Termora terminal emulator and SSH client. Use list_hosts to find hosts, " +
                        "exec_command to run commands over SSH, sftp_* to manage remote files, " +
                        "and the terminal_* tools to interact with open terminal tabs."
            )
        }
        return JsonRpc.result(request.id, result)
    }

    private fun toolsList(request: JsonRpcRequest): String {
        val result = buildJsonObject {
            put("tools", buildJsonArray {
                for (tool in tools) {
                    add(buildJsonObject {
                        put("name", tool.name())
                        put("description", tool.description())
                        put("inputSchema", tool.inputSchema())
                    })
                }
            })
        }
        return JsonRpc.result(request.id, result)
    }

    private fun toolsCall(request: JsonRpcRequest): String {
        val name = (request.params["name"] as? JsonPrimitive)?.content
            ?: throw JsonRpcException(JsonRpcError.INVALID_PARAMS, "Missing tool name", request.id)

        val tool = tools.firstOrNull { it.name() == name }
            ?: throw JsonRpcException(JsonRpcError.INVALID_PARAMS, "Unknown tool: $name", request.id)

        // 只读模式下拒绝修改类工具
        if (!tool.isReadOnly() && readOnlyMode()) {
            McpRequestLog.record(
                McpRequestLog.Entry(
                    method = "tools/call", detail = name, ok = false,
                    error = "Blocked by read-only mode",
                )
            )
            val result = buildJsonObject {
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", "Read-only mode is enabled: tool '${tool.name()}' is not allowed")
                    })
                })
                put("isError", true)
            }
            return JsonRpc.result(request.id, result)
        }

        val arguments = when (val a = request.params["arguments"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> a
            else -> throw JsonRpcException(JsonRpcError.INVALID_PARAMS, "Invalid arguments", request.id)
        }

        val startAt = System.currentTimeMillis()
        val toolResult = try {
            tool.call(arguments)
        } catch (e: Exception) {
            McpToolResult(e.message ?: e.javaClass.simpleName, isError = true)
        }
        val durationMs = System.currentTimeMillis() - startAt

        McpRequestLog.record(
            McpRequestLog.Entry(
                method = "tools/call", detail = name, ok = !toolResult.isError,
                durationMs = durationMs, error = if (toolResult.isError) toolResult.text.take(120) else null,
            )
        )
        if (log.isInfoEnabled) {
            log.info("MCP tools/call {} ok={} {}ms", name, !toolResult.isError, durationMs)
        }

        val result = buildJsonObject {
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", toolResult.text)
                })
            })
            put("isError", toolResult.isError)
        }
        return JsonRpc.result(request.id, result)
    }

    /**
     * 解析并处理原始文本。批量请求会被拒绝
     */
    fun handleRaw(text: String): String? {
        val element = runCatching { ohMyJson.parseToJsonElement(text) }.getOrElse {
            return JsonRpc.error(null, JsonRpcError.PARSE_ERROR, "Parse error")
        }

        if (element is kotlinx.serialization.json.JsonArray) {
            return JsonRpc.error(null, JsonRpcError.INVALID_REQUEST, "Batch requests are not supported")
        }
        if (element !is JsonObject) {
            return JsonRpc.error(null, JsonRpcError.INVALID_REQUEST, "Invalid request")
        }

        return try {
            handle(JsonRpc.parseRequest(text))
        } catch (e: JsonRpcException) {
            JsonRpc.error(e.id, e.code, e.message, e.data)
        }
    }
}
