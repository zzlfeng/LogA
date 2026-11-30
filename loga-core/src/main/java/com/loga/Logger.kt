package com.loga

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.PrintWriter
import java.io.StringWriter
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 异步日志引擎：
 * - 调用线程热路径前置最低等级短路过滤，零正则脱敏、零日期格式化、零堆栈序列化
 * - 有界队列（满时丢弃最旧记录，绝不阻塞调用线程）
 * - 单 IO 协程顺序完成脱敏、格式化并写入所有 [LogSink]
 * - ERROR 日志立即 flush；崩溃时支持 [flushBlocking] 同步落盘
 * - 维护最近 N 条脱敏日志环形缓冲，供崩溃报告附带上下文
 */
class LogEngine(
    val config: LoggerConfig,
    private val sinks: List<LogSink>,
    private val rateLimiter: LogRateLimiter = LogRateLimiter(config.highFreqTagIntervalsMs, config.clock),
    private val autoStartWorker: Boolean = true
) {

    private class RawQueuedItem(
        val timestampMillis: Long,
        val level: LogLevel,
        val tag: String,
        val threadName: String,
        val rawMessage: String,
        val suppressedCount: Int,
        val throwable: Throwable?
    )

    private val lock = ReentrantLock()
    private val drainedCondition = lock.newCondition()
    private val queue = ArrayDeque<RawQueuedItem>(config.queueCapacity)
    private val recentLogs = ArrayDeque<String>(config.recentLogCapacity)

    private val droppedCount = AtomicLong(0L)

    @Volatile
    private var inFlight = false

    @Volatile
    private var closed = false

    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    private val executor = if (autoStartWorker) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "loga-writer").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val dispatcher = executor?.asCoroutineDispatcher()
    private val scope = dispatcher?.let { CoroutineScope(SupervisorJob() + it) }

    init {
        if (autoStartWorker) {
            scope?.launch {
                for (signal in wakeChannel) {
                    drainQueueOnWorker()
                }
            }
        }
    }

    fun log(
        level: LogLevel,
        tag: String?,
        message: String?,
        throwable: Throwable? = null
    ) {
        if (closed) return
        if (!shouldAccept(level)) return

        val safeTag = if (tag.isNullOrBlank()) "App" else tag
        val decision = rateLimiter.check(safeTag, level)
        if (!decision.allowed) {
            return
        }

        val item = RawQueuedItem(
            timestampMillis = config.clock(),
            level = level,
            tag = safeTag,
            threadName = Thread.currentThread().name,
            rawMessage = message ?: "",
            suppressedCount = decision.suppressedSinceLastAllowed,
            throwable = throwable
        )

        lock.withLock {
            if (queue.size >= config.queueCapacity) {
                queue.pollFirst()
                droppedCount.incrementAndGet()
            }
            queue.addLast(item)
        }

        if (autoStartWorker) {
            wakeChannel.trySend(Unit)
        }
    }

    private fun shouldAccept(level: LogLevel): Boolean {
        if (sinks.isEmpty()) return false
        for (i in sinks.indices) {
            if (level.priority >= sinks[i].minLevel().priority) {
                return true
            }
        }
        return false
    }

    /**
     * 供单元测试（当 [autoStartWorker] = false）或手动同步排空队列使用。
     */
    fun drainSynchronously() {
        drainQueueOnWorker()
    }

    private fun drainQueueOnWorker() {
        var wroteAny = false
        while (true) {
            val raw = lock.withLock {
                val next = queue.pollFirst()
                if (next == null) {
                    inFlight = false
                    drainedCondition.signalAll()
                    null
                } else {
                    inFlight = true
                    next
                }
            } ?: break

            val messageWithSuppressed = if (raw.suppressedCount > 0) {
                "${raw.rawMessage} [suppressed ${raw.suppressedCount} logs]"
            } else {
                raw.rawMessage
            }
            val sanitizedMessage = LogSanitizer.sanitize(messageWithSuppressed)
            val sanitizedStack = raw.throwable?.let { LogSanitizer.sanitize(formatThrowable(it)) }

            val entry = LogEntry(
                timestampMillis = raw.timestampMillis,
                level = raw.level,
                tag = raw.tag,
                threadName = raw.threadName,
                message = sanitizedMessage,
                throwableStack = sanitizedStack
            )
            val formattedLine = LogFormatter.format(entry)

            if (config.recentLogCapacity > 0) {
                lock.withLock {
                    if (recentLogs.size >= config.recentLogCapacity) {
                        recentLogs.pollFirst()
                    }
                    recentLogs.addLast(formattedLine)
                }
            }

            wroteAny = true
            for (i in sinks.indices) {
                val sink = sinks[i]
                try {
                    sink.write(entry, formattedLine)
                    if (entry.level.priority >= LogLevel.ERROR.priority) {
                        sink.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (wroteAny) {
            flushAllSinks()
        }
        lock.withLock {
            inFlight = false
            drainedCondition.signalAll()
        }
    }

    /**
     * 阻塞等待队列消费完毕并刷新所有 Sink（崩溃时使用）。
     * 若超时或非异步模式，仍会兜底刷新所有 Sink。
     */
    fun flushBlocking(timeoutMs: Long = 1_500L): Boolean {
        if (!autoStartWorker) {
            drainSynchronously()
            flushAllSinks()
            return true
        }

        wakeChannel.trySend(Unit)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        var drained = false
        lock.withLock {
            while (queue.isNotEmpty() || inFlight) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) {
                    break
                }
                try {
                    drainedCondition.awaitNanos(remainingNanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            drained = queue.isEmpty() && !inFlight
        }
        flushAllSinks()
        return drained
    }

    fun getRecentLogs(limit: Int = config.recentLogCapacity): List<String> {
        lock.withLock {
            if (recentLogs.isEmpty() || limit <= 0) return emptyList()
            val all = ArrayList(recentLogs)
            return if (all.size <= limit) all else all.subList(all.size - limit, all.size)
        }
    }

    fun getDroppedCount(): Long = droppedCount.get()

    fun getPendingCount(): Int = lock.withLock { queue.size }

    fun shutdown(flushTimeoutMs: Long = 1_500L) {
        if (closed) return
        flushBlocking(flushTimeoutMs)
        closed = true
        wakeChannel.close()
        for (i in sinks.indices) {
            try {
                sinks[i].close()
            } catch (_: Exception) {
            }
        }
        dispatcher?.close()
        executor?.shutdown()
    }

    private fun flushAllSinks() {
        for (i in sinks.indices) {
            try {
                sinks[i].flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun formatThrowable(throwable: Throwable): String {
        val sw = StringWriter(512)
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }
}

/**
 * 全局日志门面，签名与 [android.util.Log] 保持一致，便于 Java/Kotlin 调用点直接替换。
 */
object Logger {

    @Volatile
    private var engine: LogEngine? = null

    @Volatile
    var fileManager: LogFileManager? = null
        private set

    @Volatile
    var appPackagePrefix: String = ""
        internal set

    @Volatile
    var logUploader: LogUploader = NoopLogUploader

    @Volatile
    var crashUploader: CrashUploader = NoopCrashUploader

    @Volatile
    var crashUploadScheduler: CrashUploadScheduler? = null
        private set

    @JvmStatic
    @JvmOverloads
    fun init(
        config: LoggerConfig,
        fileManager: LogFileManager,
        sinks: List<LogSink>,
        logUploader: LogUploader = NoopLogUploader,
        crashUploader: CrashUploader = NoopCrashUploader,
        crashUploadScheduler: CrashUploadScheduler? = null,
        appPackagePrefix: String = ""
    ) {
        val oldEngine = engine
        this.fileManager = fileManager
        this.appPackagePrefix = appPackagePrefix
        this.logUploader = logUploader
        this.crashUploader = crashUploader
        this.crashUploadScheduler = crashUploadScheduler
        this.engine = LogEngine(config = config, sinks = sinks)
        oldEngine?.shutdown(500L)
    }

    @JvmStatic
    fun isInitialized(): Boolean = engine != null

    @JvmStatic
    @JvmOverloads
    fun shutdown(flushTimeoutMs: Long = 1_500L) {
        val oldEngine = engine
        engine = null
        oldEngine?.shutdown(flushTimeoutMs)
    }

    @JvmStatic
    @JvmOverloads
    fun v(tag: String?, msg: String?, tr: Throwable? = null) {
        dispatch(LogLevel.VERBOSE, tag, msg, tr)
    }

    @JvmStatic
    @JvmOverloads
    fun d(tag: String?, msg: String?, tr: Throwable? = null) {
        dispatch(LogLevel.DEBUG, tag, msg, tr)
    }

    @JvmStatic
    @JvmOverloads
    fun i(tag: String?, msg: String?, tr: Throwable? = null) {
        dispatch(LogLevel.INFO, tag, msg, tr)
    }

    @JvmStatic
    @JvmOverloads
    fun w(tag: String?, msg: String?, tr: Throwable? = null) {
        dispatch(LogLevel.WARN, tag, msg, tr)
    }

    @JvmStatic
    fun w(tag: String?, tr: Throwable) {
        dispatch(LogLevel.WARN, tag, tr.message ?: "", tr)
    }

    @JvmStatic
    @JvmOverloads
    fun e(tag: String?, msg: String?, tr: Throwable? = null) {
        dispatch(LogLevel.ERROR, tag, msg, tr)
    }

    @JvmStatic
    @JvmOverloads
    fun flushBlocking(timeoutMs: Long = 1_500L): Boolean {
        return engine?.flushBlocking(timeoutMs) ?: true
    }

    @JvmStatic
    @JvmOverloads
    fun getRecentLogs(limit: Int = LoggerConfig.DEFAULT_RECENT_LOG_CAPACITY): List<String> {
        return engine?.getRecentLogs(limit) ?: emptyList()
    }

    @JvmStatic
    @JvmOverloads
    fun enableVerboseTemporarily(durationMs: Long = LoggerConfig.DEFAULT_VERBOSE_DURATION_MS) {
        engine?.config?.enableVerboseTemporarily(durationMs)
    }

    @JvmStatic
    fun disableVerboseOverride() {
        engine?.config?.disableVerboseOverride()
    }

    @JvmStatic
    fun isVerboseOverrideActive(): Boolean {
        return engine?.config?.isVerboseOverrideActive() ?: false
    }

    private fun dispatch(level: LogLevel, tag: String?, msg: String?, tr: Throwable?) {
        val currentEngine = engine
        if (currentEngine != null) {
            currentEngine.log(level, tag, msg, tr)
        } else {
            // 未初始化时的安全回退：脱敏后直接打印 Logcat
            val safeTag = tag?.ifBlank { "App" } ?: "App"
            val safeMsg = LogSanitizer.sanitize(msg ?: "")
            try {
                val full = if (tr != null) "$safeMsg\n${android.util.Log.getStackTraceString(tr)}" else safeMsg
                android.util.Log.println(level.priority, safeTag, full)
            } catch (_: Throwable) {
                // 纯 JVM 单元测试环境中 android.util.Log 不可用时静默忽略
            }
        }
    }
}
