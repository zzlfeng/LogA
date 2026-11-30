package com.loga

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets

class LogPerformanceAndOptimizationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun earlyLevelShortCircuitSkipsQueueAndDynamicallyHonorsVerboseOverride() {
        val config = LoggerConfig(
            defaultFileMinLevel = LogLevel.INFO,
            queueCapacity = 64
        )
        val manager = LogFileManager(logsDir = tempFolder.newFolder("short_circuit"))
        val fileSink = FileSink(manager, minLevelProvider = { config.effectiveFileMinLevel() })
        val engine = LogEngine(config = config, sinks = listOf(fileSink), autoStartWorker = false)

        // minLevel = INFO: VERBOSE / DEBUG 应直接短路，不入队
        engine.log(LogLevel.VERBOSE, "Perf", "v-dropped")
        engine.log(LogLevel.DEBUG, "Perf", "d-dropped")
        assertEquals(0, engine.getPendingCount())

        engine.log(LogLevel.INFO, "Perf", "i-kept")
        assertEquals(1, engine.getPendingCount())

        // 动态开启临时详细日志后，DEBUG 立即恢复入队与落盘
        config.enableVerboseTemporarily(60_000L)
        engine.log(LogLevel.DEBUG, "Perf", "d-kept-after-verbose")
        assertEquals(2, engine.getPendingCount())

        engine.drainSynchronously()
        engine.shutdown()

