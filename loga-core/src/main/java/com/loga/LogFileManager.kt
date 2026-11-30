package com.loga

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 日志与崩溃文件管理器：
 * - 普通日志：`<filePrefix>-yyyyMMdd-N.log`，单文件上限默认 4MB 自动滚动
 * - 崩溃文件：`crash/crash-yyyyMMdd_HHmmss-SSS.{txt,json,state.json}`
 * - 保留策略：默认 7 天、总量上限 100MB；超限时先删最旧普通日志，崩溃文件优先保留
 * - 支持 zip 打包用于导出与上传
 */
class LogFileManager(
    val logsDir: File,
    val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    val maxTotalSizeBytes: Long = DEFAULT_MAX_TOTAL_SIZE_BYTES,
    val retentionDays: Int = DEFAULT_RETENTION_DAYS,
    val filePrefix: String = DEFAULT_FILE_PREFIX,
    private val clock: () -> Long = System::currentTimeMillis
) {

    val crashDir: File = File(logsDir, CRASH_DIR_NAME)

    private val escapedPrefix = Regex.escape(filePrefix.ifBlank { DEFAULT_FILE_PREFIX })
    private val logFileRegex = Regex("""^$escapedPrefix-\d{8}-\d+\.log$""")

    private val dayFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyyMMdd", Locale.US)
    }

    private val lock = Any()
    private val fileGeneration = AtomicLong(0L)
    private val streamResetHooks = CopyOnWriteArrayList<WeakReference<() -> Unit>>()

    /**
     * 文件集合变更代次号：清空或外部删除日志时递增，供 [FileSink] 零 IO 感知并重开新文件。
     */
    val generation: Long
        get() = fileGeneration.get()

    internal fun registerStreamResetHook(hook: () -> Unit) {
        streamResetHooks.add(WeakReference(hook))
    }

    fun notifyFilesChanged() {
        resetAttachedStreams()
        fileGeneration.incrementAndGet()
    }

    private fun resetAttachedStreams() {
        for (ref in streamResetHooks) {
            val fn = ref.get()
            if (fn == null) {
                streamResetHooks.remove(ref)
            } else {
                try {
                    fn.invoke()
                } catch (_: Throwable) {
                }
            }
        }
    }

    init {
        ensureDirectories()
    }

    fun ensureDirectories() {
        if (!logsDir.exists()) {
            logsDir.mkdirs()
        }
        if (!crashDir.exists()) {
            crashDir.mkdirs()
        }
    }

    /**
     * 获取当前应写入的普通日志文件；若跨天或加上 [incomingBytes] 后超过 [maxFileSizeBytes] 则自动滚动新文件。
     */
    fun resolveCurrentLogFile(incomingBytes: Long = 0L, nowMillis: Long = clock()): File {
        synchronized(lock) {
            ensureDirectories()
            val prefix = filePrefix.ifBlank { DEFAULT_FILE_PREFIX }
            val dayStr = dayFormat.get()!!.format(Date(nowMillis))
            val todayFiles = listDayLogFiles(dayStr)
            if (todayFiles.isEmpty()) {
                val created = File(logsDir, "$prefix-$dayStr-1.log")
                cleanupInternal(nowMillis, protectedFile = created)
                return created
            }
            val latest = todayFiles.maxByOrNull { it.first }!!
            val candidate = latest.second
            if (candidate.length() + incomingBytes <= maxFileSizeBytes || candidate.length() == 0L) {
                return candidate
            }
            val nextFile = File(logsDir, "$prefix-$dayStr-${latest.first + 1}.log")
            cleanupInternal(nowMillis, protectedFile = nextFile)
            return nextFile
        }
    }

    /**
     * 执行保留期限（默认 7 天）和总量上限（默认 100MB）清理；崩溃文件优先保留。
     */
    fun cleanup(nowMillis: Long = clock(), protectedFile: File? = null) {
        synchronized(lock) {
            cleanupInternal(nowMillis, protectedFile)
        }
    }

    private fun cleanupInternal(nowMillis: Long, protectedFile: File?) {
        ensureDirectories()
        val cutoffMillis = nowMillis - retentionDays.toLong() * MILLIS_PER_DAY
        val protectedPath = protectedFile?.absolutePath

        // 1. 删除超过保留天数的普通日志
        listRegularLogFilesInternal().forEach { file ->
            if (file.absolutePath != protectedPath && file.lastModified() > 0L && file.lastModified() < cutoffMillis) {
                file.delete()
            }
        }

        // 2. 删除超过保留天数的崩溃文件组
        listCrashGroupsInternal().forEach { group ->
            if (group.latestModified > 0L && group.latestModified < cutoffMillis) {
                group.deleteAll()
            }
        }

        // 3. 总容量控制：先按最旧删除普通日志
        var totalSize = calculateTotalSizeBytesInternal()
        if (totalSize <= maxTotalSizeBytes) return

        val regularFilesOldestFirst = listRegularLogFilesInternal()
            .filter { it.absolutePath != protectedPath }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })

        for (file in regularFilesOldestFirst) {
            if (totalSize <= maxTotalSizeBytes) break
            val size = file.length()
            if (file.delete()) {
                totalSize -= size
            }
        }

        if (totalSize <= maxTotalSizeBytes) return

        // 4. 删完普通日志后仍超限，再按最旧删除崩溃文件组（崩溃优先保留）
        val crashGroupsOldestFirst = listCrashGroupsInternal()
            .sortedWith(compareBy<CrashFileGroup> { it.latestModified }.thenBy { it.baseName })

        for (group in crashGroupsOldestFirst) {
            if (totalSize <= maxTotalSizeBytes) break
            val groupSize = group.totalSizeBytes
            group.deleteAll()
            totalSize -= groupSize
        }
    }

    fun calculateTotalSizeBytes(): Long {
        synchronized(lock) {
            return calculateTotalSizeBytesInternal()
        }
    }

    private fun calculateTotalSizeBytesInternal(): Long {
        var total = 0L
        listRegularLogFilesInternal().forEach { total += it.length() }
        crashDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                total += file.length()
            }
        }
        return total
    }

    /**
     * 列出所有普通日志文件（按最后修改时间倒序）。
     */
    fun listLogFiles(): List<File> {
        synchronized(lock) {
            return listRegularLogFilesInternal()
                .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        }
    }

    /**
     * 列出所有崩溃结构化 JSON 文件（不含 `.state.json`，按修改时间正序或倒序）。
     */
    fun listCrashJsonFiles(newestFirst: Boolean = true): List<File> {
        synchronized(lock) {
            ensureDirectories()
            val files = crashDir.listFiles { file ->
                file.isFile &&
                    file.name.endsWith(".json") &&
                    !file.name.endsWith(STATE_SUFFIX)
            }?.toList() ?: emptyList()

            return if (newestFirst) {
                files.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            } else {
                files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            }
        }
    }

    /**
     * 列出所有人类可读的崩溃 txt 文件（最新在前）。
     */
    fun listCrashTxtFiles(): List<File> {
        synchronized(lock) {
            ensureDirectories()
            return crashDir.listFiles { file ->
                file.isFile && file.name.endsWith(".txt")
            }?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
                ?: emptyList()
        }
    }

    fun sidecarFileFor(crashJsonFile: File): File {
        val baseName = crashJsonFile.name.removeSuffix(".json")
        return File(crashJsonFile.parentFile ?: crashDir, "$baseName$STATE_SUFFIX")
    }

    fun txtFileFor(crashJsonFile: File): File {
        val baseName = crashJsonFile.name.removeSuffix(".json")
        return File(crashJsonFile.parentFile ?: crashDir, "$baseName.txt")
    }

    /**
     * 删除单条崩溃及其配套文件（`.txt` / `.json` / `.state.json`）。
     */
    fun deleteCrashGroup(crashFile: File) {
        synchronized(lock) {
            val baseName = extractCrashBaseName(crashFile.name)
            File(crashDir, "$baseName.txt").delete()
            File(crashDir, "$baseName.json").delete()
            File(crashDir, "$baseName$STATE_SUFFIX").delete()
        }
    }

    /**
     * 清空普通日志（默认不删除崩溃文件，除非 [includeCrashes] 为 true）。
     */
    fun clearLogs(includeCrashes: Boolean = false) {
        // 先在锁外释放 FileSink 句柄，避免与 FileSink.lock -> LogFileManager.lock 产生死锁
        resetAttachedStreams()
        synchronized(lock) {
            listRegularLogFilesInternal().forEach { it.delete() }
            if (includeCrashes) {
                crashDir.listFiles()?.forEach { it.delete() }
            }
            fileGeneration.incrementAndGet()
        }
    }

    /**
     * 将指定文件打包为 zip，用于导出或上传。
     */
    fun zipFiles(files: List<File>, outputZip: File): File {
        outputZip.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val usedNames = mutableSetOf<String>()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputZip))).use { zos ->
            val buffer = ByteArray(8192)
            for (file in files) {
                if (!file.exists() || !file.isFile) continue
                var entryName = file.name
                var suffix = 1
                while (!usedNames.add(entryName)) {
                    entryName = "${suffix}_${file.name}"
                    suffix++
                }
                zos.putNextEntry(ZipEntry(entryName))
                BufferedInputStream(FileInputStream(file)).use { bis ->
                    var len: Int
                    while (bis.read(buffer).also { len = it } > 0) {
                        zos.write(buffer, 0, len)
                    }
                }
                zos.closeEntry()
            }
        }
        return outputZip
    }

    private fun listDayLogFiles(dayStr: String): List<Pair<Int, File>> {
        val regex = Regex("""^$escapedPrefix-$dayStr-(\d+)\.log$""")
        val files = logsDir.listFiles() ?: return emptyList()
        return files.mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            val match = regex.matchEntire(file.name) ?: return@mapNotNull null
            val index = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            index to file
        }
    }

    private fun listRegularLogFilesInternal(): List<File> {
        return logsDir.listFiles { file ->
            file.isFile && logFileRegex.matches(file.name)
        }?.toList() ?: emptyList()
    }

    private fun listCrashGroupsInternal(): List<CrashFileGroup> {
        val files = crashDir.listFiles { it.isFile } ?: return emptyList()
        return files.groupBy { extractCrashBaseName(it.name) }
            .map { (baseName, groupFiles) -> CrashFileGroup(baseName, groupFiles) }
    }

    private fun extractCrashBaseName(fileName: String): String {
        return when {
            fileName.endsWith(STATE_SUFFIX) -> fileName.removeSuffix(STATE_SUFFIX)
            fileName.endsWith(".json") -> fileName.removeSuffix(".json")
            fileName.endsWith(".txt") -> fileName.removeSuffix(".txt")
            else -> fileName
        }
    }

    private class CrashFileGroup(
        val baseName: String,
        val files: List<File>
    ) {
        val latestModified: Long
            get() = files.maxOfOrNull { it.lastModified() } ?: 0L

        val totalSizeBytes: Long
            get() = files.sumOf { it.length() }

        fun deleteAll() {
            files.forEach { it.delete() }
        }
    }

    companion object {
        const val DEFAULT_FILE_PREFIX = "app"
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 4L * 1024 * 1024 // 4MB
        const val DEFAULT_MAX_TOTAL_SIZE_BYTES = 100L * 1024 * 1024 // 100MB
        const val DEFAULT_RETENTION_DAYS = 7
        const val CRASH_DIR_NAME = "crash"
        const val STATE_SUFFIX = ".state.json"

        private const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000
    }
}
