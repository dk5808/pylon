package com.dk.pylon.tracking.anr

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Printer
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonAnrMode
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonDeviceInfo
import com.dk.pylon.log.PylonLog
import java.io.File
import java.util.concurrent.LinkedBlockingQueue

/**
 * Real-time main-thread stall detector.
 *
 * The detector is a watchdog thread that asks the main thread once per second
 * to prove it is still able to run something:
 *
 * 1. it posts an empty [Runnable] to the main looper;
 * 2. that runnable stores the current `uptimeMillis()`;
 * 3. the watchdog compares that timestamp with the current time.
 *
 * The trick is that the posted runnable only runs when the main thread is
 * actually free. An idle app drains it immediately, a busy app runs it as soon
 * as the current message returns, and a blocked app never runs it. That keeps
 * idle screens from looking like stalls, which a plain "sleep then compare"
 * watchdog gets wrong.
 *
 * `Looper.setMessageLogging` is used on top of that to record the messages the
 * main thread was about to dispatch, so an entry answers "what was it doing"
 * instead of only "it was stuck".
 *
 * `SystemClock.uptimeMillis()` is the clock: it does not advance during deep
 * sleep, so a suspended device never produces a stall.
 *
 * Everything here must stay cheap: the posted runnable and the message printer
 * both run on the main thread.
 */
internal object PylonAnrMonitor {

    private val anomaly = PylonAnomaly.ANR

    /** How often the watchdog verifies the heartbeat. */
    private const val HEARTBEAT_INTERVAL_MILLIS = 1_000L

    /** Ring size for printer output, i.e. how much history an entry carries. */
    private const val MESSAGE_RING_SIZE = 32
    private const val MESSAGE_MAX_CHARS = 160

    /** One archive per minute at most; a stall usually repeats. */
    private const val ARCHIVE_COOLDOWN_MILLIS = 60_000L

    /** Binder probe cadence for `confirmed_a`; twice per second is plenty. */
    private const val CONFIRM_PROBE_INTERVAL_MILLIS = 500L

    /** Stops probing a confirmed episode, and caps probes in a very long freeze. */
    private const val MAX_CONFIRM_PROBES = 40

    /**
     * Service ANRs use the system's own 20s budget, which is far longer than
     * the input budget. Scaling the foreground pair keeps a single knob for
     * hosts while still matching the platform timers.
     */
    private const val SERVICE_STALL_FACTOR = 3L
    private const val SERVICE_SUSPECT_FACTOR = 4L

    /** Background stalls are stretched further; they rarely raise a dialog. */
    private const val BACKGROUND_FACTOR = 4L

    private val episode = PylonAnrEpisode()

    @Volatile
    private var installed = false

    @Volatile
    private var lastBeatAtMillis = SystemClock.uptimeMillis()

    @Volatile
    private var lastArchiveAtMillis = -ARCHIVE_COOLDOWN_MILLIS

    /**
     * True while a posted heartbeat has not run yet. Caps the queue at one
     * pending runnable so a long stall cannot pile up work for the recovery.
     */
    @Volatile
    private var pendingBeat = false

    @Volatile
    private var focusedActivity: String? = null

    /**
     * Mode that is actually active in this process, after the release-build
     * guard. Read by the later stages (native dump, confirmation, guard
     * process) to decide which capabilities may start.
     */
    @Volatile
    private var activeMode: PylonAnrMode = PylonAnrMode.ENHANCED

    private val messages = arrayOfNulls<String>(MESSAGE_RING_SIZE)

    /**
     * Total printer invocations; also the next ring slot after wrap-around.
     *
     * A `Long` even though only the low 5 bits matter: the printer runs on the
     * main thread without a try/catch, and an `Int` counter that wraps around
     * after ~2^31 dispatches would make `% MESSAGE_RING_SIZE` go negative and
     * throw `ArrayIndexOutOfBoundsException` there.
     */
    @Volatile
    private var messageCount = 0L

    private var watchdog: Thread? = null
    private var mainHandler: Handler? = null
    private var activityManager: ActivityManager? = null
    private var powerManager: PowerManager? = null
    private var processName: String = ""
    private var traceRoot: File? = null