        val logContent = manager.listLogFiles().single().readText(StandardCharsets.UTF_8)
        assertFalse(logContent.contains("v-dropped"))
        assertFalse(logContent.contains("d-dropped"))
        assertTrue(logContent.contains("i-kept"))
        assertTrue(logContent.contains("d-kept-after-verbose"))
    }

    @Test
    fun fileSinkRecoversCleanlyAfterClearLogsAndDayRollover() {
        val dayMs = 24L * 60 * 60 * 1000L
        val day1 = 1763800000000L
        val day2 = day1 + dayMs
        val manager = LogFileManager(logsDir = tempFolder.newFolder("sink_recovery"))
        val sink = FileSink(manager) { LogLevel.VERBOSE }

        val e1 = LogEntry(day1, LogLevel.INFO, "Test", "main", "before-clear")
        sink.write(e1, LogFormatter.format(e1))
        sink.flush()
        assertEquals(1, manager.listLogFiles().size)

        // 模拟运行期用户清空日志，FileSink 必须自动重开新文件而非继续写入已删除句柄
        manager.clearLogs()
        assertEquals(0, manager.listLogFiles().size)

        val e2 = LogEntry(day1 + 1000L, LogLevel.INFO, "Test", "main", "after-clear")
        sink.write(e2, LogFormatter.format(e2))
        sink.flush()
        assertEquals(1, manager.listLogFiles().size)
        assertTrue(manager.listLogFiles().single().readText(StandardCharsets.UTF_8).contains("after-clear"))

        // 模拟跨天写入，自动滚动到次日新文件
        val e3 = LogEntry(day2, LogLevel.INFO, "Test", "main", "next-day")
        sink.write(e3, LogFormatter.format(e3))
        sink.close()
        assertEquals(2, manager.listLogFiles().size)
    }

    @Test
    fun sanitizerFastPathStillMasksAllBuiltInSensitiveKeyVariants() {
        val cases = listOf(
            "pwd=abc123" to "abc123",
            "SECRET: myTopSecret" to "myTopSecret",
            "captcha=9527" to "9527",
            "sms_code=445566" to "445566",
            "X-Token: tok_upper_lower" to "tok_upper_lower",
            "Authorization: Basic dXNlcjpwYXNz" to "dXNlcjpwYXNz",
            """{"new_password":"p@ssw0rd"}""" to "p@ssw0rd",
            "https://host/api?refresh_token=rft_9988" to "rft_9988"
        )
        for ((raw, secret) in cases) {
            val out = LogSanitizer.sanitize(raw)
            assertFalse("Secret '$secret' leaked in '$out'", out.contains(secret))
            assertTrue("Expected mask in '$out'", out.contains(LogSanitizer.MASK))
        }

        // 普通含冒号和等号的日志不受误伤
        val normal = "Connected to 192.168.10.1:51001, speed=1.25m/s, status=OK"
        assertEquals(normal, LogSanitizer.sanitize(normal))
    }

    @Test
    fun benchmarkHotPathsAndFileSinkThroughput() {
        // 1. 预热 JIT
        val warmupDir = tempFolder.newFolder("bench_warmup")
        runBenchmarkOnce(warmupDir, count = 2_000)

        // 2. 正式基准测量
        val benchDir = tempFolder.newFolder("bench_run")
        val metrics = runBenchmarkOnce(benchDir, count = 10_000)

        println("=== LogA Performance Benchmark ===")
        println("Filtered-out DEBUG (50,000 calls): ${metrics.filteredMs} ms (${metrics.filteredNsPerOp} ns/op)")
        println("LogSanitizer normal fast-path (50,000 calls): ${metrics.sanitizeNormalMs} ms (${metrics.sanitizeNormalNsPerOp} ns/op)")
        println("LogFormatter cached-second (50,000 calls): ${metrics.formatMs} ms (${metrics.formatNsPerOp} ns/op)")
        println("Async FileSink enqueue (10,000 INFO calls): ${metrics.enqueueMs} ms (${metrics.enqueueNsPerOp} ns/op)")
        println("Async FileSink end-to-end disk write + flush (10,000 lines): ${metrics.endToEndMs} ms (${metrics.throughputPerSec} lines/sec)")

        // 宽裕的正确性与性能底线断言
        assertTrue("Expected 10,000 lines persisted without errors", metrics.persistedLines >= 9_000)
        assertTrue("Filtered calls should be fast", metrics.filteredMs < 1_000L)
        assertTrue("End-to-end 10k lines should complete under 5s", metrics.endToEndMs < 5_000L)
    }

    private data class BenchMetrics(
        val filteredMs: Long,
        val filteredNsPerOp: Long,
        val sanitizeNormalMs: Long,
        val sanitizeNormalNsPerOp: Long,
        val formatMs: Long,
        val formatNsPerOp: Long,
        val enqueueMs: Long,
        val enqueueNsPerOp: Long,
        val endToEndMs: Long,
        val throughputPerSec: Long,
        val persistedLines: Int
    )

    private fun runBenchmarkOnce(dir: java.io.File, count: Int): BenchMetrics {
        val manager = LogFileManager(
            logsDir = dir,
            maxFileSizeBytes = 10L * 1024 * 1024,
            maxTotalSizeBytes = 100L * 1024 * 1024
        )
        val config = LoggerConfig(
            defaultFileMinLevel = LogLevel.INFO,
            queueCapacity = count + 64,
            recentLogCapacity = 200
        )
        val fileSink = FileSink(manager, minLevelProvider = { config.effectiveFileMinLevel() })
        val engine = LogEngine(config = config, sinks = listOf(fileSink), autoStartWorker = true)

        try {
            // Filtered-out DEBUG calls
            val filterCount = 50_000
            val tFilterStart = System.nanoTime()
            for (i in 0 until filterCount) {
                engine.log(LogLevel.DEBUG, "Bench", "dropped debug line #$i")
            }
            val filterNs = System.nanoTime() - tFilterStart

            // Sanitizer normal fast-path
            val normalSample = "Connected to 192.168.10.1:51001, speed=1.25, battery=92%"
            val tSanStart = System.nanoTime()
            var sinkStr = ""
            for (i in 0 until filterCount) {
                sinkStr = LogSanitizer.sanitize(normalSample)
            }
            val sanNs = System.nanoTime() - tSanStart
            assertTrue(sinkStr.isNotEmpty())

            // Formatter cached-second path
            val baseTs = 1763800000000L
            val tFmtStart = System.nanoTime()
            var fmtOut = ""
            for (i in 0 until filterCount) {
                fmtOut = LogFormatter.format(
                    LogEntry(baseTs + (i % 999), LogLevel.INFO, "Bench", "main", "payload message $i")
                )
            }
            val fmtNs = System.nanoTime() - tFmtStart
            assertTrue(fmtOut.isNotEmpty())

            // End-to-end async FileSink enqueue + disk flush
            val tStart = System.nanoTime()
            for (i in 0 until count) {
                engine.log(LogLevel.INFO, "Bench", "payload message index=$i status=running value=42.5")
            }
            val enqueueNs = System.nanoTime() - tStart
            val drained = engine.flushBlocking(5_000L)
            val totalNs = System.nanoTime() - tStart
            assertTrue(drained)

            val lines = manager.listLogFiles().sumOf { file ->
                file.readLines(StandardCharsets.UTF_8).size
            }
            val totalMs = (totalNs / 1_000_000L).coerceAtLeast(1L)

            return BenchMetrics(
                filteredMs = filterNs / 1_000_000L,
                filteredNsPerOp = filterNs / filterCount,
                sanitizeNormalMs = sanNs / 1_000_000L,
                sanitizeNormalNsPerOp = sanNs / filterCount,
                formatMs = fmtNs / 1_000_000L,
                formatNsPerOp = fmtNs / filterCount,
                enqueueMs = enqueueNs / 1_000_000L,
                enqueueNsPerOp = enqueueNs / count,
                endToEndMs = totalMs,
                throughputPerSec = count * 1_000L / totalMs,
                persistedLines = lines
            )
        } finally {
            engine.shutdown()
        }
    }
}
