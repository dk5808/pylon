# Pylon

> Android 非侵入式全埋点。宿主零业务代码接入，运行时优先，编译期 AOP 兜底。

Pylon 会自动采集四大组件生命周期、Fragment 生命周期、View 点击和 Compose 点击，并统一写入 `event.log`。集成方只需要添加依赖并应用一个 Gradle 插件，**不需要继承任何类，也不需要调用任何埋点 API**。

> **项目状态：开发中（WIP）**
>
> Pylon 目前仍处于开发阶段。核心的运行时采集、日志缓冲、Java 异常归档、主线程卡顿检测、ANR 实时检测、进程内确认、下次启动对账与原生全线程栈已经可以运行，但 API、日志格式、归档命名和 Gradle 插件配置仍可能调整。`ne` / `ml` 采集、`confirmed_c`、SIGQUIT 接管、公开配置 API、AAR 与插件发布等尚未完成，暂不建议直接用于生产环境。

## 开发状态

| 模块 | 状态 |
| --- | --- |
| Activity / Fragment / View / Compose 运行时采集 | 已实现 |
| Service / BroadcastReceiver / ContentProvider ASM 插桩 | 已实现 |
| 日志缓冲、1 秒落盘、过期清理、归档 | 已实现 |
| Java/Kotlin 未捕获异常（`je`） | 已实现 |
| 主线程真实卡顿（`jank`） | 已实现 |
| ANR 实时检测（`anr`：watchdog + 归因 + 原生全线程栈） | 已实现 |
| ANR 系统级确认（`confirmed_a` / `confirmed_b`） | 已实现 |
| ANR 系统级确认（`confirmed_c`，ART trace 写入拦截） | 未实现（P4） |
| `maximum` 的 SIGQUIT 接管、`:guard` 子进程 | 未实现（P5） |
| Native 崩溃（`ne`）、内存泄漏（`ml`） | 仅预留命名，尚未采集 |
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
- ANR 实时检测默认最高采集能力，卡死时用 `SIGRTMIN+4` 抓原生全线程栈，开发期尽量还原现场；release 自动降级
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
- NDK `27.3.13750724`（只有 `libpylon-anr.so` 需要；没有 NDK 时 Java 层检测仍可编译，但不会打包原生栈采集）
- Java `11`

## 快速开始

推荐不要直接让宿主 `app` 模块长期 `implementation(project(":pylon"))`。用一个独立的集成模块（下面以 `:pylon-adapter` 为例）封装 Pylon，再由宿主按构建类型引用：debug 使用 `debugImplementation`，release 不依赖，避免把采集库、原生 `.so`、初始化 Provider 和运行时采集带进正式包。

### 1. 创建集成模块

在宿主工程中新建一个 Android Library 模块 `:pylon-adapter`（名字任意），并在 `settings.gradle.kts` 中引入：

```kotlin
include(":pylon-adapter")
```

在 `pylon-adapter/build.gradle.kts` 中集成 Pylon：

```kotlin
plugins {
    id("com.android.library")
    id("com.dk.pylon")
}

android {
    namespace = "com.example.pylon.adapter"
}

dependencies {
    // 当前源码仓库
    implementation(project(":pylon"))
    // 发布到 Maven 后（示例坐标，需先在发布配置里设置好 group/version）：
    // implementation("com.dk.pylon:pylon:0.1.0")
}
```

当前源码仓库的 `settings.gradle.kts` 已经包含 `includeBuild("build-logic")`，因此不需要版本号；发布到 Maven / Gradle Plugin Portal 后，插件改为：

```kotlin
plugins {
    id("com.dk.pylon") version "0.1.0"
}
```

### 2. 宿主按构建类型接入

在宿主 `app/build.gradle.kts` 中只让 debug 构建依赖集成模块：

```kotlin
dependencies {
    debugImplementation(project(":pylon-adapter"))
}
```

需要某个非 debug 构建也开启采集时，改成 `implementation(project(":pylon-adapter"))`，或按 flavor 使用 `"<flavor>Implementation"(project(":pylon-adapter"))`。

### 3. 完成

不需要在 `Application`、`Activity`、`Service` 等类里写任何 Pylon 代码。

