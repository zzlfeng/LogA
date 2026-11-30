package com.loga

import java.util.concurrent.ConcurrentHashMap

/**
 * 高频日志限流结果。
 */
data class RateLimitDecision(
    val allowed: Boolean,
    val suppressedSinceLastAllowed: Int = 0
)

/**
 * 高频日志限流器：按 tag 控制最小输出间隔，防止轮询或长连接高频日志刷满文件。
 * WARN 及以上等级始终放行，不受限流影响。
 */
class LogRateLimiter(
    private val tagMinIntervalMs: Map<String, Long> = emptyMap(),
    private val clock: () -> Long = System::currentTimeMillis
) {

    private class TagState {
        var lastAllowedAt: Long = Long.MIN_VALUE
        var suppressedCount: Int = 0
    }

    private val states = ConcurrentHashMap<String, TagState>()

    fun check(tag: String, level: LogLevel): RateLimitDecision {
        // WARN / ERROR 永不限流，确保故障和告警不丢失
        if (level.priority >= LogLevel.WARN.priority) {
            return RateLimitDecision(allowed = true, suppressedSinceLastAllowed = 0)
        }
        val minInterval = tagMinIntervalMs[tag] ?: return RateLimitDecision(allowed = true)
        if (minInterval <= 0L) {
            return RateLimitDecision(allowed = true)
        }

        val state = states.computeIfAbsent(tag) { TagState() }
        synchronized(state) {
            val now = clock()
            if (state.lastAllowedAt == Long.MIN_VALUE || now - state.lastAllowedAt >= minInterval) {
                val suppressed = state.suppressedCount
                state.lastAllowedAt = now
                state.suppressedCount = 0
                return RateLimitDecision(allowed = true, suppressedSinceLastAllowed = suppressed)
            }
            state.suppressedCount += 1
            return RateLimitDecision(allowed = false, suppressedSinceLastAllowed = 0)
        }
    }

    fun reset() {
        states.clear()
    }
}
