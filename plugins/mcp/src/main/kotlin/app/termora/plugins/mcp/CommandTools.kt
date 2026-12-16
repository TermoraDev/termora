package app.termora.plugins.mcp

import app.termora.Host
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 启动异步命令（不受 60 秒限制，配合 get_command_output 轮询）
 */
internal class StartCommandTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "start_command"

    override fun description(): String {
        return "Start a long-running command on a host in the background and return a commandId. " +
                "Poll get_command_output for output and exit status. Max 8 concurrent commands."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "command" to McpSchemas.string("Command to run in the background"),
            "keepAlive" to McpSchemas.boolean("Reuse the SSH session after the command finishes (default true)"),
            required = listOf("host", "command"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val command = arguments.stringArgOrThrow("command")
        val keepAlive = arguments.boolArg("keepAlive", true)

        val cmd = AsyncCommands.start(host, command, keepAlive)
        return McpToolResult(
            buildJsonObject {
                put("commandId", cmd.id)
                put("hostId", cmd.hostId)
                put("hostName", cmd.hostName)
                put("command", cmd.command)
                put("status", cmd.status.name)
            }.toString()
        )
    }
}

/**
 * 读取异步命令的输出
 */
internal class GetCommandOutputTool : McpTool {
    override fun name() = "get_command_output"

    override fun isReadOnly() = true

    override fun description(): String {
        return "Get the output of a background command started by start_command. " +
                "Returns status (Running/Done/Failed/Stopped), exitCode when finished, " +
                "and output text from the given byte offset (use nextOffset to continue reading)."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "commandId" to McpSchemas.string("Command id from start_command"),
            "offset" to McpSchemas.integer("Byte offset to read from (default 0)", 0),
            required = listOf("commandId"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val cmd = AsyncCommands.get(arguments.stringArgOrThrow("commandId"))
        val offset = arguments.intArg("offset", 0).coerceAtLeast(0)

        val (text, dropped) = cmd.buffer.snapshot()
        val from = offset.coerceAtMost(text.length)
        val rest = text.substring(from)

        return McpToolResult(
            buildJsonObject {
                put("commandId", cmd.id)
                put("hostName", cmd.hostName)
                put("command", cmd.command)
                put("status", cmd.status.name)
                cmd.exitCode?.let { put("exitCode", it) }
                cmd.errorMessage?.let { put("errorMessage", it) }
                put("nextOffset", text.length)
                put("droppedBytes", dropped)
                put("output", rest)
            }.toString()
        )
    }
}

/**
 * 终止异步命令
 */
internal class StopCommandTool : McpTool {
    override fun name() = "stop_command"

    // 控制类操作：只读模式下仍可终止失控命令
    override fun isReadOnly() = true

    override fun description(): String {
        return "Stop a running background command started by start_command."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "commandId" to McpSchemas.string("Command id from start_command"),
            required = listOf("commandId"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val cmd = AsyncCommands.stop(arguments.stringArgOrThrow("commandId"))
        return McpToolResult(
            buildJsonObject {
                put("commandId", cmd.id)
                put("status", cmd.status.name)
            }.toString()
        )
    }
}

/**
 * 关闭复用的 SSH 会话
 */
internal class CloseSessionTool : McpTool {
    override fun name() = "close_session"

    // 控制类操作：关闭连接不修改远端状态
    override fun isReadOnly() = true

    override fun description(): String {
        return "Close the pooled SSH session of a host (or all sessions if host is omitted). " +
                "Sessions are reused across calls and expire after 5 minutes idle."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name whose session to close (omit to close all)"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val hostArg = arguments.stringArg("host")
        if (hostArg == null) {
            McpSshSessions.close()
            return McpToolResult("""{"closed":"all"}""")
        }
        val host = McpTools.resolveHost(hostArg)
        McpSshSessions.close(host.id)
        return McpToolResult(buildJsonObject { put("closed", host.id) }.toString())
    }
}
