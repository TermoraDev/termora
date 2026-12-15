package app.termora.terminal

import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * @param oversized 单次输入超过队列总容量
 * @param pasting 该连接正在后台发送大段粘贴，用户输入被锁定（仅 Ctrl+C 可中止粘贴）
 */
internal class PtyInputRejected(val oversized: Boolean = false, val pasting: Boolean = false) :
    RuntimeException("PTY input capacity exceeded", null, false, false)

/** 底层连接暂不接受普通输入（例如 ZModem 传输进行中），写入方应丢弃该输入 */
internal class PtyInputSuspended : IOException("PTY input suspended")

/** 后台大段粘贴的结束方式 */
internal enum class PasteOutcome {
    COMPLETED,

    /** 用户按 Ctrl+C 中止 */
    CANCELLED,

    /** 底层连接暂停接收输入（ZModem 传输开始） */
    SUSPENDED,

    /** 写入失败 */
    FAILED,
}

/**
 * 同一连接的输入按提交顺序写入。即使远端等待回显被读取，EDT 和 PTY 读取线程也能继续排空输出。
 * 大段粘贴作为单个任务在后台分块写入，阻塞写入本身即按远端读取速度节流；粘贴期间可通过 [cancelPaste] 中止，
 * 中止后若处于 bracketed paste 模式会补发 `ESC[201~` 收尾，之后排队的输入（如 Ctrl+C）再按顺序发送。
 * 关闭时直接中断写入并关闭底层连接，不能在 EDT 等待队列处理完毕。
 */
internal class QueuedPtyConnector(
    connector: PtyConnector,
    private val maxBytes: Int = 16 * 1024 * 1024,
    private val maxWrites: Int = 4096,
) : PtyConnectorDelegate(connector) {
    private val writer = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(maxWrites + 1),
        // 使用平台线程：pty4j 写入是阻塞的原生（JNA）调用，虚拟线程会钉住承载线程，
        // 远端程序不读 stdin 时会长期占用共享的承载线程，拖慢整个应用的其他虚拟线程
        Thread.ofPlatform().daemon().name("pty-input").factory()
    )
    private val lock = Any()
    private var pendingBytes = 0
    private var pendingWrites = 0

    @Volatile
    private var activePaste: PasteTask? = null

    /** 粘贴非正常结束（取消、被暂停、失败）时回调，在写入线程执行 */
    @Volatile
    var pasteListener: ((PasteOutcome) -> Unit)? = null

    /** 是否正在发送（或排队等待发送）大段粘贴 */
    val isPasting: Boolean get() = activePaste != null

    private class PasteTask(val paste: TerminalPaste) {
        @Volatile
        var cancelled = false
    }

    private class PasteCancelled : InterruptedIOException("paste cancelled")

    override fun write(buffer: ByteArray, offset: Int, len: Int) {
        if (len == 0) return
        synchronized(lock) {
            if (writer.isShutdown) return
            if (len > maxBytes) throw PtyInputRejected(oversized = true)
            if (pendingWrites == maxWrites || len > maxBytes - pendingBytes) throw PtyInputRejected()
            val bytes = buffer.copyOfRange(offset, offset + len)
            pendingBytes += len
            pendingWrites++
            enqueue(len) { it.write(bytes) }
        }
    }

    internal override fun writePaste(paste: TerminalPaste) {
        synchronized(lock) {
            if (writer.isShutdown) return
            if (activePaste != null) throw PtyInputRejected(pasting = true)
            val task = PasteTask(paste)
            activePaste = task
            enqueue(null) { connector -> sendPaste(connector, task) }
        }
    }

    /** 中止进行中的大段粘贴；返回 false 表示当前没有粘贴 */
    fun cancelPaste(): Boolean {
        val task = activePaste ?: return false
        task.cancelled = true
        return true
    }

    private fun sendPaste(connector: PtyConnector, task: PasteTask) {
        val paste = task.paste
        val outcome = try {
            paste.writeTo(object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (writer.isShutdown) throw InterruptedIOException()
                    if (task.cancelled) throw PasteCancelled()
                    connector.write(b, off, len)
                }
            })
            PasteOutcome.COMPLETED
        } catch (_: PasteCancelled) {
            // 结束 bracketed paste 模式，否则 shell 会把之后的按键都当作粘贴内容
            if (paste.bracketed) {
                runCatching { connector.write(TerminalPaste.bracketEnd(paste.charset)) }
            }
            PasteOutcome.CANCELLED
        } catch (_: PtyInputSuspended) {
            PasteOutcome.SUSPENDED
        } catch (e: Exception) {
            if (writer.isShutdown) return
            LoggerFactory.getLogger(javaClass).error("PTY paste failed", e)
            PasteOutcome.FAILED
        }
        if (outcome != PasteOutcome.COMPLETED && !writer.isShutdown) {
            runCatching { pasteListener?.invoke(outcome) }
        }
    }

    // 在同一把锁内预留容量并提交。大粘贴独占一个位置，直到最后一块写完才释放。
    private fun enqueue(byteCount: Int?, send: (PtyConnector) -> Unit) {
        writer.execute {
            try {
                if (!writer.isShutdown) ptyConnector?.let(send)
            } catch (_: PtyInputSuspended) {
                // 底层暂停接收普通输入（例如 ZModem 传输中），按原行为丢弃
            } catch (e: Exception) {
                if (!writer.isShutdown) {
                    LoggerFactory.getLogger(javaClass).error("PTY input failed", e)
                }
            } finally {
                synchronized(lock) {
                    if (byteCount == null) {
                        activePaste = null
                    } else {
                        pendingWrites--
                        pendingBytes -= byteCount
                    }
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) { writer.shutdownNow() }
        super.close()
    }
}

/** 沿装饰链查找负责串行写入的 [QueuedPtyConnector] */
internal fun PtyConnector.findQueuedConnector(): QueuedPtyConnector? {
    var current: PtyConnector? = this
    while (current != null) {
        if (current is QueuedPtyConnector) return current
        current = (current as? PtyConnectorDelegate)?.ptyConnector
    }
    return null
}