    /** At most one dump in flight; a second one would describe the same freeze. */
    private val pendingDump = LinkedBlockingQueue<DumpRequest>(1)

    @Volatile
    private var nativeReady = false

    @Volatile
    private var lastTracePruneAtMillis = 0L

    /**
     * Printer state for the message that has been dispatched but not finished,
     * i.e. the message the main thread is most likely stuck in. Written by the
     * main thread, read by the watchdog.
     */
    @Volatile
    private var pendingDispatch: PylonAnrMessageParser.Dispatch? = null

    @Volatile
    private var pendingLine: String? = null

    @Volatile
    private var pendingSinceUptimeMillis = 0L

    /**
     * `Signal Catcher` CPU time when the episode started. The system asks ART
     * for a trace before raising the ANR dialog, which shows up here.
     */
    @Volatile
    private var signalCatcherBaselineMillis: Long? = null

    /** Whole-process CPU time when the episode started. */
    @Volatile
    private var processCpuBaselineMillis: Long? = null

    /** Last process CPU sample taken while the main thread still looked alive. */
    private var lastHealthyProcessCpuMillis: Long? = null

    @Volatile
    private var lastConfirmProbeAtMillis = 0L

    /** Bound on binder probes per episode, so a long freeze is not polled forever. */
    private var confirmProbeCount = 0

    private val heartbeat = Runnable {
        pendingBeat = false
        lastBeatAtMillis = SystemClock.uptimeMillis()
    }

    /**
     * Starts the watchdog. Safe to call more than once and from any thread.
     *
     * Called from [com.dk.pylon.log.PylonLogInitializer], i.e. before
     * `Application.onCreate`, so an ANR during startup is covered as well.
     */
    fun install(context: Context) {
        if (installed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { install(context) }
            return
        }

        installed = true
        activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        processName = resolveProcessName(context)
        mainHandler = Handler(Looper.getMainLooper())
        lastBeatAtMillis = SystemClock.uptimeMillis()
        activeMode = resolveMode(context)
        traceRoot = PylonLog.logDirectory()

        installMessageLogging()
        installNative(context)
        startDumper()
        startExitInfoReconciliation(context)

        val thread = Thread({ loop() }, "pylon-anr-watchdog").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
        watchdog = thread
        thread.start()
    }

    /**
     * Marks the main thread as alive. Called from cheap main-thread hooks
     * (touch dispatch, component lifecycle) so real work is visible even
     * before the next posted heartbeat runs.
     */
    fun beat() {
        lastBeatAtMillis = SystemClock.uptimeMillis()
    }

    /** Effective collection mode for this process, after the release guard. */
    internal fun mode(): PylonAnrMode = activeMode

    fun onActivityResumed(activityName: String) {
        focusedActivity = activityName
        beat()
    }

    fun onActivityPaused(activityName: String) {
        if (focusedActivity == activityName) focusedActivity = null
        beat()
    }

    private fun loop() {
        val handler = mainHandler ?: return
        while (true) {
            try {
                Thread.sleep(heartbeatIntervalMillis())
            } catch (_: InterruptedException) {
                return
            }
            runCatching { tick(handler) }
        }
    }

    /**
     * Never tick slower than a third of the configured stall threshold, so a
     * threshold below the default 1s interval is still observable.
     */
    private fun heartbeatIntervalMillis(): Long =
        (PylonConfig.anrStallThresholdMillis / 3).coerceIn(100L, HEARTBEAT_INTERVAL_MILLIS)

