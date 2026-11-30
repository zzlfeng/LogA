package com.loga.ui

import com.loga.LogFileManager
import com.loga.LogLevel
import com.loga.NoopLogUploader
import com.loga.repository.LogRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalCoroutinesApi::class)
class LogViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun loadInitialDataAndFilterByLevelTagAndKeywordWorks() = runTest(testDispatcher) {
        val logsDir = tempFolder.newFolder("vm_logs")
        val manager = LogFileManager(logsDir = logsDir)
        val logFile = File(logsDir, "app-20261130-1.log")
        logFile.writeText(
            """
            2026-11-30 10:00:01.000 D/Auth [main] Checking token
            2026-11-30 10:00:02.000 I/Sync [io] Sync started
            2026-11-30 10:00:03.000 E/Sync [io] Sync failed with timeout
            """.trimIndent(),
            StandardCharsets.UTF_8
        )

        val repo = LogRepository(
            fileManagerProvider = { manager },
            logUploaderProvider = { NoopLogUploader },
            crashSchedulerProvider = { null },
            ioDispatcher = testDispatcher
        )
        val viewModel = LogViewModel(repository = repo)

        viewModel.loadInitialData()
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.logFiles.size)
        assertEquals(3, viewModel.uiState.value.logEntries.size)

        viewModel.setTagFilter("Sync")
        advanceUntilIdle()
        assertEquals(2, viewModel.uiState.value.logEntries.size)

        viewModel.onKeywordInputChanged("timeout")
        advanceTimeBy(LogViewModel.KEYWORD_DEBOUNCE_MS + 50L)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.logEntries.size)
        assertEquals(LogLevel.ERROR, viewModel.uiState.value.logEntries.single().level)

        viewModel.setMinLevel(LogLevel.ERROR)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.logEntries.size)

        viewModel.switchTab(LogViewerTab.CRASH_RECORDS)
        advanceUntilIdle()
        assertEquals(LogViewerTab.CRASH_RECORDS, viewModel.uiState.value.activeTab)
        assertTrue(viewModel.uiState.value.crashRecords.isEmpty())
    }
}
