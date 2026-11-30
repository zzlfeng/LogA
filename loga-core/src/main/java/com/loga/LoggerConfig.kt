package com.loga

/**
 * 详细日志开关持久化接口，支持进程重启后在有效期内继续保持详细日志，过期自动恢复默认等级。
 */
interface VerboseOverrideStore {
    fun getVerboseUntilMillis(): Long
    fun setVerboseUntilMillis(timestampMillis: Long)
}

class InMemoryVerboseOverrideStore : VerboseOverrideStore {
    @Volatile
    private var until: Long = 0L

    override fun getVerboseUntilMillis(): Long = until

    override fun setVerboseUntilMillis(timestampMillis: Long) {
        until = timestampMillis
    }
}

/**
 * 日志模块运行时配置。
 */
class LoggerConfig(
    val defaultFileMinLevel: LogLevel = LogLevel.INFO,
    val logcatMinLevel: LogLevel = LogLevel.VERBOSE,
    val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    val recentLogCapacity: Int = DEFAULT_RECENT_LOG_CAPACITY,
    val highFreqTagIntervalsMs: Map<String, Long> = emptyMap(),
    val verboseOverrideStore: VerboseOverrideStore = InMemoryVerboseOverrideStore(),
    val clock: () -> Long = System::currentTimeMillis
) {
    /**
     * 当前生效的文件落盘最低等级：
     * - 若处于「详细日志」临时开启期内，返回 [LogLevel.VERBOSE]；
     * - 过期后自动恢复为 [defaultFileMinLevel]（release 默认 INFO，debug 默认 VERBOSE）。
     */
    fun effectiveFileMinLevel(): LogLevel {
        return if (isVerboseOverrideActive()) {
            LogLevel.VERBOSE
        } else {
            defaultFileMinLevel
        }
    }

    fun isVerboseOverrideActive(): Boolean {
        val until = verboseOverrideStore.getVerboseUntilMillis()
        if (until <= 0L) return false
        val now = clock()
        if (now >= until) {
            verboseOverrideStore.setVerboseUntilMillis(0L)
            return false
        }
        return true
    }

    fun enableVerboseTemporarily(durationMs: Long = DEFAULT_VERBOSE_DURATION_MS) {
        val safeDuration = durationMs.coerceAtLeast(0L)
        verboseOverrideStore.setVerboseUntilMillis(clock() + safeDuration)
    }

    fun disableVerboseOverride() {
        verboseOverrideStore.setVerboseUntilMillis(0L)
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 1024
        const val DEFAULT_RECENT_LOG_CAPACITY = 200
        const val DEFAULT_VERBOSE_DURATION_MS = 30L * 60 * 1000L // 30 分钟后自动恢复
    }
}
