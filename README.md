# LogA

轻量、独立、生产可用的 Android 本地结构化日志与崩溃收集库（支持 Kotlin 与 Java 调用，`minSdk 24`）。

---

## 模块结构

| 模块 | Maven 坐标 | 职责说明 |
|---|---|---|
| `:loga-core` | `com.loga:loga-core:1.0.0` | 核心异步日志引擎、滚动文件落盘、敏感信息脱敏、高频 Tag 限流、本地崩溃采集、Android 11+ 历史退出原因采集（ANR/Native/LMK）、崩溃上传调度器（24h 去重 + 指数退避）及流式分页查询仓库 `LogRepository` |
| `:loga-ui` | `com.loga:loga-ui:1.0.0` | 独立可复用的日志与崩溃查看器（`LogViewerActivity`、`LogViewerFragment`、`LogViewModel`），支持多文件切换、等级/Tag/关键词搜索高亮、30 分钟临时详细日志开关、Zip 导出分享与手动上传 |

---

## 核心特性

- **异步有界队列与低开销热路径**：调用线程前置最低等级短路过滤，并将敏感词脱敏、堆栈格式化与日期拼接延后至后台单线程 `loga-writer` 执行；`FileSink` 缓存当前日期与文件流，热路径零目录扫描；默认队列容量 1024，满时丢弃最旧日志，`ERROR` 即时 `flush`，崩溃时同步 `flushBlocking` 落盘。
- **滚动与保留策略**：按天 + 单文件上限（默认 4MB）自动滚动（`<prefix>-yyyyMMdd-N.log`）；默认保留 7 天 / 总容量 100MB，超限时优先保留崩溃文件。
- **敏感信息自动脱敏**：内置密码、验证码、`token`、`Authorization` / `X-Token` 等 JSON / Header / Query 掩码规则，并支持通过 `LogSanitizer.addCustomRule` 扩展自定义规则。
- **高频 Tag 限流**：按 Tag 配置最小输出间隔并汇总被抑制条数，`WARN` / `ERROR` 永不限流。
- **全链路崩溃收集**：
  - `CrashHandler` 同步采集主堆栈、全线程堆栈、最近 200 条脱敏日志及设备/内存/自定义上下文，生成可读 `.txt` + 结构化 `.json` + `.state.json` sidecar。
  - `ProcessExitReasonCollector` 在 Android 11+（API 30+）启动时自动补采 ANR、Native 崩溃、LMK 等退出原因（低于 API 30 自动安全跳过）。
- **零侵入集成**：内置 `consumer-rules.pro` 保护 Gson 模型；`:loga-ui` 使用独立的 `LogAFileProvider`（`${applicationId}.loga.fileprovider`），不与宿主 `FileProvider` 冲突，不强依赖 Material Theme。

---

## 其他 Android 项目导入方式

### 方式一：本地 Maven 仓库（推荐，已发布至 `mavenLocal`）

1. 在本仓库根目录执行发布（本项目已完成首次发布）：
   ```powershell
   .\gradlew.bat publishToMavenLocal
   ```
2. 在宿主项目的 `settings.gradle(.kts)` 中加入 `mavenLocal()`：
   ```kotlin
   dependencyResolutionManagement {
       repositories {
           mavenLocal()
           google()
           mavenCentral()
       }
   }
   ```
3. 在宿主模块 `build.gradle(.kts)` 中引入依赖：
   ```kotlin
   dependencies {
       // 仅核心日志库
       implementation("com.loga:loga-core:1.0.0")

       // 如需内置日志/崩溃查看器页面（已自动传递依赖 loga-core）
       implementation("com.loga:loga-ui:1.0.0")
   }
   ```

### 方式二：Gradle Composite Build（本地联调推荐）

在宿主项目的 `settings.gradle(.kts)` 中加入：
```kotlin
includeBuild("../LogA")
```
然后在模块 `build.gradle(.kts)` 中直接声明：
```kotlin
dependencies {
    implementation("com.loga:loga-core:1.0.0")
    implementation("com.loga:loga-ui:1.0.0") // 可选
}
```

