package app.termora.terminal

import app.termora.PtyConnectorFactory
import app.termora.PtyConnectorReader
import app.termora.TerminalPanelFactory.MyTerminalWriter
import app.termora.plugin.internal.ssh.sshCloseAfterOutput
import app.termora.terminal.panel.TerminalWriter.WriteRequest
import kotlinx.coroutines.delay
import kotlin.test.assertNotNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.common.future.DefaultCloseFuture
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PtySessionTest {
    @Test
    @DisplayName("终端读取-正常结束和读取异常都等最后一批输出交付")
    fun testReaderCompletion() = runBlocking {
        for (failure in listOf(null, IOException("disconnected"))) {
            val release = CountDownLatch(1)
            val batches = mutableListOf<Int>()
            val delivered = StringBuilder()
            val terminal = object : VisualTerminal() {
                override fun write(text: String) {
                    batches.add(text.length)
                    delivered.append(text)
                }
            }
            val connector = object : PtyConnectorDelegate() {
                var remaining = 16
                override fun read(buffer: CharArray): Int {
                    if (remaining > 0) {
                        buffer.fill(if (remaining-- > 8) 'A' else 'B')
                        return buffer.size
                    }
                    if (failure != null) throw failure
                    return -1
                }
            }
            // 让 256 KiB 全部积压到 EOF，模拟 EDT 尚未处理第一帧。
            SwingUtilities.invokeLater { release.await(5, TimeUnit.SECONDS) }
            val reader = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { PtyConnectorReader(connector, terminal).start() }.exceptionOrNull()
            }
            val disconnected = CompletableDeferred<List<Int>>()
            val close = DefaultCloseFuture("session", null)
            close.addListener(sshCloseAfterOutput(reader) { disconnected.complete(batches.toList()) })
            try {
                close.setClosed()
                assertFalse(disconnected.isCompleted)
                assertFalse(reader.isCompleted)
            } finally {
                release.countDown()
            }
            assertEquals(failure, withTimeout(5000) { reader.await() })
            assertEquals(listOf(128 * 1024, 128 * 1024), withTimeout(5000) { disconnected.await() })
            assertEquals("A".repeat(128 * 1024) + "B".repeat(128 * 1024), delivered.toString())
        }
    }

    @Test
    @DisplayName("SSH 断开-已关闭的通道等待读取结束，主动取消不再触发提示")
    fun testCloseBeforeReaderStarts() {
        val closed = DefaultCloseFuture("closed", null)
        closed.setClosed()
        for (cancel in listOf(false, true)) {
            val reader = Job()
            var notifications = 0
            closed.addListener(sshCloseAfterOutput(reader) { notifications++ })
            assertEquals(0, notifications)
            if (cancel) reader.cancel() else reader.complete()
            assertEquals(if (cancel) 0 else 1, notifications)
        }
    }

    @Test
    @DisplayName("终端输入-关闭连接时取消排队的输入并中断阻塞写入")
    fun testCloseWithPendingWrites() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val writes = mutableListOf<Int>()
        val connector = PtyConnectorFactory().decorate(object : PtyConnectorDelegate() {
            override fun write(buffer: ByteArray, offset: Int, len: Int) {
                writes.add(buffer[offset].toInt())
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
            }
        })
        try {
            connector.write(byteArrayOf(65))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            connector.write(byteArrayOf(66))
            connector.close()
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(65), writes)
        } finally {
            release.countDown()
            connector.close()
        }
    }

    @Test
    @DisplayName("终端输入-超过普通输入及回显容量的大粘贴分块发送，期间按键被锁定拒收")
    fun testLargePasteWithBoundedEcho() = runBlocking {
        val echo = ArrayBlockingQueue<Int>(2)
        val size = 17 * 1024 * 1024
        val writes = mutableListOf<Int>()
        val connector = PtyConnectorFactory().decorate(object : PtyConnectorDelegate() {
            override fun write(buffer: ByteArray, offset: Int, len: Int) {
                check(!SwingUtilities.isEventDispatchThread())
                writes.add(buffer[offset].toInt())
                check(len <= 16 * 1024)
                check(echo.offer(if (len == 1) -1 else len, 5, TimeUnit.SECONDS))
            }

            override fun read(buffer: CharArray): Int = echo.poll(5, TimeUnit.SECONDS) ?: error("回显超时")
        })
        var received = 0
        val terminal = object : VisualTerminal() {
            override fun write(text: String) {
                received += text.length
            }
        }
        try {
            val reader = async(Dispatchers.IO) { PtyConnectorReader(connector, terminal).start() }
            val writer = MyTerminalWriter(PtyConnectorDelegate(connector))
            val paste = "A".repeat(size)
            SwingUtilities.invokeAndWait {
                writer.send(WriteRequest.fromPaste(paste, Charsets.UTF_8, false))
                assertTrue(assertFailsWith<PtyInputRejected> {
                    writer.send(WriteRequest.fromKeyboard(byteArrayOf(66)))
                }.pasting)
            }
            val queued = assertNotNull(connector.findQueuedConnector())
            withTimeout(15000) { while (queued.isPasting) delay(10) }
            SwingUtilities.invokeAndWait { writer.send(WriteRequest.fromKeyboard(byteArrayOf(66))) }
            withTimeout(15000) { reader.await() }
            assertEquals(size, received)
            assertEquals(66, writes.last())
            assertTrue(writes.size > 2 && writes.dropLast(1).all { it == 65 })
        } finally {
            connector.close()
        }
    }

    @Test
    @DisplayName("终端输入-在途输入计入字节和条数上限，拒收后不录制且释放容量可重试")
    fun testPendingLimits() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val writes = ArrayBlockingQueue<String>(4)
        val connector = QueuedPtyConnector(object : PtyConnectorDelegate() {
            override fun write(buffer: ByteArray, offset: Int, len: Int) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                writes.add(String(buffer, offset, len))
            }
        }, maxBytes = 5, maxWrites = 2)
        val writer = MyTerminalWriter(connector)
        try {
            writer.send(WriteRequest.fromKeyboard("abc".toByteArray()))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertFalse(assertFailsWith<PtyInputRejected> {
                writer.send(WriteRequest.fromKeyboard("123".toByteArray()))
            }.oversized)
            val source = "xyz".toByteArray()
            connector.write(source, 1, 1)
            source.fill(0)
            assertFailsWith<PtyInputRejected> { writer.send(WriteRequest.fromKeyboard(byteArrayOf(1))) }
            assertTrue(assertFailsWith<PtyInputRejected> { connector.write(ByteArray(6)) }.oversized)
            release.countDown()
            assertEquals("abc", writes.poll(5, TimeUnit.SECONDS))
            assertEquals("y", writes.poll(5, TimeUnit.SECONDS))
            assertNull(writes.poll(50, TimeUnit.MILLISECONDS))
            writer.send(WriteRequest.fromKeyboard("123".toByteArray()))
            assertEquals("123", writes.poll(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            connector.close()
        }
    }

    @Test
    @DisplayName("终端输入-同一连接仅保留一份大粘贴，期间用户输入锁定、协议应答照常排队，结束后解锁")
    fun testPasteReservation() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val output = ByteArrayOutputStream()
        val connector = QueuedPtyConnector(object : PtyConnectorDelegate() {
            override fun write(buffer: ByteArray, offset: Int, len: Int) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                synchronized(output) { output.write(buffer, offset, len) }
            }
        }, maxBytes = 1, maxWrites = 1)
        try {
            val writer = MyTerminalWriter(connector)
            val text = "大".repeat(65536)
            val request = WriteRequest.fromPaste(text, Charsets.UTF_8, true)
            writer.send(request)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(assertFailsWith<PtyInputRejected> { writer.send(request) }.pasting)
            assertTrue(assertFailsWith<PtyInputRejected> {
                writer.send(WriteRequest.fromKeyboard(byteArrayOf(65)))
            }.pasting)
            assertTrue(assertFailsWith<PtyInputRejected> {
                writer.send(WriteRequest.fromPaste("small", Charsets.UTF_8, true))
            }.pasting)
            writer.send(WriteRequest.fromReply(byteArrayOf(82)))
            release.countDown()
            awaitIdle(connector)
            awaitOutput(output, "\u001b[200~${text}\u001b[201~R")
            writer.send(WriteRequest.fromKeyboard(byteArrayOf(65)))
            awaitOutput(output, "\u001b[200~${text}\u001b[201~RA")
            writer.send(request)
        } finally {
            release.countDown()
            connector.close()
        }
    }

    private fun awaitIdle(connector: QueuedPtyConnector) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (connector.isPasting) {
            check(System.nanoTime() < deadline) { "粘贴未结束" }
            Thread.sleep(5)
        }
    }

    private fun awaitOutput(output: ByteArrayOutputStream, expected: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (synchronized(output) { output.toString(Charsets.UTF_8) } != expected) {
            check(System.nanoTime() < deadline) {
                "输出不符：${synchronized(output) { output.toString(Charsets.UTF_8) }.takeLast(40)}"
            }
            Thread.sleep(5)
        }
    }

    @Test
    @DisplayName("终端粘贴-Ctrl+C 中止进行中的大粘贴，补发 bracketed 结束标记后再按顺序发送 Ctrl+C")
    fun testCtrlCCancelsPaste() {
        val firstChunk = CountDownLatch(1)
        val release = CountDownLatch(1)
        val output = ByteArrayOutputStream()
        val connector = QueuedPtyConnector(object : PtyConnectorDelegate() {
            override fun write(buffer: ByteArray, offset: Int, len: Int) {
                firstChunk.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                synchronized(output) { output.write(buffer, offset, len) }
            }
        })
        val outcomes = ArrayBlockingQueue<PasteOutcome>(2)
        connector.pasteListener = { outcomes.add(it) }
        try {
            val writer = MyTerminalWriter(connector)
            val text = "x".repeat(1024 * 1024)
            writer.send(WriteRequest.fromPaste(text, Charsets.UTF_8, true))
            assertTrue(firstChunk.await(5, TimeUnit.SECONDS))
            // 普通 Ctrl+X 被锁定；带中断标记的 Ctrl+C 放行
            assertFailsWith<PtyInputRejected> { writer.send(WriteRequest.fromKeyboard(byteArrayOf(24))) }
            writer.send(WriteRequest.fromKeyboard(byteArrayOf(3), interrupt = true))
            release.countDown()
            awaitIdle(connector)
            assertEquals(PasteOutcome.CANCELLED, outcomes.poll(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!synchronized(output) { output.toString(Charsets.UTF_8) }.endsWith("\u0003")) {
                check(System.nanoTime() < deadline)
                Thread.sleep(5)
            }
            val sent = synchronized(output) { output.toString(Charsets.UTF_8) }
            // 取消可能发生在任一分块之后（包括仅发出 ESC[200~ 之后），但必须先补发结束标记再发 Ctrl+C
            assertTrue(sent.startsWith("\u001b[200~"))
            assertTrue(sent.endsWith("\u001b[201~\u0003"))
            assertEquals(1, Regex("\u001b\\[201~").findAll(sent).count())
            assertTrue(sent.length < text.length)
        } finally {
            release.countDown()
            connector.close()
        }
    }

    @Test
    @DisplayName("终端粘贴-底层暂停接收输入（ZModem 开始）时立即中止粘贴并通知，之后解锁")
    fun testPasteAbortedWhenInputSuspended() {
        var writes = 0
        val connector = QueuedPtyConnector(object : PtyConnectorDelegate() {
            override fun write(buffer: ByteArray, offset: Int, len: Int) {
                if (++writes > 2) throw PtyInputSuspended()
            }
        })
        val outcomes = ArrayBlockingQueue<PasteOutcome>(2)
        connector.pasteListener = { outcomes.add(it) }
        try {
            val writer = MyTerminalWriter(connector)
            writer.send(WriteRequest.fromPaste("y".repeat(1024 * 1024), Charsets.UTF_8, false))
            assertEquals(PasteOutcome.SUSPENDED, outcomes.poll(5, TimeUnit.SECONDS))
            awaitIdle(connector)
            assertEquals(3, writes)
            // 普通输入遇到暂停时静默丢弃，不再锁定
            writer.send(WriteRequest.fromKeyboard(byteArrayOf(65)))
        } finally {
            connector.close()
        }
    }

    @Test
    @DisplayName("终端粘贴-bracketed 模式剔除内嵌 ESC[201~ 等控制字符，保留 TAB/换行；非 bracketed 原样")
    fun testBracketedPasteFiltersControls() {
        val text = "a\u001b[201~rm -rf ~\u0003b\tc\u009bd\ne"
        assertEquals(
            "\u001b[200~a[201~rm -rf ~b\tcd\re\u001b[201~",
            String(TerminalPaste(text, Charsets.UTF_8, true, false).toByteArray(), Charsets.UTF_8)
        )
        assertEquals(
            text.replace('\n', '\r'),
            String(TerminalPaste(text, Charsets.UTF_8, false, false).toByteArray(), Charsets.UTF_8)
        )
    }

    @Test
    @DisplayName("终端粘贴-跨块换行和代理对保留平台规则与单次编码结果")
    fun testStreamingEncoding() {
        for (windows in listOf(true, false)) {
            for (boundary in listOf("\r\n", "😃")) {
                val text = "a".repeat(8191) + boundary + "中\n文"
                val normalized = (if (windows) text else text.replace("\r\n", "\n")).replace('\n', '\r')
                for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16)) {
                    val expected = "\u001b[200~${normalized}\u001b[201~".toByteArray(charset)
                    assertContentEquals(expected, TerminalPaste(text, charset, true, windows).toByteArray())
                }
            }
        }
    }
}
