package com.loga.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.loga.LogEntry
import com.loga.LogLevel
import com.loga.Logger
import com.loga.UploadResult
import com.loga.repository.CrashRecordItem
import com.loga.repository.LogFileItem
import com.loga.repository.LogQuery
import com.loga.repository.LogRepository
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * 日志查看器顶栏标签页。
 */
enum class LogViewerTab {
    APP_LOGS,
    CRASH_RECORDS
}

/**
 * 日志查看器界面状态。
 */
data class LogViewerUiState(
    val activeTab: LogViewerTab = LogViewerTab.APP_LOGS,
    val logFiles: List<LogFileItem> = emptyList(),
    val selectedLogFile: LogFileItem? = null,
    val query: LogQuery = LogQuery(),
    val pageLimit: Int = LogRepository.DEFAULT_PAGE_SIZE,
    val logEntries: List<LogEntry> = emptyList(),
    val totalMatchedEntries: Int = 0,
    val hasMoreEntries: Boolean = false,
    val crashRecords: List<CrashRecordItem> = emptyList(),
    val isVerboseEnabled: Boolean = Logger.isVerboseOverrideActive(),
    val isLoading: Boolean = false
)

/**
 * 一次性界面事件（提示消息、触发系统分享面板）。
 */
sealed class LogViewerEvent {
    data class ShowMessage(val message: String) : LogViewerEvent()
    data class ShareZipFile(val zipFile: File) : LogViewerEvent()
}

/**
 * 日志查看器 ViewModel：
 * - 持有 `StateFlow<LogQuery>` 与 `StateFlow<LogViewerUiState>`
 * - 关键词输入支持 300ms 防抖
 * - 委托 [LogRepository] 在 IO 线程流式分页读取日志及管理崩溃文件
 */
