package com.loga

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * SharedPreferences 持久化的详细日志有效期存储。
 */
private class PrefsVerboseOverrideStore(
    private val prefs: SharedPreferences
) : VerboseOverrideStore {
    override fun getVerboseUntilMillis(): Long = prefs.getLong(KEY_VERBOSE_UNTIL, 0L)

    override fun setVerboseUntilMillis(timestampMillis: Long) {
        prefs.edit().putLong(KEY_VERBOSE_UNTIL, timestampMillis).apply()
    }

    companion object {
        private const val KEY_VERBOSE_UNTIL = "verbose_override_until_millis"
    }
}

/**
 * LogA 初始化配置项。Kotlin 可直接使用具名参数构造，Java 可使用 [Builder]。
 */
data class LogAOptions(
    /** 是否处于调试模式；为 null 时自动从宿主 ApplicationInfo.FLAG_DEBUGGABLE 推断。 */
    val isDebug: Boolean? = null,
    /** 默认文件落盘最低等级；为 null 时 Debug=VERBOSE，Release=INFO。 */
    val defaultFileMinLevel: LogLevel? = null,
    /** Logcat 输出最低等级。 */
    val logcatMinLevel: LogLevel = LogLevel.VERBOSE,
    /** 日志根目录；为 null 时使用 `getExternalFilesDir("logs") ?: File(filesDir, "logs")`。 */
    val logsDir: File? = null,
    /** 普通日志文件名静前缀（`<prefix>-yyyyMMdd-N.log`）。 */
    val filePrefix: String = LogFileManager.DEFAULT_FILE_PREFIX,
    /** 单个日志文件大小上限（字节），默认 4MB。 */
    val maxFileSizeBytes: Long = LogFileManager.DEFAULT_MAX_FILE_SIZE_BYTES,
    /** 日志目录（含崩溃文件）总大小上限（字节），默认 100MB。 */
    val maxTotalSizeBytes: Long = LogFileManager.DEFAULT_MAX_TOTAL_SIZE_BYTES,
    /** 日志保留天数，默认 7 天。 */
    val retentionDays: Int = LogFileManager.DEFAULT_RETENTION_DAYS,
    /** 异步内存队列容量，默认 1024。 */
    val queueCapacity: Int = LoggerConfig.DEFAULT_QUEUE_CAPACITY,
    /** 最近脱敏日志环形缓冲条数（用于附加至崩溃报告），默认 200。 */
    val recentLogCapacity: Int = LoggerConfig.DEFAULT_RECENT_LOG_CAPACITY,
    /** 高频 Tag 限流间隔映射（Tag -> 最小输出间隔 ms），WARN/ERROR 不受限。 */
    val highFreqTagIntervalsMs: Map<String, Long> = emptyMap(),
    /** 是否启用 Android Logcat 输出。 */
    val enableLogcat: Boolean = true,
    /** 是否启用本地滚动文件输出。 */
    val enableFileLog: Boolean = true,
    /** 宿主追加的自定义 Sink 列表。 */
    val extraSinks: List<LogSink> = emptyList(),
    /** 是否安装本地 UncaughtExceptionHandler。 */
    val enableCrashHandler: Boolean = true,
    /** 是否在 Android 11+ 启动时采集上次异常退出原因（ANR/Native/LMK）。 */
    val enableProcessExitCollector: Boolean = true,
    /** 宿主包名前缀（用于崩溃定位首个业务帧）；为 null 时默认取 `context.packageName`。 */
    val appPackagePrefix: String? = null,
    /** 宿主版本号名称；为 null 时自动从 PackageManager 读取。 */
    val appVersionName: String? = null,
    /** 宿主版本号整型；为 null 时自动从 PackageManager 读取。 */
    val appVersionCode: Int? = null,
    /** Git 提交短哈希；为 null 时尝试从 versionName 末尾提取。 */
    val gitHash: String? = null,
    /** 自定义设备/产品标识提供器（如机型代号、设备 SN），在崩溃现场同步调用。 */
    val deviceTagProvider: () -> String = { Build.MODEL.orEmpty().ifBlank { "unknown" } },
    /** 自定义附加崩溃上下文提供器（键值会在落盘前自动脱敏）。 */
    val extraCrashMetadataProvider: () -> Map<String, String> = { emptyMap() },
    /** 普通日志上传实现，默认 [NoopLogUploader]。 */
    val logUploader: LogUploader = NoopLogUploader,
    /** 崩溃报告上传实现，默认 [NoopCrashUploader]。 */
    val crashUploader: CrashUploader = NoopCrashUploader,
    /** 自定义网络可达性探测；为 null 时使用内置 ConnectivityManager 检测。 */
    val isNetworkAvailable: ((Context) -> Boolean)? = null,
    /** SharedPreferences 文件名。 */
    val prefsName: String = DEFAULT_PREFS_NAME,
    /** 初始化后是否在后台执行过期/超限日志清理。 */
    val autoCleanupOnInit: Boolean = true,
    /** 初始化后是否在后台扫描并尝试上传历史崩溃报告。 */
    val autoScanCrashUploadOnInit: Boolean = true
) {

    class Builder {
        private var isDebug: Boolean? = null
        private var defaultFileMinLevel: LogLevel? = null
        private var logcatMinLevel: LogLevel = LogLevel.VERBOSE
        private var logsDir: File? = null
        private var filePrefix: String = LogFileManager.DEFAULT_FILE_PREFIX
        private var maxFileSizeBytes: Long = LogFileManager.DEFAULT_MAX_FILE_SIZE_BYTES
        private var maxTotalSizeBytes: Long = LogFileManager.DEFAULT_MAX_TOTAL_SIZE_BYTES
        private var retentionDays: Int = LogFileManager.DEFAULT_RETENTION_DAYS
        private var queueCapacity: Int = LoggerConfig.DEFAULT_QUEUE_CAPACITY
        private var recentLogCapacity: Int = LoggerConfig.DEFAULT_RECENT_LOG_CAPACITY
        private var highFreqTagIntervalsMs: Map<String, Long> = emptyMap()
        private var enableLogcat: Boolean = true
        private var enableFileLog: Boolean = true
        private var extraSinks: List<LogSink> = emptyList()
        private var enableCrashHandler: Boolean = true
        private var enableProcessExitCollector: Boolean = true
        private var appPackagePrefix: String? = null
        private var appVersionName: String? = null
        private var appVersionCode: Int? = null
        private var gitHash: String? = null
        private var deviceTagProvider: () -> String = { Build.MODEL.orEmpty().ifBlank { "unknown" } }
        private var extraCrashMetadataProvider: () -> Map<String, String> = { emptyMap() }
        private var logUploader: LogUploader = NoopLogUploader
        private var crashUploader: CrashUploader = NoopCrashUploader
        private var isNetworkAvailable: ((Context) -> Boolean)? = null
        private var prefsName: String = DEFAULT_PREFS_NAME
        private var autoCleanupOnInit: Boolean = true
        private var autoScanCrashUploadOnInit: Boolean = true

        fun isDebug(debug: Boolean) = apply { this.isDebug = debug }
        fun defaultFileMinLevel(level: LogLevel) = apply { this.defaultFileMinLevel = level }
        fun logcatMinLevel(level: LogLevel) = apply { this.logcatMinLevel = level }
        fun logsDir(dir: File) = apply { this.logsDir = dir }
        fun filePrefix(prefix: String) = apply { this.filePrefix = prefix }
        fun maxFileSizeBytes(bytes: Long) = apply { this.maxFileSizeBytes = bytes }
        fun maxTotalSizeBytes(bytes: Long) = apply { this.maxTotalSizeBytes = bytes }
        fun retentionDays(days: Int) = apply { this.retentionDays = days }
        fun queueCapacity(capacity: Int) = apply { this.queueCapacity = capacity }
        fun recentLogCapacity(capacity: Int) = apply { this.recentLogCapacity = capacity }
        fun highFreqTagIntervalsMs(map: Map<String, Long>) = apply { this.highFreqTagIntervalsMs = map }
        fun enableLogcat(enable: Boolean) = apply { this.enableLogcat = enable }
        fun enableFileLog(enable: Boolean) = apply { this.enableFileLog = enable }
        fun extraSinks(sinks: List<LogSink>) = apply { this.extraSinks = sinks }
        fun enableCrashHandler(enable: Boolean) = apply { this.enableCrashHandler = enable }
        fun enableProcessExitCollector(enable: Boolean) = apply { this.enableProcessExitCollector = enable }
        fun appPackagePrefix(prefix: String) = apply { this.appPackagePrefix = prefix }
        fun appVersionName(versionName: String) = apply { this.appVersionName = versionName }
        fun appVersionCode(versionCode: Int) = apply { this.appVersionCode = versionCode }
        fun gitHash(hash: String) = apply { this.gitHash = hash }
        fun deviceTagProvider(provider: () -> String) = apply { this.deviceTagProvider = provider }
        fun extraCrashMetadataProvider(provider: () -> Map<String, String>) = apply { this.extraCrashMetadataProvider = provider }
        fun logUploader(uploader: LogUploader) = apply { this.logUploader = uploader }
        fun crashUploader(uploader: CrashUploader) = apply { this.crashUploader = uploader }
        fun isNetworkAvailable(checker: (Context) -> Boolean) = apply { this.isNetworkAvailable = checker }
        fun prefsName(name: String) = apply { this.prefsName = name }
        fun autoCleanupOnInit(enable: Boolean) = apply { this.autoCleanupOnInit = enable }
        fun autoScanCrashUploadOnInit(enable: Boolean) = apply { this.autoScanCrashUploadOnInit = enable }

        fun build(): LogAOptions = LogAOptions(
            isDebug = isDebug,
            defaultFileMinLevel = defaultFileMinLevel,
            logcatMinLevel = logcatMinLevel,
            logsDir = logsDir,
            filePrefix = filePrefix,
            maxFileSizeBytes = maxFileSizeBytes,
            maxTotalSizeBytes = maxTotalSizeBytes,
            retentionDays = retentionDays,
            queueCapacity = queueCapacity,
            recentLogCapacity = recentLogCapacity,
            highFreqTagIntervalsMs = highFreqTagIntervalsMs,
            enableLogcat = enableLogcat,
            enableFileLog = enableFileLog,
            extraSinks = extraSinks,
            enableCrashHandler = enableCrashHandler,
            enableProcessExitCollector = enableProcessExitCollector,
            appPackagePrefix = appPackagePrefix,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            gitHash = gitHash,
            deviceTagProvider = deviceTagProvider,
            extraCrashMetadataProvider = extraCrashMetadataProvider,
            logUploader = logUploader,
            crashUploader = crashUploader,
            isNetworkAvailable = isNetworkAvailable,
            prefsName = prefsName,
            autoCleanupOnInit = autoCleanupOnInit,
            autoScanCrashUploadOnInit = autoScanCrashUploadOnInit
        )
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "loga_prefs"
    }
}

