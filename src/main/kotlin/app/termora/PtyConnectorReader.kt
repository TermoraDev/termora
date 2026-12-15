package app.termora

import app.termora.terminal.PtyConnector
import app.termora.terminal.Terminal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.awt.Component
import java.awt.DisplayMode
import java.awt.GraphicsEnvironment
import java.beans.PropertyChangeListener
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.time.Duration.Companion.milliseconds

internal const val MIN_PTY_REFRESH_RATE_HZ = 30
internal const val MAX_PTY_REFRESH_RATE_HZ = 144
internal const val DEFAULT_PTY_REFRESH_RATE_HZ = 60
internal const val REFRESH_RATE_RECHECK_INTERVAL_NANOS = 2_000_000_000L

internal fun frameIntervalNanosForRefreshRate(refreshRateHz: Int): Long {
    val effectiveHz = if (refreshRateHz <= 0) {
        DEFAULT_PTY_REFRESH_RATE_HZ
    } else {
        refreshRateHz.coerceIn(MIN_PTY_REFRESH_RATE_HZ, MAX_PTY_REFRESH_RATE_HZ)
    }
    return 1_000_000_000L / effectiveHz
}

internal val DEFAULT_PTY_FRAME_INTERVAL_NANOS =
    frameIntervalNanosForRefreshRate(DEFAULT_PTY_REFRESH_RATE_HZ)

internal interface PtyFrameIntervalProvider {
    fun currentFrameIntervalNanos(): Long
    fun refreshOnEdtIfStale(nowNanos: Long) {}
}

internal class FixedFrameIntervalProvider(
    private val intervalNanos: Long,
) : PtyFrameIntervalProvider {
    override fun currentFrameIntervalNanos(): Long = intervalNanos
}

private fun readComponentRefreshRateHz(component: Component): Int {
    val gc = component.graphicsConfiguration
    if (gc != null) {
        return gc.device?.displayMode?.refreshRate ?: DisplayMode.REFRESH_RATE_UNKNOWN
    }
    if (GraphicsEnvironment.isHeadless()) {
        return DisplayMode.REFRESH_RATE_UNKNOWN
    }
    return GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.displayMode.refreshRate
}

/**
 * 追踪组件所在显示器的刷新率，将输出帧间隔钳位到 30Hz–144Hz（未知或 headless 时回退 60Hz），
 * 通过 `@Volatile` 缓存供 IO 线程无锁读取，并在 EDT 定时复检以兜底刷新率热切换。
 */
internal class DisplayFrameIntervalTracker(
    private val component: Component,
    private val refreshRateReader: () -> Int = { readComponentRefreshRateHz(component) },
    private val nanoTimeProvider: () -> Long = System::nanoTime,
    private val recheckIntervalNanos: Long = REFRESH_RATE_RECHECK_INTERVAL_NANOS,
) : PtyFrameIntervalProvider, Disposable {

    @Volatile
    private var cachedFrameIntervalNanos: Long

    @Volatile
    private var lastRefreshNanos: Long

    @Volatile
    private var disposed = false

    private val propertyChangeListener = PropertyChangeListener {
        refreshNow(nanoTimeProvider())
    }

    init {
        lastRefreshNanos = nanoTimeProvider()
        cachedFrameIntervalNanos = frameIntervalNanosForRefreshRate(safeReadRefreshRate())
        component.addPropertyChangeListener("graphicsConfiguration", propertyChangeListener)
    }

    private fun safeReadRefreshRate(): Int {
        return try {
            refreshRateReader()
        } catch (_: Throwable) {
            DisplayMode.REFRESH_RATE_UNKNOWN
        }
    }

    private fun refreshNow(nowNanos: Long) {
        if (disposed) return
        cachedFrameIntervalNanos = frameIntervalNanosForRefreshRate(safeReadRefreshRate())
        lastRefreshNanos = nowNanos
    }

    override fun currentFrameIntervalNanos(): Long = cachedFrameIntervalNanos

    override fun refreshOnEdtIfStale(nowNanos: Long) {
        if (disposed) return
        if (nowNanos - lastRefreshNanos >= recheckIntervalNanos) {
            refreshNow(nowNanos)
        }
    }

    override fun dispose() {
        disposed = true
        component.removePropertyChangeListener("graphicsConfiguration", propertyChangeListener)
    }
}

