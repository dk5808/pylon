package com.dk.pylon.log

import android.content.Context
import android.util.Log
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Lightweight buffered file logger.
 *
 * Every log call can select its target file through the optional trailing
 * [fileName] parameter; when it is omitted, entries go to `default.log`.
 *
 * Writes are batched to keep high-concurrency callers cheap:
 * - lines are buffered in memory;
 * - when the buffer grows past [MAX_PENDING_CHARS], it is spilled to
 *   `<root>/pending/` so memory stays bounded;
 * - a background task flushes memory and pending files to `live/` once per
 *   second and then removes entries older than
 *   [PylonConfig.logTraceDurationSeconds].
 *
 * Call [flush] to drop expired entries immediately and move the remaining
 * entries into a `pylon_log/<marker>_<time>/` folder.
 *
 * Initialization happens automatically through [PylonLogInitializer], which
 * Android creates before `Application.onCreate`. Call [init] manually only when
 * a custom root directory is required (for example in tests).
 */
internal object PylonLog {

    const val ROOT_DIR_NAME: String = "pylon_log"
    const val LIVE_DIR_NAME: String = "live"
    const val PENDING_DIR_NAME: String = "pending"
    const val DEFAULT_FILE_NAME: String = "default"
    const val RETENTION_MILLIS: Long =
        PylonConfig.DEFAULT_LOG_TRACE_DURATION_SECONDS * 1000L
    const val LOGCAT_TAG: String = "Pylon"

    /** How often buffered lines are written to the live files. */
    const val FLUSH_INTERVAL_MILLIS: Long = 1_000L

    /**
     * In-memory budget before the buffer is spilled to a pending file.
     * Counted in characters to keep the check cheap.
     */
    const val MAX_PENDING_CHARS: Int = 64 * 1024

    private const val TIME_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS"
    private const val FOLDER_TIME_PATTERN = "yyyyMMdd_HHmmss"

    /** Length of the `yyyyMMdd_HHmmss` part of an archive folder name. */
    private const val FOLDER_STAMP_LENGTH = 15

    private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L

    /**
     * Hard cap per anomaly type so a long retention window cannot fill the
     * device when entries are unusually large.
     */
    private const val MAX_ARCHIVE_BYTES_PER_ANOMALY = 64L * 1024L * 1024L

    private val lock = Any()
    private val timeFormat = SimpleDateFormat(TIME_PATTERN, Locale.US)
    private val folderTimeFormat = SimpleDateFormat(FOLDER_TIME_PATTERN, Locale.US)

    private var rootDirectory: File? = null
    private var scheduler: ScheduledExecutorService? = null

    /**
     * fileName (without extension) -> buffered lines. A [LinkedHashMap] keeps
     * the first-seen order, which makes spill files deterministic.
     */
    private val pending = LinkedHashMap<String, StringBuilder>()
    private var pendingChars = 0

    @Volatile
    private var logcatEnabled: Boolean = false

    /**
     * Enables or disables Logcat mirroring. File output is unaffected.
     */
    internal fun setLogcatEnabled(enabled: Boolean) {
        logcatEnabled = enabled
    }

    internal fun isLogcatEnabled(): Boolean = logcatEnabled

    /**
     * Initializes the logger under `<filesDir>/pylon_log` and starts the
     * one-second flush loop.
     */
    fun init(context: Context) {
        PylonDeviceInfo.install(context)
        init(File(context.filesDir, ROOT_DIR_NAME))
        startScheduler()
    }

    /**
     * Initializes the logger at an explicit root. The scheduler is not started
     * unless [scheduleFlush] is true, which keeps unit tests deterministic.
     */
    internal fun init(root: File, scheduleFlush: Boolean = false) {
        synchronized(lock) {
            root.mkdirs()
            rootDirectory = root
            liveDirectory(root).mkdirs()
            pendingDirectory(root).mkdirs()
            pending.clear()
            pendingChars = 0
            pruneArchivesLocked(root)
        }
        if (scheduleFlush) startScheduler()
    }

