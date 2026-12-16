package app.termora.plugins.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonRpcTest {

    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun testParseRequest() {
        val request = JsonRpc.parseRequest("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertEquals("ping", request.method)
        assertEquals(1, (request.id as JsonPrimitive).content.toInt())
        assertTrue(request.params.isEmpty())
    }

    @Test
    fun testParseNotification() {
        val request = JsonRpc.parseRequest("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertTrue(request.isNotification)
        assertNull(request.id)
    }

    @Test
    fun testParseParams() {
        val request =
            JsonRpc.parseRequest("""{"jsonrpc":"2.0","id":"abc","method":"tools/call","params":{"name":"x"}}""")
        assertEquals("abc", request.id?.jsonPrimitive?.content)
        assertEquals("x", request.params["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun testParseError() {
        assertFailsWith<JsonRpcException> {
            JsonRpc.parseRequest("not json")
        }.also { assertEquals(JsonRpcError.PARSE_ERROR, it.code) }

        assertFailsWith<JsonRpcException> {
            JsonRpc.parseRequest("""{"id":1,"method":"ping"}""")
        }.also { assertEquals(JsonRpcError.INVALID_REQUEST, it.code) }

        assertFailsWith<JsonRpcException> {
            JsonRpc.parseRequest("""{"jsonrpc":"2.0","id":1}""")
        }.also { assertEquals(JsonRpcError.INVALID_REQUEST, it.code) }
    }

    @Test
    fun testResultAndError() {
        val result = parse(JsonRpc.result(JsonPrimitive(1), buildJsonObject { put("ok", JsonPrimitive(true)) }))
        assertEquals("2.0", result["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals(1, result["id"]?.jsonPrimitive?.content?.toInt())
        assertTrue(result["result"]!!.jsonObject.containsKey("ok"))

        val error = parse(JsonRpc.error(null, JsonRpcError.METHOD_NOT_FOUND, "Method not found"))
        val errorObj = error["error"]!!.jsonObject
        assertEquals(JsonRpcError.METHOD_NOT_FOUND, errorObj["code"]?.jsonPrimitive?.content?.toInt())
        assertEquals("Method not found", errorObj["message"]?.jsonPrimitive?.content)
        // 解析失败时 id 必须为 null
        assertEquals(JsonNull, error["id"])
    }
}