internal interface PtyOutputScheduler {
    fun nanoTime(): Long
    fun invokeLater(task: () -> Unit)
    fun scheduleDelayed(delayMs: Int, task: () -> Unit): CancellableHandle
}

internal interface CancellableHandle {
    fun cancel()
}

private object SwingPtyOutputScheduler : PtyOutputScheduler {
    override fun nanoTime(): Long = System.nanoTime()

    override fun invokeLater(task: () -> Unit) {
        SwingUtilities.invokeLater(task)
    }

    override fun scheduleDelayed(delayMs: Int, task: () -> Unit): CancellableHandle {
        val timer = Timer(delayMs) { task() }
        timer.isRepeats = false
        timer.start()
        return object : CancellableHandle {
            override fun cancel() {
                timer.stop()
            }
        }
    }
}

/**
 * 带背压与自适应刷新率合批的 PTY 输出调度器：
 * - 空闲时首包立即投递 EDT（0ms 回显延迟）
 * - 高吞吐刷屏时按当前显示器刷新率（30Hz–144Hz，未知回退 60Hz）窗口合批写入并限制单帧字符数，避免堵死 EDT
 * - 背压等待最长 [maxBackpressureWaitMillis]：若整个等待窗口内 EDT 既未开始新一轮排空、也不在排空中
 *   判定为停摆并转入溢出模式继续读取；单帧 onBatch 较久时仍保留背压
 * - 溢出模式设有硬上限 [maxStalledPendingChars]，超过后重新无超时等待，防止 EDT 长期停摆时堆内存无限增长
 * - EOF 后同样按 [maxDrainCharsPerFrame] 分批连续投递，不一次性拼接全部积压
 * - 每次排程都递增代号，过期的定时器/投递任务直接忽略，避免后注册的过期句柄覆盖新句柄导致输出永久停滞
 */