    private fun startScheduler() {
        synchronized(lock) {
            if (scheduler != null) return

            val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "pylon-log-flush").apply { isDaemon = true }
            }
            scheduler = executor
            executor.scheduleWithFixedDelay(
                { runCatching { flushPending() } },
                FLUSH_INTERVAL_MILLIS,
                FLUSH_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /**
     * Root folder that contains the live logs and all archived batches,
     * or `null` before [init] has been called.
     */
    fun logDirectory(): File? = synchronized(lock) { rootDirectory }

    fun v(tag: String, message: String, fileName: String = DEFAULT_FILE_NAME) =
        write("V", tag, message, fileName = fileName)

    fun d(tag: String, message: String, fileName: String = DEFAULT_FILE_NAME) =
        write("D", tag, message, fileName = fileName)

    fun i(tag: String, message: String, fileName: String = DEFAULT_FILE_NAME) =
        write("I", tag, message, fileName = fileName)

    fun w(tag: String, message: String, fileName: String = DEFAULT_FILE_NAME) =
        write("W", tag, message, fileName = fileName)

    fun e(
        tag: String,
        message: String,
        throwable: Throwable? = null,
        fileName: String = DEFAULT_FILE_NAME
    ) = write("E", tag, message, throwable = throwable, fileName = fileName)

    /**
     * Buffers one log entry for the file selected by [fileName] (without the
     * `.log` extension). The entry becomes visible after the next flush tick or
     * after an explicit [flushPending] / [flush] call.
     */
    fun write(
        level: String,
        tag: String,
        message: String,
        throwable: Throwable? = null,
        fileName: String = DEFAULT_FILE_NAME
    ) {
        val line = synchronized(lock) {
            if (rootDirectory == null) return

            val entry = buildString {
                // SimpleDateFormat is not thread-safe; format while holding lock.
                append(timeFormat.format(Date()))
                append(" [").append(level).append("] [").append(tag).append("] ")
                append(message.replace("\n", "\\n"))
                if (throwable != null) {
                    append(' ')
                    append(throwable.stackTraceToString().replace("\n", "\\n"))
                }
            }

            val name = safeName(fileName)
            pending.getOrPut(name) { StringBuilder() }.append(entry).append('\n')
            pendingChars += entry.length + 1
            if (pendingChars >= MAX_PENDING_CHARS) {
                spillLocked()
            }
            entry
        }

        if (logcatEnabled) {
            Log.println(priorityOf(level), LOGCAT_TAG, line)
        }
    }

    /**
     * Writes buffered lines and pending files to the live directory, then
     * removes entries older than the configured trace duration.
     */
    internal fun flushPending() {
        synchronized(lock) {
            val root = rootDirectory ?: return
            drainLocked(root)
            pruneLocked(root)
        }
    }

    /**
     * Archives on the flush executor instead of the caller thread.
     *
     * Used for non-fatal events such as jank: [flush] performs synchronous file
     * I/O, which must not run on the main thread. When the scheduler has not
     * been started (unit tests), this falls back to a synchronous archive.
     */
    internal fun flushAsync(marker: String, attachments: Map<String, String> = emptyMap()) {
        enqueueArchive { flush(marker, attachments) }
    }

    /**
     * Same as [flushAsync] but collects the archive attachments on the flush
     * executor, keeping device/proc reads off callbacks that run on the main or
     * frame thread.
     */
    internal fun flushAsync(marker: String, attachmentsProvider: () -> Map<String, String>) {
        enqueueArchive {
            val attachments = runCatching(attachmentsProvider).getOrDefault(emptyMap())
            flush(marker, attachments)
        }
    }

    private fun enqueueArchive(operation: () -> Unit) {
        val executor = synchronized(lock) { scheduler }
        if (executor == null) {
            operation()
            return
        }
        try {
            executor.execute { runCatching { operation() } }
        } catch (_: RejectedExecutionException) {
            operation()
        }
    }

    /**
     * Drops expired entries immediately and moves the remaining entries into a
     * new folder named `<marker>_<time>` inside the log root.
     *
     * @param marker caller supplied label used as the folder name prefix.
     * @param attachments extra files written directly into the archive folder
     * (for example the one-shot `info.log` snapshot). Entries are keyed by file
     * name; unsafe path characters are sanitized.
     * @return the created archive folder, or `null` when nothing was left to save.
     */
    fun flush(marker: String, attachments: Map<String, String> = emptyMap()): File? {
        synchronized(lock) {
            val root = rootDirectory ?: return null
            drainLocked(root)

            val live = liveDirectory(root)
            val keptByFile = linkedMapOf<File, List<String>>()

            if (live.isDirectory) {
                val cutoff = System.currentTimeMillis() - traceDurationMillis()
                live.listFiles()
                    .orEmpty()
                    .filter { it.isFile && it.extension == "log" }
                    .forEach { file ->
                        val kept = file.readLines().filter { timestampOf(it) >= cutoff }
                        if (kept.isEmpty()) {
                            file.delete()
                        } else {
                            file.writeText(kept.joinToString(separator = "\n", postfix = "\n"))
                            keptByFile[file] = kept
                        }
                    }
            }

            if (keptByFile.isEmpty() && attachments.isEmpty()) return null

            val archive = createArchiveDirectory(root, marker)
            archive.mkdirs()
            keptByFile.forEach { (file, kept) ->
                val target = File(archive, file.name)
                if (!file.renameTo(target)) {
                    target.writeText(kept.joinToString(separator = "\n", postfix = "\n"))
                    file.delete()
                }
            }
            attachments.forEach { (name, content) ->
                runCatching {
                    File(archive, safeName(name)).writeText(content)
                }
            }
            pruneArchivesLocked(root)
            return archive
        }
    }

    internal fun resetForTest() {
        val executor: ScheduledExecutorService?
        synchronized(lock) {
            executor = scheduler
            scheduler = null
            pending.clear()
            pendingChars = 0
            rootDirectory = null
        }
        executor?.shutdownNow()
        PylonConfig.reset()
        PylonDeviceInfo.resetForTest()
    }

    /**
     * Moves pending files (older) and then the in-memory buffer (newer) into
     * the live directory. Must be called while holding [lock].
     */
    private fun drainLocked(root: File) {
        val live = liveDirectory(root).apply { mkdirs() }

        pendingDirectory(root)
            .listFiles()
            .orEmpty()
            .filter { it.isFile && it.extension == "log" }
            .sortedBy { it.name }
            .forEach { pendingFile ->
                val target = File(live, pendingFile.name)
                target.appendFrom(pendingFile)
                if (!pendingFile.delete()) {
                    // Avoid appending the same spilled lines twice next tick.
                    pendingFile.writeText("")
                }
            }

        pending.forEach { (name, buffer) ->
            if (buffer.isNotEmpty()) {
                File(live, "$name.log").appendText(buffer.toString())
            }
        }
        pending.clear()
        pendingChars = 0
    }

    /**
     * Appends the whole in-memory buffer to pending files so the process does
     * not grow without bound between flush ticks. Must be called while holding
     * [lock].
     */
    private fun spillLocked() {
        val root = rootDirectory ?: return
        if (pending.isEmpty()) return

        val directory = pendingDirectory(root).apply { mkdirs() }
        pending.forEach { (name, buffer) ->
            if (buffer.isNotEmpty()) {
                File(directory, "$name.log").appendText(buffer.toString())
            }
        }
        pending.clear()
        pendingChars = 0
    }

    /**
     * Removes entries older than the configured trace duration from every live
     * log file. Files are kept in chronological order, so only the expired
     * prefix is scanned and the retained tail is copied over the file.
     */
    private fun pruneLocked(root: File) {
        val cutoff = System.currentTimeMillis() - traceDurationMillis()
        liveDirectory(root)
            .listFiles()
            .orEmpty()
            .filter { it.isFile && it.extension == "log" }
            .forEach { file -> pruneFile(file, cutoff) }
    }

    private fun pruneFile(file: File, cutoff: Long) {
        if (!file.isFile || file.length() == 0L) return

        var firstRetainedOffset = -1L
        RandomAccessFile(file, "r").use { raf ->
            while (true) {
                val lineStart = raf.filePointer
                val line = raf.readLine() ?: break
                if (timestampOf(line) >= cutoff) {
                    firstRetainedOffset = lineStart
                    break
                }
            }
        }

        when {
            firstRetainedOffset < 0L -> file.delete()
            firstRetainedOffset == 0L -> Unit
            else -> compactPrefix(file, firstRetainedOffset)
        }
    }

    private fun compactPrefix(file: File, offset: Long) {
        val temp = File(file.parentFile, ".${file.name}.compact")
        try {
            file.inputStream().use { input ->
                input.channel.position(offset)
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        } catch (_: Exception) {
            temp.delete()
        }
    }

    private fun traceDurationMillis(): Long {
        val seconds = PylonConfig.logTraceDurationSeconds
            .coerceIn(1L, Long.MAX_VALUE / 1000L)
        return seconds * 1000L
    }

    /**
     * Per-anomaly archive retention in days, or `null` when archives of that
     * type are kept until the host deletes them.
     */
    private fun archiveRetentionDays(anomaly: PylonAnomaly): Long? = when (anomaly) {
        PylonAnomaly.ANR -> PylonConfig.anrRetentionDays
        else -> null
    }

    /**
     * Deletes archives that fell out of their retention window.
     *
     * Archive folders are named `<code>_<yyyyMMdd_HHmmss>[_n]`, so their age is
     * read from the name. File timestamps are not used because they are copied
     * from the source on some devices and from the archive time on others.
     */
    private fun pruneArchivesLocked(root: File) {
        val now = System.currentTimeMillis()
        val directories = root.listFiles().orEmpty().filter { it.isDirectory }

        PylonAnomaly.entries.forEach { anomaly ->
            val retentionDays = archiveRetentionDays(anomaly) ?: return@forEach
            val prefix = anomaly.code + "_"
            val cutoff = now - retentionDays * MILLIS_PER_DAY

            val archives = directories
                .mapNotNull { directory ->
                    if (!directory.name.startsWith(prefix)) return@mapNotNull null
                    archiveTimeOf(directory.name, prefix)?.let { directory to it }
                }
                .sortedBy { it.second }

            val kept = ArrayList<Pair<File, Long>>(archives.size)
            archives.forEach { entry ->
                if (entry.second < cutoff) {
                    entry.first.deleteRecursively()
                } else {
                    kept.add(entry)
                }
            }

            var totalBytes = kept.sumOf { directoryBytes(it.first) }
            var index = 0
            // The newest archive always survives, even when it alone is too big.
            while (totalBytes > MAX_ARCHIVE_BYTES_PER_ANOMALY && index < kept.size - 1) {
                val directory = kept[index++].first
                totalBytes -= directoryBytes(directory)
                directory.deleteRecursively()
            }
        }
    }

    private fun archiveTimeOf(name: String, prefix: String): Long? {
        if (name.length < prefix.length + FOLDER_STAMP_LENGTH) return null
        val stamp = name.substring(prefix.length, prefix.length + FOLDER_STAMP_LENGTH)
        return runCatching { folderTimeFormat.parse(stamp)?.time }.getOrNull()
    }

    private fun directoryBytes(directory: File): Long {
        var total = 0L
        directory.listFiles().orEmpty().forEach { file ->
            total += if (file.isDirectory) directoryBytes(file) else file.length()
        }
        return total
    }

    private fun File.appendFrom(source: File) {
        source.inputStream().use { input ->
            FileOutputStream(this, true).use { output -> input.copyTo(output) }
        }
    }

    private fun liveDirectory(root: File): File = File(root, LIVE_DIR_NAME)

    private fun pendingDirectory(root: File): File = File(root, PENDING_DIR_NAME)

    private fun createArchiveDirectory(root: File, marker: String): File {
        val base = "${safeName(marker)}_${folderTimeFormat.format(Date())}"
        var candidate = File(root, base)
        var index = 2
        while (candidate.exists()) {
            candidate = File(root, "${base}_$index")
            index++
        }
        return candidate
    }

    private fun timestampOf(line: String): Long {
        if (line.length < TIME_PATTERN.length) return 0L
        return runCatching { timeFormat.parse(line.substring(0, TIME_PATTERN.length))?.time ?: 0L }
            .getOrDefault(0L)
    }

    private fun priorityOf(level: String): Int = when (level) {
        "V" -> Log.VERBOSE
        "D" -> Log.DEBUG
        "W" -> Log.WARN
        "E" -> Log.ERROR
        else -> Log.INFO
    }

    private fun safeName(raw: String): String {
        val cleaned = raw.map { char ->
            if (char.isLetterOrDigit() || char == '.' || char == '_' || char == '-') char else '_'
        }.joinToString("")
        return cleaned.trim('_').ifEmpty { "default" }
    }
}
