# Pylon

> Android 非侵入式全埋点。宿主零业务代码接入，运行时优先，编译期 AOP 兜底。

Pylon 会自动采集四大组件生命周期、Fragment 生命周期、View 点击和 Compose 点击，并统一写入 `event.log`。集成方只需要添加依赖并应用一个 Gradle 插件，**不需要继承任何类，也不需要调用任何埋点 API**。

> **项目状态：开发中（WIP）**
>
> Pylon 目前仍处于开发阶段。核心的运行时采集、日志缓冲、Java 异常归档和主线程卡顿检测已经可以运行，但 API、日志格式、归档命名和 Gradle 插件配置仍可能调整。`ne` / `anr` / `ml` 采集、公开配置 API、AAR 与插件发布等尚未完成，暂不建议直接用于生产环境。

## 开发状态

| 模块 | 状态 |
| --- | --- |
| Activity / Fragment / View / Compose 运行时采集 | 已实现 |
| Service / BroadcastReceiver / ContentProvider ASM 插桩 | 已实现 |
| 日志缓冲、1 秒落盘、过期清理、归档 | 已实现 |
| Java/Kotlin 未捕获异常（`je`） | 已实现 |
| 主线程真实卡顿（`jank`） | 已实现 |
| Native 崩溃（`ne`）、ANR（`anr`）、内存泄漏（`ml`） | 仅预留命名，尚未采集 |
| 公开配置 API | 未实现，目前通过 ContentProvider `config` 配置 |
| Maven Central / Gradle Plugin Portal 发布 | 未完成 |
| 网络、数据库、方法耗时等 APM 能力 | 未开始 |

## 特性

- 四大组件生命周期与组件名：Activity、Service、BroadcastReceiver、ContentProvider
- Fragment 生命周期，以及点击事件归属到 Fragment
- View 点击采集资源 id / 十六进制 id
- Compose 点击自动采集（基于 semantics 树）
- 埋点日志统一写入 `event.log`
- 内存缓冲 + 1 秒批量落盘，短时间高并发不会逐条写文件
- 缓冲区超限自动溢写到临时文件，避免内存无限增长
- 可选 Logcat 镜像输出（可调试包默认开启）
- 日志轨迹时长可配置（秒，默认 5 分钟），每次落盘同步清理过期日志
- Java 未捕获异常自动采集，并把当前日志归档到独立的 `je_*` 文件夹
- 主线程真实卡顿自动采集（FrameMetrics + 触摸延迟），日志归档到独立的 `jank_*` 文件夹
- 日志可归档到 `pylon_log/<标记>_<时间>/`
- 宿主无业务代码侵入，library 实现类均为 `internal`
- 插件 ID 与库包名一致：`com.dk.pylon`

## 设计原则

1. **能用运行时回调，就不用 AOP**
   - Activity / Fragment / View / Compose 使用系统现成回调或轻量命中检测。
   - AOP 只用于 Android 没有进程级运行时回调的组件，避免不必要的字节码改写和性能开销。
2. **不要求宿主继承任何 library 类**
   - 不使用 `PylonService`、`PylonActivity` 之类的基类。
3. **不向宿主暴露实现类**
   - `PylonConfig`、`PylonLog`、`PylonEventTracker`、`PylonInjected`、`PylonLogInitializer` 全部为 Kotlin `internal`。
4. **自动初始化**
   - 通过 library 自带的 `ContentProvider` 在 `Application.onCreate` 之前完成日志和埋点初始化。

## 采集范围

| 事件 | 采集方式 | 是否改写字节码 |
| --- | --- | --- |
| Activity 生命周期 | `Application.ActivityLifecycleCallbacks` | 否 |
| Fragment 生命周期 | `FragmentManager.FragmentLifecycleCallbacks` | 否 |
| View 点击 | `Window.Callback` + 命中检测 | 否 |
| Compose 点击 | Compose semantics 树 | 否 |
| Service 生命周期 | 编译期 ASM 插桩 | 是 |
| BroadcastReceiver | 编译期 ASM 插桩 | 是 |
| ContentProvider | 编译期 ASM 插桩 | 是 |
| 组件声明名称 | `PackageManager` 扫描 manifest | 否 |

