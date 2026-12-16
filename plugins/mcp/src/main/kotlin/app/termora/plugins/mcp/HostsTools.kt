package app.termora.plugins.mcp

import app.termora.Host
import app.termora.HostManager
import app.termora.plugin.internal.ssh.SshClients
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.session.ClientSession

/**
 * 列出所有主机
 */
internal class ListHostsTool : McpTool {
    override fun name() = "list_hosts"

    override fun isReadOnly() = true

    override fun description(): String {
        return "List all hosts configured in Termora. Folders are hosts with protocol \"Folder\", " +
                "the tree is expressed via parentId (root is \"0\")."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.empty()
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val hosts = HostManager.getInstance().hosts()
        val items = hosts.map { host ->
            buildJsonObject {
                put("id", host.id)
                put("name", host.name)
                put("protocol", host.protocol)
                put("host", host.host)
                put("port", host.port)
                put("username", host.username)
                put("parentId", host.parentId)
                put("isFolder", host.isFolder)
                if (host.options.tags.isNotEmpty()) {
                    put("tags", JsonPrimitive(host.options.tags.joinToString(",")))
                }
            }
        }
        return McpToolResult(McpTools.jsonOf(items))
    }
}

/**
 * 在主机上执行命令（无头 SSH exec）
 *
 * @param hostResolver 主机解析器，测试时可注入，生产环境默认按 ID/名称解析
 */
internal class ExecCommandTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "exec_command"

    override fun description(): String {
        return "Execute a command on a host over SSH and return its exit code and output. " +
                "The host is resolved by id or name. Commands run synchronously (60s timeout); " +
                "use start_command/get_command_output for long-running commands. " +
                "The SSH session is reused across calls unless keepAlive is false."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "command" to McpSchemas.string("Command to execute"),
            "maxOutputBytes" to McpSchemas.integer("Maximum output size in bytes", DEFAULT_MAX_OUTPUT),
            "keepAlive" to McpSchemas.boolean("Reuse the SSH session for subsequent commands (default true)"),
            required = listOf("host", "command"),
        )
    }

    companion object {
        const val DEFAULT_MAX_OUTPUT = 262144
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val command = arguments.stringArgOrThrow("command")
        val maxOutput = arguments.intArg("maxOutputBytes", DEFAULT_MAX_OUTPUT)
        val keepAlive = arguments.boolArg("keepAlive", true)

        val (client, session) = McpSshSessions.borrow(host, keepAlive)
        try {
            val (exitCode, output) = SshClients.execChannel(session, command)
            return McpToolResult("exitCode: $exitCode\n${McpTools.truncate(output, maxOutput)}")
        } finally {
            if (!keepAlive) {
                runCatching { session.close() }
                runCatching { client.close() }
            }
        }
    }
}
