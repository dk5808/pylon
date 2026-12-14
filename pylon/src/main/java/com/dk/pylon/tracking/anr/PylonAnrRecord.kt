package com.dk.pylon.tracking.anr

import java.util.Locale

/**
 * How strongly the current stall is backed by evidence.
 *
 * This is deliberately not a boolean: a third-party app can never prove that
 * the system really raised an ANR, it can only collect evidence of increasing
 * strength. [CONFIRMED_A] and [CONFIRMED_B] are produced by the in-process and
 * next-launch confirmation layers; [CONFIRMED_C] is reserved.
 */
internal enum class PylonAnrConfidence(val wire: String) {
    /** The main thread missed heartbeats, nothing more. */
    LONG_STALL("long_stall"),

    /** Heartbeat missed while the process was in a state that can produce an ANR. */
    SUSPECTED("suspected"),

    /** `getProcessesInErrorState()` reported `NOT_RESPONDING` during the stall. */
    CONFIRMED_A("confirmed_a"),

    /** `getHistoricalProcessExitReasons()` reported `REASON_ANR` after a restart. */
    CONFIRMED_B("confirmed_b"),

    /** ART's own trace write path was intercepted, so the system dumped a trace. */
    CONFIRMED_C("confirmed_c");

    /** True for every confidence that is backed by the system, not by timing. */
    val isConfirmed: Boolean
        get() = this == CONFIRMED_A || this == CONFIRMED_B || this == CONFIRMED_C
}

/**
 * Which of the system ANR timers the stall most likely belongs to.
 *
 * Only used to pick thresholds; [UNKNOWN] keeps the schema stable for records
 * that could not be attributed to a component.
 */
internal enum class PylonAnrType(val wire: String) {
    INPUT("input"),
    BROADCAST("broadcast"),
    SERVICE("service"),
    PROVIDER("provider"),
    WINDOW("window"),
    UNKNOWN("unknown")
}

/**
 * Process importance at the moment the stall was observed. Background ANRs do
 * not show a dialog and are therefore not collected in real time.
 */
internal enum class PylonAnrTier(val wire: String) {
    FOREGROUND("foreground"),
    SERVICE("service"),
    BACKGROUND("background")
}

/**
 * One `anr.log` entry.
 *
 * The JSON is built by hand instead of through `org.json`: this runs from the
 * watchdog thread while the main thread is blocked, so it must not depend on
 * classes that are stubbed in unit tests, and the key order stays stable for
 * downstream parsers.
 */