    private fun tick(handler: Handler) {
        val now = SystemClock.uptimeMillis()
        postHeartbeat(handler)

        val silence = now - lastBeatAtMillis
        val baseStall = PylonConfig.anrStallThresholdMillis
        // Only sample CPU once the main thread has already missed a beat, so
        // an idle app pays nothing; the last healthy sample becomes the
        // baseline for the CPU delta over the stall.
        val sampledCpu = if (silence >= 500L) PylonAnrSystemState.processCpuMillis() else null
        if (silence < baseStall) {
            if (silence < 500L) {
                lastHealthyProcessCpuMillis = null
            } else if (sampledCpu != null) {
                lastHealthyProcessCpuMillis = sampledCpu
            }
            episode.reset()
            resetEpisodeEvidence()
            return
        }

        // A debugger stops the main thread on purpose; that is not an ANR.
        // `waitingForDebugger` covers the window before the debugger attaches.
        val waitingForDebugger = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            Debug.waitingForDebugger()
        if (Debug.isDebuggerConnected() || waitingForDebugger) {
            beat()
            episode.reset()
            resetEpisodeEvidence()
            return
        }

        val snapshot = tierNow()
        val tier = snapshot.tier
        if (tier == PylonAnrTier.BACKGROUND && !PylonConfig.anrIncludeBackground) {
            // Turning background collection off also re-bases the heartbeat so
            // a background stall is not reported the moment the app returns to
            // the foreground.
            episode.reset()
            resetEpisodeEvidence()
            beat()
            return
        }

        // Baseline for the `/proc` probe. Taken once per episode, before the
        // system has any reason to dump a trace.
        if (signalCatcherBaselineMillis == null) {
            signalCatcherBaselineMillis = PylonAnrSystemState.signalCatcherCpuMillis()
        }
        if (processCpuBaselineMillis == null) {
            processCpuBaselineMillis = lastHealthyProcessCpuMillis ?: sampledCpu
        }

        val (stallMillis, suspectMillis) = thresholdsFor(tier, baseStall)

        // Confirmation goes first: when the system already confirmed the
        // freeze, the entry should not step through `suspected` on the way.
        val evidence = probeConfirmation(now, silence, suspectMillis)
        if (evidence != null && episode.confirm(now)) {
            emit(PylonAnrConfidence.CONFIRMED_A, silence, tier, now, snapshot.importance, evidence)
            return
        }

        val confidence = episode.evaluate(now, silence, stallMillis, suspectMillis) ?: return
        emit(confidence, silence, tier, now, snapshot.importance, null)
    }

    /**
     * Clears the evidence that only belongs to one episode. The pending
     * dispatch is deliberately kept: it belongs to the main thread's printer,
     * not to the episode, and may already describe the message that is about
     * to block.
     */
    private fun resetEpisodeEvidence() {
        signalCatcherBaselineMillis = null
        processCpuBaselineMillis = null
        lastConfirmProbeAtMillis = 0L
        confirmProbeCount = 0
    }

    private fun probeConfirmation(
        now: Long,
        silenceMillis: Long,
        suspectMillis: Long
    ): PylonAnrSystemState.Evidence? {
        if (!PylonConfig.anrConfirmInProcess) return null
        if (activeMode == PylonAnrMode.STANDARD) return null
        if (silenceMillis < suspectMillis) return null
        // Once the system confirmed the episode there is nothing more to learn,
        // and a 60s freeze must not turn into 120 binder calls.
        if (episode.isConfirmed) return null
        if (confirmProbeCount >= MAX_CONFIRM_PROBES) return null
        // The error-state probe is a binder call; twice per second is enough.
        if (now - lastConfirmProbeAtMillis < CONFIRM_PROBE_INTERVAL_MILLIS) return null
        lastConfirmProbeAtMillis = now
        confirmProbeCount++
        return PylonAnrSystemState.probe(activityManager, signalCatcherBaselineMillis)
    }

    private fun postHeartbeat(handler: Handler) {
        if (pendingBeat) return
        pendingBeat = true
        if (!handler.post(heartbeat)) {
            pendingBeat = false
        }
    }

    private fun thresholdsFor(tier: PylonAnrTier, baseStall: Long): Pair<Long, Long> {
        val baseSuspect = maxOf(PylonConfig.anrSuspectThresholdMillis, baseStall)
        return when (tier) {
            PylonAnrTier.FOREGROUND -> baseStall to baseSuspect
            PylonAnrTier.SERVICE -> baseStall * SERVICE_STALL_FACTOR to
                baseSuspect * SERVICE_SUSPECT_FACTOR

            PylonAnrTier.BACKGROUND -> baseStall * BACKGROUND_FACTOR to
                baseSuspect * BACKGROUND_FACTOR
        }
    }