@OptIn(FlowPreview::class)
class LogViewModel(
    private val repository: LogRepository = LogRepository()
) : ViewModel() {

    private val _query = MutableStateFlow(LogQuery())
    val query: StateFlow<LogQuery> = _query.asStateFlow()

    private val _uiState = MutableStateFlow(LogViewerUiState())
    val uiState: StateFlow<LogViewerUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<LogViewerEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<LogViewerEvent> = _events.asSharedFlow()

    private val keywordInputFlow = MutableStateFlow("")
    private var queryJob: Job? = null

    init {
        viewModelScope.launch {
            keywordInputFlow
                .debounce(KEYWORD_DEBOUNCE_MS)
                .distinctUntilChanged()
                .collectLatest { debouncedKeyword ->
                    if (_query.value.keyword != debouncedKeyword) {
                        updateQuery(_query.value.copy(keyword = debouncedKeyword), resetPage = true)
                    }
                }
        }
    }

    fun loadInitialData() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isVerboseEnabled = Logger.isVerboseOverrideActive()
                )
            }
            val files = repository.listLogFiles()
            val crashes = repository.listCrashRecords()
            val currentSelectedPath = _uiState.value.selectedLogFile?.file?.absolutePath
            val selected = files.firstOrNull { it.file.absolutePath == currentSelectedPath }
                ?: files.firstOrNull()

            _uiState.update {
                it.copy(
                    logFiles = files,
                    selectedLogFile = selected,
                    crashRecords = crashes,
                    isLoading = false
                )
            }
            reloadSelectedLogFile()
        }
    }

    fun switchTab(tab: LogViewerTab) {
        if (_uiState.value.activeTab == tab) return
        _uiState.update { it.copy(activeTab = tab) }
        if (tab == LogViewerTab.CRASH_RECORDS) {
            refreshCrashRecords()
        } else {
            refreshLogFiles()
        }
    }

    fun selectLogFile(item: LogFileItem) {
        _uiState.update {
            it.copy(
                selectedLogFile = item,
                pageLimit = LogRepository.DEFAULT_PAGE_SIZE
            )
        }
        reloadSelectedLogFile()
    }

    fun onKeywordInputChanged(rawKeyword: String) {
        keywordInputFlow.value = rawKeyword
    }

    fun setTagFilter(tag: String) {
        val trimmed = tag.trim()
        if (_query.value.tagFilter == trimmed) return
        updateQuery(_query.value.copy(tagFilter = trimmed), resetPage = true)
    }

    fun setMinLevel(level: LogLevel) {
        updateQuery(
            _query.value.copy(
                minLevel = level,
                selectedLevels = null
            ),
            resetPage = true
        )
    }

    fun toggleSelectedLevel(level: LogLevel, checked: Boolean) {
        val currentSet = (_query.value.selectedLevels ?: LogLevel.entries.toSet()).toMutableSet()
        if (checked) {
            currentSet.add(level)
        } else {
            currentSet.remove(level)
        }
        val normalizedSet = if (currentSet.size == LogLevel.entries.size) null else currentSet
        updateQuery(_query.value.copy(selectedLevels = normalizedSet), resetPage = true)
    }

    fun loadMoreEntries() {
        val currentState = _uiState.value
        if (!currentState.hasMoreEntries || currentState.isLoading) return
        val nextLimit = currentState.pageLimit + LogRepository.DEFAULT_PAGE_SIZE
        _uiState.update { it.copy(pageLimit = nextLimit) }
        reloadSelectedLogFile()
    }

    fun setVerboseLoggingEnabled(enabled: Boolean) {
        if (enabled) {
            Logger.enableVerboseTemporarily()
        } else {
            Logger.disableVerboseOverride()
        }
        val active = Logger.isVerboseOverrideActive()
        _uiState.update { it.copy(isVerboseEnabled = active) }
    }

    fun deleteSelectedLogFile() {
        val selected = _uiState.value.selectedLogFile ?: return
        viewModelScope.launch {
            repository.deleteLogFile(selected.file)
            loadInitialData()
        }
    }

    fun clearAllRegularLogs() {
        viewModelScope.launch {
            repository.clearAllLogs(includeCrashes = false)
            loadInitialData()
        }
    }

    fun deleteCrashRecord(item: CrashRecordItem) {
        viewModelScope.launch {
            repository.deleteCrashRecord(item.jsonFile)
            refreshCrashRecords()
        }
    }

    fun exportSelectedOrAllLogs() {
        viewModelScope.launch {
            val state = _uiState.value
            val zipFile = when (state.activeTab) {
                LogViewerTab.APP_LOGS -> {
                    val selected = state.selectedLogFile?.file
                    if (selected != null && selected.exists()) {
                        repository.exportToZip(listOf(selected), "${selected.nameWithoutExtension}.zip")
                    } else {
                        repository.exportAllRecentToZip()
                    }
                }
                LogViewerTab.CRASH_RECORDS -> {
                    val files = state.crashRecords.flatMap { listOf(it.jsonFile, it.txtFile) }
                    if (files.isNotEmpty()) {
                        repository.exportToZip(files, "loga_crashes_export.zip")
                    } else {
                        repository.exportAllRecentToZip()
                    }
                }
            }
            if (zipFile != null && zipFile.exists()) {
                _events.tryEmit(LogViewerEvent.ShareZipFile(zipFile))
            } else {
                _events.tryEmit(LogViewerEvent.ShowMessage("暂无可导出的日志文件"))
            }
        }
    }

    fun exportSingleCrash(item: CrashRecordItem) {
        viewModelScope.launch {
            val zipFile = repository.exportToZip(
                listOf(item.jsonFile, item.txtFile),
                "${item.jsonFile.nameWithoutExtension}.zip"
            )
            if (zipFile != null && zipFile.exists()) {
                _events.tryEmit(LogViewerEvent.ShareZipFile(zipFile))
            } else {
                _events.tryEmit(LogViewerEvent.ShowMessage("崩溃文件导出失败"))
            }
        }
    }

    fun triggerUploadCurrentLog() {
        viewModelScope.launch {
            val selectedFile = _uiState.value.selectedLogFile?.file
            val targetFiles = if (selectedFile != null && selectedFile.exists()) {
                listOf(selectedFile)
            } else {
                _uiState.value.logFiles.map { it.file }
            }
            if (targetFiles.isEmpty()) {
                _events.tryEmit(LogViewerEvent.ShowMessage("暂无可上传的日志文件"))
                return@launch
            }
            when (val result = repository.uploadLogs(targetFiles)) {
                is UploadResult.Success -> _events.tryEmit(LogViewerEvent.ShowMessage("日志上传成功"))
                is UploadResult.NotConfigured -> _events.tryEmit(LogViewerEvent.ShowMessage("日志上传服务未配置"))
                is UploadResult.Failure -> _events.tryEmit(LogViewerEvent.ShowMessage("上传失败：${result.reason}"))
            }
        }
    }

    fun triggerUploadCrash(item: CrashRecordItem) {
        viewModelScope.launch {
            val result = repository.uploadCrashRecord(item.jsonFile)
            when (result) {
                is UploadResult.Success -> _events.tryEmit(LogViewerEvent.ShowMessage("崩溃报告上传成功"))
                is UploadResult.NotConfigured -> _events.tryEmit(LogViewerEvent.ShowMessage("崩溃上传服务未配置"))
                is UploadResult.Failure -> _events.tryEmit(LogViewerEvent.ShowMessage("上传失败：${result.reason}"))
            }
            refreshCrashRecords()
        }
    }

    private fun refreshLogFiles() {
        viewModelScope.launch {
            val files = repository.listLogFiles()
            val currentSelectedPath = _uiState.value.selectedLogFile?.file?.absolutePath
            val selected = files.firstOrNull { it.file.absolutePath == currentSelectedPath }
                ?: files.firstOrNull()
            _uiState.update {
                it.copy(
                    logFiles = files,
                    selectedLogFile = selected,
                    isVerboseEnabled = Logger.isVerboseOverrideActive()
                )
            }
            reloadSelectedLogFile()
        }
    }

    private fun refreshCrashRecords() {
        viewModelScope.launch {
            val crashes = repository.listCrashRecords()
            _uiState.update { it.copy(crashRecords = crashes) }
        }
    }

    private fun updateQuery(newQuery: LogQuery, resetPage: Boolean) {
        _query.value = newQuery
        _uiState.update { state ->
            state.copy(
                query = newQuery,
                pageLimit = if (resetPage) LogRepository.DEFAULT_PAGE_SIZE else state.pageLimit
            )
        }
        reloadSelectedLogFile()
    }

    private fun reloadSelectedLogFile() {
        queryJob?.cancel()
        val selectedFile = _uiState.value.selectedLogFile?.file
        if (selectedFile == null || !selectedFile.exists()) {
            _uiState.update {
                it.copy(
                    logEntries = emptyList(),
                    totalMatchedEntries = 0,
                    hasMoreEntries = false,
                    isLoading = false
                )
            }
            return
        }
        val activeQuery = _query.value
        val limit = _uiState.value.pageLimit
        queryJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val page = repository.queryLogFile(selectedFile, activeQuery, limit)
            _uiState.update {
                it.copy(
                    logEntries = page.entries,
                    totalMatchedEntries = page.totalMatched,
                    hasMoreEntries = page.hasMore,
                    isLoading = false
                )
            }
        }
    }

    companion object {
        const val KEYWORD_DEBOUNCE_MS = 300L
    }
}
