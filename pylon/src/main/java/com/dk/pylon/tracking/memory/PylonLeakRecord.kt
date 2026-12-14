package com.dk.pylon.tracking.memory

import java.util.Locale

/**
 * One `ml.log` entry. JSON is built by hand to keep key order stable and avoid
 * depending on org.json stubs in unit tests.
 */
internal object PylonLeakRecord {

    const val VERSION: Int = 1

    fun toJson(
        entry: PylonLeakWatcher.Entry,
        checkedAtWallMillis: Long,
        retainedMillis: Long,
        foregroundActivity: String?,
        pageStack: List<String>,
        lastClick: String?,
        suspects: List<PylonLeakSuspect>
    ): String = buildString(384) {
        append('{')
        append("\"v\":").append(VERSION).append(',')
        append("\"type\":\"").append(entry.type).append("\",")
        append("\"name\":\"").append(escape(entry.className)).append("\",")
        append("\"state\":\"suspect\",")
        append("\"reason\":\"destroyed_retained\",")
        append("\"key\":\"").append(escape(entry.key)).append("\",")
        append("\"destroyedAt\":").append(entry.destroyedAtWallMillis).append(',')
        append("\"destroyedUptimeMs\":").append(entry.watchedAtUptimeMillis).append(',')
        append("\"checkedAt\":").append(checkedAtWallMillis).append(',')
        append("\"retainedMs\":").append(retainedMillis).append(',')
        append("\"hostActivity\":").append(jsonStringOrNull(entry.hostActivity)).append(',')
        append("\"foreground\":").append(jsonStringOrNull(foregroundActivity)).append(',')
        append("\"pageStack\":[")
        pageStack.forEachIndexed { index, item ->
            if (index > 0) append(',')
            append(jsonString(item))
        }
        append("],")
        append("\"lastClick\":").append(jsonStringOrNull(lastClick)).append(',')
        append("\"suspects\":[")
        suspects.forEachIndexed { index, suspect ->
            if (index > 0) append(',')
            append('{')
            append("\"kind\":").append(jsonString(suspect.kind)).append(',')
            append("\"chain\":").append(jsonString(suspect.chain)).append(',')
            append("\"site\":").append(jsonString(suspect.site)).append(',')
            append("\"confidence\":").append(jsonString(suspect.confidence))
            append('}')
        }
        append("]}")
    }

    private fun jsonStringOrNull(value: String?): String =
        if (value == null) "null" else jsonString(value)

    private fun jsonString(value: String): String = "\"${escape(value)}\""

    private fun escape(value: String): String {
        val builder = StringBuilder(value.length + 8)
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
        return builder.toString()
    }
}
