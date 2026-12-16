package app.termora.plugins.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpProtocolTest {

    private class EchoTool : McpTool {
        override fun name() = "echo"
        override fun description() = "Echo back the message"
        override fun isReadOnly() = true
        override fun inputSchema(): JsonObject = McpSchemas.of(
            "message" to McpSchemas.string("Message to echo"),
            required = listOf("message"),
        )

        override fun call(arguments: JsonObject): McpToolResult {
            val message = arguments.stringArgOrThrow("message")
            if (message == "boom") throw IllegalStateException("boom")
            return McpToolResult("echo: $message")
        }
    }

    private class FailTool : McpTool {
        override fun name() = "fail"
        override fun description() = "Always fails"
        override fun inputSchema() = McpSchemas.empty()
        override fun call(arguments: JsonObject): McpToolResult {
            return McpToolResult("failed", isError = true)
        }
    }

    private class MutatingTool : McpTool {
        override fun name() = "mutate"
        override fun description() = "A mutating tool"
        override fun inputSchema() = McpSchemas.empty()
        override fun isReadOnly() = false
        override fun call(arguments: JsonObject): McpToolResult = McpToolResult("mutated")
    }

    private val protocol = McpProtocol(listOf(EchoTool(), FailTool()), serverVersion = "1.2.3")

    private fun call(method: String, params: String? = null, id: Int = 1): JsonObject {
        val text = if (params == null) {
            """{"jsonrpc":"2.0","id":$id,"method":"$method"}"""
        } else {
            """{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}"""
        }
        return Json.parseToJsonElement(protocol.handleRaw(text)!!).jsonObject
    }

    @Test
    fun testInitialize() {
        val response = call("initialize", """{"protocolVersion":"2025-03-26","capabilities":{}}""")
        val result = response["result"]!!.jsonObject
        assertEquals("2025-03-26", result["protocolVersion"]?.jsonPrimitive?.content)
        assertEquals("termora", result["serverInfo"]!!.jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("1.2.3", result["serverInfo"]!!.jsonObject["version"]?.jsonPrimitive?.content)
        assertTrue(result["capabilities"]!!.jsonObject.containsKey("tools"))
    }

    @Test
    fun testInitializeUnknownVersionFallsBackToLatest() {
        val response = call("initialize", """{"protocolVersion":"1999-01-01"}""")
        val result = response["result"]!!.jsonObject
        assertEquals(
            McpProtocol.SUPPORTED_PROTOCOL_VERSIONS.first(),
            result["protocolVersion"]?.jsonPrimitive?.content
        )
    }

    @Test
    fun testPing() {
        val response = call("ping")
        assertEquals("2.0", response["jsonrpc"]?.jsonPrimitive?.content)
        assertTrue(response.containsKey("result"))
    }

    @Test
    fun testToolsList() {
        val response = call("tools/list")
        val tools = response["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(2, tools.size)
        val names = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("echo", "fail"), names)
        val schema = tools[0].jsonObject["inputSchema"]!!.jsonObject
        assertTrue(schema.containsKey("properties"))
    }

    @Test
    fun testToolsCall() {
        val response = call("tools/call", """{"name":"echo","arguments":{"message":"hi"}}""")
        val result = response["result"]!!.jsonObject
        assertFalse(result["isError"]!!.jsonPrimitive.content.toBoolean())
        val text = result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("echo: hi", text)
    }

    @Test
    fun testToolsCallExceptionBecomesIsError() {
        val response = call("tools/call", """{"name":"echo","arguments":{"message":"boom"}}""")
        val result = response["result"]!!.jsonObject
        assertTrue(result["isError"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun testToolsCallErrorResult() {
        val response = call("tools/call", """{"name":"fail","arguments":{}}""")
        val result = response["result"]!!.jsonObject
        assertTrue(result["isError"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun testUnknownTool() {
        val response = call("tools/call", """{"name":"nope","arguments":{}}""")
        assertEquals(JsonRpcError.INVALID_PARAMS, response["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun testUnknownMethod() {
        val response = call("nope/nope")
        assertEquals(JsonRpcError.METHOD_NOT_FOUND, response["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun testNotificationReturnsNull() {
        assertNull(protocol.handleRaw("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
    }

    @Test
    fun testBatchRejected() {
        val response = Json.parseToJsonElement(
            protocol.handleRaw("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")!!
        ).jsonObject
        assertEquals(JsonRpcError.INVALID_REQUEST, response["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun testParseErrorInHandleRaw() {
        val response = Json.parseToJsonElement(protocol.handleRaw("not json")!!).jsonObject
        assertEquals(JsonRpcError.PARSE_ERROR, response["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        assertEquals(JsonNull, response["id"])
    }

    @Test
    fun testReadOnlyModeBlocksMutatingTools() {
        // EchoTool 默认 isReadOnly=false（保守分类），此处用显式 MutatingTool 验证拦截
        var readOnly = true
        val p = McpProtocol(
            tools = listOf(EchoTool(), MutatingTool()),
            readOnlyMode = { readOnly },
        )
        // 只读模式下 mutating 被拦截为 isError
        val blocked = Json.parseToJsonElement(
            p.handleRaw("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"mutate","arguments":{}}}""")!!
        ).jsonObject
        val blockedResult = blocked["result"]!!.jsonObject
        assertTrue(blockedResult["isError"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(blockedResult["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Read-only"))

        // 解除只读后放行
        readOnly = false
        val allowed = Json.parseToJsonElement(
            p.handleRaw("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"mutate","arguments":{}}}""")!!
        ).jsonObject
        val allowedResult = allowed["result"]!!.jsonObject
        assertFalse(allowedResult["isError"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun testReadOnlyModeAllowsReadOnlyTools() {
        val p = McpProtocol(tools = listOf(FailTool()), readOnlyMode = { true })
        // FailTool 是 mutating（默认 isReadOnly=false），在只读模式下应被拦截而不是执行
        val blocked = Json.parseToJsonElement(
            p.handleRaw("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fail","arguments":{}}}""")!!
        ).jsonObject
        val blockedResult = blocked["result"]!!.jsonObject
        assertTrue(blockedResult["isError"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(blockedResult["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Read-only"))

        // 只读工具（isReadOnly=true）在只读模式下仍可执行
        val p2 = McpProtocol(tools = listOf(EchoTool()), readOnlyMode = { true })
        val allowed = Json.parseToJsonElement(
            p2.handleRaw("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hi"}}}""")!!
        ).jsonObject
        val allowedResult = allowed["result"]!!.jsonObject
        assertFalse(allowedResult["isError"]!!.jsonPrimitive.content.toBoolean())
    }
}
