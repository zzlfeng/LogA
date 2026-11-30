package com.loga

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class LogFileManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rollsOverWhenMaxFileSizeExceededAndSupportsCustomPrefix() {
        val now = 1763800000000L
        val manager = LogFileManager(
            logsDir = tempFolder.newFolder("logs"),
            maxFileSizeBytes = 100L,
            maxTotalSizeBytes = 10_000L,
            retentionDays = 7,
            filePrefix = "demo",
            clock = { now }
        )
        val sink = FileSink(manager) { LogLevel.VERBOSE }

        repeat(6) { i ->
            val entry = LogEntry(
                timestampMillis = now + i,
                level = LogLevel.INFO,
                tag = "RollTest",
                threadName = "main",
                message = "payload-line-0123456789-$i"
            )
            sink.write(entry, LogFormatter.format(entry))
        }
        sink.close()

        val files = manager.listLogFiles()
        assertTrue("Expected rollover to create multiple files, got ${files.size}", files.size >= 2)
        assertTrue(files.all { it.name.startsWith("demo-") })
        assertTrue(files.any { it.name.endsWith("-1.log") })
        assertTrue(files.any { it.name.endsWith("-2.log") })
    }

    @Test
    fun cleanupRemovesExpiredFilesBeyondRetentionDays() {
        val dayMs = 24L * 60 * 60 * 1000
        val now = 100L * dayMs
        val logsDir = tempFolder.newFolder("logs_retention")
        val manager = LogFileManager(
            logsDir = logsDir,
            maxFileSizeBytes = 1024L,
            maxTotalSizeBytes = 1024L * 1024L,
            retentionDays = 7,
            clock = { now }
        )

        val oldLog = File(logsDir, "app-20261110-1.log").apply {
            writeText("old")
            setLastModified(now - 8 * dayMs)
        }
        val recentLog = File(logsDir, "app-20261121-1.log").apply {
            writeText("recent")
            setLastModified(now - 2 * dayMs)
        }
        val oldCrashJson = File(manager.crashDir, "crash-old.json").apply {
            writeText("{}")
            setLastModified(now - 9 * dayMs)
        }
        val oldCrashTxt = File(manager.crashDir, "crash-old.txt").apply {
            writeText("old crash")
            setLastModified(now - 9 * dayMs)
        }

        manager.cleanup(nowMillis = now)

        assertFalse(oldLog.exists())
        assertTrue(recentLog.exists())
        assertFalse(oldCrashJson.exists())
        assertFalse(oldCrashTxt.exists())
    }

    @Test
    fun cleanupDeletesRegularLogsBeforeCrashFilesWhenTotalSizeExceeded() {
        val now = 1763800000000L
        val logsDir = tempFolder.newFolder("logs_quota")
        val manager = LogFileManager(
            logsDir = logsDir,
            maxFileSizeBytes = 10_000L,
            maxTotalSizeBytes = 250L,
            retentionDays = 7,
            clock = { now }
        )

        val reg1 = File(logsDir, "app-20261120-1.log").apply {
            writeBytes(ByteArray(100) { 'a'.code.toByte() })
            setLastModified(now - 3_000L)
        }
        val reg2 = File(logsDir, "app-20261121-1.log").apply {
            writeBytes(ByteArray(100) { 'b'.code.toByte() })
            setLastModified(now - 2_000L)
        }

        val crash1 = File(manager.crashDir, "crash-1.json").apply {
            writeBytes(ByteArray(100) { 'c'.code.toByte() })
            setLastModified(now - 5_000L)
        }
        val crash2 = File(manager.crashDir, "crash-2.json").apply {
            writeBytes(ByteArray(100) { 'd'.code.toByte() })
            setLastModified(now - 4_000L)
        }

        manager.cleanup(nowMillis = now)

        assertFalse(reg1.exists())
        assertFalse(reg2.exists())
        assertTrue(crash1.exists())
        assertTrue(crash2.exists())
        assertEquals(200L, manager.calculateTotalSizeBytes())
    }

    @Test
    fun zipFilesPackagesMultipleFilesCleanly() {
        val logsDir = tempFolder.newFolder("logs_zip")
        val manager = LogFileManager(logsDir = logsDir)
        val f1 = File(logsDir, "app-20261122-1.log").apply { writeText("line1") }
        val f2 = File(logsDir, "app-20261122-2.log").apply { writeText("line2") }
        val zipOut = File(tempFolder.root, "export.zip")

        manager.zipFiles(listOf(f1, f2), zipOut)

        assertTrue(zipOut.exists())
        ZipFile(zipOut).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertEquals(setOf("app-20261122-1.log", "app-20261122-2.log"), names)
        }
    }
}
