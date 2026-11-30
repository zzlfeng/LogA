package com.loga

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.math.min

/**
 * 单次扫描上传统计结果。
 */
data class CrashUploadScanSummary(
    val uploaded: Int = 0,
    val skippedDuplicate: Int = 0,
    val failed: Int = 0,
    val notConfigured: Boolean = false,
    val deferred: Int = 0
)

/**
 * 崩溃报告后台上传调度器：
 * - 崩溃当下不上传，由下次启动且网络可用时调用 [scanAndUpload]
 * - 用 sidecar 文件追踪状态（PENDING / UPLOADED / FAILED / SKIPPED_DUPLICATE）
 * - 同一 `crashId` 在 24 小时内不重复上传
 * - 失败按指数退避重试并设上限；[NoopCrashUploader] 返回 `NotConfigured` 时保持 PENDING 不丢文件
 */
class CrashUploadScheduler(
    private val fileManager: LogFileManager,
    private val stateStore: CrashUploadStateStore,
    private val uploaderProvider: () -> CrashUploader,
    private val isNetworkAvailable: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    val baseRetryDelayMs: Long = DEFAULT_BASE_RETRY_DELAY_MS,
    val maxRetryDelayMs: Long = DEFAULT_MAX_RETRY_DELAY_MS,
    val maxRetries: Int = DEFAULT_MAX_RETRIES,
    val dedupWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS
) {

    private val mutex = Mutex()

    suspend fun scanAndUpload(): CrashUploadScanSummary = mutex.withLock {
        if (!isNetworkAvailable()) {
            return@withLock CrashUploadScanSummary()
        }

        val now = clock()
        val crashFiles = fileManager.listCrashJsonFiles(newestFirst = false)
        if (crashFiles.isEmpty()) {
            return@withLock CrashUploadScanSummary()
        }

        // 先收集 24 小时窗口内已上传的 crashId
        val recentlyUploadedIds = mutableSetOf<String>()
        val loadedEntries = mutableListOf<Triple<File, CrashReport, CrashUploadState>>()

        for (file in crashFiles) {
            val report = CrashReport.fromJsonFile(file) ?: continue
            val state = stateStore.readOrCreate(file, report.crashId)
            if (state.status == CrashUploadStatus.UPLOADED &&
                now - state.uploadedAt <= dedupWindowMs
            ) {
                recentlyUploadedIds.add(report.crashId)
            }
            loadedEntries.add(Triple(file, report, state))
        }

        val uploader = uploaderProvider()
        var uploaded = 0
        var skippedDuplicate = 0
        var failed = 0
        var deferred = 0

        for ((file, report, state) in loadedEntries) {
            when (state.status) {
                CrashUploadStatus.UPLOADED,
                CrashUploadStatus.SKIPPED_DUPLICATE -> continue

                CrashUploadStatus.FAILED -> {
                    if (state.retryCount >= maxRetries) {
                        continue
                    }
                    if (now < state.nextRetryAt) {
                        deferred++
                        continue
                    }
                }

                CrashUploadStatus.PENDING -> {
                    if (state.nextRetryAt > 0L && now < state.nextRetryAt) {
                        deferred++
                        continue
                    }
                }
            }

            // 24 小时内相同 crashId 去重
            if (report.crashId in recentlyUploadedIds) {
                stateStore.write(
                    file,
                    state.copy(
                        status = CrashUploadStatus.SKIPPED_DUPLICATE,
                        lastAttemptAt = now,
                        lastError = null
                    )
                )
                skippedDuplicate++
                continue
            }

            val result = try {
                uploader.upload(report)
            } catch (e: Exception) {
                UploadResult.Failure(e.message ?: e.javaClass.simpleName, retryable = true)
            }

            when (result) {
                is UploadResult.Success -> {
                    stateStore.write(
                        file,
                        state.copy(
                            status = CrashUploadStatus.UPLOADED,
                            lastAttemptAt = now,
                            uploadedAt = now,
                            nextRetryAt = 0L,
                            lastError = null
                        )
                    )
                    recentlyUploadedIds.add(report.crashId)
                    uploaded++
                }

                is UploadResult.NotConfigured -> {
                    // 未配置服务端时不改状态、不消耗重试次数、不删文件，直接结束本轮扫描
                    return@withLock CrashUploadScanSummary(
                        uploaded = uploaded,
                        skippedDuplicate = skippedDuplicate,
                        failed = failed,
                        notConfigured = true,
                        deferred = deferred
                    )
                }

                is UploadResult.Failure -> {
                    val nextRetryCount = if (result.retryable) state.retryCount + 1 else maxRetries
                    val delayMs = calculateBackoffDelayMs(nextRetryCount)
                    stateStore.write(
                        file,
                        state.copy(
                            status = CrashUploadStatus.FAILED,
                            retryCount = nextRetryCount,
                            lastAttemptAt = now,
                            nextRetryAt = if (nextRetryCount < maxRetries) now + delayMs else 0L,
                            lastError = result.reason
                        )
                    )
                    failed++
                }
            }
        }

        CrashUploadScanSummary(
            uploaded = uploaded,
            skippedDuplicate = skippedDuplicate,
            failed = failed,
            notConfigured = false,
            deferred = deferred
        )
    }

    /**
     * 在界面手动触发单条崩溃报告上传（绕过退避与 24h 去重限制）。
     */
    suspend fun uploadSingle(crashJsonFile: File): UploadResult = mutex.withLock {
        if (!isNetworkAvailable()) {
            return@withLock UploadResult.Failure("Network unavailable", retryable = true)
        }
        val report = CrashReport.fromJsonFile(crashJsonFile)
            ?: return@withLock UploadResult.Failure("Invalid crash report file", retryable = false)
        val state = stateStore.readOrCreate(crashJsonFile, report.crashId)
        val now = clock()

        val result = try {
            uploaderProvider().upload(report)
        } catch (e: Exception) {
            UploadResult.Failure(e.message ?: e.javaClass.simpleName, retryable = true)
        }

        when (result) {
            is UploadResult.Success -> {
                stateStore.write(
                    crashJsonFile,
                    state.copy(
                        status = CrashUploadStatus.UPLOADED,
                        lastAttemptAt = now,
                        uploadedAt = now,
                        nextRetryAt = 0L,
                        lastError = null
                    )
                )
            }

            is UploadResult.NotConfigured -> {
                // 保持原状态不变
            }

            is UploadResult.Failure -> {
                val nextRetryCount = if (result.retryable) state.retryCount + 1 else maxRetries
                val delayMs = calculateBackoffDelayMs(nextRetryCount)
                stateStore.write(
                    crashJsonFile,
                    state.copy(
                        status = CrashUploadStatus.FAILED,
                        retryCount = nextRetryCount,
                        lastAttemptAt = now,
                        nextRetryAt = if (nextRetryCount < maxRetries) now + delayMs else 0L,
                        lastError = result.reason
                    )
                )
            }
        }
        result
    }

    fun calculateBackoffDelayMs(attemptNumber: Int): Long {
        if (attemptNumber <= 1) return min(baseRetryDelayMs, maxRetryDelayMs)
        val shift = (attemptNumber - 1).coerceAtMost(20)
        val raw = baseRetryDelayMs * (1L shl shift)
        return min(raw, maxRetryDelayMs)
    }

    companion object {
        const val DEFAULT_BASE_RETRY_DELAY_MS = 60_000L // 1 分钟
        const val DEFAULT_MAX_RETRY_DELAY_MS = 60L * 60 * 1000L // 1 小时
        const val DEFAULT_MAX_RETRIES = 5
        const val DEFAULT_DEDUP_WINDOW_MS = 24L * 60 * 60 * 1000L // 24 小时
    }
}
