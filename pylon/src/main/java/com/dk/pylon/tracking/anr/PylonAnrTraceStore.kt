package com.dk.pylon.tracking.anr

import java.io.File

/**
 * Keeps the native traces that belong to `anr.log` entries.
 *
 * Traces are far too big to sit in a JSON line, so each one is a separate file
 * next to the log root and the record only carries its relative path. They are
 * not part of [com.dk.pylon.log.PylonLog]'s archive folders: a trace has to be
 * complete *before* the record is written, otherwise a process killed by the
 * system right after the ANR would leave a record pointing at nothing.
 *
 * Cleanup mirrors the archive rules of `PylonLog`: `anrRetentionDays` and a
 * total size cap, newest first.
 */
internal object PylonAnrTraceStore {

    const val DIRECTORY_NAME: String = "anr_trace"

    private const val FILE_PREFIX = "anr_"
    private const val SYSTEM_PREFIX = "system_"
    private const val EXTENSION = "txt"
    private const val SIDECAR_SUFFIX = ".meta.json"
    private val PRUNED_EXTENSIONS = setOf(EXTENSION, "json")
    private const val MAX_BYTES = 64L * 1024L * 1024L
    private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L

    /** How far a native dump may be from the death it is matched to. */
    private const val DEFAULT_MATCH_TOLERANCE_MILLIS = 90_000L

    /**
     * Reserves a trace file for one event.
     *
     * The name is built from wall clock plus uptime: wall clock keeps the
     * directory sorted by date, uptime makes collisions between two events in
     * the same millisecond impossible.
     *
     * @return the file to dump into and the path written into the record,
     *   relative to the log root.
     */
    fun create(root: File, wallMillis: Long, uptimeMillis: Long): Pair<File, String> =
        create(root, nativeName(wallMillis, uptimeMillis))

    /**
     * Pure path calculation for [create]. Does no file I/O, so the watchdog
     * thread can call it while the main thread is blocked; the dumper thread
     * creates the directory before writing.
     */
    fun path(root: File, wallMillis: Long, uptimeMillis: Long): Pair<File, String> =
        path(root, nativeName(wallMillis, uptimeMillis))

    /**
     * Reserves a file for a trace captured outside this process: the system ANR
     * trace from `ProcessErrorStateInfo`, or the one attached to an
     * `ApplicationExitInfo`. They are named `system_<timestamp>.txt` so a
     * directory listing makes the origin obvious.
     */
    fun createSystem(root: File, wallMillis: Long, uptimeMillis: Long): Pair<File, String> =
        create(root, systemName(wallMillis, uptimeMillis))

    /** Pure path calculation for [createSystem]. */
    fun pathSystem(root: File, wallMillis: Long, uptimeMillis: Long): Pair<File, String> =
        path(root, systemName(wallMillis, uptimeMillis))

    /** Platform trace attached to a process death; keyed by its timestamp. */
    fun createExit(root: File, timestampMillis: Long): Pair<File, String> =
        create(root, "${SYSTEM_PREFIX}exit_$timestampMillis.$EXTENSION")

    private fun nativeName(wallMillis: Long, uptimeMillis: Long): String =
        "$FILE_PREFIX${wallMillis}_${uptimeMillis}.$EXTENSION"

    private fun systemName(wallMillis: Long, uptimeMillis: Long): String =
        "$SYSTEM_PREFIX${wallMillis}_${uptimeMillis}.$EXTENSION"

    /**
     * Finds the native trace closest to [wallMillis], so a next-launch
     * [PylonAnrConfidence.CONFIRMED_B] record can point at the all-thread dump
     * that was captured in-process while the main thread was stuck.
     *
     * Only files written by [create] are considered; system traces have their
     * own field. The tolerance keeps an unrelated old dump from being attached
     * to this death.
     *
     * @return the relative path, or `null` when no trace is close enough.
     */
    fun findNativeNear(
        root: File,
        wallMillis: Long,
        toleranceMillis: Long = DEFAULT_MATCH_TOLERANCE_MILLIS
    ): String? {
        val directory = directory(root)
        val best = directory.listFiles().orEmpty()
            .asSequence()
            .filter { it.isFile && it.extension == EXTENSION }
            .mapNotNull { file ->
                if (!file.name.startsWith(FILE_PREFIX)) return@mapNotNull null
                val wall = file.name
                    .substring(FILE_PREFIX.length)
                    .substringBefore('_')
                    .toLongOrNull() ?: return@mapNotNull null
                val distance = kotlin.math.abs(wall - wallMillis)
                if (distance > toleranceMillis) null else file to distance
            }
            .minByOrNull { it.second }

        return best?.let { "$DIRECTORY_NAME/${it.first.name}" }
    }

    /**
     * Small metadata sidecar written next to a native trace so a next-launch
     * [PylonAnrConfidence.CONFIRMED_B] record can recover the Java-level
     * context (`messages`, `pending`, `blocker`, ...) of the same freeze.
     */
    fun sidecarFile(traceFile: File): File =
        File(traceFile.parentFile, traceFile.nameWithoutExtension + SIDECAR_SUFFIX)

    /** Sidecar for a trace path relative to the log root. */
    fun sidecarFile(root: File, traceRelativePath: String): File =
        sidecarFile(File(root, traceRelativePath))

    private fun create(root: File, name: String): Pair<File, String> {
        val (file, relative) = path(root, name)
        directory(root).mkdirs()
        return file to relative
    }

    private fun path(root: File, name: String): Pair<File, String> =
        File(directory(root), name) to "$DIRECTORY_NAME/$name"

    /**
     * Deletes traces older than [retentionDays] and then the oldest ones until
     * the directory fits into [MAX_BYTES].
     *
     * @return how many files were removed.
     */
    fun prune(root: File, retentionDays: Long, now: Long = System.currentTimeMillis()): Int {
        val directory = directory(root)
        val files = directory.listFiles().orEmpty()
            .filter { it.isFile && it.extension in PRUNED_EXTENSIONS }
        if (files.isEmpty()) return 0

        val days = retentionDays.coerceAtLeast(1L)
        val cutoff = now - days * MILLIS_PER_DAY
        var removed = 0
        var total = 0L

        files.sortedByDescending { it.lastModified() }.forEach { file ->
            total += file.length()
            val expired = file.lastModified() < cutoff
            if (expired || total > MAX_BYTES) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    private fun directory(root: File): File = File(root, DIRECTORY_NAME)
}