internal class PtyOutputDispatcher(
    private val scheduler: PtyOutputScheduler = SwingPtyOutputScheduler,
    private val frameIntervalProvider: PtyFrameIntervalProvider = FixedFrameIntervalProvider(
        DEFAULT_PTY_FRAME_INTERVAL_NANOS
    ),
    private val maxPendingChars: Int = 256 * 1024,
    private val maxDrainCharsPerFrame: Int = 128 * 1024,
    private val maxBackpressureWaitMillis: Long = 100,
    private val maxStalledPendingChars: Int = 32 * maxPendingChars,
    private val onBatch: (String) -> Unit,
) {
    private val lock = Any()
    private val pending = ArrayDeque<String>()
    private var pendingChars = 0
    private var scheduled = false
    private var cancelled = false
    private var eofReached = false
    private var hasDrained = false
    private var lastDrainNanos = 0L
    private var spaceAvailable: CompletableDeferred<Unit>? = null
    private var pendingTimerHandle: CancellableHandle? = null
    private var scheduleGeneration = 0L
    private var edtStalled = false
    private var drainSeq = 0L
    private var draining = false
    private val drained = CompletableDeferred<Unit>()

    /** 当前积压字符数（测试观测用） */
    internal val pendingCharCount: Int get() = synchronized(lock) { pendingChars }

    private fun currentFrameIntervalNanos(): Long {
        return frameIntervalProvider.currentFrameIntervalNanos().coerceAtLeast(1_000_000L)
    }

    suspend fun enqueue(text: String) {
        if (text.isEmpty()) return

        while (true) {
            var waitDeferred: CompletableDeferred<Unit>? = null
            var scheduleAction = 0 // 0=none, 1=invokeLater, 2=delayed
            var delayMs = 0
            var token = 0L
            var seqAtWait = 0L
            var waitWithTimeout = true

            synchronized(lock) {
                if (cancelled) return
                val overCap = pendingChars >= maxPendingChars && pending.isNotEmpty()
                val overStalledCeiling = pendingChars >= maxStalledPendingChars
                if (overCap && (!edtStalled || overStalledCeiling)) {
                    seqAtWait = drainSeq
                    // 溢出模式已达硬上限：不再以超时逃逸，等待 EDT 真正排空
                    waitWithTimeout = !edtStalled
                    val existing = spaceAvailable
                    waitDeferred = if (existing != null && !existing.isCompleted) {
                        existing
                    } else {
                        CompletableDeferred<Unit>().also { spaceAvailable = it }
                    }
                } else {
                    pending.addLast(text)
                    pendingChars += text.length
                    if (!scheduled) {
                        scheduled = true
                        token = ++scheduleGeneration
                        val frameIntervalNanos = currentFrameIntervalNanos()
                        val elapsed = scheduler.nanoTime() - lastDrainNanos
                        if (!hasDrained || elapsed >= frameIntervalNanos) {
                            scheduleAction = 1
                        } else {
                            scheduleAction = 2
                            delayMs = ((frameIntervalNanos - elapsed + 999_999L) / 1_000_000L)
                                .toInt().coerceAtLeast(1)
                        }
                    }
                }
            }

            val wait = waitDeferred
            if (wait != null) {
                if (!waitWithTimeout) {
                    wait.await()
                    continue
                }
                val released = withTimeoutOrNull(maxBackpressureWaitMillis) { wait.await() }
                if (released == null) {
                    synchronized(lock) {
                        // 仅当等待窗口内没有任何排空开始、且当前也不在排空中，才判定 EDT 停摆
                        if (!cancelled && spaceAvailable === wait && !draining && drainSeq == seqAtWait) {
                            edtStalled = true
                        }
                    }
                }
                continue
            }

            schedule(scheduleAction, delayMs, token)
            return
        }
    }

    private fun schedule(action: Int, delayMs: Int, token: Long) {
        when (action) {
            1 -> scheduler.invokeLater { drainOnEdt(token) }
            2 -> {
                val handle = scheduler.scheduleDelayed(delayMs) { drainOnEdt(token) }
                var stale: CancellableHandle? = null
                synchronized(lock) {
                    if (cancelled || !scheduled || scheduleGeneration != token) {
                        // 定时器可能已在注册前触发并排了新一轮；过期句柄直接作废，绝不覆盖新句柄
                        stale = handle
                    } else {
                        stale = pendingTimerHandle
                        pendingTimerHandle = handle
                    }
                }
                stale?.cancel()
            }
        }
    }

    private fun drainOnEdt(token: Long) {
        var batch: String? = null
        var oldTimer: CancellableHandle? = null
        val frameStartNanos = scheduler.nanoTime()
        frameIntervalProvider.refreshOnEdtIfStale(frameStartNanos)

        synchronized(lock) {
            if (token != scheduleGeneration) {
                // 过期任务：已有更新一轮排程负责排空
                return
            }
            edtStalled = false
            oldTimer = pendingTimerHandle
            pendingTimerHandle = null
            if (cancelled || pending.isEmpty()) {
                scheduled = false
                spaceAvailable?.complete(Unit)
                spaceAvailable = null
                return@synchronized
            }
            batch = popBatchLocked()
            drainSeq++
            draining = true
            hasDrained = true
            lastDrainNanos = frameStartNanos
            if (pendingChars < maxPendingChars) {
                spaceAvailable?.complete(Unit)
                spaceAvailable = null
            }
        }
        oldTimer?.cancel()

        val text = batch ?: return
        try {
            onBatch(text)
        } finally {
            var nextAction = 0
            var nextDelayMs = 0
            var nextToken = 0L
            synchronized(lock) {
                draining = false
                if (cancelled) {
                    scheduled = false
                    pending.clear()
                    pendingChars = 0
                    spaceAvailable?.complete(Unit)
                    spaceAvailable = null
                } else if (pending.isEmpty()) {
                    scheduled = false
                    if (eofReached) drained.complete(Unit)
                } else {
                    scheduled = true
                    nextToken = ++scheduleGeneration
                    val frameIntervalNanos = currentFrameIntervalNanos()
                    val elapsed = scheduler.nanoTime() - frameStartNanos
                    if (eofReached || elapsed >= frameIntervalNanos) {
                        nextAction = 1
                    } else {
                        nextAction = 2
                        nextDelayMs = ((frameIntervalNanos - elapsed + 999_999L) / 1_000_000L)
                            .toInt().coerceAtLeast(1)
                    }
                }
            }

            schedule(nextAction, nextDelayMs, nextToken)
        }
    }

    private fun popBatchLocked(): String? {
        if (pending.isEmpty()) return null
        val first = pending.removeFirst()
        pendingChars -= first.length
        if (pending.isEmpty() || first.length >= maxDrainCharsPerFrame) {
            return first
        }

        val sb = StringBuilder(first.length + minOf(pendingChars, maxDrainCharsPerFrame))
        sb.append(first)
        while (pending.isNotEmpty() && sb.length < maxDrainCharsPerFrame) {
            val next = pending.removeFirst()
            pendingChars -= next.length
            sb.append(next)
        }
        return sb.toString()
    }

    /** 等到最后一批 onBatch 返回，读取协程才能结束并关闭录制。 */
    fun flushOnEof(): Deferred<Unit> {
        var timerToCancel: CancellableHandle? = null
        var needInvokeLater = false
        var token = 0L
        synchronized(lock) {
            if (cancelled || eofReached) return drained
            eofReached = true
            // 正在执行的 onBatch 会在 finally 中继续排空或通知完成。
            if (draining) return drained
            timerToCancel = pendingTimerHandle
            pendingTimerHandle = null
            if (pending.isNotEmpty()) {
                scheduled = true
                token = ++scheduleGeneration
                needInvokeLater = true
            } else {
                drained.complete(Unit)
            }
        }
        timerToCancel?.cancel()
        if (needInvokeLater) {
            scheduler.invokeLater { drainOnEdt(token) }
        }
        return drained
    }

    fun cancel() {
        var timerToCancel: CancellableHandle? = null
        var waiter: CompletableDeferred<Unit>? = null
        synchronized(lock) {
            cancelled = true
            scheduled = false
            scheduleGeneration++
            pending.clear()
            pendingChars = 0
            timerToCancel = pendingTimerHandle
            pendingTimerHandle = null
            waiter = spaceAvailable
            spaceAvailable = null
        }
        timerToCancel?.cancel()
        waiter?.cancel()
        drained.cancel()
    }
}