## 构建类型

**Pylon 的环境区分通过「集成模块 + debugImplementation」完成，而不是在插件内部区分 debug / release。**

- debug 构建依赖 `:pylon-adapter`，Pylon 的 AAR、`libpylon-anr.so`、`ContentProvider` 初始化、运行时采集和日志能力自动生效；
- release 构建不依赖 `:pylon-adapter`，Pylon 及其全部依赖不会进入 APK，没有体积、启动和运行时开销；
- 如果宿主自己的 `Service` / `BroadcastReceiver` / `ContentProvider` 需要 ASM 插桩，`com.dk.pylon` 插件需要应用到包含这些组件的模块。插件当前不按 variant 过滤，会对所应用模块的所有 variant 插桩，因此该模块在需要插桩的构建里仍要保留 Pylon 依赖，或在不插桩的构建里显式关闭：

```kotlin
pylon {
    enabled = false
}
```

如果只使用 Activity / Fragment / View / Compose 的运行时采集，把插件和 `:pylon` 依赖都放在 `:pylon-adapter` 里即可，release 构建不依赖它。

对于应用了插件的构建，Release 打包仍然安全：

- ASM 插桩发生在 D8/R8 之前；
- R8 会一并处理注入调用，不会把 `PylonInjected` 裁掉；
- `consumer-rules.pro` 保留 Compose 反射入口；
- 已在 release APK 中验证 `Service` / `Receiver` / `Provider` 的注入调用仍然存在。

## 日志

### 目录

```text
filesDir/
└── pylon_log/
    ├── live/
    │   └── event.log
    ├── pending/                 # 缓冲区超限时的临时文件
    │   └── event.log
    ├── anr_trace/               # 原生全线程栈，独立于归档目录
    │   └── anr_<wallMs>_<uptimeMs>.txt
    ├── manual_20261203_165012/
    │   ├── event.log
    │   └── je.log
    ├── je_20261208_204853/
    │   ├── event.log
    │   └── je.log
    ├── jank_20261210_101233/
    │   ├── event.log
    │   └── jank.log
    └── anr_20261211_093001/
        ├── event.log
        └── anr.log
```

- 根目录：`filesDir/pylon_log`
- 实时埋点：`pylon_log/live/event.log`
- 临时溢写：`pylon_log/pending/event.log`
- 手动归档：`pylon_log/<标记>_<yyyyMMdd_HHmmss>/`
- 异常归档：`pylon_log/<code>_<yyyyMMdd_HHmmss>/`，`code` 见下方「异常编码」
- 卡顿归档：`pylon_log/jank_<yyyyMMdd_HHmmss>/`
- 原生栈：`pylon_log/anr_trace/anr_<wallMs>_<uptimeMs>.txt`，由 `anr.log` 的 `trace` 字段以相对路径引用；不随 `anr_*` 归档移动，按 `anrRetentionDays` 和 64MB 总上限单独清理
- 系统栈：`pylon_log/anr_trace/system_<wallMs>_<uptimeMs>.txt`（进程内 `ProcessErrorStateInfo`）或 `system_exit_<时间戳>.txt`（下次启动从 `ApplicationExitInfo` 取回），由 `systemTrace` 字段引用

### 异常编码

异常类型使用稳定的小写短代码。同一个 `code` 同时作为**日志文件名**（`<code>.log`）和**归档目录前缀**（`<code>_<时间>/`），新增异常类型时不需要再设计第二套命名。

| code | 含义 | 日志文件 | 状态 |
| --- | --- | --- | --- |
| `je` | Java/Kotlin 未捕获异常 | `je.log` | 已实现 |
| `ne` | Native 崩溃（SIGSEGV、SIGABRT 等） | `ne.log` | 预留 |
| `anr` | Application Not Responding | `anr.log` | 已实现（P0） |
| `ml` | 内存泄漏 | `ml.log` | 预留 |
| `jank` | 主线程真实卡顿 | `jank.log` | 已实现 |

`ne` / `ml` 目前只确定了名称和归档规则，尚未接入采集实现；它们不会凭空产生日志。后续实现时直接复用 `PylonAnomaly`，避免代码里散落字符串。