## 工作原理

```text
App 启动
  └─ PylonLogInitializer(ContentProvider)
       ├─ PylonLog.init(filesDir/pylon_log)
       │    └─ 1 秒定时任务：内存/pending -> live，并清理过期日志
       ├─ PylonUncaughtExceptionHandler.install()
       └─ PylonEventTracker.install(Application)
            ├─ ActivityLifecycleCallbacks
            │    └─ FrameMetrics + 触摸延迟 -> 主线程卡顿
            ├─ Window.Callback -> View / Compose 点击
            └─ PackageManager -> 组件声明名称

Activity 创建
  └─ FragmentLifecycleCallbacks -> Fragment 生命周期

构建期
  └─ com.dk.pylon Gradle 插件
       └─ ASM -> Service / BroadcastReceiver / ContentProvider
            └─ PylonInjected.service / receiver / provider
```

## 模块

| 模块 | 说明 |
| --- | --- |
| `:pylon` | Android Library，埋点与日志实现 |
| `:app` | Demo 应用，包名 `com.dk.demo` |
| `build-logic` | Gradle 插件，编译期 ASM 插桩 |

## 环境要求

当前仓库使用的版本：

- AGP `9.5.1`
- Gradle `9.6.0`
- Kotlin `2.2.10`
- compileSdk `37`
- targetSdk `37`
- minSdk `24`
- Java `11`

## 快速开始

### 1. 添加依赖

当前源码仓库：

```kotlin
dependencies {
    implementation(project(":pylon"))
}
```

发布到 Maven 后（示例坐标，需先在发布配置里设置好 group/version）：

```kotlin
dependencies {
    implementation("com.dk.pylon:pylon:0.1.0")
}
```

### 2. 应用插件

当前源码仓库，`settings.gradle.kts` 已经包含 `includeBuild("build-logic")`，因此不需要版本号：

```kotlin
plugins {
    id("com.dk.pylon")
}
```

发布到 Maven / Gradle Plugin Portal 后：

```kotlin
plugins {
    id("com.dk.pylon") version "0.1.0"
}
```

### 3. 完成

不需要在 `Application`、`Activity`、`Service` 等类里写任何 Pylon 代码。

## 构建类型

**不区分 debug / release。** 插件通过 `androidComponents.onVariants` 对所有 variant 默认插桩，正式测试和线上使用 release 包也能完整采集，不依赖 debug 包。

Release 构建同样安全：

- ASM 插桩发生在 D8/R8 之前；
- R8 会一并处理注入调用，不会把 `PylonInjected` 裁掉；
- `consumer-rules.pro` 保留 Compose 反射入口；
- 已在 release APK 中验证 `Service` / `Receiver` / `Provider` 的注入调用仍然存在。

如果需要在某个构建里整体关闭 AOP，可以显式配置：

```kotlin
pylon {
    enabled = false
}
```

运行时采集（Activity / Fragment / View / Compose）由依赖配置决定；正常接入时使用 `implementation` 即可，debug 和 release 都生效。

## 日志

### 目录

```text
filesDir/
└── pylon_log/
    ├── live/
    │   └── event.log
    ├── pending/                 # 缓冲区超限时的临时文件
    │   └── event.log
    ├── manual_20261203_165012/
    │   ├── event.log
    │   └── je.log
    ├── je_20261208_204853/
    │   ├── event.log
    │   └── je.log
    └── jank_20261210_101233/
        ├── event.log
        └── jank.log
```

- 根目录：`filesDir/pylon_log`
- 实时埋点：`pylon_log/live/event.log`
- 临时溢写：`pylon_log/pending/event.log`
- 手动归档：`pylon_log/<标记>_<yyyyMMdd_HHmmss>/`
- 异常归档：`pylon_log/<code>_<yyyyMMdd_HHmmss>/`，`code` 见下方「异常编码」
- 卡顿归档：`pylon_log/jank_<yyyyMMdd_HHmmss>/`

### 异常编码

异常类型使用稳定的小写短代码。同一个 `code` 同时作为**日志文件名**（`<code>.log`）和**归档目录前缀**（`<code>_<时间>/`），新增异常类型时不需要再设计第二套命名。