class PtyConnectorReader internal constructor(
    private val ptyConnector: PtyConnector,
    private val terminal: Terminal,
    private val frameIntervalProvider: PtyFrameIntervalProvider,
) {

    constructor(
        ptyConnector: PtyConnector,
        terminal: Terminal,
    ) : this(
        ptyConnector = ptyConnector,
        terminal = terminal,
        frameIntervalProvider = FixedFrameIntervalProvider(DEFAULT_PTY_FRAME_INTERVAL_NANOS),
    )

    companion object {
        private val log = LoggerFactory.getLogger(PtyConnectorReader::class.java)
        private const val READ_BUFFER_SIZE = 16 * 1024
    }

    suspend fun start() {
        val dispatcher = PtyOutputDispatcher(
            frameIntervalProvider = frameIntervalProvider,
        ) { batch ->
            terminal.write(batch)
        }

        try {
            try {
                readOutput(dispatcher)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 异常断线也要先交付已经读取的内容。
                if (currentCoroutineContext().isActive) dispatcher.flushOnEof().await()
                throw e
            }
            if (currentCoroutineContext().isActive) dispatcher.flushOnEof().await()
        } finally {
            dispatcher.cancel()
        }

        if (log.isDebugEnabled) {
            log.debug("PtyConnectorReader stopped")
        }
    }

    private suspend fun readOutput(dispatcher: PtyOutputDispatcher) {
        val buffer = CharArray(READ_BUFFER_SIZE)
        while (currentCoroutineContext().isActive) {
            when (val count = ptyConnector.read(buffer)) {
                -1 -> return
                0 -> delay(10.milliseconds)
                else -> dispatcher.enqueue(String(buffer, 0, count))
            }
        }
    }

}