实现方式建议：

- `ne`：崩溃时进程可能已经无法安全写文件，计划在**下次启动**通过 `ActivityManager.getHistoricalProcessExitReasons()`（API 30+）读取 `REASON_CRASH_NATIVE` 及 trace，再写入 `ne.log`；
- `anr`：已实现进程内实时检测（见下方「ANR 采集」），原生栈采集与系统级确认分阶段补充；
- `ml`：在 Activity / Fragment `onDestroy` 后对实例做弱引用和 GC 观察，或接入 LeakCanary 的检测结果，确认泄漏后再写 `ml.log`。

### 写入模型

为了适配高并发场景，埋点不会每来一条就写一次磁盘：

1. 日志先进入内存缓冲区；
2. 当前缓冲区超过 `64K` 字符时，整体追加到 `pending/` 下的临时文件，内存占用保持有界；
3. 后台线程每 **1 秒** 触发一次落盘：先把 `pending/` 中的旧数据、再把内存中的新数据追加到 `live/`；
4. 落盘完成后，立即清理 `live/` 中超过日志轨迹时长的记录，写入和清理在同一个 1 秒任务里同步完成。

因此进程被杀时最多丢失约 1 秒的日志；需要立即看到日志时，可以触发一次归档，归档会先强制落盘。

### ANR 采集

ANR 不能假设进程被杀：用户点「等待」后进程继续运行，所以必须在**进程内实时检测**。检测到卡死后，原生层立刻抓一份全线程栈——不 ptrace、不 fork、不暂停进程。

检测模型（`PylonAnrMonitor`）：

1. 看门狗线程每 1 秒向主线程 `post` 一个空 `Runnable`，由主线程执行时写入心跳时间戳；
2. 主线程空闲时会立即执行该 `Runnable`，被长消息占用或阻塞时则不会执行，因此**息屏待机不会被误判为卡死**；
3. `SystemClock.uptimeMillis()` 作为时钟，设备休眠期间不前进，不会产生假事件；
4. `Looper.setMessageLogging` 记录主线程即将分发的消息（环形缓冲 32 条），事件里可以直接看到「卡在哪个消息之后」；
5. 触摸分发、组件生命周期回调也会刷新心跳，覆盖不走消息队列的输入事件。

置信度不是布尔值，第三方 App 无法证明系统真的判定了 ANR，只能给出证据强度。当前产出四档：

| confidence | 来源 | 含义 |
| --- | --- | --- |
| `long_stall` | 看门狗 | 主线程超过 `anrStallThresholdMillis` 没有任何心跳 |
| `suspected` | 看门狗 | 前台卡顿继续达到 `anrSuspectThresholdMillis`，同一事件升级 |
| `confirmed_a` | 进程内 | `getProcessesInErrorState()` 报 `NOT_RESPONDING`，或隐藏的 `notResponding` 标志为真，或 `Signal Catcher` 线程已因系统抓栈产生 CPU 时间 |
| `confirmed_b` | 下次启动 | `getHistoricalProcessExitReasons()` 报 `REASON_ANR`，进程在上次运行中确实被系统因 ANR 杀死 |

`confirmed_a` 每 500ms 最多探测一次，只在达到 `suspected` 阈值后开始。三条证据按可靠性排序：`getProcessesInErrorState()`（API 24+，还能拿到系统自己的 ANR 文案和栈）→ `RunningAppProcessInfo.notResponding` 隐藏字段（被 hidden API 限制时自动停用）→ `/proc/self/task/<tid>/stat` 里 `Signal Catcher` 的 CPU 时间（系统抓栈前会唤醒它）。确认成功后同一 episode 直接以 `confirmed_a` 落一条记录，不再降级。

`confirmed_b` 只在主进程、API 30+ 的启动阶段跑一次：按 `anrRetentionDays` 过滤、用 SharedPreferences 记录已处理的最大时间戳，避免每次启动重复写。`ApplicationExitInfo` 里能拿到的 `reason` / `status` / `description` / PSS / RSS / importance 全部写入记录，设备保留了平台 trace 时保存为 `system_exit_<时间戳>.txt`。