| code | 含义 | 日志文件 | 状态 |
| --- | --- | --- | --- |
| `je` | Java/Kotlin 未捕获异常 | `je.log` | 已实现 |
| `ne` | Native 崩溃（SIGSEGV、SIGABRT 等） | `ne.log` | 预留 |
| `anr` | Application Not Responding | `anr.log` | 预留 |
| `ml` | 内存泄漏 | `ml.log` | 预留 |
| `jank` | 主线程真实卡顿 | `jank.log` | 已实现 |

`ne` / `anr` / `ml` 目前只确定了名称和归档规则，尚未接入采集实现；它们不会凭空产生日志。后续实现时直接复用 `PylonAnomaly`，避免代码里散落字符串。

实现方式建议：

- `ne` / `anr`：崩溃或 ANR 发生时进程可能已经无法安全写文件，计划在**下次启动**通过 `ActivityManager.getHistoricalProcessExitReasons()`（API 30+）读取 `REASON_CRASH_NATIVE` / `REASON_ANR` 及 trace，再写入 `ne.log` / `anr.log`；
- `ml`：在 Activity / Fragment `onDestroy` 后对实例做弱引用和 GC 观察，或接入 LeakCanary 的检测结果，确认泄漏后再写 `ml.log`。

### 写入模型

为了适配高并发场景，埋点不会每来一条就写一次磁盘：

1. 日志先进入内存缓冲区；
2. 当前缓冲区超过 `64K` 字符时，整体追加到 `pending/` 下的临时文件，内存占用保持有界；
3. 后台线程每 **1 秒** 触发一次落盘：先把 `pending/` 中的旧数据、再把内存中的新数据追加到 `live/`；
4. 落盘完成后，立即清理 `live/` 中超过日志轨迹时长的记录，写入和清理在同一个 1 秒任务里同步完成。

因此进程被杀时最多丢失约 1 秒的日志；需要立即看到日志时，可以触发一次归档，归档会先强制落盘。

### 运行时配置

| 参数 | 单位 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `logTraceDurationSeconds` | 秒 | 300 | 实时日志最长保留时间 |
| `jankThresholdMillis` | 毫秒 | 200 | UI 线程帧耗时或触摸分发延迟超过该值视为卡顿 |

目前通过 ContentProvider 的 `config` 方法配置，参数放在 `extras` 中：

```kotlin
val extras = Bundle().apply {
    putLong("logTraceDurationSeconds", 600)
    putLong("jankThresholdMillis", 300)
}
val result = context.contentResolver.call(
    Uri.parse("content://${context.packageName}.pylon.log"),
    "config",
    null,
    extras
)
val traceSeconds = result?.getLong("logTraceDurationSeconds")
val jankMillis = result?.getLong("jankThresholdMillis")
```

兼容旧写法，`arg` 传秒数仍可单独设置日志轨迹时长：

```kotlin
context.contentResolver.call(uri, "config", "600", null)
```

不传 `arg` 和 `extras` 时返回当前配置。后续公开的配置 API 会直接读写同一组参数，不会引入第二套配置。

### 未捕获异常

`PylonUncaughtExceptionHandler` 在 ContentProvider 初始化时自动安装，宿主不需要调用任何代码：

1. 发生未捕获的 Java/Kotlin 线程异常时，先写入 `je.log`（code 为 `je`），包含线程名、线程 id 和完整堆栈；
2. 随后同步执行归档，把缓冲区中的 `event.log` 和 `je.log` 一起移动到 `pylon_log/je_<时间>/`；
3. 最后调用之前安装的 handler，不会吞掉系统崩溃流程，也能和 Crashlytics 等 SDK 共存。

```text
pylon_log/
└── je_20261208_204853/
    ├── event.log
    └── je.log
```

适用范围：

- 只覆盖 Java/Kotlin 线程的未捕获异常；
- 不覆盖 ANR、native crash 和 `System.exit`；这三类分别预留给 `anr`、`ne`，主动退出不属于异常；
- 崩溃时进程即将结束，归档是同步文件 I/O；日志量很大时会稍微延长崩溃收尾时间。

Demo 中的 **Trigger uncaught exception** 按钮会在工作线程抛出异常，用于验证该流程；点击后 demo 进程会退出。