    private data class TierSnapshot(val tier: PylonAnrTier, val importance: Int)

    /**
     * Importance of the calling process. `getMyMemoryState()` is the only
     * importance query that needs no permission, but it is a binder call, so
     * it only runs when the heartbeat already looks late.
     */
    private fun tierNow(): TierSnapshot {
        val manager = activityManager ?: return TierSnapshot(PylonAnrTier.BACKGROUND, 0)
        val state = ActivityManager.RunningAppProcessInfo()
        return runCatching {
            ActivityManager.getMyMemoryState(state)
            val tier = when {
                state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE ->
                    PylonAnrTier.FOREGROUND

                state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE ->
                    PylonAnrTier.SERVICE

                else -> PylonAnrTier.BACKGROUND
            }
            TierSnapshot(tier, state.importance)
        }.getOrDefault(TierSnapshot(PylonAnrTier.FOREGROUND, 0))
    }

    private fun emit(
        confidence: PylonAnrConfidence,
        silenceMillis: Long,
        tier: PylonAnrTier,
        now: Long,
        importance: Int,
        evidence: PylonAnrSystemState.Evidence?
    ) {
        // Cheap context that is only read while something is already wrong.
        val runtime = Runtime.getRuntime()
        val wallMillis = System.currentTimeMillis()

        // Archiving and the native dump are rate limited together: a stall
        // repeats on every heartbeat and those dumps would all describe the
        // same freeze. A system confirmation is not a repeated heartbeat, so it
        // always gets its own dump even inside the cooldown.
        val archive = now - lastArchiveAtMillis >= ARCHIVE_COOLDOWN_MILLIS
        if (archive) lastArchiveAtMillis = now
        val confirmed = confidence == PylonAnrConfidence.CONFIRMED_A
        val withTrace = archive || confirmed

        val trace = if (withTrace) reserveTrace(wallMillis, now) else null
        val systemTrace = if (withTrace) reserveSystemTrace(wallMillis, now, evidence) else null
        val queue = if (withTrace) PylonAnrQueueSnapshot.capture() else null

        val pending = snapshotPending(now)
        val confirmDetail = evidence?.detail()
        val type = PylonAnrMessageParser.inferType(pendingDispatch)
            .takeUnless { it == PylonAnrType.UNKNOWN }
            ?: PylonAnrMessageParser.inferTypeFromSystemDetail(confirmDetail)
            ?: PylonAnrType.UNKNOWN
        val processCpuMs = processCpuBaselineMillis?.let { baseline ->
            PylonAnrSystemState.processCpuMillis()
                ?.let { (it - baseline).coerceAtLeast(0L) }
        }
        val record = PylonAnrRecord(
            confidence = confidence,
            stallMillis = silenceMillis,
            tier = tier,
            type = type,
            screenOn = powerManager?.isInteractive ?: false,
            focusedActivity = focusedActivity,
            processName = processName,
            messages = snapshotMessages(),
            threadCount = procThreadCount(),
            heapUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
            heapMaxBytes = runtime.maxMemory(),
            sdkInt = Build.VERSION.SDK_INT,
            uptimeMillis = now,
            wallMillis = wallMillis,
            trace = trace?.second,
            systemTrace = systemTrace?.path,
            pending = pending,
            queue = queue?.messages.orEmpty(),
            queueSize = queue?.size ?: 0,
            importance = importance,
            confirmSource = evidence?.source,
            confirmDetail = confirmDetail,
            processCpuMs = processCpuMs
        )

        // Never do the dump or file I/O on the watchdog thread: the main
        // thread is blocked, and the watchdog has to keep watching.
        if (pendingDump.offer(DumpRequest(record, trace?.first, systemTrace, archive))) return

        // A dump for the previous event is still running. Keep the evidence
        // that was just collected, but do not queue behind work describing the
        // same freeze, and do not leave a record pointing at a file that was
        // never written.
        PylonLog.w(
            anomaly.tag,
            record.copy(trace = null, systemTrace = null).toJson(),
            fileName = anomaly.code
        )
        if (archive || confirmed) {
            PylonLog.flushAsync(
                anomaly.code,
                PylonDeviceInfo.attachment(anomaly, confidence.wire)
            )
        }
    }

