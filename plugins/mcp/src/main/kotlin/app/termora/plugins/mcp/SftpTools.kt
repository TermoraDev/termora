package app.termora.plugins.mcp

import app.termora.Host
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.*

/**
 * 列出远程目录
 */
internal class SftpListTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_list"

    override fun isReadOnly() = true

    override fun description(): String {
        return "List a remote directory over SFTP. Paths are absolute or relative to the host's " +
                "default SFTP directory. The host is resolved by id or name."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "path" to McpSchemas.string("Directory path, default is the host's SFTP default directory"),
            required = listOf("host"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val items = mutableListOf<JsonObject>()

        McpTools.withPathHandler(host) { handler ->
            val dir = McpTools.resolvePath(handler, arguments.stringArg("path"))
            Files.newDirectoryStream(dir).use { stream ->
                for (entry in stream) {
                    val attrs = runCatching { Files.readAttributes(entry, java.nio.file.attribute.BasicFileAttributes::class.java) }.getOrNull()
                    items.add(buildJsonObject {
                        put("name", entry.fileName.toString())
                        put("path", entry.toString())
                        put("isDirectory", attrs?.isDirectory ?: false)
                        put("size", attrs?.size() ?: 0L)
                        put("modifiedTime", attrs?.lastModifiedTime()?.toMillis() ?: 0L)
                    })
                }
            }
        }

        items.sortBy { it.toString() }
        return McpToolResult(McpTools.jsonOf(items))
    }
}

/**
 * 读取远程文件
 */
internal class SftpGetTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_get"

    override fun isReadOnly() = true

    override fun description(): String {
        return "Read a remote file over SFTP and return its content as text (base64 if binary)."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "path" to McpSchemas.string("File path, absolute or relative to the host's SFTP default directory"),
            required = listOf("host", "path"),
        )
    }

    companion object {
        const val MAX_BYTES = 1048576
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val path = arguments.stringArgOrThrow("path")

        return McpTools.withPathHandler(host) { handler ->
            val file = McpTools.resolvePath(handler, path)
            if (!Files.isRegularFile(file)) {
                throw IllegalArgumentException("Not a regular file: $path")
            }
            val size = Files.size(file)
            if (size > MAX_BYTES) {
                throw IllegalArgumentException("File too large ($size bytes), max is $MAX_BYTES")
            }
            val bytes = Files.readAllBytes(file)
            val text = if (isText(bytes)) String(bytes, Charsets.UTF_8)
            else Base64.getEncoder().encodeToString(bytes)
            McpToolResult(
                buildJsonObject {
                    put("path", file.toString())
                    put("size", size)
                    put("encoding", if (isText(bytes)) "utf-8" else "base64")
                    put("content", text)
                }.toString()
            )
        }
    }

    private fun isText(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 4096)
        for (i in 0 until n) {
            val b = bytes[i].toInt()
            if (b == 0) return false
        }
        return true
    }
}

/**
 * 写入远程文件
 */
internal class SftpPutTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_put"

    override fun description(): String {
        return "Write content to a remote file over SFTP. Content is UTF-8 text unless encoding is \"base64\"."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "path" to McpSchemas.string("File path, absolute or relative to the host's SFTP default directory"),
            "content" to McpSchemas.string("File content"),
            "encoding" to McpSchemas.string("\"utf-8\" (default) or \"base64\""),
            required = listOf("host", "path", "content"),
        )
    }

    companion object {
        const val MAX_BYTES = 1048576
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val path = arguments.stringArgOrThrow("path")
        val content = arguments.stringArgOrThrow("content")
        val encoding = arguments.stringArg("encoding") ?: "utf-8"

        val bytes = when (encoding.lowercase(Locale.ROOT)) {
            "utf-8" -> content.toByteArray(Charsets.UTF_8)
            "base64" -> Base64.getDecoder().decode(content)
            else -> throw IllegalArgumentException("Unsupported encoding: $encoding")
        }
        if (bytes.size > MAX_BYTES) {
            throw IllegalArgumentException("Content too large (${bytes.size} bytes), max is $MAX_BYTES")
        }

        McpTools.withPathHandler(host) { handler ->
            val file = McpTools.resolvePath(handler, path)
            val parent = file.parent
            if (parent != null) {
                runCatching { Files.createDirectories(parent) }
            }
            Files.write(file, bytes)
        }

        return McpToolResult(
            buildJsonObject {
                put("path", path)
                put("bytes", bytes.size)
            }.toString()
        )
    }
}