### 主线程卡顿

卡顿检测不看“两次帧回调之间的间隔”，而是看**这一帧是否真的需要渲染，以及主线程处理它花了多久**。实现基于 `Window.addOnFrameMetricsAvailableListener`（`FrameMetrics`），并补充触摸分发延迟：

- 只统计真正产生了渲染帧的 Window；屏幕静止、没有绘制需求时不会产生 `FrameMetrics`，因此不会被误判为卡顿；
- 从帧耗时中取 UI 线程阶段：`UNKNOWN_DELAY + INPUT_HANDLING + ANIMATION + LAYOUT_MEASURE + DRAW`；只有超过 `jankThresholdMillis`（默认 200ms）才写入 `jank.log`；
- `SYNC_DURATION` 和 GPU 阶段不计入主线程卡顿。它们超时属于“掉帧”，不是主线程被业务代码占住；本库不会把掉帧写成 jank；
- 主线程在屏幕空闲时被阻塞，虽然没有新帧，但用户下一次触摸会排队；在 `dispatchTouchEvent` 中比较 `SystemClock.uptimeMillis()` 与 `MotionEvent.eventTime`，首个触摸延迟超过阈值时也记为真实卡顿；
- 每个 Activity `onResume` 时挂载监听，`onPause` / `onDestroy` 时卸载；多窗口、分屏各自独立统计；
- 帧回调在专用 `pylon-jank` 线程执行，主线程只做监听注册；
- 检测到卡顿后异步归档到 `pylon_log/jank_<时间>/`，归档有 10 秒冷却；冷却期间的卡顿记录仍会写入 `jank.log`。

```text
pylon_log/
└── jank_20261210_101233/
    ├── event.log
    └── jank.log
```

`jank.log` 示例：

```text
2026-12-10 10:12:33.845 [W] [Jank] Frame stall | uiMs=512 | inputMs=0 | animationMs=3 | layoutMs=4 | drawMs=505 | syncMs=8 | totalMs=520 | frameIntervalMs=16 | droppedFrames=31 | systemDrops=0 | refreshRate=60.0 | thresholdMs=200
2026-12-10 10:13:02.110 [W] [Jank] Input stall | delayMs=640 | thresholdMs=200 | activity=com.dk.demo.MainActivity
```

区分方式总结：

| 现象 | 判定 |
| --- | --- |
| 屏幕静止，长时间没有新帧 | 没有绘制需求，不是卡顿 |
| 有帧，但 UI 线程阶段耗时低于阈值，总耗时超出 vsync | 掉帧（GPU / 合成 / 背压），不写 jank |
| 有帧，且 UI 线程阶段耗时达到阈值 | 真正的主线程卡顿，写 jank |
| 主线程阻塞，触摸事件迟迟未分发 | 真正的卡顿，写 jank（Input stall） |

限制：

- 只覆盖主线程，后台线程耗时不会触发；
- `FrameMetrics` 从 API 24 开始可用，minSdk 24 满足；
- 不同设备的刷新率、调试模式和系统负载会影响“掉了多少帧”，但不会改变“UI 线程阶段是否超阈值”的判定；
- 首次绘制帧会被跳过，避免冷启动阶段误报。

Demo 中的 **Trigger jank (500ms)** 按钮会阻塞主线程 500ms，用于验证卡顿检测与归档。

### 格式

```text
2026-12-03 16:50:12.123 [I] [Event] Activity.onCreate: com.dk.demo.MainActivity
2026-12-03 16:50:12.456 [I] [Event] Fragment.onResume: com.dk.demo.HomeFragment
2026-12-03 16:50:13.001 [I] [Event] View.click: com.dk.demo:id/archive_button | class=com.google.android.material.button.MaterialButton | id=0x7f080101 | text=归档 | path=DecorView[0]/…/MaterialButton[2] | bounds=48,1820,984,120 | fragment=com.dk.demo.HomeFragment
2026-12-03 16:50:13.200 [I] [Event] Compose.click: archive_logs | nodeId=42 | text=归档日志 | role=Button | path=root[0]/…/Button[1] | bounds=48,300,984,120 | click=540,360
2026-12-03 16:50:14.000 [I] [Event] Service.onCreate: com.dk.demo.DemoService
2026-12-03 16:50:14.100 [I] [Event] BroadcastReceiver.onReceive: com.dk.demo.DemoReceiver | com.dk.demo.TRACK_EVENT
2026-12-03 16:50:14.200 [I] [Event] ContentProvider.onCreate: com.dk.demo.DemoProvider
```