### 方式三：直接引入 Release AAR

运行 `.\gradlew.bat assembleRelease` 后，从以下路径复制 `.aar` 到宿主项目的 `app/libs/` 目录：
- `loga-core/build/outputs/aar/loga-core-release.aar`
- `loga-ui/build/outputs/aar/loga-ui-release.aar`

> 注意：直接引入本地 AAR 时，需在宿主项目手动补齐传递依赖（`kotlinx-coroutines-core`、`kotlinx-coroutines-android`、`gson`；若使用 `loga-ui` 还需 `appcompat`、`core-ktx`、`fragment-ktx`、`lifecycle-*`、`recyclerview`）。

### 方式四：JitPack / 私有 Maven

项目已配置 `maven-publish`（含 `sources.jar`）与 `jitpack.yml`，推送至 Git 仓库后可直接对接 JitPack 或内网 Nexus/Artifactory。

---

## 快速使用

### 1. 初始化（在 `Application.onCreate()` 中调用）

**零配置一键初始化（Kotlin / Java）**：
```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LogA.init(this)
    }
}
```

**完整自定义配置（Kotlin）**：
```kotlin
LogA.init(
    context = this,
    options = LogAOptions(
        isDebug = BuildConfig.DEBUG,
        filePrefix = "myapp",
        maxFileSizeBytes = 4L * 1024 * 1024,
        maxTotalSizeBytes = 100L * 1024 * 1024,
        retentionDays = 7,
        highFreqTagIntervalsMs = mapOf(
            "MqttClient" to 1_000L,
            "SensorPoller" to 2_000L
        ),
        deviceTagProvider = { "MODEL-X1" },
        extraCrashMetadataProvider = { mapOf("env" to "prod") },
        logUploader = myLogUploader,
        crashUploader = myCrashUploader
    )
)
```

**Java Builder 写法**：
```java
LogAOptions options = new LogAOptions.Builder()
        .isDebug(BuildConfig.DEBUG)
        .filePrefix("myapp")
        .retentionDays(7)
        .build();
LogA.init(this, options);
```

### 2. 打印日志（API 签名与 `android.util.Log` 兼容）

```kotlin
import com.loga.Logger

Logger.v("Main", "verbose detail")
Logger.d("Main", "debug message")
Logger.i("Auth", """{"user":"alice","password":"secret"}""") // 自动脱敏为 ***
Logger.w("Sync", "retrying...")
Logger.e("Network", "request failed", exception)

// 临时开启 30 分钟详细日志（Release 下无需重新发包即可采集 V/D 日志）
Logger.enableVerboseTemporarily()
```

### 3. 打开内置日志查看器（需引入 `:loga-ui`）

**方式 A：一键打开独立 Activity**
```kotlin
import com.loga.ui.LogViewerActivity

LogViewerActivity.launch(context, title = "系统日志")
```

**方式 B：将 Fragment 嵌入宿主页面**
```kotlin
import com.loga.ui.LogViewerFragment

supportFragmentManager.beginTransaction()
    .replace(R.id.container, LogViewerFragment.newInstance())
    .commit()
```

### 4. 自定义脱敏与日志查询

```kotlin
// 追加自定义脱敏规则（例如手机号）
val phoneRegex = Regex("""\b1[3-9]\d{9}\b""")
LogSanitizer.addCustomRule { input -> phoneRegex.replace(input, "1**********") }

// 使用 LogRepository 进行流式查询或打包导出
val repository = LogRepository()
val files = repository.listLogFiles()
val zipFile = repository.exportAllRecentToZip()
```

---

## 常用构建命令

```powershell
# 运行全量单元测试
.\gradlew.bat testDebugUnitTest

# 构建 Release AAR
.\gradlew.bat assembleRelease

# 发布到本地 Maven (~/.m2/repository/com/loga)
.\gradlew.bat publishToMavenLocal
```