    private fun snapshotPending(now: Long): PylonAnrPending? {
        val line = pendingLine ?: return null
        val since = pendingSinceUptimeMillis
        if (since <= 0L) return null
        return PylonAnrPending(
            message = line,
            handler = pendingDispatch?.handler,
            callback = pendingDispatch?.callback,
            what = pendingDispatch?.what,
            sinceUptimeMillis = since,
            elapsedMillis = (now - since).coerceAtLeast(0L)
        )
    }

    private data class DumpRequest(
        val record: PylonAnrRecord,
        val trace: File?,
        val systemTrace: SystemTraceRequest?,
        val archive: Boolean
    )

    private data class SystemTraceRequest(
        val file: File,
        val path: String,
        val text: String
    )

    private fun PylonAnrSystemState.Evidence.detail(): String? =
        shortMsg?.takeIf { it.isNotBlank() } ?: longMsg?.takeIf { it.isNotBlank() }

    private fun installNative(context: Context) {
        val debuggable =
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val error = PylonAnrNative.install(debuggable)
        nativeReady = error == null
        if (error != null) {
            PylonLog.w(anomaly.tag, "native trace unavailable | $error", fileName = anomaly.code)
        }
    }

    /**
     * Reconciles deaths recorded while the process was not running. Only the
     * main process does this: the history is per package, so every process
     * doing it would duplicate the same records.
     */
    private fun startExitInfoReconciliation(context: Context) {
        if (!PylonConfig.anrExitInfoEnabled) return
        if (activeMode == PylonAnrMode.STANDARD) return
        if (processName != context.packageName) return
        PylonAnrExitInfo.reconcileAsync(context, traceRoot)
    }

    /**
     * Single background thread that dumps and writes one event at a time.
     *
     * It is a plain thread instead of an executor so the process keeps exactly
     * one of them for its whole lifetime and no queue can build up behind a
     * slow dump.
     */
    private fun startDumper() {
        val thread = Thread({
            // Directory pruning is file I/O; doing it here keeps the main and
            // watchdog threads free of it.
            pruneTraces(SystemClock.uptimeMillis(), force = true)
            while (true) {
                val request = try {
                    pendingDump.take()
                } catch (_: InterruptedException) {
                    return@Thread
                }
                runCatching { persist(request) }
            }
        }, "pylon-anr-dumper").apply { isDaemon = true }
        thread.start()
    }

    private data class TraceResult(
        val written: Boolean,
        val analysis: PylonAnrTraceAnalysis.MainThread? = null
    )

    private fun persist(request: DumpRequest) {
        pruneTraces(SystemClock.uptimeMillis())

        val systemTraceWritten = request.systemTrace?.let(::writeSystemTrace) ?: true
        var record = if (systemTraceWritten) {
            request.record
        } else {
            // Do not point at a file that was never written.
            request.record.copy(systemTrace = null)
        }

        var writtenTrace: File? = null
        request.trace?.let { file ->
            val result = writeTrace(file, record)
            if (result.written) {
                writtenTrace = file
                val analysis = result.analysis
                if (analysis != null) {
                    record = record.copy(
                        blocker = analysis.blocker,
                        mainState = analysis.state,
                        mainWchan = analysis.wchan,
                        mainCpuMs = analysis.cpuMillis
                    )
                }
            } else {
                // Same rule as systemTrace: never leave a dangling path.
                record = record.copy(trace = null)
            }
        }

        if (writtenTrace != null) {
            writeSidecar(writtenTrace, record)
        }

        PylonLog.w(anomaly.tag, record.toJson(), fileName = anomaly.code)
        if (request.archive || record.confidence.isConfirmed) {
            PylonLog.flushAsync(
                anomaly.code,
                PylonDeviceInfo.attachment(anomaly, record.confidence.wire)
            )
        }
    }