### Logcat 输出

日志会同时镜像到 Logcat，tag 为 `Pylon`。是否打印由 debug 判断控制：

- 可调试包（`android:debuggable="true"`）：默认打印；
- release 包：默认不打印。

判断依据是宿主 `ApplicationInfo.FLAG_DEBUGGABLE`，不是 library 自身的 `BuildConfig.DEBUG`，所以发布成 AAR 后也能正确反映宿主的 debug/release。

如果正式测试需要用 release 包临时查看，可以通过 provider 字符串方法打开：

```kotlin
context.contentResolver.call(
    Uri.parse("content://${context.packageName}.pylon.log"),
    "logcat",
    "true",
    null
)
```

关闭：

```kotlin
context.contentResolver.call(
    Uri.parse("content://${context.packageName}.pylon.log"),
    "logcat",
    "false",
    null
)
```

文件写入不受 Logcat 开关影响。

### 归档

归档会先强制落盘，再删除超过当前日志轨迹时长的记录，并把剩余日志移动到新的归档目录。

宿主可以通过 ContentProvider 的字符串方法触发归档，不需要引用任何 Pylon 类：

```kotlin
val authority = "${context.packageName}.pylon.log"
val result = context.contentResolver.call(
    Uri.parse("content://$authority"),
    "archive",
    "manual",
    null
)
val archivePath = result?.getString("path")
```

对应 provider：

```xml
<provider
    android:name="com.dk.pylon.log.PylonLogInitializer"
    android:authorities="${applicationId}.pylon.log"
    android:exported="false"
    android:initOrder="1000" />
```

### 日志文件选择

内部日志 API 支持在方法最后传入 `fileName`，默认写入 `default.log`：

```kotlin
PylonLog.i("Network", "request", fileName = "network") // network.log
PylonLog.i("App", "started")                           // default.log
```

埋点事件统一使用 `fileName = "event"`，即 `event.log`。

## Compose 支持

Compose 点击不需要宿主加 `Modifier`。Pylon 会在触摸命中时读取 Compose semantics 树：

- 过滤带 `SemanticsActions.OnClick` 的节点；
- 取命中坐标下面积最小的节点作为点击目标；
- 名称优先取 `TestTag`，其次 `ContentDescription`、`Text`，最后 `nodeId`。

建议给关键控件加稳定的 `testTag`：

```kotlin
Button(
    modifier = Modifier.testTag("archive_logs"),
    onClick = { /* ... */ }
) {
    Text("Archive logs")
}
```

限制：

- 依赖 `AndroidComposeView.getSemanticsOwner()`，已通过 `consumer-rules.pro` 保留该反射入口；
- Compose 内部实现变化时可能需要同步调整；
- Dialog / PopupWindow 等独立 Window 可能不经过 Activity 的 `Window.Callback`。

## 没有 id 时如何定位控件

View 可能没有 `android:id`，Compose 本身就没有 `android:id`。Pylon 不要求宿主补代码，而是按下面的优先级生成尽可能可定位的身份信息：

| 优先级 | View | Compose |
| --- | --- | --- |
| 1. 稳定标识 | `android:id` | `Modifier.testTag` |
| 2. 语义标识 | `contentDescription`、`TextView.text` | `ContentDescription`、`Text` |
| 3. 结构路径 | 从 `DecorView` 开始的 class + 子 View 下标 | 从 semantics 根节点开始的 role/text/testTag + 子节点下标 |
| 4. 几何位置 | `bounds=x,y,w,h` | `bounds=x,y,w,h` + `click=x,y` |
| 5. 兜底 | 类名 | `role`、`nodeId` |

例如没有 id 的按钮会记录成：

