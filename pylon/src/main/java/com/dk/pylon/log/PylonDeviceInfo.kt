package com.dk.pylon.log

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * One-shot device, app and runtime snapshot attached as `info.log` to every
 * anomaly archive.
 *
 * The snapshot is collected only when an anomaly is triggered, never on a timer.
 * It is intentionally best-effort: every Android API and `/proc` read is
 * guarded so a missing permission, a restricted ROM or a stub environment never
 * breaks anomaly handling. Large identifiers (IMEI, MAC, serial, ...) are
 * deliberately not collected.
 */
internal object PylonDeviceInfo {

    const val FILE_NAME: String = "info.log"
    const val VERSION: Int = 1

    private const val MAX_PAGE_STACK = 16
    private const val PROC_READ_LIMIT = 8 * 1024
    private const val CPUINFO_READ_LIMIT = 4 * 1024

    @Volatile
    private var appContext: Context? = null

    private val stateLock = Any()

    @Volatile
    private var lastTrimLevel: Int? = null

    @Volatile
    private var lastTrimAtUptimeMillis: Long? = null

    @Volatile
    private var foregroundActivity: String? = null

    @Volatile
    private var foregroundFragment: String? = null

    @Volatile
    private var lastClick: String? = null

    @Volatile
    private var lastClickAtWallMillis: Long? = null

    private val pageStack = ArrayList<String>()
    private var callbacksRegistered = false

    fun install(context: Context) {
        val application = context.applicationContext ?: context
        appContext = application
        if (callbacksRegistered) return
        synchronized(stateLock) {
            if (callbacksRegistered) return
            callbacksRegistered = true
            val app = application as? Application ?: return
            safe {
                app.registerComponentCallbacks(object : ComponentCallbacks2 {
                    override fun onConfigurationChanged(newConfig: Configuration) = Unit
                    override fun onLowMemory() = Unit
                    override fun onTrimMemory(level: Int) {
                        lastTrimLevel = level
                        lastTrimAtUptimeMillis = SystemClock.uptimeMillis()
                    }
                })
            }
        }
    }

    fun onActivityResumed(activityName: String) {
        foregroundActivity = activityName
        synchronized(stateLock) {
            if (pageStack.lastOrNull() != activityName) {
                pageStack.add(activityName)
                while (pageStack.size > MAX_PAGE_STACK) {
                    pageStack.removeAt(0)
                }
            }
        }
    }

    fun onActivityPaused(activityName: String) {
        if (foregroundActivity == activityName) {
            foregroundActivity = null
        }
    }

    fun onActivityDestroyed(activityName: String) {
        if (foregroundActivity == activityName) {
            foregroundActivity = null
        }
        synchronized(stateLock) {
            val index = pageStack.lastIndexOf(activityName)
            if (index >= 0) pageStack.removeAt(index)
        }
    }

    fun onFragmentResumed(fragmentName: String) {
        foregroundFragment = fragmentName
    }

    fun onFragmentPaused(fragmentName: String) {
        if (foregroundFragment == fragmentName) {
            foregroundFragment = null
        }
    }

    fun onFragmentDestroyed(fragmentName: String) {
        if (foregroundFragment == fragmentName) {
            foregroundFragment = null
        }
    }

    fun onClick(label: String) {
        lastClick = label
        lastClickAtWallMillis = System.currentTimeMillis()
    }

    /**
     * Builds the `info.log` content at the anomaly trigger point. Any failure in
     * one section is isolated so the remaining environment details survive.
     */
    fun collectJson(anomaly: PylonAnomaly, reason: String): String =
        try {
            buildJson(anomaly, reason)
        } catch (_: Throwable) {
            fallbackJson(anomaly, reason)
        }

    fun attachment(anomaly: PylonAnomaly, reason: String): Map<String, String> =
        mapOf(FILE_NAME to collectJson(anomaly, reason))

    fun foregroundActivityName(): String? = foregroundActivity