    /** @return `true` when the file exists afterwards. */
    private fun writeSystemTrace(request: SystemTraceRequest): Boolean {
        val error = runCatching {
            request.file.parentFile?.mkdirs()
            request.file.writeText(request.text)
        }.exceptionOrNull()
        if (error != null) {
            PylonLog.w(
                anomaly.tag,
                "system trace ${request.file.name} | " +
                    (error.message ?: error.javaClass.simpleName),
                fileName = anomaly.code
            )
            return false
        }
        return true
    }

    private fun writeSidecar(traceFile: File, record: PylonAnrRecord) {
        val error = runCatching {
            PylonAnrTraceStore.sidecarFile(traceFile).writeText(record.toJson())
        }.exceptionOrNull()
        if (error != null) {
            PylonLog.w(
                anomaly.tag,
                "anr sidecar ${traceFile.name} | " +
                    (error.message ?: error.javaClass.simpleName),
                fileName = anomaly.code
            )
        }
    }

    private fun writeTrace(file: File, record: PylonAnrRecord): TraceResult {
        // `reserveTrace` only computes the path (no file I/O on the watchdog
        // thread), so the directory is created here before the native open.
        runCatching { file.parentFile?.mkdirs() }
        val trigger = "confidence=${record.confidence.wire}" +
            " type=${record.type.wire}" +
            " tier=${record.tier.wire}" +
            " stallMs=${record.stallMillis}" +
            " uptimeMs=${record.uptimeMillis}"
        val summary = PylonAnrNative.dump(file, trigger)
        if (!summary.startsWith("ok")) {
            // The file itself already explains the failure; mirror it into
            // anr.log so a missing trace is visible without opening it.
            PylonLog.w(anomaly.tag, "native trace ${file.name} | $summary", fileName = anomaly.code)
        }

        // Java stacks fill the gap the native unwinder cannot cover (Java
        // method names, input ANRs without a pending message). Best effort and
        // time-bounded, and appended even when the native dump only left an
        // error header behind.
        val javaStack = PylonAnrJavaStack.capture()
        if (!javaStack.isNullOrBlank()) {
            val javaError = runCatching {
                file.parentFile?.mkdirs()
                if (!file.exists()) {
                    file.writeText("----- pylon anr (native unavailable) -----\n")
                }
                file.appendText("\n$javaStack")
            }.exceptionOrNull()
            if (javaError != null) {
                PylonLog.w(
                    anomaly.tag,
                    "java stack ${file.name} | " +
                        (javaError.message ?: javaError.javaClass.simpleName),
                    fileName = anomaly.code
                )
            }
        }

        val written = file.isFile && file.length() > 0L
        if (!written) return TraceResult(written = false)

        val analysis = runCatching {
            PylonAnrTraceAnalysis.analyze(file.readText())
        }.getOrNull()
        return TraceResult(written = true, analysis = analysis)
    }

    /** Reserves a trace path, or `null` when the native layer is not usable. */
    private fun reserveTrace(wallMillis: Long, now: Long): Pair<File, String>? {
        val root = traceRoot ?: return null
        if (!nativeReady) return null
        return runCatching { PylonAnrTraceStore.path(root, wallMillis, now) }.getOrNull()
    }

    /**
     * Reserves a path for the stack the system collected itself. Only
     * `getProcessesInErrorState()` carries it, and only on some builds; when it
     * is missing the record simply has no `systemTrace`.
     */
    private fun reserveSystemTrace(
        wallMillis: Long,
        now: Long,
        evidence: PylonAnrSystemState.Evidence?
    ): SystemTraceRequest? {
        val text = evidence?.stackTrace?.takeIf { it.isNotBlank() } ?: return null
        val root = traceRoot ?: return null
        val (file, path) = runCatching {
            PylonAnrTraceStore.pathSystem(root, wallMillis, now)
        }.getOrNull() ?: return null
        return SystemTraceRequest(file, path, text)
    }

