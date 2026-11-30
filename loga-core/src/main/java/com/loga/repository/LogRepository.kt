package com.loga.repository

import com.loga.CrashReport
import com.loga.CrashUploadScheduler
import com.loga.CrashUploadState
import com.loga.CrashUploadStateStore
import com.loga.CrashUploadStatus
import com.loga.LogEntry
import com.loga.LogFileManager
import com.loga.LogFormatter
import com.loga.LogLevel
import com.loga.LogUploader
import com.loga.Logger
import com.loga.UploadResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 日志查询与过滤条件。
 */
data class LogQuery(
    val minLevel: LogLevel = LogLevel.VERBOSE,
    val selectedLevels: Set<LogLevel>? = null,
    val keyword: String = "",
    val tagFilter: String = "",
    val startTimeMillis: Long? = null,
    val endTimeMillis: Long? = null
) {
    /**
     * 判断一条完整（含续行）的 [LogEntry] 是否命中过滤条件。
     */
    fun matches(entry: LogEntry): Boolean {
        if (selectedLevels != null) {
            if (entry.level !in selectedLevels) return false
        } else {
            if (entry.level.priority < minLevel.priority) return false
        }

        if (startTimeMillis != null && entry.timestampMillis > 0L && entry.timestampMillis < startTimeMillis) {
            return false
        }
        if (endTimeMillis != null && entry.timestampMillis > 0L && entry.timestampMillis > endTimeMillis) {
            return false
        }

        if (tagFilter.isNotBlank()) {
            if (!entry.tag.contains(tagFilter.trim(), ignoreCase = true)) {
                return false
            }
        }

        if (keyword.isNotBlank()) {
            val kw = keyword.trim()
            val hitMessage = entry.message.contains(kw, ignoreCase = true)
            val hitTag = entry.tag.contains(kw, ignoreCase = true)
            val hitStack = entry.throwableStack?.contains(kw, ignoreCase = true) == true
            if (!hitMessage && !hitTag && !hitStack) {
                return false
            }
        }

        return true
    }
}

/**
 * 普通日志文件摘要信息。
 */
data class LogFileItem(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMillis: Long
)

/**
 * 分页读取日志结果。
 */
data class LogPageResult(
    val entries: List<LogEntry>,
    val totalMatched: Int,
    val hasMore: Boolean,
    val nextLimit: Int
)

/**
 * 崩溃记录摘要项（展示堆栈首个宿主应用帧与上传状态）。
 */
data class CrashRecordItem(
    val jsonFile: File,
    val txtFile: File,
    val report: CrashReport,
    val firstAppFrame: String?,
    val uploadState: CrashUploadState
) {
    val uploadStatus: CrashUploadStatus
        get() = uploadState.status
}

/**
 * 日志与崩溃记录数据仓库：
 * - 在 IO 线程流式逐行读取并归并堆栈续行，不将大文件一次性拼接载入主线程
 * - 支持按 [LogQuery]（等级、关键词、Tag、时间范围）过滤与尾部流式分页返回（默认单页 5000 条）
 * - 支持列出、删除、清空、zip 打包导出与触发上传
 */
