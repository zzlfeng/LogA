package com.loga

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 崩溃时采集的环境上下文（全部在崩溃现场同步读取，不可阻塞或抛出异常）。
 */
data class CrashEnvironment(
    val appVersion: String,
    val versionCode: Int,
    val gitHash: String,
    val deviceTag: String = "unknown",
    val deviceInfo: String,
    val memoryInfo: String,
    val extras: Map<String, String> = emptyMap()
)

/**
 * 本地未捕获异常处理器：
 * - 接管 [Thread.setDefaultUncaughtExceptionHandler]，先保存系统原有的 handler
 * - 崩溃时同步 flush 异步日志队列，并同步写入 `.txt`、`.json` 及 `.state.json` sidecar
 * - 写完后将异常交还给原有 handler，保证进程崩溃行为与系统一致
 */
class CrashHandler(
    private val fileManager: LogFileManager,
    private val stateStore: CrashUploadStateStore,
    private val environmentProvider: () -> CrashEnvironment,
    private val appPackagePrefix: String = Logger.appPackagePrefix,
    private val recentLogsProvider: () -> List<String> = { Logger.getRecentLogs() },
    private val flushLogsAction: () -> Unit = { Logger.flushBlocking(1_000L) },
    private val clock: () -> Long = System::currentTimeMillis
) : Thread.UncaughtExceptionHandler {

    @Volatile
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    private val installed = AtomicBoolean(false)
    private val handling = AtomicBoolean(false)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current !== this) {
            previousHandler = current
            Thread.setDefaultUncaughtExceptionHandler(this)
        }
    }

    /**
     * 卸载当前处理器并恢复先前注册的 handler。
     */
    fun uninstall() {
        if (!installed.compareAndSet(true, false)) return
        if (Thread.getDefaultUncaughtExceptionHandler() === this) {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
        previousHandler = null
    }

    /**
     * 供单元测试显式注入前驱 handler 后验证链式调用。
     */
    internal fun installWithPrevious(previous: Thread.UncaughtExceptionHandler?) {
        previousHandler = previous
        installed.set(true)
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (handling.compareAndSet(false, true)) {
            try {
                captureSynchronously(thread, throwable)
            } catch (_: Throwable) {
                // 绝不在崩溃处理器内部二次抛出异常导致死循环
            }
        }
        val prev = previousHandler
        if (prev != null && prev !== this) {
            prev.uncaughtException(thread, throwable)
        }
    }

    /**
     * 同步采集并落盘崩溃文件，返回生成的 JSON 文件。
     */
    fun captureSynchronously(thread: Thread, throwable: Throwable): File {
        try {
            flushLogsAction()
        } catch (_: Throwable) {
        }

        val now = clock()
        val env = try {
            environmentProvider()
        } catch (_: Throwable) {
            CrashEnvironment(
                appVersion = "unknown",
                versionCode = 0,
                gitHash = "unknown",
                deviceTag = "unknown",
                deviceInfo = "unknown",
                memoryInfo = "unknown"
            )
        }

        val rawStack = formatThrowable(throwable)
        val sanitizedStack = LogSanitizer.sanitize(rawStack)
        val allThreads = LogSanitizer.sanitize(collectAllThreadsStack())
        val recentLogs = try {
            recentLogsProvider().map { LogSanitizer.sanitize(it) }
        } catch (_: Throwable) {
            emptyList()
        }
        val sanitizedExtras = env.extras.mapValues { (_, v) -> LogSanitizer.sanitize(v) }

        val report = CrashReport(
            crashId = CrashIdGenerator.generate(sanitizedStack),
            timestamp = now,
            appVersion = env.appVersion,
            versionCode = env.versionCode,
            gitHash = env.gitHash,
            deviceTag = env.deviceTag,
            deviceInfo = env.deviceInfo,
            memoryInfo = env.memoryInfo,
            threadName = thread.name,
            stackTrace = sanitizedStack,
            allThreadsStack = allThreads,
            recentLogs = recentLogs,
            exitReason = null,
            extras = sanitizedExtras
        )

        return writeCrashFiles(
            fileManager = fileManager,
            stateStore = stateStore,
            report = report,
            suffix = "",
            appPackagePrefix = appPackagePrefix
        )
    }

    private fun formatThrowable(throwable: Throwable): String {
        val sw = StringWriter(1024)
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }

    private fun collectAllThreadsStack(): String {
        return try {
            val sb = StringBuilder(2048)
            val allStacks = Thread.getAllStackTraces()
            for ((t, frames) in allStacks) {
                sb.append('"').append(t.name).append("\" state=").append(t.state).append('\n')
                for (frame in frames) {
                    sb.append("    at ").append(frame).append('\n')
                }
            }
            sb.toString()
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        private val fileTimeFormat = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyyMMdd_HHmmss-SSS", Locale.US)
        }

        @JvmStatic
        @JvmOverloads
        fun writeCrashFiles(
            fileManager: LogFileManager,
            stateStore: CrashUploadStateStore,
            report: CrashReport,
            suffix: String = "",
            appPackagePrefix: String = Logger.appPackagePrefix
        ): File {
            fileManager.ensureDirectories()
            val timePart = fileTimeFormat.get()!!.format(Date(report.timestamp))
            val baseName = "crash-$timePart$suffix"
            val txtFile = File(fileManager.crashDir, "$baseName.txt")
            val jsonFile = File(fileManager.crashDir, "$baseName.json")

            txtFile.writeText(report.toReadableText(appPackagePrefix), StandardCharsets.UTF_8)
            jsonFile.writeText(report.toJson(), StandardCharsets.UTF_8)
            stateStore.write(
                jsonFile,
                CrashUploadState(
                    crashId = report.crashId,
                    status = CrashUploadStatus.PENDING
                )
            )
            try {
                fileManager.cleanup(nowMillis = report.timestamp)
            } catch (_: Throwable) {
            }
            return jsonFile
        }
    }
}