    fun pageStackSnapshot(): List<String> = synchronized(stateLock) { pageStack.toList() }

    fun lastClickLabel(): String? = lastClick

    internal fun resetForTest() {
        appContext = null
        lastTrimLevel = null
        lastTrimAtUptimeMillis = null
        foregroundActivity = null
        foregroundFragment = null
        lastClick = null
        lastClickAtWallMillis = null
        synchronized(stateLock) {
            pageStack.clear()
            callbacksRegistered = false
        }
    }

    private fun buildJson(anomaly: PylonAnomaly, reason: String): String {
        val json = JsonBuilder()
        json.beginObject()
        json.put("v", VERSION)
        json.objectField("meta") { writeMeta(this, anomaly, reason) }
        json.objectField("app") { writeApp(this, appContext) }
        json.objectField("device") { writeDevice(this) }
        json.objectField("cpu") { writeCpu(this) }
        json.objectField("display") { writeDisplay(this, appContext) }
        json.objectField("memory") { writeMemory(this, appContext) }
        json.objectField("gc") { writeGc(this) }
        json.objectField("runtime") { writeRuntime(this, appContext) }
        json.objectField("storage") { writeStorage(this, appContext) }
        json.objectField("pylon") { writePylon(this) }
        json.endObject()
        return json.build()
    }

    private fun fallbackJson(anomaly: PylonAnomaly, reason: String): String =
        "{\"v\":$VERSION," +
            "\"meta\":{\"anomaly\":${quote(anomaly.code)}" +
            ",\"reason\":${quote(reason)}" +
            ",\"collectedAt\":${System.currentTimeMillis()}}}"

    @Suppress("DEPRECATION")
    private fun writeMeta(json: JsonBuilder, anomaly: PylonAnomaly, reason: String) {
        val now = System.currentTimeMillis()
        val thread = Thread.currentThread()
        val mainThread = safe {
            Looper.getMainLooper()?.thread === thread
        } ?: false
        json.put("anomaly", anomaly.code)
        json.put("reason", reason)
        json.put("collectedAt", now)
        json.put("collectedAtText", formatTime(now))
        json.put("uptimeMs", safe { SystemClock.uptimeMillis() })
        json.put("elapsedRealtimeMs", safe { SystemClock.elapsedRealtime() })
        json.put("pid", safe { Process.myPid() })
        json.put("tid", safe { Process.myTid() })
        json.put("uid", safe { Process.myUid() })
        json.put("thread", thread.name)
        json.put("threadId", thread.id)
        json.put("mainThread", mainThread)
        json.put("cpuTimeMs", safe { Process.getElapsedCpuTime() })
        json.put("startUptimeMs", safe { Process.getStartUptimeMillis() })
        json.put("startElapsedRealtimeMs", safe { Process.getStartElapsedRealtime() })
    }

