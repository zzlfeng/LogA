package com.loga

import android.util.Log

/**
 * 日志等级，与 [android.util.Log] 优先级保持一致。
 */
enum class LogLevel(
    val priority: Int,
    val shortCode: Char
) {
    VERBOSE(Log.VERBOSE, 'V'),
    DEBUG(Log.DEBUG, 'D'),
    INFO(Log.INFO, 'I'),
    WARN(Log.WARN, 'W'),
    ERROR(Log.ERROR, 'E');

    companion object {
        @JvmStatic
        fun fromShortCode(code: Char): LogLevel? {
            return entries.firstOrNull { it.shortCode == code.uppercaseChar() }
        }

        @JvmStatic
        fun fromPriority(priority: Int): LogLevel {
            return entries.firstOrNull { it.priority == priority } ?: INFO
        }
    }
}
