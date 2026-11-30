package com.loga

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 日志行格式化与解析。
 *
 * 格式：`2026-11-22 16:04:49.123 E/Tag [thread] message`
 * 若存在异常堆栈或换行，后续行作为续行归属前一条日志。
 */
object LogFormatter {

    private const val FULL_DATE_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS"
    private const val SECOND_DATE_PATTERN = "yyyy-MM-dd HH:mm:ss"

    private class SecondTimestampCache {
        var secondEpoch: Long = Long.MIN_VALUE
        var tzOffsetMillis: Int = Int.MIN_VALUE
        var formattedSecond: String = ""
        val secondFormat = SimpleDateFormat(SECOND_DATE_PATTERN, Locale.US)

        fun appendTimestamp(sb: StringBuilder, timestampMillis: Long) {
            val second = Math.floorDiv(timestampMillis, 1000L)
            val tz = TimeZone.getDefault()
            val offset = tz.getOffset(timestampMillis)
            if (second != secondEpoch || offset != tzOffsetMillis) {
                secondFormat.timeZone = tz
                formattedSecond = secondFormat.format(Date(second * 1000L))
                secondEpoch = second
                tzOffsetMillis = offset
            }
            val millis = Math.floorMod(timestampMillis, 1000L).toInt()
            sb.append(formattedSecond)
                .append('.')
                .append(('0'.code + millis / 100).toChar())
                .append(('0'.code + (millis / 10) % 10).toChar())
                .append(('0'.code + millis % 10).toChar())
        }
    }

    private val threadLocalTimestampCache = object : ThreadLocal<SecondTimestampCache>() {
        override fun initialValue(): SecondTimestampCache = SecondTimestampCache()
    }

    private val threadLocalParseFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat {
            return SimpleDateFormat(FULL_DATE_PATTERN, Locale.US)
        }
    }

    private val headerRegex = Regex(
        """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) ([VDIWE])/([^\s]+) \[([^\]]*)] (.*)$"""
    )

    @JvmStatic
    fun format(entry: LogEntry): String {
        val stackLen = entry.throwableStack?.length ?: 0
        val sb = StringBuilder(entry.message.length + stackLen + 64)
        threadLocalTimestampCache.get()!!.appendTimestamp(sb, entry.timestampMillis)
        sb.append(' ')
            .append(entry.level.shortCode)
            .append('/')
            .append(entry.tag.ifEmpty { "App" })
            .append(" [")
            .append(entry.threadName.ifEmpty { "unknown" })
            .append("] ")
            .append(entry.message)
        if (!entry.throwableStack.isNullOrEmpty()) {
            sb.append('\n').append(entry.throwableStack.trimEnd())
        }
        return sb.toString()
    }

    /**
     * 解析日志首行；如果该行不是合法日志头（例如堆栈续行），返回 null。
     */
    @JvmStatic
    fun parseHeaderLine(line: String): LogEntry? {
        val match = headerRegex.matchEntire(line) ?: return null
        val timestampStr = match.groupValues[1]
        val levelChar = match.groupValues[2][0]
        val tag = match.groupValues[3]
        val threadName = match.groupValues[4]
        val message = match.groupValues[5]

        val level = LogLevel.fromShortCode(levelChar) ?: return null
        val timestampMillis = try {
            threadLocalParseFormat.get()!!.parse(timestampStr)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
        return LogEntry(
            timestampMillis = timestampMillis,
            level = level,
            tag = tag,
            threadName = threadName,
            message = message
        )
    }

    /**
     * 将原始文本行序列解析为完整的 [LogEntry] 列表，堆栈与多行内容作为续行归属前一条记录。
     */
    fun parseLines(lines: Sequence<String>): List<LogEntry> {
        val result = mutableListOf<LogEntry>()
        var current: LogEntry? = null
        var continuationBuilder: StringBuilder? = null

        fun flushCurrent() {
            val item = current ?: return
            val extra = continuationBuilder?.toString()
            if (extra.isNullOrEmpty()) {
                result.add(item)
            } else {
                result.add(item.copy(throwableStack = extra))
            }
            current = null
            continuationBuilder = null
        }

        for (line in lines) {
            val parsed = parseHeaderLine(line)
            if (parsed != null) {
                flushCurrent()
                current = parsed
            } else if (current != null) {
                val builder = continuationBuilder ?: StringBuilder().also { continuationBuilder = it }
                if (builder.isNotEmpty()) {
                    builder.append('\n')
                }
                builder.append(line)
            }
        }
        flushCurrent()
        return result
    }
}