internal data class PylonAnrRecord(
    val confidence: PylonAnrConfidence,
    val stallMillis: Long,
    val tier: PylonAnrTier,
    val type: PylonAnrType,
    val screenOn: Boolean,
    val focusedActivity: String?,
    val processName: String,
    val messages: List<String>,
    val threadCount: Int = 0,
    val heapUsedBytes: Long = 0L,
    val heapMaxBytes: Long = 0L,
    val sdkInt: Int = 0,
    val uptimeMillis: Long = 0L,
    val wallMillis: Long = System.currentTimeMillis(),
    /**
     * Native all-thread trace for this event, relative to the log root
     * (`anr_trace/anr_<wall>_<uptime>.txt`), or `null` when no dump was taken.
     */
    val trace: String? = null,
    /**
     * Trace captured outside this process: the system stack from
     * `ProcessErrorStateInfo`, or the trace attached to an
     * `ApplicationExitInfo`. Relative to the log root, like [trace].
     */
    val systemTrace: String? = null,
    /** Message the main thread was dispatching when the stall was detected. */
    val pending: PylonAnrPending? = null,
    /** Main-thread queue snapshot behind the blocked message (best effort). */
    val queue: List<String> = emptyList(),
    val queueSize: Int = 0,
    /** `RunningAppProcessInfo.importance` when the record was written. */
    val importance: Int = 0,
    /** Which probe produced `confirmed_a` (`processes_in_error_state`, ...). */
    val confirmSource: String? = null,
    /** Short system message, e.g. "Input dispatching timed out". */
    val confirmDetail: String? = null,
    /** `anr` for `ApplicationExitInfo` records, `null` otherwise. */
    val exitReason: String? = null,
    val exitStatus: Int? = null,
    val exitDescription: String? = null,
    val pssKb: Long = 0L,
    val rssKb: Long = 0L,
    /** Coarse blocking cause derived from the main-thread stack. */
    val blocker: PylonAnrBlocker? = null,
    /** Main thread /proc state at capture time, e.g. `S` or `R`. */
    val mainState: String? = null,
    /** Kernel wait channel of the main thread, when readable. */
    val mainWchan: String? = null,
    /** Main thread CPU time at capture time, in milliseconds. */
    val mainCpuMs: Long? = null,
    /** Process CPU time spent between the start of the stall and emission. */
    val processCpuMs: Long? = null
) {

    fun toJson(): String = buildString(384) {
        append('{')
        append("\"v\":").append(VERSION).append(',')
        append("\"confidence\":\"").append(confidence.wire).append("\",")
        append("\"type\":\"").append(type.wire).append("\",")
        append("\"tier\":\"").append(tier.wire).append("\",")
        append("\"stallMs\":").append(stallMillis).append(',')
        append("\"wallMs\":").append(wallMillis).append(',')
        append("\"uptimeMs\":").append(uptimeMillis).append(',')
        append("\"screenOn\":").append(screenOn).append(',')
        append("\"focused\":").append(jsonStringOrNull(focusedActivity)).append(',')
        append("\"process\":").append(jsonString(processName)).append(',')
        append("\"trace\":").append(jsonStringOrNull(trace)).append(',')
        append("\"systemTrace\":").append(jsonStringOrNull(systemTrace)).append(',')
        append("\"confirm\":").append(jsonStringOrNull(confirmSource)).append(',')
        append("\"confirmDetail\":").append(jsonStringOrNull(confirmDetail)).append(',')
        append("\"importance\":").append(importance).append(',')
        append("\"pending\":").append(jsonPending(pending)).append(',')
        append("\"queueSize\":").append(queueSize).append(',')
        append("\"queue\":[")
        queue.forEachIndexed { index, message ->
            if (index > 0) append(',')
            append(jsonString(message))
        }
        append("],")
        append("\"exitReason\":").append(jsonStringOrNull(exitReason)).append(',')
        append("\"exitStatus\":").append(exitStatus?.toString() ?: "null").append(',')
        append("\"exitDescription\":").append(jsonStringOrNull(exitDescription)).append(',')
        append("\"pss\":").append(pssKb).append(',')
        append("\"rss\":").append(rssKb).append(',')
        append("\"threads\":").append(threadCount).append(',')
        append("\"heapUsed\":").append(heapUsedBytes).append(',')
        append("\"heapMax\":").append(heapMaxBytes).append(',')
        append("\"sdkInt\":").append(sdkInt).append(',')
        append("\"blocker\":").append(jsonStringOrNull(blocker?.wire)).append(',')
        append("\"mainState\":").append(jsonStringOrNull(mainState)).append(',')
        append("\"mainWchan\":").append(jsonStringOrNull(mainWchan)).append(',')
        append("\"mainCpuMs\":").append(jsonLongOrNull(mainCpuMs)).append(',')
        append("\"processCpuMs\":").append(jsonLongOrNull(processCpuMs)).append(',')
        append("\"messages\":[")
        messages.forEachIndexed { index, message ->
            if (index > 0) append(',')
            append(jsonString(message))
        }
        append("]}")
    }

    companion object {
        const val VERSION: Int = 1

        private fun jsonStringOrNull(value: String?): String =
            if (value == null) "null" else jsonString(value)

        private fun jsonLongOrNull(value: Long?): String =
            value?.toString() ?: "null"

        private fun jsonPending(pending: PylonAnrPending?): String {
            if (pending == null) return "null"
            return buildString(256) {
                append('{')
                append("\"handler\":").append(jsonStringOrNull(pending.handler)).append(',')
                append("\"callback\":").append(jsonStringOrNull(pending.callback)).append(',')
                append("\"what\":").append(jsonStringOrNull(pending.what)).append(',')
                append("\"sinceUptimeMs\":").append(pending.sinceUptimeMillis).append(',')
                append("\"elapsedMs\":").append(pending.elapsedMillis).append(',')
                append("\"message\":").append(jsonString(pending.message))
                append('}')
            }
        }

        private fun jsonString(value: String): String {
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
    }
}
