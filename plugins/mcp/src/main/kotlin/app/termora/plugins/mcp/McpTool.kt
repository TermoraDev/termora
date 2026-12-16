package app.termora.plugins.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * MCP 工具调用结果
 */
data class McpToolResult(val text: String, val isError: Boolean = false)

/**
 * 一个 MCP 工具
 */
interface McpTool {
    fun name(): String
    fun description(): String

    /**
     * 是否只读（只读模式下仅放行只读工具）
     */
    fun isReadOnly(): Boolean = false

    /**
     * JSON Schema
     */
    fun inputSchema(): JsonObject

    /**
     * 执行工具，抛出的异常会被包装成 isError 结果
     */
    fun call(arguments: JsonObject): McpToolResult
}

object McpSchemas {
    fun empty(): JsonObject {
        return buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {})
        }
    }

    fun of(vararg properties: Pair<String, JsonObject>, required: List<String> = emptyList()): JsonObject {
        return buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for ((name, schema) in properties) {
                    put(name, schema)
                }
            })
            if (required.isNotEmpty()) {
                put("required", buildJsonArray(required))
            }
        }
    }

    fun string(description: String): JsonObject {
        return buildJsonObject {
            put("type", "string")
            put("description", description)
        }
    }

    fun integer(description: String, default: Int? = null): JsonObject {
        return buildJsonObject {
            put("type", "integer")
            put("description", description)
            if (default != null) {
                put("default", default)
            }
        }
    }

    fun boolean(description: String, default: Boolean? = null): JsonObject {
        return buildJsonObject {
            put("type", "boolean")
            put("description", description)
            if (default != null) {
                put("default", default)
            }
        }
    }

    private fun buildJsonArray(values: List<String>): kotlinx.serialization.json.JsonArray {
        return kotlinx.serialization.json.JsonArray(values.map { kotlinx.serialization.json.JsonPrimitive(it) })
    }
}

/**
 * 从参数中读取字符串
 */
fun JsonObject.stringArg(name: String): String? {
    val element = this[name] ?: return null
    val primitive = element as? kotlinx.serialization.json.JsonPrimitive ?: return null
    return primitive.content
}

fun JsonObject.stringArgOrThrow(name: String): String {
    return stringArg(name) ?: throw IllegalArgumentException("Missing required argument: $name")
}

fun JsonObject.intArg(name: String, defaultValue: Int): Int {
    return stringArg(name)?.toIntOrNull() ?: defaultValue
}

fun JsonObject.boolArg(name: String, defaultValue: Boolean): Boolean {
    val element = this[name] as? kotlinx.serialization.json.JsonPrimitive ?: return defaultValue
    return when {
        element.isString -> element.content.toBoolean()
        else -> element.content.toBoolean()
    }
}
