package com.loga

import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.TimeZone

/**
 * 日志输出端抽象（如 Logcat、本地文件或自定义远程管道）。
 */
interface LogSink {
    /**
     * 当前 Sink 可接受的最低日志等级，供引擎在调用线程做快速短路过滤。
     */
    fun minLevel(): LogLevel = LogLevel.VERBOSE

    fun write(entry: LogEntry, formattedLine: String)
    fun flush() {}
    fun close() {}
}

/**
 * 输出到 Android Logcat。
 */
class LogcatSink(
    private val minLevelProvider: () -> LogLevel = { LogLevel.VERBOSE }
) : LogSink {

    override fun minLevel(): LogLevel = minLevelProvider()

    override fun write(entry: LogEntry, formattedLine: String) {
        if (entry.level.priority < minLevelProvider().priority) return
        val fullMsg = if (entry.throwableStack.isNullOrEmpty()) {
            entry.message
        } else {
            "${entry.message}\n${entry.throwableStack}"
        }
        Log.println(entry.level.priority, entry.tag.ifEmpty { "App" }, fullMsg)
    }
}

/**
 * 输出到本地滚动文件：
 * - 缓存当前日期、当前输出流与已写字节数，热路径零目录扫描（零 `listFiles()` 系统调用）
 * - 仅在首次打开、跨天、超过单文件上限或外部清空/删除文件时才重新解析与滚动文件
 * - ERROR 等级即时 flush
 */
class FileSink(
    private val fileManager: LogFileManager,
    private val minLevelProvider: () -> LogLevel = { LogLevel.INFO }
) : LogSink {

    private val lock = Any()
    private var currentFile: File? = null
    private var currentFileBytes: Long = 0L
    private var currentDayKey: Long = Long.MIN_VALUE
    private var lastSeenGeneration: Long = Long.MIN_VALUE
    private var outputStream: BufferedOutputStream? = null

    private val resetHook: () -> Unit = { close() }

    init {
        fileManager.registerStreamResetHook(resetHook)
    }

    override fun minLevel(): LogLevel = minLevelProvider()

    override fun write(entry: LogEntry, formattedLine: String) {
        if (entry.level.priority < minLevelProvider().priority) return
        val lineBytes = formattedLine.toByteArray(StandardCharsets.UTF_8)
        val incomingBytes = lineBytes.size + 1L // +1 for '\n'

        synchronized(lock) {
            try {
                val dayKey = localDayKey(entry.timestampMillis)
                val generation = fileManager.generation
                val needsRollover = currentFileBytes > 0L &&
                    currentFileBytes + incomingBytes > fileManager.maxFileSizeBytes
                val needsResolve = currentFile == null ||
                    outputStream == null ||
                    dayKey != currentDayKey ||
                    generation != lastSeenGeneration ||
                    needsRollover

                if (needsResolve) {
                    closeStreamLocked()
                    val targetFile = fileManager.resolveCurrentLogFile(
                        incomingBytes = incomingBytes,
                        nowMillis = entry.timestampMillis
                    )
                    targetFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
                    outputStream = BufferedOutputStream(FileOutputStream(targetFile, true), BUFFER_SIZE_BYTES)
                    currentFile = targetFile
                    currentFileBytes = targetFile.length()
                    currentDayKey = dayKey
                    lastSeenGeneration = fileManager.generation
                }

                val out = outputStream ?: return
                out.write(lineBytes)
                out.write('\n'.code)
                currentFileBytes += incomingBytes
                if (entry.level.priority >= LogLevel.ERROR.priority) {
                    out.flush()
                }
            } catch (_: Exception) {
                // 避免日志写入失败反向影响业务
                closeStreamLocked()
            }
        }
    }

    override fun flush() {
        synchronized(lock) {
            try {
                outputStream?.flush()
            } catch (_: Exception) {
                closeStreamLocked()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closeStreamLocked()
        }
    }

    private fun closeStreamLocked() {
        try {
            outputStream?.flush()
        } catch (_: Exception) {
        }
        try {
            outputStream?.close()
        } catch (_: Exception) {
        }
        outputStream = null
        currentFile = null
        currentFileBytes = 0L
        currentDayKey = Long.MIN_VALUE
        lastSeenGeneration = Long.MIN_VALUE
    }

    private fun localDayKey(timestampMillis: Long): Long {
        val offset = TimeZone.getDefault().getOffset(timestampMillis)
        return Math.floorDiv(timestampMillis + offset, MILLIS_PER_DAY)
    }

    companion object {
        private const val BUFFER_SIZE_BYTES = 8192
        private const val MILLIS_PER_DAY = 86_400_000L
    }
}
