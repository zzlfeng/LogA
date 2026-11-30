package com.loga

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 崩溃文件上传状态。
 */
enum class CrashUploadStatus {
    PENDING,
    UPLOADED,
    FAILED,
    SKIPPED_DUPLICATE
}

/**
 * 存储在崩溃文件旁的 sidecar 状态文件（`<base>.state.json`），零外部数据库依赖。
 */
data class CrashUploadState(
    val crashId: String,
    val status: CrashUploadStatus = CrashUploadStatus.PENDING,
    val retryCount: Int = 0,
    val lastAttemptAt: Long = 0L,
    val nextRetryAt: Long = 0L,
    val uploadedAt: Long = 0L,
    val lastError: String? = null
)

/**
 * Sidecar 状态文件读写器。
 */
class CrashUploadStateStore(
    private val fileManager: LogFileManager
) {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    fun readOrCreate(crashJsonFile: File, crashId: String): CrashUploadState {
        val stateFile = fileManager.sidecarFileFor(crashJsonFile)
        if (stateFile.exists()) {
            try {
                val parsed = gson.fromJson(
                    stateFile.readText(StandardCharsets.UTF_8),
                    CrashUploadState::class.java
                )
                if (parsed != null) return parsed
            } catch (_: Exception) {
            }
        }
        return CrashUploadState(crashId = crashId, status = CrashUploadStatus.PENDING)
    }

    fun write(crashJsonFile: File, state: CrashUploadState) {
        val stateFile = fileManager.sidecarFileFor(crashJsonFile)
        stateFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmpFile = File(stateFile.parentFile, "${stateFile.name}.tmp")
        tmpFile.writeText(gson.toJson(state), StandardCharsets.UTF_8)
        if (!tmpFile.renameTo(stateFile)) {
            stateFile.writeText(gson.toJson(state), StandardCharsets.UTF_8)
            tmpFile.delete()
        }
    }
}
