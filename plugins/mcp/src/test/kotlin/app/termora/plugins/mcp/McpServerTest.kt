package app.termora.plugins.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class McpServerTest {

    private class HelloTool : McpTool {
        override fun name() = "hello"
        override fun description() = "Say hello"
        override fun inputSchema() = McpSchemas.empty()
        override fun call(arguments: JsonObject): McpToolResult = McpToolResult("world")
    }

    private val token = "test-token-123"
    private lateinit var server: McpServer
    private val client: HttpClient = HttpClient.newHttpClient()

    @BeforeTest
    fun setup() {
        server = McpServer(0, token, McpProtocol(listOf(HelloTool())))
        server.start()
    }

    @AfterTest
    fun teardown() {
        server.stop()
    }

    private fun post(body: String, token: String? = this.token): HttpResponse<String> {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${server.boundPort}${McpServer.PATH}"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        if (token != null) {
            builder.header("Authorization", "Bearer $token")
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun testUnauthorized() {
        val response = post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = null)
        assertEquals(401, response.statusCode())

        val response2 = post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = "wrong")
        assertEquals(401, response2.statusCode())
    }

    @Test
    fun testMethodNotAllowed() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${server.boundPort}${McpServer.PATH}"))
            .GET()
            .header("Authorization", "Bearer $token")
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(405, response.statusCode())
    }

    @Test
    fun testPing() {
        val response = post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertEquals(200, response.statusCode())
        assertEquals("2.0", Json.parseToJsonElement(response.body()).jsonObject["jsonrpc"]?.jsonPrimitive?.content)
    }

    @Test
    fun testInitializeAndToolsCall() {
        val init = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
        assertEquals(200, init.statusCode())
        val initResult = Json.parseToJsonElement(init.body()).jsonObject["result"]!!.jsonObject
        assertEquals("2025-06-18", initResult["protocolVersion"]!!.jsonPrimitive.content)

        val list = post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        val tools = Json.parseToJsonElement(list.body()).jsonObject["result"]!!.jsonObject["tools"]!!.toString()
        assertContains(tools, "hello")

        val call = post("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"hello","arguments":{}}}""")
        val result = Json.parseToJsonElement(call.body()).jsonObject["result"]!!.jsonObject
        val text = result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("world", text)
    }

    @Test
    fun testNotificationAccepted() {
        val response = post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, response.statusCode())
    }

    @Test
    fun testEmptyTokenRejects() {
        val s = McpServer(0, "", McpProtocol(listOf(HelloTool())))
        s.start()
        try {
            val builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:${s.boundPort}${McpServer.PATH}"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"ping"}"""))
            val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(401, response.statusCode())
        } finally {
            s.stop()
        }
    }
}

private fun assertContains(text: String, needle: String) {
    if (!text.contains(needle)) {
        throw AssertionError("Expected to contain: $needle\nActual: $text")
    }
}
