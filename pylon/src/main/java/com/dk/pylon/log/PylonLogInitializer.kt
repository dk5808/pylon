package com.dk.pylon.log

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.dk.pylon.PylonAnrMode
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonLog
import com.dk.pylon.tracking.PylonEventTracker
import com.dk.pylon.tracking.anr.PylonAnrMonitor
import com.dk.pylon.tracking.memory.PylonMemoryLeakMonitor

/**
 * Initializes [PylonLog] and the runtime event tracker as early as possible.
 *
 * Android creates content providers before `Application.onCreate`, so logging
 * works without the host app having to call [PylonLog.init] itself and without
 * the host app referencing any Pylon class.
 *
 * The provider is also the only control channel exposed to the host. It accepts
 * the string methods `archive`, `logcat` and `config` through [call], so
 * archiving, Logcat mirroring and runtime thresholds can be controlled without
 * the host importing a Pylon type.
 *
 * Uncaught Java exceptions are captured during initialization as well, through
 * [PylonUncaughtExceptionHandler].
 */
internal class PylonLogInitializer : ContentProvider() {

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        PylonLog.init(appContext)
        PylonLog.setLogcatEnabled(isDebuggable(appContext))
        PylonUncaughtExceptionHandler.install()
        PylonAnrMonitor.install(appContext)
        PylonMemoryLeakMonitor.install(appContext)
        (appContext as? Application)?.let(PylonEventTracker::install)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_ARCHIVE -> {
                val marker = arg?.takeIf { it.isNotBlank() } ?: "manual"
                val folder = PylonLog.flush(marker)
                Bundle().apply {
                    putString(RESULT_PATH, folder?.absolutePath)
                }
            }

            METHOD_LOGCAT -> {
                val enabled = when (arg?.lowercase()) {
                    "false", "off", "0" -> false
                    "true", "on", "1" -> true
                    else -> !PylonLog.isLogcatEnabled()
                }
                PylonLog.setLogcatEnabled(enabled)
                Bundle().apply {
                    putBoolean(RESULT_LOGCAT_ENABLED, enabled)
                }
            }

