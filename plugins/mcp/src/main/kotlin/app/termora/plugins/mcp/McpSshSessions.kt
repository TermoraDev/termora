package app.termora.plugins.mcp

import app.termora.Host
import app.termora.plugin.internal.ssh.SshClients
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.session.ClientSession
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * SSH 会话池：按主机 ID 复用连接，避免每条命令都重新认证
 */
internal object McpSshSessions {

    private val log = LoggerFactory.getLogger(McpSshSessions::class.java)

    private const val IDLE_MS = 5 * 60 * 1000L
    private const val MAX_SESSIONS = 16

    private class Pooled(
        val client: SshClient,
        val session: ClientSession,
        @Volatile var lastUsed: Long = System.currentTimeMillis(),
    )

    private val sessions = ConcurrentHashMap<String, Pooled>()

    /**
     * 借出一个会话。[reuse] 为 false 时返回全新会话（用完须调用 [close]）
     */
    fun borrow(host: Host, reuse: Boolean = true): Pair<SshClient, ClientSession> {
        if (!reuse) {
            return open(host)
        }

        evictIdle()

        val key = host.id
        sessions[key]?.let { pooled ->
            if (pooled.session.isOpen) {
                pooled.lastUsed = System.currentTimeMillis()
                return pooled.client to pooled.session
            }
            sessions.remove(key, pooled)
            closeQuietly(pooled)
        }

        // 容量上限：满了就关掉最久未用的
        if (sessions.size >= MAX_SESSIONS) {
            sessions.entries.minByOrNull { it.value.lastUsed }?.let { eldest ->
                if (sessions.remove(eldest.key, eldest.value)) {
                    closeQuietly(eldest.value)
                }
            }
        }

        val (client, session) = open(host)
        val pooled = Pooled(client, session)
        val prev = sessions.put(key, pooled)
        if (prev != null) {
            closeQuietly(prev)
        }
        return client to session
    }

    /**
     * 当前池中的会话数
     */
    fun count(): Int = sessions.size

    /**
     * 关闭并移除某个主机的会话，[hostId] 为空则全部关闭
     */
    fun close(hostId: String? = null) {
        if (hostId == null) {
            for (key in sessions.keys.toList()) {
                val pooled = sessions.remove(key) ?: continue
                closeQuietly(pooled)
            }
            return
        }
        val pooled = sessions.remove(hostId) ?: return
        closeQuietly(pooled)
    }

    private fun open(host: Host): Pair<SshClient, ClientSession> {
        val client = SshClients.openClient(host)
        return try {
            client to SshClients.openSession(host, client)
        } catch (e: Exception) {
            runCatching { client.close() }
            throw e
        }
    }

    private fun closeQuietly(pooled: Pooled) {
        runCatching { pooled.session.close() }
        runCatching { pooled.client.close() }
    }

    private fun evictIdle() {
        val now = System.currentTimeMillis()
        for ((key, pooled) in sessions) {
            if (now - pooled.lastUsed > IDLE_MS && sessions.remove(key, pooled)) {
                closeQuietly(pooled)
                if (log.isInfoEnabled) {
                    log.info("Evicted idle SSH session: {}", key)
                }
            }
        }
    }
}
