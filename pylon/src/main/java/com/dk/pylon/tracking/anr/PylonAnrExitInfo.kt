package com.dk.pylon.tracking.anr

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonDeviceInfo
import com.dk.pylon.log.PylonLog
import org.json.JSONObject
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
 * not written again on every launch. When the in-process dump from the same
 * freeze is still on disk, its metadata sidecar is merged back into the record
 * so Java-level evidence (`messages`, `pending`, `blocker`, ...) survives too.
 */
internal object PylonAnrExitInfo {

    private const val PREFS_NAME = "pylon_anr"
    private const val KEY_WATERMARK = "exitInfoWatermark"
    private const val QUERY_EXIT_INFO = 32
    private const val MAX_EXIT_RECORDS = 8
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
            manager.getHistoricalProcessExitReasons(context.packageName, 0, QUERY_EXIT_INFO)
        }.getOrNull() ?: return

        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val watermark = preferences.getLong(KEY_WATERMARK, 0L)
        val cutoff = System.currentTimeMillis() -
            PylonConfig.anrRetentionDays * MILLIS_PER_DAY

        var newest = watermark

        // Oldest first: a backlog larger than the per-launch cap is drained
        // over the next launches instead of being skipped by the watermark.
        val selected = reasons.asSequence()
            .filter { it.reason == ApplicationExitInfo.REASON_ANR }
            .filter { it.timestamp > watermark && it.timestamp >= cutoff }
            .sortedBy { it.timestamp }
            .take(MAX_EXIT_RECORDS)
            .toList()

        selected.forEach { info ->
            val trace = PylonAnrTraceStore.findNativeNear(root, info.timestamp)
            var record = PylonAnrRecord(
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
                trace = trace,
                systemTrace = saveTrace(root, info),
                exitReason = "anr",
                exitStatus = info.status,
                exitDescription = info.description,
                pssKb = info.pss,
                rssKb = info.rss,
                importance = info.importance
            )
            if (trace != null) {
                record = applySidecar(root, trace, record)
            }

            PylonLog.w(PylonAnomaly.ANR.tag, record.toJson(), fileName = PylonAnomaly.ANR.code)
            newest = maxOf(newest, info.timestamp)
        }

        if (newest > watermark) {
            // Make the reconciled lines visible without waiting for the next
            // flush tick, and remember the newest death that was handled.
            PylonLog.flushAsync(
                PylonAnomaly.ANR.code,
                PylonDeviceInfo.attachment(
                    PylonAnomaly.ANR,
                    PylonAnrConfidence.CONFIRMED_B.wire
                )
            )
            preferences.edit().putLong(KEY_WATERMARK, newest).apply()
            runCatching { PylonAnrTraceStore.prune(root, PylonConfig.anrRetentionDays) }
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

    /**
     * Enriches a reconciled record with the in-process record written next to
     * the matched native trace. All fields are best effort; a missing or
     * unreadable sidecar leaves the exit-info-only record untouched.
     */
    private fun applySidecar(
        root: File,
        tracePath: String,
        record: PylonAnrRecord
    ): PylonAnrRecord {
        val sidecar = PylonAnrTraceStore.sidecarFile(root, tracePath)
        if (!sidecar.isFile) return record
        val json = runCatching { JSONObject(sidecar.readText()) }.getOrNull() ?: return record

        return record.copy(
            tier = PylonAnrTier.entries.firstOrNull { it.wire == json.stringOrNull("tier") }
                ?: record.tier,
            type = PylonAnrType.entries.firstOrNull { it.wire == json.stringOrNull("type") }
                ?: record.type,
            stallMillis = json.longOrNull("stallMs") ?: record.stallMillis,
            screenOn = if (json.has("screenOn")) {
                json.optBoolean("screenOn", record.screenOn)
            } else {
                record.screenOn
            },
            focusedActivity = json.stringOrNull("focused") ?: record.focusedActivity,
            messages = json.stringList("messages") ?: record.messages,
            pending = json.pendingOrNull() ?: record.pending,
            queue = json.stringList("queue") ?: record.queue,
            queueSize = json.intOrNull("queueSize") ?: record.queueSize,
            importance = json.intOrNull("importance") ?: record.importance,
            blocker = PylonAnrBlocker.fromWire(json.stringOrNull("blocker")) ?: record.blocker,
            mainState = json.stringOrNull("mainState") ?: record.mainState,
            mainWchan = json.stringOrNull("mainWchan") ?: record.mainWchan,
            mainCpuMs = json.longOrNull("mainCpuMs") ?: record.mainCpuMs,
            processCpuMs = json.longOrNull("processCpuMs") ?: record.processCpuMs,
            threadCount = json.intOrNull("threads") ?: record.threadCount,
            heapUsedBytes = json.longOrNull("heapUsed") ?: record.heapUsedBytes,
            heapMaxBytes = json.longOrNull("heapMax") ?: record.heapMaxBytes,
            uptimeMillis = json.longOrNull("uptimeMs") ?: record.uptimeMillis
        )
    }

    private fun JSONObject.stringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private fun JSONObject.longOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else runCatching { optLong(key) }.getOrNull()

    private fun JSONObject.intOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else runCatching { optInt(key) }.getOrNull()

    private fun JSONObject.stringList(key: String): List<String>? {
        if (!has(key) || isNull(key)) return null
        val array = optJSONArray(key) ?: return null
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            result.add(array.optString(index))
        }
        return result
    }

    private fun JSONObject.pendingOrNull(): PylonAnrPending? {
        val obj = optJSONObject("pending") ?: return null
        val message = obj.stringOrNull("message") ?: return null
        return PylonAnrPending(
            message = message,
            handler = obj.stringOrNull("handler"),
            callback = obj.stringOrNull("callback"),
            what = obj.stringOrNull("what"),
            sinceUptimeMillis = obj.longOrNull("sinceUptimeMs") ?: 0L,
            elapsedMillis = obj.longOrNull("elapsedMs") ?: 0L
        )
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