class LogRepository(
    private val fileManagerProvider: () -> LogFileManager? = { Logger.fileManager },
    private val logUploaderProvider: () -> LogUploader = { Logger.logUploader },
    private val crashSchedulerProvider: () -> CrashUploadScheduler? = { Logger.crashUploadScheduler },
    private val appPackagePrefixProvider: () -> String = { Logger.appPackagePrefix },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    suspend fun listLogFiles(): List<LogFileItem> = withContext(ioDispatcher) {
        Logger.flushBlocking(300L)
        val manager = fileManagerProvider() ?: return@withContext emptyList()
        manager.listLogFiles().map { file ->
            LogFileItem(
                file = file,
                name = file.name,
                sizeBytes = file.length(),
                lastModifiedMillis = file.lastModified()
            )
        }
    }

    /**
     * 流式读取指定日志文件并按 [query] 过滤，返回最新（尾部 [limit] 条）记录。
     * 当匹配总数超过 [limit] 时标记 [LogPageResult.hasMore] = true，增大 [limit] 即可加载更早记录。
     */
    suspend fun queryLogFile(
        logFile: File,
        query: LogQuery = LogQuery(),
        limit: Int = DEFAULT_PAGE_SIZE
    ): LogPageResult = withContext(ioDispatcher) {
        if (!logFile.exists() || !logFile.isFile) {
            return@withContext LogPageResult(
                entries = emptyList(),
                totalMatched = 0,
                hasMore = false,
                nextLimit = limit
            )
        }

        val safeLimit = limit.coerceAtLeast(1)
        val ringBuffer = ArrayDeque<LogEntry>(safeLimit.coerceAtMost(MAX_INITIAL_BUFFER))
        var totalMatched = 0

        fun emitEntryIfMatches(entry: LogEntry) {
            if (query.matches(entry)) {
                totalMatched++
                if (ringBuffer.size >= safeLimit) {
                    ringBuffer.removeFirst()
                }
                ringBuffer.addLast(entry)
            }
        }

        logFile.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            var current: LogEntry? = null
            var continuationBuilder: StringBuilder? = null

            fun flushCurrent() {
                val item = current ?: return
                val extra = continuationBuilder?.toString()
                val finalized = if (extra.isNullOrEmpty()) {
                    item
                } else {
                    item.copy(throwableStack = extra)
                }
                emitEntryIfMatches(finalized)
                current = null
                continuationBuilder = null
            }

            for (line in lines) {
                val parsed = LogFormatter.parseHeaderLine(line)
                if (parsed != null) {
                    flushCurrent()
                    current = parsed
                } else if (current != null) {
                    val builder = continuationBuilder ?: StringBuilder().also { continuationBuilder = it }
                    if (builder.isNotEmpty()) {
                        builder.append('\n')
                    }
                    builder.append(line)
                }
            }
            flushCurrent()
        }

        val entries = ringBuffer.toList()
        val hasMore = totalMatched > entries.size
        LogPageResult(
            entries = entries,
            totalMatched = totalMatched,
            hasMore = hasMore,
            nextLimit = safeLimit + DEFAULT_PAGE_SIZE
        )
    }

    suspend fun listCrashRecords(): List<CrashRecordItem> = withContext(ioDispatcher) {
        val manager = fileManagerProvider() ?: return@withContext emptyList()
        val stateStore = CrashUploadStateStore(manager)
        val packagePrefix = appPackagePrefixProvider()
        manager.listCrashJsonFiles(newestFirst = true).mapNotNull { jsonFile ->
            val report = CrashReport.fromJsonFile(jsonFile) ?: return@mapNotNull null
            val state = stateStore.readOrCreate(jsonFile, report.crashId)
            val txtFile = manager.txtFileFor(jsonFile)
            CrashRecordItem(
                jsonFile = jsonFile,
                txtFile = txtFile,
                report = report,
                firstAppFrame = report.firstAppFrame(packagePrefix),
                uploadState = state
            )
        }
    }

    suspend fun deleteLogFile(file: File): Boolean = withContext(ioDispatcher) {
        if (file.exists() && file.isFile) {
            // 先释放可能打开该文件的 FileSink 句柄，确保立即回收空间且跨平台可删
            fileManagerProvider()?.notifyFilesChanged()
            file.delete()
        } else {
            false
        }
    }

    suspend fun deleteCrashRecord(jsonFile: File) = withContext(ioDispatcher) {
        fileManagerProvider()?.deleteCrashGroup(jsonFile)
    }

    suspend fun clearAllLogs(includeCrashes: Boolean = false) = withContext(ioDispatcher) {
        fileManagerProvider()?.clearLogs(includeCrashes = includeCrashes)
    }

    /**
     * 将指定的普通日志或崩溃文件打包为 zip，保存到 `<logsDir>/export/` 下。
     */
    suspend fun exportToZip(
        files: List<File>,
        zipFileName: String = "loga_export.zip"
    ): File? = withContext(ioDispatcher) {
        Logger.flushBlocking(300L)
        val manager = fileManagerProvider() ?: return@withContext null
        val validFiles = files.filter { it.exists() && it.isFile }
        if (validFiles.isEmpty()) return@withContext null
        val exportDir = File(manager.logsDir, EXPORT_DIR_NAME)
        if (!exportDir.exists()) {
            exportDir.mkdirs()
        }
        val outputZip = File(exportDir, zipFileName)
        manager.zipFiles(validFiles, outputZip)
    }

    /**
     * 导出全部近期普通日志与崩溃报告到一个 zip 包。
     */
    suspend fun exportAllRecentToZip(
        maxLogFiles: Int = 5,
        maxCrashFiles: Int = 10,
        zipFileName: String = "loga_all.zip"
    ): File? = withContext(ioDispatcher) {
        Logger.flushBlocking(300L)
        val manager = fileManagerProvider() ?: return@withContext null
        val filesToZip = mutableListOf<File>()
        filesToZip.addAll(manager.listLogFiles().take(maxLogFiles))
        manager.listCrashJsonFiles(newestFirst = true).take(maxCrashFiles).forEach { jsonFile ->
            filesToZip.add(jsonFile)
            val txtFile = manager.txtFileFor(jsonFile)
            if (txtFile.exists()) {
                filesToZip.add(txtFile)
            }
        }
        if (filesToZip.isEmpty()) return@withContext null
        exportToZip(filesToZip, zipFileName)
    }

    /**
     * 手动触发普通日志上传（默认 [com.loga.NoopLogUploader] 返回 [UploadResult.NotConfigured]）。
     */
    suspend fun uploadLogs(files: List<File>): UploadResult = withContext(ioDispatcher) {
        Logger.flushBlocking(300L)
        val validFiles = files.filter { it.exists() && it.isFile }
        if (validFiles.isEmpty()) {
            return@withContext UploadResult.Failure("No log files to upload", retryable = false)
        }
        logUploaderProvider().upload(validFiles)
    }

    /**
     * 手动触发单条崩溃报告上传。
     */
    suspend fun uploadCrashRecord(crashJsonFile: File): UploadResult = withContext(ioDispatcher) {
        val scheduler = crashSchedulerProvider()
        if (scheduler != null) {
            scheduler.uploadSingle(crashJsonFile)
        } else {
            val report = CrashReport.fromJsonFile(crashJsonFile)
                ?: return@withContext UploadResult.Failure("Invalid crash file", retryable = false)
            Logger.crashUploader.upload(report)
        }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 5000
        const val EXPORT_DIR_NAME = "export"
        private const val MAX_INITIAL_BUFFER = 5000
    }
}