```text
View.click: 提交订单 | class=android.widget.Button | text=提交订单 | path=DecorView[0]/…/LinearLayout[0]/Button[2] | bounds=48,1820,984,120
Compose.click: 提交订单 | nodeId=42 | role=Button | path=root[0]/…/Button[1] | bounds=48,300,984,120 | click=540,360
```

这样即使没有 id，也能通过「文案 + 类名 + 路径 + 位置」定位到具体控件。

需要注意：

- `nodeId`、View 的 `path` 只在当前页面结构/本次运行内稳定，不能当作跨版本、跨会话的唯一 ID；
- `EditText` 的输入内容不会写入日志，避免密码、搜索词等敏感信息落盘；
- 要获得真正稳定的标识，仍建议给关键控件设置 `android:id`，Compose 设置 `Modifier.testTag`；
- 动态列表项的路径会随位置变化，优先使用业务 id / testTag，其次再依赖文案和位置。

## AOP 插件细节

插件 ID 与库包名保持一致：`com.dk.pylon`。

插桩目标：

- `android.app.Service` 子类
  - `onCreate`
  - `onStartCommand`
  - `onBind`
  - `onUnbind`
  - `onRebind`
  - `onDestroy`
- `android.content.BroadcastReceiver` 子类
  - `onReceive`
- `android.content.ContentProvider` 子类
  - `onCreate`

注入形式：

```java
invokestatic com/dk/pylon/tracking/PylonInjected->service(Landroid/app/Service;Ljava/lang/String;)V
invokestatic com/dk/pylon/tracking/PylonInjected->receiver(Landroid/content/BroadcastReceiver;Landroid/content/Intent;)V
invokestatic com/dk/pylon/tracking/PylonInjected->provider(Landroid/content/ContentProvider;)V
```

默认使用 `InstrumentationScope.PROJECT`，只处理当前模块的组件类。如果 library 模块里也有需要采集的组件，可以把同一个插件应用到那个模块，或者把插件内的 scope 改为 `InstrumentationScope.ALL`。

**为什么 Activity / Fragment / View / Compose 不用 AOP？**

- Activity / Fragment 的系统回调覆盖面更广，包括第三方库中的组件；
- Kotlin/Java 的 `setOnClickListener {}` 可能走 `invokedynamic`，D8 在 ASM 之后才生成 lambda 类，AOP 插不到；
- Compose 不走 `View.OnClickListener`，只能通过 semantics 采集；
- 运行时方案没有字节码改写成本，符合「运行时优先，AOP 兜底」的原则。

## 构建

Windows：

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :pylon:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

macOS / Linux：

