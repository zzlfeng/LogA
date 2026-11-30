package com.loga

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.loga.repository.LogQuery
import com.loga.repository.LogRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets

@RunWith(AndroidJUnit4::class)
class LogDeviceBenchmarkTest {

    @Test
    fun benchmarkOnRealAndroidDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootBenchDir = File(context.filesDir, "loga_bench_internal").apply {
            deleteRecursively()
            mkdirs()
        }
        val externalBenchDir = context.getExternalFilesDir("loga_bench_external")?.apply {
            deleteRecursively()
            mkdirs()
        }

        try {
            // JIT 预热
            val warmupDir = File(rootBenchDir, "warmup").apply { mkdirs() }
            runDiskBench(warmupDir, count = 2_000)
            warmupDir.deleteRecursively()

            val filterCount = 50_000
            val diskCount = 10_000

            // 1. 过滤短路基准
            val filterManager = LogFileManager(logsDir = File(rootBenchDir, "filter").apply { mkdirs() })
            val filterConfig = LoggerConfig(defaultFileMinLevel = LogLevel.INFO, queueCapacity = 1024)
            val filterSink = FileSink(filterManager) { filterConfig.effectiveFileMinLevel() }
            val filterEngine = LogEngine(filterConfig, listOf(filterSink), autoStartWorker = true)
            val filteredNs: Long
            try {
                val t0 = System.nanoTime()
                for (i in 0 until filterCount) {
                    filterEngine.log(LogLevel.DEBUG, "Bench", "dropped debug line #$i")
                }
                filteredNs = System.nanoTime() - t0
            } finally {
                filterEngine.shutdown()
            }

            // 2. LogSanitizer 普通日志快路径基准
            val normalSample = "Connected to 192.168.10.1:51001, speed=1.25, battery=92%"
            val tSan0 = System.nanoTime()
            var sanOut = ""
            for (i in 0 until filterCount) {
                sanOut = LogSanitizer.sanitize(normalSample)
            }
            val sanNs = System.nanoTime() - tSan0
            assertTrue(sanOut.isNotEmpty())

            // 3. LogFormatter 同秒缓存基准
            val baseTs = 1763800000000L
            val tFmt0 = System.nanoTime()
            var fmtOut = ""
            for (i in 0 until filterCount) {
                fmtOut = LogFormatter.format(
                    LogEntry(baseTs + (i % 999), LogLevel.INFO, "Bench", "main", "payload message $i")
                )
            }
            val fmtNs = System.nanoTime() - tFmt0
            assertTrue(fmtOut.isNotEmpty())

            // 4. 内部存储 (filesDir) 端到端写入基准
            val internalDir = File(rootBenchDir, "internal_10k").apply { mkdirs() }
            val internalRes = runDiskBench(internalDir, diskCount)

            // 5. 外部存储 (getExternalFilesDir, FUSE) 端到端写入基准
            val externalRes = externalBenchDir?.let { extDir ->
                runDiskBench(extDir, diskCount)
            }

            // 6. LogRepository 流式查询 10,000 行日志耗时
            val repo = LogRepository(fileManagerProvider = {
                LogFileManager(logsDir = internalDir)
            })
            val targetLogFile = internalDir.listFiles()?.firstOrNull { it.name.endsWith(".log") }
            var queryMs = -1L
            var matched = 0
            if (targetLogFile != null) {
                val tQ0 = System.nanoTime()
                val page = runBlocking {
                    repo.queryLogFile(
                        targetLogFile,
                        LogQuery(minLevel = LogLevel.INFO, keyword = "index=999"),
                        limit = 5_000
                    )
                }
                queryMs = (System.nanoTime() - tQ0) / 1_000_000L
                matched = page.totalMatched
            }

            Log.i(TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            Log.i(TAG, "Filtered-out DEBUG ($filterCount calls): ${filteredNs / 1_000_000L} ms (${filteredNs / filterCount} ns/op)")
            Log.i(TAG, "LogSanitizer normal fast-path ($filterCount calls): ${sanNs / 1_000_000L} ms (${sanNs / filterCount} ns/op)")
            Log.i(TAG, "LogFormatter cached-second ($filterCount calls): ${fmtNs / 1_000_000L} ms (${fmtNs / filterCount} ns/op)")
            Log.i(
                TAG,
                "Internal storage ($diskCount lines): enqueue=${internalRes.enqueueMs} ms (${internalRes.enqueueNsPerOp} ns/op), " +
                    "endToEnd=${internalRes.endToEndMs} ms (${internalRes.throughputPerSec} lines/sec), persisted=${internalRes.persistedLines}"
            )
            if (externalRes != null) {
                Log.i(
                    TAG,
                    "External storage/FUSE ($diskCount lines): enqueue=${externalRes.enqueueMs} ms (${externalRes.enqueueNsPerOp} ns/op), " +
                        "endToEnd=${externalRes.endToEndMs} ms (${externalRes.throughputPerSec} lines/sec), persisted=${externalRes.persistedLines}"
                )
            }
            Log.i(TAG, "LogRepository streaming query ($diskCount lines, matched=$matched): $queryMs ms")

            assertTrue(internalRes.persistedLines == diskCount)
            if (externalRes != null) {
                assertTrue(externalRes.persistedLines == diskCount)
            }
            assertTrue(matched > 0)
        } finally {
            rootBenchDir.deleteRecursively()
            externalBenchDir?.deleteRecursively()
        }
    }

    private data class DiskBenchResult(
        val enqueueMs: Long,
        val enqueueNsPerOp: Long,
        val endToEndMs: Long,
        val throughputPerSec: Long,
        val persistedLines: Int
    )

    private fun runDiskBench(dir: File, count: Int): DiskBenchResult {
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
        val fileSink = FileSink(manager) { config.effectiveFileMinLevel() }
        val engine = LogEngine(config = config, sinks = listOf(fileSink), autoStartWorker = true)
        try {
            val tStart = System.nanoTime()
            for (i in 0 until count) {
                engine.log(LogLevel.INFO, "Bench", "payload message index=$i status=running value=42.5")
            }
            val enqueueNs = System.nanoTime() - tStart
            val drained = engine.flushBlocking(10_000L)
            val totalNs = System.nanoTime() - tStart
            assertTrue(drained)

            val lines = manager.listLogFiles().sumOf { file ->
                file.readLines(StandardCharsets.UTF_8).size
            }
            val totalMs = (totalNs / 1_000_000L).coerceAtLeast(1L)
            return DiskBenchResult(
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

    companion object {
        private const val TAG = "LogABenchmark"
    }
}
