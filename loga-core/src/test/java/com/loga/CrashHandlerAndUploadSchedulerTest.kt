package com.loga

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CrashHandlerAndUploadSchedulerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun crashIdIgnoresLineNumberAndObjectHashChanges() {
        val stackA = """
            java.lang.NullPointerException: missing dependency
                at com.example.demo.ui.HomeFragment.onClick(HomeFragment.kt:120)
                at android.view.View@1a2b3c4d.performClick(View.java:7448)
        """.trimIndent()
        val stackB = """
            java.lang.NullPointerException: missing dependency
                at com.example.demo.ui.HomeFragment.onClick(HomeFragment.kt:135)
                at android.view.View@9f8e7d6c.performClick(View.java:7500)
        """.trimIndent()
        val stackC = """
            java.lang.IllegalStateException: socket disconnected
                at com.example.demo.net.SocketClient.publish(SocketClient.kt:88)
        """.trimIndent()

        val idA = CrashIdGenerator.generate(stackA)
        val idB = CrashIdGenerator.generate(stackB)
        val idC = CrashIdGenerator.generate(stackC)

        assertEquals(32, idA.length)
        assertEquals(idA, idB)
        assertNotEquals(idA, idC)
        assertEquals("aca0d03", CrashReport.extractGitHash("2.16.20261122v91_aca0d03"))
    }

    @Test
    fun crashHandlerWritesSanitizedFilesFlushesLogsAndDelegatesToPreviousHandler() {
        val logsDir = tempFolder.newFolder("crash_handler_test")
        val fileManager = LogFileManager(logsDir = logsDir)
        val stateStore = CrashUploadStateStore(fileManager)

        var flushed = false
        var previousCalled = false
        val previous = Thread.UncaughtExceptionHandler { _, _ -> previousCalled = true }

        val handler = CrashHandler(
            fileManager = fileManager,
            stateStore = stateStore,
            environmentProvider = {
                CrashEnvironment(
                    appVersion = "1.0.0_aca0d03",
                    versionCode = 10,
                    gitHash = "aca0d03",
                    deviceTag = "DEV-01",
                    deviceInfo = "TestDevice / Android 12",
                    memoryInfo = "heap=32MB/256MB",
                    extras = mapOf("session" to "token=extraSecretValue", "env" to "staging")
                )
            },
            appPackagePrefix = "com.loga",
            recentLogsProvider = { listOf("""2026-11-22 22:00:00.000 I/Auth [main] {"password":"plainPassword"}""") },
            flushLogsAction = { flushed = true },
            clock = { 1763800000000L }
        )
        handler.installWithPrevious(previous)

        handler.uncaughtException(
            Thread.currentThread(),
            IllegalStateException("token=superSecretToken failed")
        )

        assertTrue(flushed)
        assertTrue(previousCalled)

        val jsonFiles = fileManager.listCrashJsonFiles()
        assertEquals(1, jsonFiles.size)
        val jsonFile = jsonFiles[0]
        val txtFile = fileManager.txtFileFor(jsonFile)
        val sidecar = fileManager.sidecarFileFor(jsonFile)

        assertTrue(txtFile.exists())
        assertTrue(sidecar.exists())

        val report = CrashReport.fromJsonFile(jsonFile)
        assertNotNull(report)
        assertEquals("DEV-01", report!!.deviceTag)
        assertEquals("aca0d03", report.gitHash)
        assertEquals("staging", report.extras["env"])
        assertFalse(report.extras["session"]!!.contains("extraSecretValue"))
        assertFalse(report.stackTrace.contains("superSecretToken"))
        assertFalse(report.recentLogs.first().contains("plainPassword"))
        assertTrue(report.firstAppFrame("com.loga")?.contains("CrashHandlerAndUploadSchedulerTest") == true)

        val state = stateStore.readOrCreate(jsonFile, report.crashId)
        assertEquals(CrashUploadStatus.PENDING, state.status)
    }

    @Test
    fun noopUploaderKeepsFilesAndPendingStateUntouched() = runTest {
        val fileManager = LogFileManager(tempFolder.newFolder("noop_sched"))
        val stateStore = CrashUploadStateStore(fileManager)
        val jsonFile = createSampleCrash(fileManager, stateStore, "crash-a", timestamp = 1_000L)

        val scheduler = CrashUploadScheduler(
            fileManager = fileManager,
            stateStore = stateStore,
            uploaderProvider = { NoopCrashUploader },
            isNetworkAvailable = { true },
            clock = { 2_000L }
        )

        val summary = scheduler.scanAndUpload()
        assertTrue(summary.notConfigured)
        assertEquals(0, summary.uploaded)
        assertEquals(0, summary.failed)
        assertTrue(jsonFile.exists())

        val state = stateStore.readOrCreate(jsonFile, "crash-a")
        assertEquals(CrashUploadStatus.PENDING, state.status)
        assertEquals(0, state.retryCount)
    }

    @Test
    fun schedulerDeduplicatesWithin24HoursAndAllowsAfterWindow() = runTest {
        var now = 10_000L
        val fileManager = LogFileManager(tempFolder.newFolder("dedup_sched"))
        val stateStore = CrashUploadStateStore(fileManager)
        val f1 = createSampleCrash(fileManager, stateStore, "dup-id", timestamp = 1_000L, suffix = "-1")
        val f2 = createSampleCrash(fileManager, stateStore, "dup-id", timestamp = 2_000L, suffix = "-2")

        val uploadedReports = mutableListOf<CrashReport>()
        val uploader = object : CrashUploader {
            override suspend fun upload(report: CrashReport): UploadResult {
                uploadedReports.add(report)
                return UploadResult.Success
            }
        }

        val scheduler = CrashUploadScheduler(
            fileManager = fileManager,
            stateStore = stateStore,
            uploaderProvider = { uploader },
            isNetworkAvailable = { true },
            clock = { now },
            dedupWindowMs = 24L * 3600_000L
        )

        val firstSummary = scheduler.scanAndUpload()
        assertEquals(1, firstSummary.uploaded)
        assertEquals(1, firstSummary.skippedDuplicate)
        assertEquals(1, uploadedReports.size)
        assertEquals(CrashUploadStatus.UPLOADED, stateStore.readOrCreate(f1, "dup-id").status)
        assertEquals(CrashUploadStatus.SKIPPED_DUPLICATE, stateStore.readOrCreate(f2, "dup-id").status)

        now += 24L * 3600_000L + 1_000L
        val f3 = createSampleCrash(fileManager, stateStore, "dup-id", timestamp = now - 500L, suffix = "-3")
        val secondSummary = scheduler.scanAndUpload()
        assertEquals(1, secondSummary.uploaded)
        assertEquals(2, uploadedReports.size)
        assertEquals(CrashUploadStatus.UPLOADED, stateStore.readOrCreate(f3, "dup-id").status)
    }

    @Test
    fun schedulerAppliesExponentialBackoffAndRespectsMaxRetries() = runTest {
        var now = 100_000L
        val fileManager = LogFileManager(tempFolder.newFolder("backoff_sched"))
        val stateStore = CrashUploadStateStore(fileManager)
        val jsonFile = createSampleCrash(fileManager, stateStore, "retry-id", timestamp = 90_000L)

        var attempts = 0
        val failingUploader = object : CrashUploader {
            override suspend fun upload(report: CrashReport): UploadResult {
                attempts++
                return UploadResult.Failure("503 service unavailable", retryable = true)
            }
        }

        val scheduler = CrashUploadScheduler(
            fileManager = fileManager,
            stateStore = stateStore,
            uploaderProvider = { failingUploader },
            isNetworkAvailable = { true },
            clock = { now },
            baseRetryDelayMs = 1_000L,
            maxRetryDelayMs = 10_000L,
            maxRetries = 3
        )

        val s1 = scheduler.scanAndUpload()
        assertEquals(1, s1.failed)
        assertEquals(1, attempts)
        val st1 = stateStore.readOrCreate(jsonFile, "retry-id")
        assertEquals(CrashUploadStatus.FAILED, st1.status)
        assertEquals(1, st1.retryCount)
        assertEquals(now + 1_000L, st1.nextRetryAt)

        now += 500L
        val sDeferred = scheduler.scanAndUpload()
        assertEquals(1, sDeferred.deferred)
        assertEquals(1, attempts)

        now += 500L
        val s2 = scheduler.scanAndUpload()
        assertEquals(1, s2.failed)
        assertEquals(2, attempts)
        val st2 = stateStore.readOrCreate(jsonFile, "retry-id")
        assertEquals(2, st2.retryCount)
        assertEquals(now + 2_000L, st2.nextRetryAt)

        now += 2_000L
        val s3 = scheduler.scanAndUpload()
        assertEquals(1, s3.failed)
        assertEquals(3, attempts)

        now += 60_000L
        val s4 = scheduler.scanAndUpload()
        assertEquals(0, s4.failed)
        assertEquals(3, attempts)
        assertTrue(jsonFile.exists())
    }

    private fun createSampleCrash(
        fileManager: LogFileManager,
        stateStore: CrashUploadStateStore,
        crashId: String,
        timestamp: Long,
        suffix: String = ""
    ): File {
        val report = CrashReport(
            crashId = crashId,
            timestamp = timestamp,
            appVersion = "1.0.0_aca0d03",
            versionCode = 1,
            gitHash = "aca0d03",
            deviceTag = "DEV-01",
            deviceInfo = "UnitTest",
            memoryInfo = "heap=10MB/64MB",
            threadName = "main",
            stackTrace = "java.lang.RuntimeException: test\n\tat com.example.demo.Main.a(Main.kt:10)",
            allThreadsStack = "",
            recentLogs = emptyList()
        )
        return CrashHandler.writeCrashFiles(fileManager, stateStore, report, suffix = suffix)
    }
}