            METHOD_CONFIG -> {
                arg?.toLongOrNull()?.let { seconds ->
                    PylonConfig.logTraceDurationSeconds = seconds
                }
                extras?.let { values ->
                    if (values.containsKey(RESULT_LOG_TRACE_DURATION_SECONDS)) {
                        PylonConfig.logTraceDurationSeconds =
                            values.getLong(RESULT_LOG_TRACE_DURATION_SECONDS)
                    }
                    if (values.containsKey(RESULT_JANK_THRESHOLD_MILLIS)) {
                        PylonConfig.jankThresholdMillis =
                            values.getLong(RESULT_JANK_THRESHOLD_MILLIS)
                    }
                    if (values.containsKey(RESULT_JANK_FRAME_MULTIPLIER)) {
                        PylonConfig.jankFrameMultiplier =
                            values.getFloat(RESULT_JANK_FRAME_MULTIPLIER)
                    }
                    if (values.containsKey(RESULT_JANK_SUMMARY_INTERVAL_SECONDS)) {
                        PylonConfig.jankSummaryIntervalSeconds =
                            values.getLong(RESULT_JANK_SUMMARY_INTERVAL_SECONDS)
                    }
                    if (values.containsKey(RESULT_ANR_MODE)) {
                        PylonAnrMode.fromWire(values.getString(RESULT_ANR_MODE))
                            ?.let { PylonConfig.anrMode = it }
                    }
                    if (values.containsKey(RESULT_ANR_RETENTION_DAYS)) {
                        PylonConfig.anrRetentionDays =
                            values.getLong(RESULT_ANR_RETENTION_DAYS)
                    }
                    if (values.containsKey(RESULT_ANR_STALL_THRESHOLD_MILLIS)) {
                        PylonConfig.anrStallThresholdMillis =
                            values.getLong(RESULT_ANR_STALL_THRESHOLD_MILLIS)
                    }
                    if (values.containsKey(RESULT_ANR_SUSPECT_THRESHOLD_MILLIS)) {
                        PylonConfig.anrSuspectThresholdMillis =
                            values.getLong(RESULT_ANR_SUSPECT_THRESHOLD_MILLIS)
                    }
                    if (values.containsKey(RESULT_ANR_MESSAGE_LOGGING)) {
                        PylonConfig.anrMessageLoggingEnabled =
                            values.getBoolean(RESULT_ANR_MESSAGE_LOGGING)
                    }
                    if (values.containsKey(RESULT_ANR_ALLOW_IN_RELEASE)) {
                        PylonConfig.anrAllowInRelease =
                            values.getBoolean(RESULT_ANR_ALLOW_IN_RELEASE)
                    }
                    if (values.containsKey(RESULT_ANR_INCLUDE_BACKGROUND)) {
                        PylonConfig.anrIncludeBackground =
                            values.getBoolean(RESULT_ANR_INCLUDE_BACKGROUND)
                    }
                    if (values.containsKey(RESULT_ANR_CONFIRM_IN_PROCESS)) {
                        PylonConfig.anrConfirmInProcess =
                            values.getBoolean(RESULT_ANR_CONFIRM_IN_PROCESS)
                    }
                    if (values.containsKey(RESULT_ANR_EXIT_INFO)) {
                        PylonConfig.anrExitInfoEnabled =
                            values.getBoolean(RESULT_ANR_EXIT_INFO)
                    }
                    if (values.containsKey(RESULT_MEMORY_LEAK_ENABLED)) {
                        PylonConfig.memoryLeakEnabled =
                            values.getBoolean(RESULT_MEMORY_LEAK_ENABLED)
                    }
                    if (values.containsKey(RESULT_MEMORY_LEAK_WATCH_DELAY_MILLIS)) {
                        PylonConfig.memoryLeakWatchDelayMillis =
                            values.getLong(RESULT_MEMORY_LEAK_WATCH_DELAY_MILLIS)
                    }
                    if (values.containsKey(RESULT_MEMORY_LEAK_COOLDOWN_MILLIS)) {
                        PylonConfig.memoryLeakCooldownMillis =
                            values.getLong(RESULT_MEMORY_LEAK_COOLDOWN_MILLIS)
                    }
                }
                Bundle().apply {
                    putLong(
                        RESULT_LOG_TRACE_DURATION_SECONDS,
                        PylonConfig.logTraceDurationSeconds
                    )
                    putLong(
                        RESULT_JANK_THRESHOLD_MILLIS,
                        PylonConfig.jankThresholdMillis
                    )
                    putFloat(
                        RESULT_JANK_FRAME_MULTIPLIER,
                        PylonConfig.jankFrameMultiplier
                    )
                    putLong(
                        RESULT_JANK_SUMMARY_INTERVAL_SECONDS,
                        PylonConfig.jankSummaryIntervalSeconds
                    )
                    putString(RESULT_ANR_MODE, PylonConfig.anrMode.wire)
                    putLong(RESULT_ANR_RETENTION_DAYS, PylonConfig.anrRetentionDays)
                    putLong(
                        RESULT_ANR_STALL_THRESHOLD_MILLIS,
                        PylonConfig.anrStallThresholdMillis
                    )
                    putLong(
                        RESULT_ANR_SUSPECT_THRESHOLD_MILLIS,
                        PylonConfig.anrSuspectThresholdMillis
                    )
                    putBoolean(
                        RESULT_ANR_MESSAGE_LOGGING,
                        PylonConfig.anrMessageLoggingEnabled
                    )
                    putBoolean(
                        RESULT_ANR_ALLOW_IN_RELEASE,
                        PylonConfig.anrAllowInRelease
                    )
                    putBoolean(
                        RESULT_ANR_INCLUDE_BACKGROUND,
                        PylonConfig.anrIncludeBackground
                    )
                    putBoolean(
                        RESULT_ANR_CONFIRM_IN_PROCESS,
                        PylonConfig.anrConfirmInProcess
                    )
                    putBoolean(RESULT_ANR_EXIT_INFO, PylonConfig.anrExitInfoEnabled)
                    putBoolean(RESULT_MEMORY_LEAK_ENABLED, PylonConfig.memoryLeakEnabled)
                    putLong(
                        RESULT_MEMORY_LEAK_WATCH_DELAY_MILLIS,
                        PylonConfig.memoryLeakWatchDelayMillis
                    )
                    putLong(
                        RESULT_MEMORY_LEAK_COOLDOWN_MILLIS,
                        PylonConfig.memoryLeakCooldownMillis
                    )
                }
            }

            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    internal companion object {
        const val METHOD_ARCHIVE: String = "archive"
        const val METHOD_LOGCAT: String = "logcat"
        const val METHOD_CONFIG: String = "config"
        const val RESULT_PATH: String = "path"
        const val RESULT_LOGCAT_ENABLED: String = "enabled"
        const val RESULT_LOG_TRACE_DURATION_SECONDS: String = "logTraceDurationSeconds"
        const val RESULT_JANK_THRESHOLD_MILLIS: String = "jankThresholdMillis"
        const val RESULT_JANK_FRAME_MULTIPLIER: String = "jankFrameMultiplier"
        const val RESULT_JANK_SUMMARY_INTERVAL_SECONDS: String =
            "jankSummaryIntervalSeconds"
        const val RESULT_ANR_MODE: String = "anrMode"
        const val RESULT_ANR_RETENTION_DAYS: String = "anrRetentionDays"
        const val RESULT_ANR_STALL_THRESHOLD_MILLIS: String = "anrStallThresholdMillis"
        const val RESULT_ANR_SUSPECT_THRESHOLD_MILLIS: String = "anrSuspectThresholdMillis"
        const val RESULT_ANR_MESSAGE_LOGGING: String = "anrMessageLogging"
        const val RESULT_ANR_ALLOW_IN_RELEASE: String = "anrAllowInRelease"
        const val RESULT_ANR_INCLUDE_BACKGROUND: String = "anrIncludeBackground"
        const val RESULT_ANR_CONFIRM_IN_PROCESS: String = "anrConfirmInProcess"
        const val RESULT_ANR_EXIT_INFO: String = "anrExitInfoEnabled"
        const val RESULT_MEMORY_LEAK_ENABLED: String = "memoryLeakEnabled"
        const val RESULT_MEMORY_LEAK_WATCH_DELAY_MILLIS: String =
            "memoryLeakWatchDelayMillis"
        const val RESULT_MEMORY_LEAK_COOLDOWN_MILLIS: String =
            "memoryLeakCooldownMillis"
    }

    private fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}