    @Suppress("DEPRECATION")
    private fun writeApp(json: JsonBuilder, context: Context?) {
        val packageName = safe { context?.packageName }
        val packageInfo = safe {
            if (context != null) {
                context.packageManager.getPackageInfo(context.packageName, 0)
            } else {
                null
            }
        }
        val appInfo = safe { context?.applicationInfo } ?: safe { packageInfo?.applicationInfo }
        val longVersionCode = safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo?.longVersionCode
            } else {
                packageInfo?.versionCode?.toLong()
            }
        }
        val processName = safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                null
            }
        } ?: safe { appInfo?.processName }
        val declaredProcessName = safe { appInfo?.processName }
        val activityManager = safe {
            context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }

        json.put("packageName", packageName)
        json.put("versionName", safe { packageInfo?.versionName })
        json.put("versionCode", longVersionCode)
        json.put("longVersionCode", safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo?.longVersionCode
            } else {
                null
            }
        })
        json.put("targetSdkVersion", safe { appInfo?.targetSdkVersion })
        json.put("minSdkVersion", safe { appInfo?.minSdkVersion })
        json.put("debuggable", safe {
            appInfo?.let { (it.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }
        })
        json.put("largeHeap", safe {
            appInfo?.let { (it.flags and ApplicationInfo.FLAG_LARGE_HEAP) != 0 }
        })
        json.put("processName", processName)
        json.put("declaredProcessName", declaredProcessName)
        json.put("mainProcess", safe {
            processName != null && processName == (declaredProcessName ?: packageName)
        })
        json.put("memoryClassMb", safe { activityManager?.memoryClass })
        json.put("largeMemoryClassMb", safe { activityManager?.largeMemoryClass })
        json.put("firstInstallTime", safe { packageInfo?.firstInstallTime })
        json.put("lastUpdateTime", safe { packageInfo?.lastUpdateTime })
        json.put("installerPackageName", safe {
            if (context != null) {
                context.packageManager.getInstallerPackageName(context.packageName)
            } else {
                null
            }
        })
    }

    private fun writeDevice(json: JsonBuilder) {
        json.put("manufacturer", safe { Build.MANUFACTURER })
        json.put("brand", safe { Build.BRAND })
        json.put("model", safe { Build.MODEL })
        json.put("device", safe { Build.DEVICE })
        json.put("product", safe { Build.PRODUCT })
        json.put("board", safe { Build.BOARD })
        json.put("hardware", safe { Build.HARDWARE })
        json.put("fingerprint", safe { Build.FINGERPRINT })
        json.put("bootloader", safe { Build.BOOTLOADER })
        json.put("display", safe { Build.DISPLAY })
        json.put("id", safe { Build.ID })
        json.put("tags", safe { Build.TAGS })
        json.put("type", safe { Build.TYPE })
        json.put("sdkInt", safe { Build.VERSION.SDK_INT })
        json.put("release", safe { Build.VERSION.RELEASE })
        json.put("securityPatch", safe { Build.VERSION.SECURITY_PATCH })
        json.put("codename", safe { Build.VERSION.CODENAME })
        json.put("incremental", safe { Build.VERSION.INCREMENTAL })
        json.put("baseOs", safe { Build.VERSION.BASE_OS })
        json.put("radio", safe { Build.getRadioVersion() })
        json.put("socManufacturer", safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null
        })
        json.put("socModel", safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        })
        json.putArray("abis", safe { Build.SUPPORTED_ABIS?.toList() })
        json.putArray("abis32", safe { Build.SUPPORTED_32_BIT_ABIS?.toList() })
        json.putArray("abis64", safe { Build.SUPPORTED_64_BIT_ABIS?.toList() })
        json.put("is64Bit", safe { Process.is64Bit() })
    }

    private fun writeCpu(json: JsonBuilder) {
        val cores = safe { Runtime.getRuntime().availableProcessors() }
        json.put("cores", cores)
        json.put("cpuInfo", readTextFile("/proc/cpuinfo", CPUINFO_READ_LIMIT))
        json.put("loadAvg", readTextFile("/proc/loadavg", 512))
        json.put("procStat", safe {
            readTextFile("/proc/stat", 1024)?.lineSequence()?.firstOrNull()
        })

        val currentFrequencies = ArrayList<String>()
        val maxFrequencies = ArrayList<String>()
        val governors = ArrayList<String>()
        safe {
            val count = (cores ?: 0).coerceIn(0, 16)
            for (index in 0 until count) {
                val base = "/sys/devices/system/cpu/cpu$index/cpufreq"
                readTextFile("$base/scaling_cur_freq", 64)
                    ?.let { currentFrequencies.add("$index:$it") }
                readTextFile("$base/cpuinfo_max_freq", 64)
                    ?.let { maxFrequencies.add("$index:$it") }
                readTextFile("$base/scaling_governor", 64)
                    ?.let { governors.add("$index:$it") }
            }
        }
        json.putArray("scalingCurFreqKhz", currentFrequencies)
        json.putArray("cpuInfoMaxFreqKhz", maxFrequencies)
        json.putArray("scalingGovernor", governors)
    }

    @Suppress("DEPRECATION")
    private fun writeDisplay(json: JsonBuilder, context: Context?) {
        val display = safe {
            val manager = context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            manager?.getDisplay(Display.DEFAULT_DISPLAY)
        }
        val metrics = safe {
            val result = DisplayMetrics()
            display?.getRealMetrics(result)
            result
        }
        json.put("widthPixels", safe { metrics?.widthPixels })
        json.put("heightPixels", safe { metrics?.heightPixels })
        json.put("densityDpi", safe { metrics?.densityDpi })
        json.put("density", safe { metrics?.density })
        json.put("xdpi", safe { metrics?.xdpi })
        json.put("ydpi", safe { metrics?.ydpi })
        json.put("refreshRate", safe { display?.refreshRate })
        json.put("rotation", safe { display?.rotation })

        val mode = safe { display?.mode }
        json.objectField("mode") {
            put("width", safe { mode?.physicalWidth })
            put("height", safe { mode?.physicalHeight })
            put("refreshRate", safe { mode?.refreshRate })
        }

        val configuration = safe { context?.resources?.configuration }
        json.objectField("configuration") {
            put("screenWidthDp", safe { configuration?.screenWidthDp })
            put("screenHeightDp", safe { configuration?.screenHeightDp })
            put("smallestScreenWidthDp", safe { configuration?.smallestScreenWidthDp })
            put("densityDpi", safe { configuration?.densityDpi })
            put("orientation", safe { configuration?.orientation })
            put("uiMode", safe { configuration?.uiMode })
            put("screenLayout", safe { configuration?.screenLayout })
            put("colorMode", safe { configuration?.colorMode })
            put("fontScale", safe { configuration?.fontScale })
            put("locale", safe { Locale.getDefault().toLanguageTag() })
            put("timeZone", safe { TimeZone.getDefault().id })
        }

        val activityManager = safe {
            context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }
        val configurationInfo = safe { activityManager?.deviceConfigurationInfo }
        json.put("glEsVersion", safe { configurationInfo?.glEsVersion })
        json.put("glEsVersionCode", safe { configurationInfo?.reqGlEsVersion })
    }

    private fun writeMemory(json: JsonBuilder, context: Context?) {
        val runtime = Runtime.getRuntime()
        val total = runtime.totalMemory()
        val free = runtime.freeMemory()
        val max = runtime.maxMemory()
        json.objectField("java") {
            put("totalBytes", total)
            put("freeBytes", free)
            put("maxBytes", max)
            put("usedBytes", total - free)
        }
        json.objectField("native") {
            put("allocatedBytes", safe { Debug.getNativeHeapAllocatedSize() })
            put("sizeBytes", safe { Debug.getNativeHeapSize() })
            put("freeBytes", safe { Debug.getNativeHeapFreeSize() })
        }

        val activityManager = safe {
            context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }
        json.objectField("process") {
            val memoryInfo = safe { processMemoryInfo(activityManager) }
            put("totalPssKb", safe { memoryInfo?.totalPss })
            put("totalPrivateDirtyKb", safe { memoryInfo?.totalPrivateDirty })
            put("totalSharedDirtyKb", safe { memoryInfo?.totalSharedDirty })
            put("totalPrivateCleanKb", safe { memoryInfo?.totalPrivateClean })
            put("totalSharedCleanKb", safe { memoryInfo?.totalSharedClean })
            put("totalSwappablePssKb", safe { memoryInfo?.totalSwappablePss })
            put("dalvikPssKb", safe { memoryInfo?.dalvikPss })
            put("nativePssKb", safe { memoryInfo?.nativePss })
            put("otherPssKb", safe { memoryInfo?.otherPss })
            put("dalvikPrivateDirtyKb", safe { memoryInfo?.dalvikPrivateDirty })
            put("nativePrivateDirtyKb", safe { memoryInfo?.nativePrivateDirty })
            put("otherPrivateDirtyKb", safe { memoryInfo?.otherPrivateDirty })
            put("dalvikSharedDirtyKb", safe { memoryInfo?.dalvikSharedDirty })
            put("nativeSharedDirtyKb", safe { memoryInfo?.nativeSharedDirty })
            put("otherSharedDirtyKb", safe { memoryInfo?.otherSharedDirty })
            put("debugPssKb", safe { Debug.getPss() })
            putStringMap("memoryStats", safe { memoryInfo?.memoryStats })
        }

        json.putStringMap("procStatus", parseKeyValue(readTextFile("/proc/self/status", PROC_READ_LIMIT)))
        json.put("procStatm", readTextFile("/proc/self/statm", 512))
        json.put("procStat", readTextFile("/proc/self/stat", 1024))

        json.objectField("system") {
            val info = safe {
                val memoryInfo = ActivityManager.MemoryInfo()
                activityManager?.getMemoryInfo(memoryInfo)
                memoryInfo
            }
            put("totalMemBytes", safe { info?.totalMem })
            put("availMemBytes", safe { info?.availMem })
            put("thresholdBytes", safe { info?.threshold })
            put("lowMemory", safe { info?.lowMemory })
            put("isLowRamDevice", safe { activityManager?.isLowRamDevice })
        }
        json.putStringMap("memInfo", parseKeyValue(readTextFile("/proc/meminfo", PROC_READ_LIMIT)))
    }

    private fun processMemoryInfo(activityManager: ActivityManager?): Debug.MemoryInfo? {
        val fromManager = safe {
            val pid = Process.myPid()
            val result = activityManager?.getProcessMemoryInfo(intArrayOf(pid))
            if (result != null && result.isNotEmpty()) result[0] else null
        }
        if (fromManager != null) return fromManager

        val fallback = Debug.MemoryInfo()
        val captured = safe {
            Debug.getMemoryInfo(fallback)
            true
        } ?: false
        return if (captured) fallback else null
    }

    private fun writeGc(json: JsonBuilder) {
        val stats = safe { Debug.getRuntimeStats() }
        if (stats == null) {
            json.putStringMap("art", null)
        } else {
            val sorted = LinkedHashMap<String, String>()
            stats.keys.sorted().forEach { key ->
                val value = stats[key]
                if (value != null) sorted[key] = value
            }
            json.putStringMap("art", sorted)
        }
        json.put("debuggerConnected", safe { Debug.isDebuggerConnected() })
        json.put("waitingForDebugger", safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Debug.waitingForDebugger()
            } else {
                false
            }
        })
    }

    private fun writeRuntime(json: JsonBuilder, context: Context?) {
        val processState = safe {
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            state
        }
        json.objectField("process") {
            put("importance", safe { processState?.importance })
            put("lastTrimLevel", safe { processState?.lastTrimLevel })
            put("lru", safe { processState?.lru })
            put("importanceReasonCode", safe { processState?.importanceReasonCode })
            put("importanceReasonPid", safe { processState?.importanceReasonPid })
            put("processName", safe { processState?.processName })
        }

        json.objectField("pylonState") {
            put("lastTrimLevel", lastTrimLevel)
            put("lastTrimAtUptimeMs", lastTrimAtUptimeMillis)
            put("foregroundActivity", foregroundActivity)
            put("foregroundFragment", foregroundFragment)
            val stack = synchronized(stateLock) { pageStack.toList() }
            putArray("pageStack", stack)
            put("lastClick", lastClick)
            put("lastClickAtWallMs", lastClickAtWallMillis)
        }

        val powerManager = safe {
            context?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }
        json.objectField("power") {
            put("screenInteractive", safe { powerManager?.isInteractive })
            put("deviceIdleMode", safe { powerManager?.isDeviceIdleMode })
            put("powerSaveMode", safe { powerManager?.isPowerSaveMode })
            put("thermalStatus", safe {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    powerManager?.currentThermalStatus
                } else {
                    null
                }
            })
        }

        json.objectField("battery") { writeBattery(this, context) }

        val connectivityManager = safe {
            context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }
        json.objectField("network") { writeNetwork(this, connectivityManager) }
    }

    @Suppress("DEPRECATION")
    private fun writeBattery(json: JsonBuilder, context: Context?) {
        val intent = safe {
            context?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        val level = safe { intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) }
        val scale = safe { intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) }
        val percent = if (level != null && scale != null && level >= 0 && scale > 0) {
            level * 100 / scale
        } else {
            null
        }
        json.put("level", level)
        json.put("scale", scale)
        json.put("percent", percent)
        json.put("status", safe { intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) })
        json.put("plugged", safe { intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) })
        json.put("health", safe { intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) })
        json.put("temperatureTenthsC", safe {
            intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeUnless { it == Int.MIN_VALUE }
        })
        json.put("voltageMv", safe { intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) })
        json.put("technology", safe { intent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) })
    }

    private fun writeNetwork(json: JsonBuilder, connectivityManager: ConnectivityManager?) {
        val activeNetwork = safe { connectivityManager?.activeNetwork }
        val capabilities = safe {
            if (activeNetwork != null) {
                connectivityManager?.getNetworkCapabilities(activeNetwork)
            } else {
                null
            }
        }
        json.put("connected", safe { activeNetwork != null })
        json.put("metered", safe { connectivityManager?.isActiveNetworkMetered })
        json.put("validated", safe {
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        })
        json.put("notMeteredCapability", safe {
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        })
        json.put("downstreamKbps", safe { capabilities?.linkDownstreamBandwidthKbps })
        json.put("upstreamKbps", safe { capabilities?.linkUpstreamBandwidthKbps })

        val transports = ArrayList<String>()
        safe {
            if (capabilities != null) {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    transports.add("wifi")
                }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    transports.add("cellular")
                }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    transports.add("ethernet")
                }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    transports.add("vpn")
                }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
                    transports.add("bluetooth")
                }
            }
        }
        json.putArray("transports", transports)
    }

    private fun writeStorage(json: JsonBuilder, context: Context?) {
        val filesDir = safe { context?.filesDir }
        val cacheDir = safe { context?.cacheDir }
        json.objectField("data") { writeStatFs(this, filesDir?.absolutePath) }
        json.objectField("cache") { writeStatFs(this, cacheDir?.absolutePath) }
        json.objectField("appDirs") {
            put("filesDir", safe { filesDir?.absolutePath })
            put("cacheDir", safe { cacheDir?.absolutePath })
            put("filesDirUsableSpace", safe { filesDir?.usableSpace })
        }
    }

    private fun writeStatFs(json: JsonBuilder, path: String?) {
        val stats = safe {
            if (path != null) {
                val stat = StatFs(path)
                Triple(stat.totalBytes, stat.availableBytes, stat.freeBytes)
            } else {
                null
            }
        }
        json.put("path", path)
        json.put("totalBytes", safe { stats?.first })
        json.put("availableBytes", safe { stats?.second })
        json.put("freeBytes", safe { stats?.third })
    }

    private fun writePylon(json: JsonBuilder) {
        json.put("logTraceDurationSeconds", safe { PylonConfig.logTraceDurationSeconds })
        json.put("jankThresholdMillis", safe { PylonConfig.jankThresholdMillis })
        json.put("jankFrameMultiplier", safe { PylonConfig.jankFrameMultiplier })
        json.put("jankSummaryIntervalSeconds", safe { PylonConfig.jankSummaryIntervalSeconds })
        json.put("anrMode", safe { PylonConfig.anrMode.wire })
        json.put("anrAllowInRelease", safe { PylonConfig.anrAllowInRelease })
        json.put("anrRetentionDays", safe { PylonConfig.anrRetentionDays })
        json.put("anrStallThresholdMillis", safe { PylonConfig.anrStallThresholdMillis })
        json.put("anrSuspectThresholdMillis", safe { PylonConfig.anrSuspectThresholdMillis })
        json.put("anrMessageLogging", safe { PylonConfig.anrMessageLoggingEnabled })
        json.put("anrIncludeBackground", safe { PylonConfig.anrIncludeBackground })
        json.put("anrConfirmInProcess", safe { PylonConfig.anrConfirmInProcess })
        json.put("anrExitInfoEnabled", safe { PylonConfig.anrExitInfoEnabled })
        json.put("logcatEnabled", safe { PylonLog.isLogcatEnabled() })
    }

    private fun formatTime(millis: Long): String? = safe {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(millis))
    }

    private fun readTextFile(path: String, maxBytes: Int): String? = safe {
        val file = File(path)
        if (!file.isFile) {
            null
        } else {
            file.inputStream().use { input ->
                val buffer = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buffer, total, maxBytes - total)
                    if (read <= 0) break
                    total += read
                }
                String(buffer, 0, total, Charsets.UTF_8).trim()
            }
        }
    }

    private fun parseKeyValue(text: String?): Map<String, String>? {
        if (text.isNullOrEmpty()) return null
        val result = LinkedHashMap<String, String>()
        text.lineSequence().forEach { line ->
            val index = line.indexOf(':')
            if (index > 0) {
                val key = line.substring(0, index).trim()
                val value = line.substring(index + 1).trim()
                if (key.isNotEmpty()) result[key] = value
            }
        }
        return result
    }

    private fun quote(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        value.forEach { char ->
            when (char) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> if (char < ' ') {
                    builder.append(String.format(Locale.US, "\\u%04x", char.code))
                } else {
                    builder.append(char)
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    private inline fun <T> safe(block: () -> T): T? =
        try {
            block()
        } catch (_: Throwable) {
            null
        }

    private class JsonBuilder {
        private val out = StringBuilder(4096)
        private val first = ArrayList<Boolean>()

        fun beginObject() {
            out.append('{')
            first.add(true)
        }

        fun endObject() {
            first.removeAt(first.lastIndex)
            out.append('}')
        }

        private fun separator() {
            val index = first.lastIndex
            if (first[index]) {
                first[index] = false
            } else {
                out.append(',')
            }
        }

        private fun fieldName(name: String) {
            separator()
            out.append(quote(name)).append(':')
        }

        fun put(name: String, value: String?) {
            fieldName(name)
            if (value == null) out.append("null") else out.append(quote(value))
        }

        fun put(name: String, value: Int?) {
            fieldName(name)
            if (value == null) out.append("null") else out.append(value)
        }

        fun put(name: String, value: Long?) {
            fieldName(name)
            if (value == null) out.append("null") else out.append(value)
        }

        fun put(name: String, value: Boolean?) {
            fieldName(name)
            if (value == null) out.append("null") else out.append(value)
        }

        fun put(name: String, value: Float?) {
            fieldName(name)
            if (value == null || !value.isFinite()) out.append("null") else out.append(value)
        }

        fun putArray(name: String, values: List<String>?) {
            fieldName(name)
            if (values == null) {
                out.append("null")
                return
            }
            out.append('[')
            values.forEachIndexed { index, value ->
                if (index > 0) out.append(',')
                out.append(quote(value))
            }
            out.append(']')
        }

        fun putStringMap(name: String, values: Map<String, String>?) {
            fieldName(name)
            if (values == null) {
                out.append("null")
                return
            }
            out.append('{')
            first.add(true)
            values.forEach { (key, value) -> put(key, value) }
            first.removeAt(first.lastIndex)
            out.append('}')
        }

        fun objectField(name: String, block: JsonBuilder.() -> Unit) {
            fieldName(name)
            out.append('{')
            first.add(true)
            block()
            first.removeAt(first.lastIndex)
            out.append('}')
        }

        fun build(): String = out.toString()
    }
}