/**
 * LogA Android 端一键初始化入口，推荐在宿主应用的 `Application.onCreate()` 中调用。
 */
object LogA {

    private const val TAG = "LogA"
    private const val LOGS_SUBDIR = "logs"

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var crashHandler: CrashHandler? = null

    @JvmStatic
    @JvmOverloads
    fun init(context: Context, options: LogAOptions = LogAOptions()) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(options.prefsName, Context.MODE_PRIVATE)
        val logsDir = options.logsDir ?: resolveDefaultLogsDirectory(appContext)
        val fileManager = LogFileManager(
            logsDir = logsDir,
            maxFileSizeBytes = options.maxFileSizeBytes,
            maxTotalSizeBytes = options.maxTotalSizeBytes,
            retentionDays = options.retentionDays,
            filePrefix = options.filePrefix
        )
        val stateStore = CrashUploadStateStore(fileManager)

        val resolvedDebug = options.isDebug ?: isAppDebuggable(appContext)
        val defaultFileLevel = options.defaultFileMinLevel
            ?: if (resolvedDebug) LogLevel.VERBOSE else LogLevel.INFO

        val config = LoggerConfig(
            defaultFileMinLevel = defaultFileLevel,
            logcatMinLevel = options.logcatMinLevel,
            queueCapacity = options.queueCapacity,
            recentLogCapacity = options.recentLogCapacity,
            highFreqTagIntervalsMs = options.highFreqTagIntervalsMs,
            verboseOverrideStore = PrefsVerboseOverrideStore(prefs)
        )