`confirmed_b` 记录会顺带把上次运行期间抓到的原生栈挂回 `trace`：`PylonAnrTraceStore.findNativeNear()` 在 `anr_trace/` 里找时间戳最接近这次死亡的 `anr_*` 文件（容忍 90 秒），所以「进程被杀后再启动」仍能同时看到系统 trace 和卡死当时的全线程栈。

`confirmed_c`（ART trace 写入拦截）仍在 schema 中预留，P4 接入。

采样策略：

- **前台 / 前台 Service / 后台各一套阈值**：后台默认也采（`tier: background`），只是放大到 4 倍；不需要时关掉 `anrIncludeBackground`；
- 同一进程 15 秒内只写一条首次事件，但同一卡顿升级到 `suspected` / `confirmed_a` 时会追加一条；
- 调试器连接时整体跳过，避免断点被当成 ANR；
- 每条事件触发一次归档（最多每分钟一次），`confirmed_a` 不受冷却限制，保证确认证据一定落盘并归档；
- `applicationExitInfo` 对账在启动时最多处理 8 条、4MB trace，且不阻塞主线程。

#### 原生全线程栈

命中卡死后，`pylon-anr-dumper` 线程抓一份 debuggerd 风格的全线程栈：

1. 初始化时用 `sigaction` 注册 `SIGRTMIN+4`。bionic 的 `SIGRTMIN` 是函数调用而不是常量，所以信号号在运行时确定；ART 只占用 `SIGQUIT`，bionic 线程调试用 `SIGRTMIN`，`+4` 留出间隔；
2. dumper 对每个 `tid` 调 `tgkill`，handler 只把 `ucontext` 复制进预分配的槽位，然后 futex 等待。解栈由普通线程完成——`malloc` 不是 async-signal-safe，不能放进 handler；
3. 解栈用内置的精简版 libunwindstack，主线程（`tid == pid`）同样支持；dumper 自己的栈最后用 `RegsGetLocal` 补上；
4. 每个线程的 `state` / `cpu` / `nice` / `prio` / `wchan` 都在发信号**之前**读 `/proc`；线程被 park 后再读会一律显示 `S`，看不出当时是在自旋还是在睡眠；
5. 单次预算 1500ms，实测 25 线程约 26ms；失败也会留下文件，并把原因镜像到 `anr.log`；
6. 普通记录与归档共用 60 秒冷却；`confirmed_a` 追加一份，确保系统确认时的线程现场也落盘。

输出示例（`pylon_log/anr_trace/`）：

```text
----- pylon anr -----
time: 2026-12-12 07:46:46.710
trigger: confidence=long_stall type=unknown tier=foreground stallMs=3192 uptimeMs=146319
pid: 3931  ppid: 440  uid: 10235
cmdline: com.dk.demo
abi: x86_64  sdk: 37  release: 17  type: user  debuggable: 1
kernel: Linux 6.12.81-android16-6-g4f69fc7b210c-ab16167562 x86_64
status: Threads: 25 VmSize: 16902672 kB VmRSS: 199808 kB VmPeak: 18496476 kB
threads: 25

----- thread 3931 (main) state=S cpu=1.030s nice=-10 prio=10 wchan=futex_wait -----
  #00 pc 0000000000059978  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+24)
  #01 pc 0000000000482557  /apex/com.android.art/lib64/libart.so (art::ConditionVariable::TimedWait(...)+151)
  ...
----- thread 3932 (Signal Catcher) state=S cpu=0.000s nice=-20 prio=0 wchan=do_sigtimedwait -----
  ...
----- end: captured=24 failed=0 elapsed=26ms -----
```

`SIGRTMIN+4` 已被宿主或其它 SDK 占用时，Pylon 关闭原生栈能力，在 `anr.log` 写一行 `native trace unavailable | SIGRTMIN+4 is already handled by another component`，Java 层检测不受影响。JIT 生成的代码可能让解栈提前结束，解释器帧和 ABI 帧正常展开。

`anr.log` 每行是一条 JSON，字段稳定：

