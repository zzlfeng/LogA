package com.loga

import java.io.File

/**
 * 日志 / 崩溃上传结果。
 */
sealed class UploadResult {
    data object Success : UploadResult()
    data class Failure(val reason: String, val retryable: Boolean = true) : UploadResult()
    data object NotConfigured : UploadResult()
}

/**
 * 普通日志上传接口，由宿主应用实现并注入至 [LogAOptions] 或 [Logger.logUploader]。
 */
interface LogUploader {
    suspend fun upload(files: List<File>): UploadResult
}

/**
 * 默认空实现：服务端未配置时返回 [UploadResult.NotConfigured]。
 */
object NoopLogUploader : LogUploader {
    override suspend fun upload(files: List<File>): UploadResult = UploadResult.NotConfigured
}

/**
 * 崩溃报告上传接口（与 [LogUploader] 独立，便于宿主应用按需分别对接或合并）。
 */
interface CrashUploader {
    suspend fun upload(report: CrashReport): UploadResult
}

/**
 * 默认空实现：服务端未配置时返回 [UploadResult.NotConfigured]，不会消耗重试次数或丢失文件。
 */
object NoopCrashUploader : CrashUploader {
    override suspend fun upload(report: CrashReport): UploadResult = UploadResult.NotConfigured
}
