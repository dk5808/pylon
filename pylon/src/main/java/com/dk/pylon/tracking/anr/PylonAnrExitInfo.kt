package com.dk.pylon.tracking.anr

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonLog
import java.io.File

/**
 * Next-launch reconciliation through `ApplicationExitInfo` (`confirmed_b`).
 *
 * When the system kills a process because of an ANR it records the reason and
 * (depending on the capture policy) the platform trace. `getHistoricalProcessExitReasons`
 * exposes both to the app on Android 11+, which is the only confirmation that
 * survives "the process was killed while the main thread was stuck".
 *
 * The collector runs once per start on a background thread, writes one
 * `anr.log` line per previously unseen ANR, saves the platform trace under
 * `anr_trace/`, and persists the newest handled timestamp so the same death is
 * not written again on every launch.
 */
internal object PylonAnrExitInfo {

    private const val PREFS_NAME = "pylon_anr"
    private const val KEY_WATERMARK = "exitInfoWatermark"
    private const val MAX_EXIT_INFO = 8
    private const val MAX_TRACE_BYTES = 4L * 1024L * 1024L
    private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L

    /** Runs on a daemon thread and never throws into the caller. */
    fun reconcileAsync(context: Context, root: File?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || root == null) return

        val thread = Thread({ runCatching { reconcile(context, root) } }, "pylon-anr-exitinfo")
        thread.isDaemon = true
        thread.priority = Thread.MIN_PRIORITY
        thread.start()
    }

    private fun reconcile(context: Context, root: File) {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return

        val reasons = runCatching {
            manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_INFO)
        }.getOrNull() ?: return

        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val watermark = preferences.getLong(KEY_WATERMARK, 0L)
        val cutoff = System.currentTimeMillis() -
            PylonConfig.anrRetentionDays * MILLIS_PER_DAY

        var newest = watermark
        var written = 0

        reasons.asSequence()
            .filter { it.reason == ApplicationExitInfo.REASON_ANR }
            .filter { it.timestamp > watermark && it.timestamp >= cutoff }
            .sortedBy { it.timestamp }
            .forEach { info ->
                if (written >= MAX_EXIT_INFO) return@forEach

                val record = PylonAnrRecord(
                    confidence = PylonAnrConfidence.CONFIRMED_B,
                    stallMillis = 0L,
                    tier = tierOf(info.importance),
                    type = PylonAnrMessageParser.inferTypeFromSystemDetail(info.description)
                        ?: PylonAnrType.UNKNOWN,
                    screenOn = false,
                    focusedActivity = null,
                    processName = info.processName ?: context.packageName,
                    messages = emptyList(),
                    sdkInt = Build.VERSION.SDK_INT,
                    wallMillis = info.timestamp,
                    trace = PylonAnrTraceStore.findNativeNear(root, info.timestamp),
                    systemTrace = saveTrace(root, info),
                    exitReason = "anr",
                    exitStatus = info.status,
                    exitDescription = info.description,
                    pssKb = info.pss,
                    rssKb = info.rss,
                    importance = info.importance
                )

                PylonLog.w(PylonAnomaly.ANR.tag, record.toJson(), fileName = PylonAnomaly.ANR.code)
                written++
                newest = maxOf(newest, info.timestamp)
            }

        if (newest > watermark) {
            // Make the reconciled lines visible without waiting for the next
            // flush tick, and remember the newest death that was handled.
            PylonLog.flushAsync(PylonAnomaly.ANR.code)
            preferences.edit().putLong(KEY_WATERMARK, newest).apply()
        }
    }

    /**
     * Copies the platform trace next to the native ones. The stream can be
     * absent when the device is configured not to keep ANR traces, which is
     * normal; the record then only carries the exit metadata.
     */
    private fun saveTrace(root: File, info: ApplicationExitInfo): String? {
        val stream = runCatching { info.traceInputStream }.getOrNull() ?: return null
        val (file, relative) = PylonAnrTraceStore.createExit(root, info.timestamp)
        val written = runCatching {
            file.outputStream().use { output ->
                stream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (total < MAX_TRACE_BYTES) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        val allowed = minOf(read.toLong(), MAX_TRACE_BYTES - total).toInt()
                        output.write(buffer, 0, allowed)
                        total += allowed
                        if (allowed < read) break
                    }
                }
            }
            file.length()
        }.getOrNull()
        if (written == null || written == 0L) {
            file.delete()
            return null
        }
        return relative
    }

    private fun tierOf(importance: Int): PylonAnrTier = when {
        // `getImportance()` returns 0 when the platform did not record it; do
        // not claim a foreground ANR without evidence.
        importance <= 0 -> PylonAnrTier.BACKGROUND
        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE ->
            PylonAnrTier.FOREGROUND

        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE ->
            PylonAnrTier.SERVICE

        else -> PylonAnrTier.BACKGROUND
    }
}
