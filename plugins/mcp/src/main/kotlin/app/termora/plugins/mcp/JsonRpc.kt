package app.termora.plugins.mcp

import app.termora.Application.ohMyJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * JSON-RPC 2.0 请求
 */
data class JsonRpcRequest(
    val id: JsonElement?,
    val method: String,
    val params: JsonObject,
) {
    val isNotification: Boolean get() = id == null
}

/**
 * JSON-RPC 2.0 错误码
 */
object JsonRpcError {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
}

object JsonRpc {

    /**
     * 解析请求，非法消息抛出 [JsonRpcException]
     */
    fun parseRequest(text: String): JsonRpcRequest {
        val element = try {
            ohMyJson.parseToJsonElement(text)
        } catch (e: Exception) {
            throw JsonRpcException(JsonRpcError.PARSE_ERROR, "Parse error: ${e.message}", null)
        }

        if (element !is JsonObject) {
            throw JsonRpcException(JsonRpcError.INVALID_REQUEST, "Invalid request", null)
        }

        val jsonrpc = element["jsonrpc"]
        if (jsonrpc !is JsonPrimitive || jsonrpc.content != "2.0") {
            throw JsonRpcException(JsonRpcError.INVALID_REQUEST, "Invalid request: jsonrpc", null)
        }

        val method = element["method"]
        if (method !is JsonPrimitive || method.content.isEmpty()) {
            throw JsonRpcException(JsonRpcError.INVALID_REQUEST, "Invalid request: method", null)
        }

        val params = when (val p = element["params"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> p
            is JsonNull -> JsonObject(emptyMap())
            else -> throw JsonRpcException(JsonRpcError.INVALID_PARAMS, "Invalid params", element["id"])
        }

        return JsonRpcRequest(
            id = element["id"],
            method = method.content,
            params = params,
        )
    }

    fun result(id: JsonElement?, result: JsonElement): String {
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            put("result", result)
        }.toString()
    }

    fun error(id: JsonElement?, code: Int, message: String, data: JsonElement? = null): String {
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
                if (data != null) {
                    put("data", data)
                }
            })
        }.toString()
    }

    fun parseObject(text: String): JsonObject {
        return ohMyJson.parseToJsonElement(text).jsonObject
    }
}

/**
 * 携带 JSON-RPC 错误码的异常
 */
class JsonRpcException(
    val code: Int,
    override val message: String,
    val id: JsonElement?,
    val data: JsonElement? = null,
) : Exception(message)