        val sinks = buildList {
            if (options.enableLogcat) {
                add(LogcatSink(minLevelProvider = { config.logcatMinLevel }))
            }
            if (options.enableFileLog) {
                add(FileSink(fileManager = fileManager, minLevelProvider = { config.effectiveFileMinLevel() }))
            }
            addAll(options.extraSinks)
        }

        val networkChecker: () -> Boolean = {
            try {
                options.isNetworkAvailable?.invoke(appContext) ?: defaultIsNetworkAvailable(appContext)
            } catch (_: Throwable) {
                false
            }
        }

        val scheduler = CrashUploadScheduler(
            fileManager = fileManager,
            stateStore = stateStore,
            uploaderProvider = { Logger.crashUploader },
            isNetworkAvailable = networkChecker
        )

        val packagePrefix = options.appPackagePrefix?.takeIf { it.isNotBlank() }
            ?: appContext.packageName.orEmpty()

        Logger.init(
            config = config,
            fileManager = fileManager,
            sinks = sinks,
            logUploader = options.logUploader,
            crashUploader = options.crashUploader,
            crashUploadScheduler = scheduler,
            appPackagePrefix = packagePrefix
        )

        val versionMeta = resolveAppVersion(appContext, options)
        val environmentProvider = {
            collectEnvironment(appContext, options, versionMeta)
        }