```json
{"v":1,"confidence":"confirmed_a","type":"input","tier":"foreground","stallMs":5576,"wallMs":1765400000000,"uptimeMs":91234,"screenOn":true,"focused":"com.dk.demo.MainActivity","process":"com.dk.demo","trace":"anr_trace/anr_1765400000000_91234.txt","systemTrace":null,"confirm":"processes_in_error_state","confirmDetail":"ANR Input dispatching timed out (MainActivity is not responding. Waited 5000ms for MotionEvent).","importance":100,"pending":null,"queueSize":0,"queue":[],"exitReason":null,"exitStatus":null,"exitDescription":null,"pss":0,"rss":0,"threads":24,"heapUsed":18874368,"heapMax":268435456,"sdkInt":34,"messages":[">>>>> Dispatching to Handler ...", "..."]}
```

| 字段 | 说明 |
| --- | --- |
| `trace` | 原生全线程栈；`null` 表示这一条没有（冷却中、JNI 库没打包、信号被占用、dump 队列正忙） |
| `systemTrace` | 系统自己抓的栈；`confirmed_a` 来自 `ProcessErrorStateInfo`，`confirmed_b` 来自 `ApplicationExitInfo` |
| `pending` | 主线程正在执行、尚未 `<<<<<` 的消息（Handler / `what` / 已持续毫秒）；输入事件不走消息队列，这里会是 `null` |
| `queue` / `queueSize` | 阻塞消息之后的主线程队列快照，最多 12 条；hidden API 被限制时为空 |
| `confirm` / `confirmDetail` | 进程内确认来源与系统 ANR 文案 |
| `exitReason` / `exitStatus` / `exitDescription` | 下次启动对账时来自 `ApplicationExitInfo` |
| `pss` / `rss` | `ApplicationExitInfo` 记录的内存快照，单位 KB |
| `messages` | 打印机环形缓冲，回答「卡在哪个消息之后」 |

注意：Android 的输入事件从 `MessageQueue.next()` 的文件描述符回调直接分发，不会产生 `>>>>>` 行，所以「点按钮卡住」这类输入 ANR 的 `pending` 为空，`type` 需要靠 `confirmDetail` 反推（`Input dispatching timed out` → `input`）。Handler 消息型卡死（广播、Service、`ActivityThread$H`）仍然能拿到完整的 `pending`。

后续阶段：`confirmed_c`（ART trace 写入拦截）、`maximum` 的 SIGQUIT 接管、`:guard` 子进程；以及 binder / 锁阻塞归因。

### 运行时配置

| 参数 | 单位 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `logTraceDurationSeconds` | 秒 | 300 | 实时日志最长保留时间 |
| `jankThresholdMillis` | 毫秒 | 200 | UI 线程帧耗时或触摸分发延迟超过该值视为卡顿 |
| `anrMode` | 枚举 | `maximum` | ANR 采集能力：`standard` / `enhanced` / `maximum` |
| `anrAllowInRelease` | 布尔 | `false` | 是否允许 `maximum` 在非 debuggable 构建里生效 |
| `anrRetentionDays` | 天 | 7 | `anr_<时间>/` 归档与 `anr_trace/` 原生栈的保留天数，最小 1 天；原生栈另有 64MB 总上限 |
| `anrStallThresholdMillis` | 毫秒 | 3000 | 前台主线程多少毫秒无心跳记为 `long_stall` |
| `anrSuspectThresholdMillis` | 毫秒 | 5000 | 升级为 `suspected` 的阈值，读取时不小于上面的值 |
| `anrMessageLogging` | 布尔 | `true` | 是否记录主线程即将分发的消息；关闭后 `anr.log` 不再带 `messages`，也没有 `pending` |
| `anrIncludeBackground` | 布尔 | `true` | 后台是否也检测卡死（阈值放大 4 倍，`tier: background`） |
| `anrConfirmInProcess` | 布尔 | `true` | 是否做进程内 `confirmed_a` 探测（binder 调用，最多每 500ms 一次） |
| `anrExitInfoEnabled` | 布尔 | `true` | 是否在下次启动用 `ApplicationExitInfo` 对账 `confirmed_b`（API 30+） |

`anrMode` 的三档含义：

