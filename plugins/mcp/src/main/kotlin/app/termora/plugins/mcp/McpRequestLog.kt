package app.termora.plugins.mcp

import java.text.SimpleDateFormat
import java.util.*

/**
 * MCP 请求日志（环形缓冲），用于设置页排查问题
 *
 * 同时会以 SLF4J 写入 ~/.termora/logs（不记录命令内容/输出等敏感数据）
 */
internal object McpRequestLog {

    private const val MAX = 200

    data class Entry(
        val timestamp: Long = System.currentTimeMillis(),
        val method: String,
        val detail: String = "",
        val ok: Boolean = true,
        val durationMs: Long = 0,
        val error: String? = null,
    )

    private val entries = ArrayDeque<Entry>()

    fun record(entry: Entry) {
        synchronized(entries) {
            entries.addLast(entry)
            while (entries.size > MAX) {
                entries.removeFirst()
            }
        }
    }

    fun snapshot(): List<Entry> {
        synchronized(entries) {
            return entries.toList()
        }
    }

    fun clear() {
        synchronized(entries) {
            entries.clear()
        }
    }

    fun size(): Int {
        synchronized(entries) {
            return entries.size
        }
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss")

    /**
     * 格式化为界面文本
     */
    fun format(snapshot: List<Entry> = snapshot()): String {
        if (snapshot.isEmpty()) return "(empty)"
        return snapshot.joinToString("\n") { e ->
            val time = synchronized(timeFormat) { timeFormat.format(Date(e.timestamp)) }
            val status = if (e.ok) "OK" else "ERROR"
            val err = if (e.error != null) "  ${e.error.take(120)}" else ""
            val detail = if (e.detail.isNotBlank()) "  ${e.detail.take(80)}" else ""
            "$time  ${e.method}$detail  $status  ${e.durationMs}ms$err"
        }
    }
}
