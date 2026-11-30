package com.loga

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 结构化崩溃报告模型（同时可序列化为 JSON 与可读 TXT）。
 */
data class CrashReport(
    val crashId: String,
    val timestamp: Long,
    val appVersion: String,
    val versionCode: Int,
    val gitHash: String,
    val deviceTag: String = "unknown",
    val deviceInfo: String,
    val memoryInfo: String,
    val threadName: String,
    val stackTrace: String,
    val allThreadsStack: String,
    val recentLogs: List<String>,
    val exitReason: String? = null,
    val extras: Map<String, String> = emptyMap()
) {
    /**
     * 提取堆栈中第一条属于指定包名前缀的帧，便于快速定位宿主业务代码位置。
     */
    @JvmOverloads
    fun firstAppFrame(packagePrefix: String = Logger.appPackagePrefix): String? {
        if (packagePrefix.isBlank()) return null
        return stackTrace.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("at $packagePrefix") || it.contains(packagePrefix) }
    }

    @JvmOverloads
    fun toReadableText(packagePrefix: String = Logger.appPackagePrefix): String {
        val formattedTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(timestamp))
        return buildString {
            appendLine("========== CRASH REPORT ==========")
            appendLine("CrashId     : $crashId")
            appendLine("Time        : $formattedTime ($timestamp)")
            appendLine("AppVersion  : $appVersion (code=$versionCode)")
            appendLine("GitHash     : $gitHash")
            if (deviceTag.isNotBlank() && deviceTag != "unknown") {
                appendLine("DeviceTag   : $deviceTag")
            }
            appendLine("Device      : $deviceInfo")
            appendLine("Memory      : $memoryInfo")
            appendLine("Thread      : $threadName")
            if (!exitReason.isNullOrBlank()) {
                appendLine("ExitReason  : $exitReason")
            }
            if (extras.isNotEmpty()) {
                for ((k, v) in extras) {
                    appendLine("Extra[$k] : $v")
                }
            }
            firstAppFrame(packagePrefix)?.let { appendLine("FirstFrame  : $it") }
            appendLine()
            appendLine("--- StackTrace ---")
            appendLine(stackTrace.trimEnd())
            if (recentLogs.isNotEmpty()) {
                appendLine()
                appendLine("--- Recent Logs (${recentLogs.size}) ---")
                recentLogs.forEach { appendLine(it) }
            }
            if (allThreadsStack.isNotBlank()) {
                appendLine()
                appendLine("--- All Threads ---")
                appendLine(allThreadsStack.trimEnd())
            }
        }
    }

    fun toJson(): String = gson.toJson(this)

    companion object {
        private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

        @JvmStatic
        fun fromJson(json: String): CrashReport? {
            return try {
                gson.fromJson(json, CrashReport::class.java)
            } catch (_: Exception) {
                null
            }
        }

        @JvmStatic
        fun fromJsonFile(file: File): CrashReport? {
            return try {
                if (!file.exists()) return null
                fromJson(file.readText(StandardCharsets.UTF_8))
            } catch (_: Exception) {
                null
            }
        }

        /**
         * 从 versionName（例如 `2.16.20261122v91_aca0d03`）中提取末尾下划线后的 git 短哈希。
         */
        @JvmStatic
        fun extractGitHash(versionName: String): String {
            val idx = versionName.lastIndexOf('_')
            if (idx in 0 until versionName.length - 1) {
                return versionName.substring(idx + 1)
            }
            return "unknown"
        }
    }
}

/**
 * 崩溃指纹生成器：移除行号与对象内存地址后计算 SHA-256 哈希（取前 32 位 hex），用于 24 小时去重。
 */
object CrashIdGenerator {

    private val lineNumberRegex = Regex(""":\d+\)""")
    private val objectHashRegex = Regex("""@[0-9a-fA-F]{4,}""")

    @JvmStatic
    @JvmOverloads
    fun generate(stackTrace: String, exitReason: String? = null): String {
        val normalized = stackTrace.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(15)
            .joinToString("\n") { line ->
                line.replace(lineNumberRegex, ")")
                    .replace(objectHashRegex, "@_")
            }

        val seed = if (normalized.isNotEmpty()) {
            normalized
        } else {
            exitReason?.trim().orEmpty().ifEmpty { "unknown_crash" }
        }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(StandardCharsets.UTF_8))

        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            sb.append(String.format(Locale.US, "%02x", digest[i]))
        }
        return sb.toString()
    }
}