| 档位 | 开启的能力 |
| --- | --- |
| `standard` | 看门狗、原生栈自 dump、归因（`long_stall` / `suspected`） |
| `enhanced` | 增加进程内确认（`confirmed_a`）与下次启动对账（`confirmed_b`） |
| `maximum` | 默认档；当前等同 `enhanced`，后续在这里接入 SIGQUIT 接管、ART trace hook（`confirmed_c`）与 `:guard` 子进程 |

Pylon 的定位是**开发期工具**（类似 LeakCanary），不是线上埋点，所以默认就是 `maximum`，目标是把能拿到的信息都拿到。

`maximum` 规划了进程级信号接管与额外进程，因此后续接入时仍会保留构建保护：**非 debuggable 构建自动降级为 `enhanced`**，并在 `anr.log` 里写一行降级原因。确实需要在 release 包里跑，显式打开 `anrAllowInRelease` 即可。

目前通过 ContentProvider 的 `config` 方法配置，参数放在 `extras` 中：

```kotlin
val extras = Bundle().apply {
    putLong("logTraceDurationSeconds", 600)
    putLong("jankThresholdMillis", 300)
    putString("anrMode", "enhanced")
    putLong("anrRetentionDays", 7)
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
- 不覆盖 ANR、native crash 和 `System.exit`；ANR 由 `PylonAnrMonitor` 独立检测（见「ANR 采集」），native crash 预留给 `ne`，主动退出不属于异常；
- 崩溃时进程即将结束，归档是同步文件 I/O；日志量很大时会稍微延长崩溃收尾时间。

Demo 中的 **Trigger uncaught exception** 按钮会在工作线程抛出异常，用于验证该流程；点击后 demo 进程会退出。**Trigger ANR (6s block)** 会占用主线程 6 秒，用于验证 `anr.log` 的 `long_stall` / `suspected` 两档记录，在可见窗口下也可能触发系统真实 ANR。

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
│   ├── src/main/cpp/            # 原生全线程栈采集
│   │   ├── CMakeLists.txt
│   │   ├── anr/
│   │   │   └── pylon_anr.cpp
│   │   └── third_party/
│   │       └── libunwindstack/  # 精简版，Apache-2.0
│   └── src/main/java/com/dk/pylon/
│       ├── PylonAnomaly.kt
│       ├── PylonAnrMode.kt
│       ├── PylonConfig.kt
│       ├── log/
│       │   ├── PylonLog.kt
│       │   ├── PylonLogInitializer.kt
│       │   └── PylonUncaughtExceptionHandler.kt
│       └── tracking/
│           ├── PylonEventTracker.kt
│           ├── PylonInjected.kt
│           ├── PylonJankMonitor.kt
│           └── anr/
│               ├── PylonAnrAttribution.kt
│               ├── PylonAnrEpisode.kt
│               ├── PylonAnrExitInfo.kt
│               ├── PylonAnrMonitor.kt
│               ├── PylonAnrNative.kt
│               ├── PylonAnrQueueSnapshot.kt
│               ├── PylonAnrRecord.kt
│               ├── PylonAnrSystemState.kt
│               └── PylonAnrTraceStore.kt
├── settings.gradle.kts
└── README.md
```

## 已知限制

- 首次 Activity `onCreate` 期间创建的 Fragment，其最初的 `onCreate` 可能采集不到；后续 `onViewCreated` / `onStart` / `onResume` 等不受影响。
- Dialog / PopupWindow 等独立 Window 的触摸不一定经过 Activity 的 `Window.Callback`。
- Compose 点击依赖反射读取 semantics，属于最佳努力方案。
- 日志采用 1 秒批量落盘，进程被系统杀死时最多丢失约 1 秒数据。
- 异常采集目前只实现 Java/Kotlin 未捕获异常（`je`）和 ANR（`anr`：实时检测 + 原生全线程栈 + `confirmed_a` / `confirmed_b`）；`confirmed_c`、SIGQUIT 接管、ART trace hook 尚未接入，native 崩溃（`ne`）、内存泄漏（`ml`）已预留名称和归档规则。
- 输入事件从 Looper 的文件描述符回调分发，不产生 `>>>>>` 打印，所以输入型 ANR 的 `pending` 为空；`type` 靠系统的 `Input dispatching timed out` 文案反推。
- `confirmed_b` 依赖 `getHistoricalProcessExitReasons()`（API 30+）；低版本、系统关闭 exit info 历史、或 ANR 时进程没有被杀时都拿不到，只保留进程内证据。
- `getProcessesInErrorState()` 和 `ApplicationExitInfo.traceInputStream` 在部分构建/设备上返回空栈或直接拒绝，Pylon 不会因此降级已有记录。
- 原生栈由 `libpylon-anr.so` 提供：源码构建需要 NDK（`27.3.13750724`），使用已发布的 AAR 时不需要。JNI 库未打包（例如裁剪了 ABI）时自动降级为纯 Java 证据。
- 原生栈需要 `SIGRTMIN+4`。与占用该信号的其它 SDK 同时运行时，先安装的一方生效；Pylon 会关闭原生栈并记录原因，不会覆盖别人的 handler。
- JIT 生成的代码可能让单帧解栈提前结束（调用链偏短）；解释器帧、`arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` 的 ABI 帧可正常展开。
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

