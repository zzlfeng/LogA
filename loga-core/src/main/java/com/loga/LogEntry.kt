package com.loga

/**
 * 单条结构化日志记录。
 */
data class LogEntry(
    val timestampMillis: Long,
    val level: LogLevel,
    val tag: String,
    val threadName: String,
    val message: String,
    val throwableStack: String? = null
)