        crashHandler?.uninstall()
        crashHandler = null
        if (options.enableCrashHandler) {
            val handler = CrashHandler(
                fileManager = fileManager,
                stateStore = stateStore,
                environmentProvider = environmentProvider,
                appPackagePrefix = packagePrefix
            )
            handler.install()
            crashHandler = handler
        }

        Logger.i(
            TAG,
            "LogA initialized: dir=${logsDir.absolutePath}, defaultFileLevel=$defaultFileLevel, " +
                "version=${versionMeta.versionName} (${versionMeta.versionCode})"
        )

        backgroundScope.launch {
            if (options.autoCleanupOnInit) {
                try {
                    fileManager.cleanup()
                } catch (e: Exception) {
                    Logger.w(TAG, "Initial log cleanup failed", e)
                }
            }

            if (options.enableProcessExitCollector) {
                try {
                    val collector = ProcessExitReasonCollector(
                        context = appContext,
                        fileManager = fileManager,
                        stateStore = stateStore,
                        prefs = prefs,
                        environmentProvider = environmentProvider,
                        appPackagePrefix = packagePrefix
                    )
                    collector.collectNewExitReasons()
                } catch (e: Exception) {
                    Logger.w(TAG, "ProcessExitReasonCollector failed", e)
                }
            }

            if (options.autoScanCrashUploadOnInit) {
                try {
                    scheduler.scanAndUpload()
                } catch (e: Exception) {
                    Logger.w(TAG, "CrashUploadScheduler scan failed", e)
                }
            }
        }
    }

    /**
     * 供宿主应用在网络恢复或配置完 [Logger.crashUploader] 后手动触发一次后台崩溃报告扫描上传。
     */
    @JvmStatic
    fun triggerCrashUploadScan() {
        val scheduler = Logger.crashUploadScheduler ?: return
        backgroundScope.launch {
            try {
                scheduler.scanAndUpload()
            } catch (e: Exception) {
                Logger.w(TAG, "Triggered crash upload scan failed", e)
            }
        }
    }

    private data class VersionMeta(
        val versionName: String,
        val versionCode: Int,
        val gitHash: String
    )

    private fun resolveAppVersion(context: Context, options: LogAOptions): VersionMeta {
        val pkgInfo = getPackageInfoSafely(context)
        val versionName = options.appVersionName
            ?: pkgInfo?.versionName?.takeIf { it.isNotBlank() }
            ?: "unknown"
        val versionCode = options.appVersionCode ?: pkgInfo?.let { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
        } ?: 0
        val gitHash = options.gitHash ?: CrashReport.extractGitHash(versionName)
        return VersionMeta(versionName, versionCode, gitHash)
    }

    private fun getPackageInfoSafely(context: Context): PackageInfo? {
        return try {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isAppDebuggable(context: Context): Boolean {
        return try {
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveDefaultLogsDirectory(context: Context): File {
        val externalDir = try {
            context.getExternalFilesDir(LOGS_SUBDIR)
        } catch (_: Throwable) {
            null
        }
        return externalDir ?: File(context.filesDir, LOGS_SUBDIR)
    }

    private fun defaultIsNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun collectEnvironment(
        context: Context,
        options: LogAOptions,
        versionMeta: VersionMeta
    ): CrashEnvironment {
        val deviceTag = try {
            options.deviceTagProvider().takeIf { it.isNotBlank() } ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }

        val extras = try {
            options.extraCrashMetadataProvider()
        } catch (_: Throwable) {
            emptyMap()
        }

        val deviceInfo = buildString {
            append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            append(" / Android ").append(Build.VERSION.RELEASE)
            append(" (API ").append(Build.VERSION.SDK_INT).append(')')
            append(" / ABI=").append(Build.SUPPORTED_ABIS.joinToString(","))
        }

        val memoryInfo = buildMemoryInfo(context)

        return CrashEnvironment(
            appVersion = versionMeta.versionName,
            versionCode = versionMeta.versionCode,
            gitHash = versionMeta.gitHash,
            deviceTag = deviceTag,
            deviceInfo = deviceInfo,
            memoryInfo = memoryInfo,
            extras = extras
        )
    }

    private fun buildMemoryInfo(context: Context): String {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        val maxMb = runtime.maxMemory() / (1024 * 1024)
        val sysInfo = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                val availMb = mi.availMem / (1024 * 1024)
                val totalMb = mi.totalMem / (1024 * 1024)
                ", sysAvail=${availMb}MB/${totalMb}MB, lowMem=${mi.lowMemory}"
            } else {
                ""
            }
        } catch (_: Throwable) {
            ""
        }
        return "heap=${usedMb}MB/${maxMb}MB$sysInfo"
    }
}
