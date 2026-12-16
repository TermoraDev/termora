package app.termora.plugins.mcp

import app.termora.Host
import org.apache.sshd.client.channel.ChannelExec
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.session.ClientSession
import org.slf4j.LoggerFactory
import java.io.OutputStream
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 异步命令注册表：start_command 启动、get_command_output 轮询、stop_command 终止
 */
internal object AsyncCommands {

    private val log = LoggerFactory.getLogger(AsyncCommands::class.java)

    private const val MAX_RUNNING = 8
    private const val MAX_BUFFER_BYTES = 1048576
    private const val DONE_RETENTION_MS = 10 * 60 * 1000L
    private const val MAX_RUNTIME_MS = 6 * 60 * 60 * 1000L

    enum class Status { Running, Done, Failed, Stopped }

    class CappedBuffer(private val cap: Int) {
        private val chunks = CopyOnWriteArrayList<ByteArray>()
        private var size = 0
        private var dropped = 0

        @Synchronized
        fun append(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            chunks.add(b.copyOfRange(off, off + len))
            size += len
            while (size > cap && chunks.size > 1) {
                val removed = chunks.removeAt(0)
                size -= removed.size
                dropped += removed.size
            }
        }

        @Synchronized
        fun snapshot(): Pair<String, Int> {
            val bytes = ByteArray(size)
            var pos = 0
            for (chunk in chunks) {
                System.arraycopy(chunk, 0, bytes, pos, chunk.size)
                pos += chunk.size
            }
            return String(bytes, Charsets.UTF_8) to dropped
        }
    }

    class AsyncCommand(
        val id: String,
        val hostId: String,
        val hostName: String,
        val command: String,
        val startedAt: Long = System.currentTimeMillis(),
    ) {
        val buffer = CappedBuffer(MAX_BUFFER_BYTES)

        @Volatile
        var status: Status = Status.Running

        @Volatile
        var exitCode: Int? = null

        @Volatile
        var errorMessage: String? = null

        @Volatile
        var finishedAt: Long = 0

        @Volatile
        var channel: ChannelExec? = null

        @Volatile
        var session: ClientSession? = null

        @Volatile
        var reuseSession: Boolean = true

        val isFinished: Boolean get() = status != Status.Running
    }

    private val commands = ConcurrentHashMap<String, AsyncCommand>()

    /**
     * 启动异步命令
     */
    fun start(host: Host, command: String, reuseSession: Boolean = true): AsyncCommand {
        gc()
        val running = commands.values.count { !it.isFinished }
        if (running >= MAX_RUNNING) {
            throw IllegalStateException("Too many running commands ($running), max is $MAX_RUNNING")
        }

        val cmd = AsyncCommand(
            id = UUID.randomUUID().toString(),
            hostId = host.id,
            hostName = host.name,
            command = command,
        )
        cmd.reuseSession = reuseSession
        commands[cmd.id] = cmd

        val (client, session) = McpSshSessions.borrow(host, reuseSession)
        cmd.session = session

        try {
            val channel = session.createExecChannel(command)
            channel.out = streamTo(cmd.buffer)
            channel.err = streamTo(cmd.buffer)
            if (!channel.open().verify(java.time.Duration.ofSeconds(30)).await(java.time.Duration.ofSeconds(30))) {
                throw IllegalStateException("Failed to open exec channel")
            }
            cmd.channel = channel
        } catch (e: Exception) {
            commands.remove(cmd.id)
            if (!reuseSession) {
                runCatching { session.close() }
                runCatching { client.close() }
            }
            throw e
        }

        // 后台等待命令结束
        Thread.ofVirtual().start {
            try {
                val closed = channel(cmd).waitFor(
                    EnumSet.of(ClientChannelEvent.CLOSED),
                    java.time.Duration.ofMillis(MAX_RUNTIME_MS),
                )
                if (!closed.contains(ClientChannelEvent.CLOSED)) {
                    cmd.errorMessage = "Command timed out after ${MAX_RUNTIME_MS / 60000} minutes"
                    runCatching { channel(cmd).close(false) }
                    cmd.status = Status.Failed
                } else {
                    cmd.exitCode = channel(cmd).exitStatus ?: -1
                    cmd.status = Status.Done
                }
            } catch (e: Exception) {
                cmd.errorMessage = e.message ?: e.javaClass.simpleName
                cmd.status = Status.Failed
                if (log.isErrorEnabled) {
                    log.error(e.message, e)
                }
            } finally {
                cmd.finishedAt = System.currentTimeMillis()
                runCatching { channel(cmd).close(false) }
                if (!cmd.reuseSession) {
                    runCatching { cmd.session?.close() }
                }
            }
        }

        return cmd
    }

    fun get(id: String): AsyncCommand {
        gc()
        return commands[id] ?: throw IllegalArgumentException("Command not found: $id")
    }

    /**
     * 正在运行的命令数
     */
    fun runningCount(): Int = commands.values.count { !it.isFinished }

    /**
     * 记录中的命令总数（含已结束未清理的）
     */
    fun totalCount(): Int = commands.size

    /**
     * 终止命令
     */
    fun stop(id: String): AsyncCommand {
        val cmd = get(id)
        if (cmd.isFinished) return cmd
        runCatching { cmd.channel?.close(false) }
        cmd.status = Status.Stopped
        cmd.finishedAt = System.currentTimeMillis()
        return cmd
    }

    /**
     * 关闭所有命令（应用退出时调用）
     */
    fun closeAll() {
        for (cmd in commands.values) {
            if (!cmd.isFinished) {
                runCatching { cmd.channel?.close(false) }
                cmd.status = Status.Stopped
                cmd.finishedAt = System.currentTimeMillis()
            }
            if (!cmd.reuseSession) {
                runCatching { cmd.session?.close() }
            }
        }
        commands.clear()
    }

    private fun channel(cmd: AsyncCommand): ChannelExec {
        return cmd.channel ?: throw IllegalStateException("Command channel not ready")
    }

    private fun streamTo(buffer: CappedBuffer): OutputStream {
        return object : OutputStream() {
            override fun write(b: Int) {
                buffer.append(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                buffer.append(b, off, len)
            }
        }
    }

    private fun gc() {
        val now = System.currentTimeMillis()
        for ((id, cmd) in commands) {
            if (cmd.isFinished && now - cmd.finishedAt > DONE_RETENTION_MS) {
                commands.remove(id, cmd)
            }
        }
    }
}
