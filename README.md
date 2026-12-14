# Pylon

> Android 非侵入式全埋点。宿主零业务代码接入，运行时优先，编译期 AOP 兜底。

Pylon 会自动采集四大组件生命周期、Fragment 生命周期、View 点击和 Compose 点击，并统一写入 `event.log`。集成方只需要添加依赖并应用一个 Gradle 插件，**不需要继承任何类，也不需要调用任何埋点 API**。

> **项目状态：开发中（WIP）**
>
> Pylon 目前仍处于开发阶段，API、日志格式、归档命名和插件配置仍可能调整，暂不建议直接用于生产环境。

## 特性

- 自动采集 Activity / Fragment / Service / BroadcastReceiver / ContentProvider 生命周期
- 自动采集 View 点击与 Compose 点击，支持隐藏 id 控件的定位信息
- 日志缓冲、定时落盘、过期清理与归档
- Java / Kotlin 未捕获异常自动采集与归档
- 主线程真实卡顿检测与归档、相对帧预算的 jank 汇总与页面状态上下文
- ANR 实时检测、进程内确认、下次启动对账与原生全线程栈
- 可在调试包中查看 Logcat 镜像输出
- 宿主零业务代码侵入，无基类要求

## 模块

| 模块 | 说明 |
| --- | --- |
| `:pylon` | Android Library，埋点与日志实现 |
| `:pylon-adapter` | 集成模块，封装 Pylon 依赖和 Demo 组件，仅 debug 构建引入 |
| `:app` | Demo 应用，包名 `com.dk.demo` |
| `build-logic` | Gradle 插件，编译期 ASM 插桩 |

## 环境要求

- Android Gradle Plugin `9.5.1`
- Gradle `9.6.0`
- Kotlin `2.2.10`
- compileSdk / targetSdk `37`，minSdk `24`
- Java `11`
- 从源码构建原生栈需要 NDK `27.3.13750724`；使用已发布的 AAR 时不需要

## 快速开始

推荐不要直接在宿主 `app` 模块里引入 Pylon。用一个独立的集成模块（下面以 `:pylon-adapter` 为例）通过远程 Maven 依赖封装 Pylon，再由宿主按构建类型引用：debug 使用 `debugImplementation`，release 不依赖，避免把采集库、原生 `.so`、初始化 Provider 和运行时采集带进正式包。

### 1. 创建集成模块

在宿主工程中新建一个 Android Library 模块 `:pylon-adapter`（名字任意），并在 `settings.gradle.kts` 中引入：

```kotlin
include(":pylon-adapter")
```

在 `pylon-adapter/build.gradle.kts` 中通过远程仓库依赖集成 Pylon（坐标与版本为示例，按实际发布仓库配置；添加 `mavenCentral()` 或对应私有仓库）：

```kotlin
plugins {
    id("com.android.library")
    id("com.dk.pylon") version "0.1.0"
}

android {
    namespace = "com.example.pylon.adapter"
}

dependencies {
    implementation("com.dk.pylon:pylon:0.1.0")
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

本仓库的 `:app` 已按该方案通过 `debugImplementation(project(":pylon-adapter"))` 接入，可直接参考。

## 构建类型

**Pylon 的环境区分通过「集成模块 + `debugImplementation`」完成，而不是在插件内部区分 debug / release。**

- debug 构建依赖 `:pylon-adapter`，Pylon 的 AAR、`libpylon-anr.so`、`ContentProvider` 初始化、运行时采集和日志能力自动生效；
- release 构建不依赖 `:pylon-adapter`，Pylon 及其全部依赖不会进入 APK，没有体积、启动和运行时开销；
- 如果宿主自己的 `Service` / `BroadcastReceiver` / `ContentProvider` 需要 ASM 插桩，`com.dk.pylon` 插件需要应用到包含这些组件的模块。插件当前不按 variant 过滤，会对所应用模块的所有 variant 插桩，因此该模块在需要插桩的构建里仍要保留 Pylon 依赖，或在不插桩的构建里显式关闭：

```kotlin
pylon {
    enabled = false
}
```

如果只使用 Activity / Fragment / View / Compose 的运行时采集，把插件和 Pylon 依赖都放在 `:pylon-adapter` 里即可，release 构建不依赖它。

## 配置与日志

运行时配置目前通过 ContentProvider（authority 为 `<packageName>.pylon.log`）的 `config` 方法完成，日志归档通过 `archive` 方法触发，Logcat 镜像通过 `logcat` 方法开关。配置项与默认值直接查看 `pylon/src/main/java/com/dk/pylon/PylonConfig.kt`。

日志默认输出到 `filesDir/pylon_log/`：

- `live/event.log`：实时埋点日志
- `live/jank.log`：实时卡顿详情与帧汇总
- `je_<时间>/`：未捕获异常归档
- `jank_<时间>/`：主线程卡顿归档
- `anr_<时间>/`：ANR 归档
- `anr_trace/`：ANR 原生全线程栈与系统 trace

日志字段、归档策略和更多实现说明请直接查看 `pylon/` 源码。

## 本地构建

```powershell
.\gradlew.bat :pylon:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

## Roadmap

- 发布 AAR 与 Gradle 插件到 Maven Central / Gradle Plugin Portal
- 公开 `Pylon.configure { }` 配置 API
- 更完整的 Compose 与 Dialog 场景覆盖
- 完善 ANR、Native 崩溃与内存泄漏采集能力
- 可配置事件输出（文件 / 回调 / 上报）

## License

本项目采用 [Apache License 2.0](LICENSE)。

`pylon/src/main/cpp/third_party/libunwindstack` 内置了 AOSP `libunwindstack` 的精简副本，遵循 Apache-2.0，来源与本地改动见该目录下的 `LICENSE` 与 `README.pylon.md`。
