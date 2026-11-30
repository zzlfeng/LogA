package com.loga

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * 下次启动时采集上次进程退出原因（Android 11+ / API 30+ 生效，低于 API 30 自动安全跳过）：
 * 补齐 Java `UncaughtExceptionHandler` 无法捕获的 ANR、Native 崩溃、系统低内存查杀（LMK）等退出场景。
 */
class ProcessExitReasonCollector(
    private val context: Context,
    private val fileManager: LogFileManager,
    private val stateStore: CrashUploadStateStore,
    private val prefs: SharedPreferences,
    private val environmentProvider: () -> CrashEnvironment,
    private val appPackagePrefix: String = Logger.appPackagePrefix
) {

    fun collectNewExitReasons(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        return collectNewExitReasonsApi30()
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun collectNewExitReasonsApi30(): Int {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0

        val exitInfos = try {
            activityManager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_QUERY_REASONS)
        } catch (e: Exception) {
            Logger.w(TAG, "Failed to query historical process exit reasons", e)
            return 0
        }

        if (exitInfos.isEmpty()) return 0

        val lastProcessedTimestamp = prefs.getLong(KEY_LAST_EXIT_TIMESTAMP, 0L)
        var newestTimestamp = lastProcessedTimestamp
        var recorded = 0

        // 按时间正序处理，确保 newestTimestamp 单调递增
        val pendingInfos = exitInfos
            .filter { it.timestamp > lastProcessedTimestamp }
            .sortedBy { it.timestamp }

        val env = environmentProvider()

        for (info in pendingInfos) {
            if (info.timestamp > newestTimestamp) {
                newestTimestamp = info.timestamp
            }
            if (!isAbnormalExit(info.reason)) {
                continue
            }

            // 如果 Java CrashHandler 已经在同一时间点（±5秒）写了 Java 崩溃文件，避免重复记录
            if (info.reason == ApplicationExitInfo.REASON_CRASH &&
                hasNearbyJavaCrashFile(info.timestamp)
            ) {
                continue
            }

            val reasonName = reasonToString(info.reason)
            val description = LogSanitizer.sanitize(info.description.orEmpty())
            val traceSnippet = readTraceSnippet(info)
            val exitReasonSummary = buildString {
                append(reasonName)
                append(" (code=").append(info.reason)
                append(", status=").append(info.status)
                append(", importance=").append(info.importance)
                append(", pss=").append(info.pss).append("KB")
                append(", rss=").append(info.rss).append("KB)")
                if (description.isNotEmpty()) {
                    append(": ").append(description)
                }
            }

            val stackText = if (traceSnippet.isNotEmpty()) {
                traceSnippet
            } else {
                "Process exit: $exitReasonSummary"
            }

            val report = CrashReport(
                crashId = CrashIdGenerator.generate(stackText, exitReasonSummary),
                timestamp = info.timestamp,
                appVersion = env.appVersion,
                versionCode = env.versionCode,
                gitHash = env.gitHash,
                deviceTag = env.deviceTag,
                deviceInfo = env.deviceInfo,
                memoryInfo = "pss=${info.pss}KB, rss=${info.rss}KB",
                threadName = info.processName ?: "unknown",
                stackTrace = stackText,
                allThreadsStack = "",
                recentLogs = emptyList(),
                exitReason = exitReasonSummary,
                extras = env.extras
            )

            try {
                CrashHandler.writeCrashFiles(
                    fileManager = fileManager,
                    stateStore = stateStore,
                    report = report,
                    suffix = "-exit",
                    appPackagePrefix = appPackagePrefix
                )
                recorded++
                Logger.w(TAG, "Captured historical process exit reason: $exitReasonSummary")
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to persist process exit report", e)
            }
        }

        if (newestTimestamp > lastProcessedTimestamp) {
            prefs.edit().putLong(KEY_LAST_EXIT_TIMESTAMP, newestTimestamp).apply()
        }
        return recorded
    }

    private fun hasNearbyJavaCrashFile(exitTimestamp: Long): Boolean {
        val windowMs = 5_000L
        return fileManager.listCrashJsonFiles(newestFirst = true)
            .filter { !it.name.endsWith("-exit.json") }
            .any { file ->
                val report = CrashReport.fromJsonFile(file)
                report != null && kotlin.math.abs(report.timestamp - exitTimestamp) <= windowMs
            }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun readTraceSnippet(info: ApplicationExitInfo): String {
        return try {
            info.traceInputStream?.use { stream ->
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    val sb = StringBuilder()
                    var line: String?
                    while (reader.readLine().also { line = it } != null && sb.length < MAX_TRACE_CHARS) {
                        sb.append(line).append('\n')
                    }
                    LogSanitizer.sanitize(sb.toString())
                }
            } ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        private const val TAG = "ProcessExitCollector"
        private const val KEY_LAST_EXIT_TIMESTAMP = "last_processed_exit_timestamp"
        private const val MAX_QUERY_REASONS = 10
        private const val MAX_TRACE_CHARS = 32 * 1024

        @TargetApi(Build.VERSION_CODES.R)
        internal fun isAbnormalExit(reason: Int): Boolean {
            return when (reason) {
                ApplicationExitInfo.REASON_ANR,
                ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_LOW_MEMORY,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                ApplicationExitInfo.REASON_SIGNALED,
                ApplicationExitInfo.REASON_FREEZER -> true

                else -> false
            }
        }

        @TargetApi(Build.VERSION_CODES.R)
        internal fun reasonToString(reason: Int): String {
            return when (reason) {
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
                ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                else -> "OTHER($reason)"
            }
        }
    }
}