/**
 * 创建远程目录
 */
internal class SftpMkdirTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_mkdir"

    override fun description(): String {
        return "Create a remote directory over SFTP (including parents)."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "path" to McpSchemas.string("Directory path, absolute or relative to the host's SFTP default directory"),
            required = listOf("host", "path"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val path = arguments.stringArgOrThrow("path")
        return McpTools.withPathHandler(host) { handler ->
            val dir = McpTools.resolvePath(handler, path)
            Files.createDirectories(dir)
            McpToolResult(buildJsonObject { put("path", dir.toString()) }.toString())
        }
    }
}

/**
 * 删除远程文件/目录
 */
internal class SftpDeleteTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_delete"

    override fun description(): String {
        return "Delete a remote file or directory over SFTP. " +
                "Set recursive=true to delete a non-empty directory tree (like rm -rf)."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "path" to McpSchemas.string("File or directory path"),
            "recursive" to McpSchemas.boolean("Recursively delete directories (default false)", false),
            required = listOf("host", "path"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val path = arguments.stringArgOrThrow("path")
        val recursive = arguments.boolArg("recursive", false)

        return McpTools.withPathHandler(host) { handler ->
            val file = McpTools.resolvePath(handler, path)
            if (!Files.exists(file)) {
                throw IllegalArgumentException("Not found: $path")
            }
            if (Files.isDirectory(file)) {
                if (recursive) {
                    Files.walkFileTree(file, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                        override fun visitFile(p: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                            Files.delete(p)
                            return java.nio.file.FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(p: java.nio.file.Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                            Files.delete(p)
                            return java.nio.file.FileVisitResult.CONTINUE
                        }
                    })
                } else {
                    Files.delete(file) // 非空目录会抛 DirectoryNotEmptyException
                }
            } else {
                Files.delete(file)
            }
            McpToolResult(buildJsonObject { put("deleted", path) }.toString())
        }
    }
}

/**
 * 重命名/移动远程文件
 */
internal class SftpRenameTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_rename"

    override fun description(): String {
        return "Rename or move a remote file/directory over SFTP."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "from" to McpSchemas.string("Source path"),
            "to" to McpSchemas.string("Target path"),
            required = listOf("host", "from", "to"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val from = arguments.stringArgOrThrow("from")
        val to = arguments.stringArgOrThrow("to")

        return McpTools.withPathHandler(host) { handler ->
            val src = McpTools.resolvePath(handler, from)
            val dst = McpTools.resolvePath(handler, to)
            Files.move(src, dst)
            McpToolResult(
                buildJsonObject {
                    put("from", src.toString())
                    put("to", dst.toString())
                }.toString()
            )
        }
    }
}

/**
 * 修改远程文件权限
 */
internal class SftpChmodTool(
    private val hostResolver: (String) -> Host = { McpTools.resolveHost(it) },
) : McpTool {
    override fun name() = "sftp_chmod"

    override fun description(): String {
        return "Change permissions of a remote file over SFTP. " +
                "mode is octal like \"0755\" or \"644\"."
    }

    override fun inputSchema(): JsonObject {
        return McpSchemas.of(
            "host" to McpSchemas.string("Host id or name"),
            "path" to McpSchemas.string("File or directory path"),
            "mode" to McpSchemas.string("Octal mode, e.g. \"0755\""),
            required = listOf("host", "path", "mode"),
        )
    }

    override fun call(arguments: JsonObject): McpToolResult {
        val host = hostResolver(arguments.stringArgOrThrow("host"))
        val path = arguments.stringArgOrThrow("path")
        val mode = arguments.stringArgOrThrow("mode")

        val perms = try {
            val bits = mode.trim().toInt(8)
            java.nio.file.attribute.PosixFilePermissions.fromString(buildString {
                for (shift in intArrayOf(6, 3, 0)) {
                    val triad = (bits shr shift) and 0b111
                    append(if (triad and 0b100 != 0) 'r' else '-')
                    append(if (triad and 0b010 != 0) 'w' else '-')
                    append(if (triad and 0b001 != 0) 'x' else '-')
                }
            })
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid mode: $mode (expected octal like 0755)")
        }

        return McpTools.withPathHandler(host) { handler ->
            val file = McpTools.resolvePath(handler, path)
            Files.setPosixFilePermissions(file, perms)
            McpToolResult(
                buildJsonObject {
                    put("path", file.toString())
                    put("mode", mode)
                }.toString()
            )
        }
    }
}