    private fun pruneTraces(now: Long, force: Boolean = false) {
        val root = traceRoot ?: return
        // Directory listings are cheap, but this also runs inside a stall.
        if (!force && now - lastTracePruneAtMillis < ARCHIVE_COOLDOWN_MILLIS) return
        lastTracePruneAtMillis = now
        runCatching {
            PylonAnrTraceStore.prune(root, PylonConfig.anrRetentionDays)
        }
    }

    /**
     * Pylon is a development tool. [PylonAnrMode.MAXIMUM] is allowed in a
     * debuggable build, or in a release build when the host explicitly opts in
     * with [PylonConfig.anrAllowInRelease]. Everything else is downgraded to
     * [PylonAnrMode.ENHANCED] and the downgrade is visible in `anr.log`.
     */
    private fun resolveMode(context: Context): PylonAnrMode {
        val requested = PylonConfig.anrMode
        if (requested != PylonAnrMode.MAXIMUM) return requested

        val debuggable =
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable || PylonConfig.anrAllowInRelease) return requested

        PylonLog.i(
            anomaly.tag,
            "mode=${requested.wire} downgraded to ${PylonAnrMode.ENHANCED.wire}" +
                " | reason=non-debuggable build | anrAllowInRelease=false",
            fileName = anomaly.code
        )
        return PylonAnrMode.ENHANCED
    }

    /**
     * Chaining the printer needs the previous instance, and `Looper` has no
     * getter for it. When reflection is blocked (targetSdk 28+) the printer is
     * replaced anyway: losing another library's message logging is a much
     * smaller problem than losing ANR attribution.
     */
    private fun installMessageLogging() {
        if (!PylonConfig.anrMessageLoggingEnabled) return
        val looper = Looper.getMainLooper()
        val previous = readPrinter(looper)
        looper.setMessageLogging(
            Printer { message ->
                lastBeatAtMillis = SystemClock.uptimeMillis()
                recordMessage(message)
                previous?.println(message)
            }
        )
    }

    private fun readPrinter(looper: Looper): Printer? = runCatching {
        Looper::class.java
            .getDeclaredField("mLogging")
            .apply { isAccessible = true }
            .get(looper) as? Printer
    }.getOrNull()

    private fun recordMessage(message: String) {
        val index = messageCount
        messages[(index % MESSAGE_RING_SIZE).toInt()] =
            if (message.length <= MESSAGE_MAX_CHARS) message else message.take(MESSAGE_MAX_CHARS)
        messageCount = index + 1
        trackDispatch(message)
    }

    /**
     * Keeps the single message between its `>>>>>` and `<<<<<` lines.
     *
     * The printer runs on the main thread, so a dispatch line is always
     * followed by either its finish line or the stall. The watchdog can read
     * this without locking because it is only a hint for attribution.
     */
    private fun trackDispatch(message: String) {
        when {
            PylonAnrMessageParser.isDispatch(message) -> {
                pendingDispatch = PylonAnrMessageParser.parseDispatch(message)
                pendingLine = message.take(MESSAGE_MAX_CHARS)
                pendingSinceUptimeMillis = SystemClock.uptimeMillis()
            }

            PylonAnrMessageParser.isFinished(message) -> {
                pendingDispatch = null
                pendingLine = null
                pendingSinceUptimeMillis = 0L
            }
        }
    }

    /** Oldest first, so the last element is the message that started the stall. */
    private fun snapshotMessages(): List<String> {
        val count = messageCount
        val size = if (count < MESSAGE_RING_SIZE) count.toInt() else MESSAGE_RING_SIZE
        if (size == 0) return emptyList()

        val result = ArrayList<String>(size)
        for (offset in size - 1 downTo 0) {
            val slot = ((count - 1 - offset) % MESSAGE_RING_SIZE).toInt()
            messages[slot]?.let(result::add)
        }
        return result
    }

    /** Thread count from `/proc` (all native threads), not just Java threads. */
    private fun procThreadCount(): Int =
        File("/proc/self/task").list()?.size?.takeIf { it > 0 } ?: Thread.activeCount()

    private fun resolveProcessName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }
        }
        return runCatching {
            File("/proc/self/cmdline").readText().trim('\u0000', '\n', ' ')
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: context.packageName
    }
}