推荐分开：用集成模块封装 Pylon，宿主在 debug 中使用 `debugImplementation(project(":pylon-adapter"))`，release 不依赖，Pylon 不会进入正式包。`com.dk.pylon` 插件本身不按 variant 过滤，应用到哪个模块就会对该模块所有 variant 插桩；只有在需要整体关闭 AOP 时才配置 `pylon { enabled = false }`。

**混淆后还能用吗？**

可以。插桩发生在 R8 之前，`consumer-rules.pro` 保留 Compose 反射入口；release APK 已验证。

**会和运行时采集重复吗？**

不会。两套机制覆盖的组件集合不重叠；`declared` 事件是 manifest 声明名称，单独记录。

**会影响 Crashlytics 等崩溃采集吗？**

不会。Pylon 会保存并调用安装之前的 `Thread.UncaughtExceptionHandler`，相当于在原有链路上加了一层日志归档。如果 Pylon 之后又有 SDK 安装 handler，它也会包住 Pylon。

**ANR 原生栈会和 xCrash / Matrix 冲突吗？**

Pylon 用 `SIGRTMIN+4`，不碰 ART 的 `SIGQUIT`，所以不会和系统 ANR 流程、以及接管 `SIGQUIT` 的采集库冲突。真正冲突的是同样抢 `SIGRTMIN+4` 的库：后安装的一方会发现信号已被占用，关闭自己的原生栈并在 `anr.log` 里记录原因。

**为什么 main 线程的原生栈只有几帧？**

如果阻塞点落在 JIT 生成的代码里，libunwindstack 可能拿不到下一帧的 CFA 信息，解栈会提前结束；解释器帧和 ABI 帧不受影响。此时结合 `anr.log` 的 `messages`（卡在哪个消息之后）和 Java 栈一起看。

**没有安装 NDK 能构建吗？**

引用已发布 AAR 时不需要 NDK。从本仓库源码构建 `:pylon` 时需要 NDK（版本见「环境要求」），因为要编译 `libpylon-anr.so`。

**崩溃日志在哪里？**

在 `filesDir/pylon_log/je_<yyyyMMdd_HHmmss>/`，包含崩溃前的 `event.log` 和记录线程、堆栈的 `je.log`。`je` 是 Java/Kotlin 异常的固定 code；native 崩溃和内存泄漏分别预留为 `ne`、`ml`，ANR 使用 `anr`。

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
- ANR 系统级确认：已完成进程内 `confirmed_a` 与 `ApplicationExitInfo` 对账 `confirmed_b`；待做 `confirmed_c`（ART trace hook）与 `SIGQUIT` 接管
- ANR 归因：已完成 pending Handler 消息与主线程队列快照；待做 binder / 锁归因，以及 `:guard` 子进程

## License

暂未确定。开源发布前建议补充 `LICENSE` 文件（MIT 或 Apache-2.0）。

`pylon/src/main/cpp/third_party/libunwindstack` 内置了 AOSP `libunwindstack` 的精简副本，遵循 Apache-2.0，来源、裁剪范围和本地改动见该目录下的 `LICENSE` 与 `README.pylon.md`。
