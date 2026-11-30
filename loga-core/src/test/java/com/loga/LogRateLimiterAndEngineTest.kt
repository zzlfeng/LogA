package com.loga

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRateLimiterAndEngineTest {

    private class RecordingSink : LogSink {
        val entries = mutableListOf<LogEntry>()
        val lines = mutableListOf<String>()
        var flushCalls = 0

        override fun write(entry: LogEntry, formattedLine: String) {
            entries.add(entry)
            lines.add(formattedLine)
        }

        override fun flush() {
            flushCalls++
        }
    }

    @Test
    fun rateLimiterThrottlesHighFreqTagButAllowsWarnAndError() {
        var now = 10_000L
        val limiter = LogRateLimiter(
            tagMinIntervalMs = mapOf("TelemetryPoller" to 1_000L),
            clock = { now }
        )

        assertTrue(limiter.check("TelemetryPoller", LogLevel.DEBUG).allowed)

        now += 300L
        assertFalse(limiter.check("TelemetryPoller", LogLevel.INFO).allowed)

        now += 300L
        assertFalse(limiter.check("TelemetryPoller", LogLevel.DEBUG).allowed)

        // WARN 与 ERROR 不受限流
        assertTrue(limiter.check("TelemetryPoller", LogLevel.WARN).allowed)
        assertTrue(limiter.check("TelemetryPoller", LogLevel.ERROR).allowed)

        // 超过窗口后再次放行，并报告被抑制的 2 条
        now += 500L
        val decision = limiter.check("TelemetryPoller", LogLevel.INFO)
        assertTrue(decision.allowed)
        assertEquals(2, decision.suppressedSinceLastAllowed)
    }

    @Test
    fun boundedQueueDropsOldestWhenFull() {
        val sink = RecordingSink()
        val config = LoggerConfig(
            queueCapacity = 3,
            recentLogCapacity = 10,
            highFreqTagIntervalsMs = emptyMap()
        )
        val engine = LogEngine(config = config, sinks = listOf(sink), autoStartWorker = false)

        for (i in 1..5) {
            engine.log(LogLevel.INFO, "Test", "msg-$i")
        }

        assertEquals(2L, engine.getDroppedCount())
        assertEquals(3, engine.getPendingCount())

        engine.drainSynchronously()

        assertEquals(listOf("msg-3", "msg-4", "msg-5"), sink.entries.map { it.message })
    }

    @Test
    fun errorLogTriggersImmediateFlush() {
        val sink = RecordingSink()
        val config = LoggerConfig(
            queueCapacity = 16,
            highFreqTagIntervalsMs = emptyMap()
        )
        val engine = LogEngine(config = config, sinks = listOf(sink), autoStartWorker = false)

        engine.log(LogLevel.INFO, "Test", "normal")
        engine.log(LogLevel.ERROR, "Test", "boom")
        engine.drainSynchronously()

        assertEquals(2, sink.entries.size)
        assertTrue(sink.flushCalls >= 2)
    }

    @Test
    fun asyncEngineFlushBlockingDrainsAllAndMasksRecentLogs() {
        val sink = RecordingSink()
        val config = LoggerConfig(
            queueCapacity = 32,
            recentLogCapacity = 5,
            highFreqTagIntervalsMs = emptyMap()
        )
        val engine = LogEngine(config = config, sinks = listOf(sink), autoStartWorker = true)
        try {
            engine.log(LogLevel.INFO, "Auth", """{"password":"secretValue"}""")
            engine.log(LogLevel.ERROR, "Auth", "login failed")

            val drained = engine.flushBlocking(2_000L)
            assertTrue(drained)
            assertEquals(2, sink.entries.size)
            assertFalse(sink.lines[0].contains("secretValue"))
            assertTrue(sink.lines[0].contains("***"))

            val recent = engine.getRecentLogs()
            assertEquals(2, recent.size)
            assertFalse(recent[0].contains("secretValue"))
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun verboseOverrideAutoExpiresBackToDefaultLevel() {
        var now = 1_000_000L
        val config = LoggerConfig(
            defaultFileMinLevel = LogLevel.INFO,
            clock = { now }
        )

        assertEquals(LogLevel.INFO, config.effectiveFileMinLevel())
        assertFalse(config.isVerboseOverrideActive())

        config.enableVerboseTemporarily(durationMs = 60_000L)
        assertEquals(LogLevel.VERBOSE, config.effectiveFileMinLevel())
        assertTrue(config.isVerboseOverrideActive())

        now += 59_999L
        assertEquals(LogLevel.VERBOSE, config.effectiveFileMinLevel())

        now += 1L
        assertFalse(config.isVerboseOverrideActive())
        assertEquals(LogLevel.INFO, config.effectiveFileMinLevel())
    }

    @Test
    fun optionsBuilderConstructsExpectedConfiguration() {
        val opts = LogAOptions.Builder()
            .isDebug(true)
            .defaultFileMinLevel(LogLevel.DEBUG)
            .filePrefix("my_app")
            .maxFileSizeBytes(2L * 1024 * 1024)
            .retentionDays(14)
            .highFreqTagIntervalsMs(mapOf("Sensor" to 500L))
            .appPackagePrefix("com.example.myapp")
            .build()

        assertEquals(true, opts.isDebug)
        assertEquals(LogLevel.DEBUG, opts.defaultFileMinLevel)
        assertEquals("my_app", opts.filePrefix)
        assertEquals(2L * 1024 * 1024, opts.maxFileSizeBytes)
        assertEquals(14, opts.retentionDays)
        assertEquals(500L, opts.highFreqTagIntervalsMs["Sensor"])
        assertEquals("com.example.myapp", opts.appPackagePrefix)
    }
}
