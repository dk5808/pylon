package com.dk.pylon.log

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.dk.pylon.PylonConfig
import com.dk.pylon.tracking.PylonEventTracker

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
    }

    private fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}
