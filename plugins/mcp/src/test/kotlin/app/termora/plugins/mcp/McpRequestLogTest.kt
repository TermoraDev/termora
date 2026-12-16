package app.termora.plugins.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class McpRequestLogTest {

    @Test
    fun testRecordAndFormat() {
        McpRequestLog.clear()
        McpRequestLog.record(McpRequestLog.Entry(method = "tools/call", detail = "list_hosts", ok = true, durationMs = 12))
        McpRequestLog.record(McpRequestLog.Entry(method = "http", ok = false, error = "401 unauthorized", durationMs = 1))

        val snapshot = McpRequestLog.snapshot()
        assertEquals(2, snapshot.size)
        assertTrue(snapshot[0].detail == "list_hosts")
        assertTrue(!snapshot[1].ok)

        val text = McpRequestLog.format()
        assertTrue(text.contains("list_hosts"), text)
        assertTrue(text.contains("401"), text)
    }

    @Test
    fun testCapAtMax() {
        McpRequestLog.clear()
        repeat(250) {
            McpRequestLog.record(McpRequestLog.Entry(method = "ping", detail = "#$it"))
        }
        assertEquals(200, McpRequestLog.size())
        // 老条目被淘汰，保留最新的
        val last = McpRequestLog.snapshot().last()
        assertTrue(last.detail.contains("249"), last.detail)
    }

    @Test
    fun testProtocolRecordsToolCalls() {
        McpRequestLog.clear()
        val tool = object : McpTool {
            override fun name() = "echo"
            override fun description() = "echo"
            override fun isReadOnly() = true
            override fun inputSchema() = McpSchemas.empty()
            override fun call(arguments: kotlinx.serialization.json.JsonObject) = McpToolResult("ok")
        }
        val protocol = McpProtocol(listOf(tool), readOnlyMode = { false })
        protocol.handleRaw("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{}}}""")
        val entries = McpRequestLog.snapshot()
        assertTrue(entries.any { it.method == "tools/call" && it.detail == "echo" && it.ok })
    }
}
