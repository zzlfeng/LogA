package com.loga.repository

import com.loga.CrashHandler
import com.loga.CrashReport
import com.loga.CrashUploadStateStore
import com.loga.CrashUploadStatus
import com.loga.LogFileManager
import com.loga.LogLevel
import com.loga.NoopLogUploader
import com.loga.UploadResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class LogRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `queryLogFile attaches multiline stack traces to owning entry and filters by level and keyword`() = runBlocking {
        val logsDir = tempFolder.newFolder("logs")
        val manager = LogFileManager(logsDir = logsDir)
        val repository = LogRepository(
            fileManagerProvider = { manager },
            logUploaderProvider = { NoopLogUploader },
            crashSchedulerProvider = { null },
            appPackagePrefixProvider = { "com.example.demo" }
        )

        val logFile = File(logsDir, "app-20261123-1.log")
        logFile.writeText(
            """
            2026-11-23 10:00:01.100 D/Network [main] Starting HTTP request to /v1/login
            2026-11-23 10:00:02.200 I/MqttClient [mqtt-worker] Connected to broker 10.0.0.1
            2026-11-23 10:00:03.300 W/Worker [io-1] High latency detected: 2500ms
            2026-11-23 10:00:04.400 E/MqttClient [mqtt-worker] Connection lost unexpectedly
            java.io.IOException: Broken pipe
                at com.example.demo.net.MqttClient.connect(MqttClient.kt:88)
                at java.lang.Thread.run(Thread.java:923)
            2026-11-23 10:00:05.500 I/Status [main] Status normal
            """.trimIndent(),
            StandardCharsets.UTF_8
        )

        val allResult = repository.queryLogFile(logFile, LogQuery())
        assertEquals(5, allResult.totalMatched)
        assertEquals(5, allResult.entries.size)
        assertFalse(allResult.hasMore)
        val errorEntry = allResult.entries[3]
        assertEquals(LogLevel.ERROR, errorEntry.level)
        assertEquals("MqttClient", errorEntry.tag)
        assertNotNull(errorEntry.throwableStack)
        assertTrue(errorEntry.throwableStack!!.contains("Broken pipe"))
        assertTrue(errorEntry.throwableStack!!.contains("MqttClient.kt:88"))

        val warnResult = repository.queryLogFile(logFile, LogQuery(minLevel = LogLevel.WARN))
        assertEquals(2, warnResult.totalMatched)
        assertEquals(listOf(LogLevel.WARN, LogLevel.ERROR), warnResult.entries.map { it.level })

        val infoOnlyResult = repository.queryLogFile(
            logFile,
            LogQuery(selectedLevels = setOf(LogLevel.INFO))
        )
        assertEquals(2, infoOnlyResult.totalMatched)
        assertTrue(infoOnlyResult.entries.all { it.level == LogLevel.INFO })

        val stackKeywordResult = repository.queryLogFile(
            logFile,
            LogQuery(keyword = "broken PIPE")
        )
        assertEquals(1, stackKeywordResult.totalMatched)
        assertEquals(LogLevel.ERROR, stackKeywordResult.entries.single().level)

        val tagResult = repository.queryLogFile(
            logFile,
            LogQuery(tagFilter = "mqtt")
        )
        assertEquals(2, tagResult.totalMatched)
    }

    @Test
    fun `queryLogFile supports streaming tail pagination when matched entries exceed limit`() = runBlocking {
        val logsDir = tempFolder.newFolder("logs_page")
        val manager = LogFileManager(logsDir = logsDir)
        val repository = LogRepository(fileManagerProvider = { manager })

        val logFile = File(logsDir, "app-20261123-1.log")
        val lines = (1..120).joinToString("\n") { idx ->
            val sec = String.format("%02d", idx % 60)
            "2026-11-23 10:00:$sec.000 I/TestTag [main] Line number #$idx"
        }
        logFile.writeText(lines, StandardCharsets.UTF_8)

        val page1 = repository.queryLogFile(logFile, LogQuery(), limit = 50)
        assertEquals(120, page1.totalMatched)
        assertEquals(50, page1.entries.size)
        assertTrue(page1.hasMore)
        assertEquals("Line number #71", page1.entries.first().message)
        assertEquals("Line number #120", page1.entries.last().message)

        val pageAll = repository.queryLogFile(logFile, LogQuery(), limit = 150)
        assertEquals(120, pageAll.totalMatched)
        assertEquals(120, pageAll.entries.size)
        assertFalse(pageAll.hasMore)
        assertEquals("Line number #1", pageAll.entries.first().message)
    }

    @Test
    fun `listCrashRecords parses firstAppFrame using configured package prefix and exports zip`() = runBlocking {
        val logsDir = tempFolder.newFolder("logs_crash")
        val manager = LogFileManager(logsDir = logsDir)
        val stateStore = CrashUploadStateStore(manager)
        val repository = LogRepository(
            fileManagerProvider = { manager },
            logUploaderProvider = { NoopLogUploader },
            crashSchedulerProvider = { null },
            appPackagePrefixProvider = { "com.example.demo" }
        )

        val stack = """
            java.lang.IllegalStateException: Boom
                at java.util.Objects.requireNonNull(Objects.java:220)
                at com.example.demo.ui.MainFragment.initView(MainFragment.kt:142)
                at androidx.fragment.app.Fragment.performViewCreated(Fragment.java:3120)
        """.trimIndent()

        val report = CrashReport(
            crashId = "1234567890abcdef1234567890abcdef",
            timestamp = 1763900000000L,
            appVersion = "1.0.0_aca0d03",
            versionCode = 1,
            gitHash = "aca0d03",
            deviceTag = "Pixel-8",
            deviceInfo = "Google Pixel 8",
            memoryInfo = "heap=48MB/256MB",
            threadName = "main",
            stackTrace = stack,
            allThreadsStack = "",
            recentLogs = listOf("2026-11-23 10:00:00.000 I/Test [main] hello"),
            exitReason = null
        )
        CrashHandler.writeCrashFiles(manager, stateStore, report, appPackagePrefix = "com.example.demo")

        val crashes = repository.listCrashRecords()
        assertEquals(1, crashes.size)
        val item = crashes.single()
        assertEquals(CrashUploadStatus.PENDING, item.uploadStatus)
        assertNotNull(item.firstAppFrame)
        assertTrue(item.firstAppFrame!!.contains("com.example.demo.ui.MainFragment.initView"))

        val zipFile = repository.exportToZip(listOf(item.jsonFile, item.txtFile), "test_crash.zip")
        assertNotNull(zipFile)
        assertTrue(zipFile!!.exists())
        assertTrue(zipFile.length() > 0L)

        val uploadRes = repository.uploadLogs(listOf(item.txtFile))
        assertTrue(uploadRes is UploadResult.NotConfigured)
    }
}