```bash
./gradlew :pylon:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

产物：

```text
pylon/build/outputs/aar/pylon-debug.aar
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release-unsigned.apk
```

## 目录结构

```text
pylon/
├── app/                         # Demo 应用
├── build-logic/                 # Gradle 插件（ASM 插桩）
│   └── src/main/kotlin/com/dk/pylon/gradle/
│       └── PylonInstrumentationPlugin.kt
├── pylon/                       # Android Library
│   ├── consumer-rules.pro
│   └── src/main/java/com/dk/pylon/
│       ├── PylonAnomaly.kt
│       ├── PylonConfig.kt
│       ├── log/
│       │   ├── PylonLog.kt
│       │   ├── PylonLogInitializer.kt
│       │   └── PylonUncaughtExceptionHandler.kt
│       └── tracking/
│           ├── PylonEventTracker.kt
│           ├── PylonInjected.kt
│           └── PylonJankMonitor.kt
├── settings.gradle.kts
└── README.md
```

## 已知限制

- 首次 Activity `onCreate` 期间创建的 Fragment，其最初的 `onCreate` 可能采集不到；后续 `onViewCreated` / `onStart` / `onResume` 等不受影响。
- Dialog / PopupWindow 等独立 Window 的触摸不一定经过 Activity 的 `Window.Callback`。
- Compose 点击依赖反射读取 semantics，属于最佳努力方案。
- 日志采用 1 秒批量落盘，进程被系统杀死时最多丢失约 1 秒数据。
- 异常采集目前只实现 Java/Kotlin 未捕获异常（`je`）；native 崩溃（`ne`）、ANR（`anr`）、内存泄漏（`ml`）已预留名称和归档规则，尚未采集。
- 卡顿采集只覆盖主线程，基于 `FrameMetrics` 的 UI 线程阶段耗时和触摸分发延迟；后台线程耗时、纯 GPU 掉帧不计入 jank。
- 清理过期日志时会重写实时文件；单个日志文件很大时，这次重写会产生一次与保留数据量相当的拷贝。
- 内存缓冲区按字符数计算，阈值为 `64K`；单条超大日志会立即触发溢写。
- 当前只做 UI 与组件生命周期埋点，不包含网络、数据库、方法耗时等 APM 能力。
- 所有实现类为 `internal`，不提供宿主编写日志的公开 API；如需要可单独公开 `PylonLog`。

## FAQ

**必须用 Gradle 插件方式引入吗？**

只有 Service / BroadcastReceiver / ContentProvider 的自动采集需要插件。AAR 本身不能自动 apply 一个 Gradle 插件，而 AGP 的 `AsmClassVisitorFactory` 必须由插件注册。Activity / Fragment / View / Compose 的运行时采集只依赖 AAR。

**插件会拖慢构建吗？**

`isInstrumentable` 会先过滤，只有组件类会进入 ASM visitor；普通业务类不会被改写。

**debug 和 release 要分开配置吗？**

不需要。默认所有 variant（包括 release）都插桩，正式测试直接用 release 包即可。只有在需要整体关闭 AOP 时才配置 `pylon { enabled = false }`。

**混淆后还能用吗？**

可以。插桩发生在 R8 之前，`consumer-rules.pro` 保留 Compose 反射入口；release APK 已验证。

**会和运行时采集重复吗？**

不会。两套机制覆盖的组件集合不重叠；`declared` 事件是 manifest 声明名称，单独记录。

**会影响 Crashlytics 等崩溃采集吗？**

不会。Pylon 会保存并调用安装之前的 `Thread.UncaughtExceptionHandler`，相当于在原有链路上加了一层日志归档。如果 Pylon 之后又有 SDK 安装 handler，它也会包住 Pylon。

**崩溃日志在哪里？**

在 `filesDir/pylon_log/je_<yyyyMMdd_HHmmss>/`，包含崩溃前的 `event.log` 和记录线程、堆栈的 `je.log`。`je` 是 Java/Kotlin 异常的固定 code；native、ANR、内存泄漏分别预留为 `ne`、`anr`、`ml`。

**为什么屏幕静止时没有卡顿日志？**

因为屏幕没有绘制需求时不会产生新帧。Pylon 只统计真实渲染帧的 UI 线程耗时，不会把“空闲时两帧间隔很长”当成卡顿；如果主线程此时被阻塞，用户下一次触摸会出现分发延迟，这时才会记录 `Input stall`。

**掉帧和卡顿有什么区别？**

掉帧是帧没有赶上 vsync，可能由 GPU、合成或渲染线程背压导致；卡顿是主线程处理 UI 工作本身超时。Pylon 只在 UI 线程阶段耗时超过 `jankThresholdMillis` 时写 `jank.log`，纯掉帧不会写成卡顿。

**卡顿归档会阻塞主线程吗？**

不会。`jank.log` 只是写入内存缓冲区，归档通过 `flushAsync` 交给日志后台线程执行。真正的同步归档只用于崩溃这种进程即将结束的场景。

**为什么刚产生的日志在文件里看不到？**

日志先写入内存缓冲区，最多延迟 1 秒落盘。触发一次归档会强制落盘，也可以等待下一个 1 秒 tick。

**日志轨迹时长和归档阈值是同一个吗？**

是。清理、归档都读取 `PylonConfig.logTraceDurationSeconds`，默认 300 秒；修改后下一次落盘立即生效。

## Roadmap

- 发布 AAR 与 Gradle 插件到 Maven Central / Gradle Plugin Portal
- 公开 `Pylon.configure { }` 配置 API（复用现有 `PylonConfig`）
- 可配置事件输出（文件 / 回调 / 上报）
- 更完整的 Compose 与 Dialog 场景覆盖
- 采样、开关、事件过滤等运行时配置

## License

暂未确定。开源发布前建议补充 `LICENSE` 文件（MIT 或 Apache-2.0）。
