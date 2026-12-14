package com.dk.pylon

/**
 * Global configuration model for the Pylon runtime.
 *
 * The host-facing configuration API will be built on top of this model. Until
 * then the same values can be changed through the content provider `config`
 * method, which keeps the host free of any `com.dk.pylon` reference.
 *
 * All classes in the library stay `internal`; only the future public
 * configuration facade will read and write these values.
 */
internal object PylonConfig {

    const val DEFAULT_LOG_TRACE_DURATION_SECONDS: Long = 5 * 60L
    const val DEFAULT_JANK_THRESHOLD_MILLIS: Long = 200L
    const val DEFAULT_JANK_FRAME_MULTIPLIER: Float = 2.0f
    const val DEFAULT_JANK_SUMMARY_INTERVAL_SECONDS: Long = 60L
    const val DEFAULT_ANR_RETENTION_DAYS: Long = 7L
    const val DEFAULT_ANR_STALL_THRESHOLD_MILLIS: Long = 3_000L
    const val DEFAULT_ANR_SUSPECT_THRESHOLD_MILLIS: Long = 5_000L
    const val DEFAULT_MEMORY_LEAK_WATCH_DELAY_MILLIS: Long = 10_000L
    const val DEFAULT_MEMORY_LEAK_COOLDOWN_MILLIS: Long = 30_000L

    /**
     * How long events stay in the live log files, in seconds.
     *
     * The 1-second flush loop removes everything older than this value and the
     * archive operation applies the same threshold. Values below 1 second are
     * clamped to 1 second.
     */
    @Volatile
    var logTraceDurationSeconds: Long = DEFAULT_LOG_TRACE_DURATION_SECONDS
        set(value) {
            field = value.coerceAtLeast(1L)
        }

    /**
     * UI-thread frame work or touch dispatch delay that is considered a real
     * main-thread stall, in milliseconds. Values below 1 ms are clamped to 1 ms.
     *
     * Frame drops caused only by GPU/present backpressure stay below this
     * threshold, so they are not reported as main-thread stalls. Frame jank
     * rate/summary uses [jankFrameMultiplier] separately.
     */
    @Volatile
    var jankThresholdMillis: Long = DEFAULT_JANK_THRESHOLD_MILLIS
        set(value) {
            field = value.coerceAtLeast(1L)
        }

    /**
     * Multiplier applied to the per-frame budget when classifying a frame as
     * jank for the frame summary. The default `2.0` treats a frame taking more
     * than two refresh intervals as jank. Zero is allowed as a test hook and
     * marks every frame as jank; negative or non-finite values fall back to the
     * default, and values above 100 are clamped.
     */
    @Volatile
    var jankFrameMultiplier: Float = DEFAULT_JANK_FRAME_MULTIPLIER
        set(value) {
            field = when {
                !value.isFinite() -> DEFAULT_JANK_FRAME_MULTIPLIER
                value < 0f -> DEFAULT_JANK_FRAME_MULTIPLIER
                else -> value.coerceAtMost(100f)
            }
        }

    /**
     * How often a cumulative `Frame summary` line is written for an active
     * window, in seconds. Zero disables periodic summaries; a final summary is
     * still emitted when the window is paused or destroyed. Negative values are
     * clamped to zero.
     */
    @Volatile
    var jankSummaryIntervalSeconds: Long = DEFAULT_JANK_SUMMARY_INTERVAL_SECONDS
        set(value) {
            field = value.coerceAtLeast(0L)
        }

    /**
     * How much ANR evidence may be collected. The watchdog always runs; the
     * higher levels add confirmation and intrusive techniques.
     *
     * Defaults to [PylonAnrMode.MAXIMUM] because Pylon is a development tool:
     * it is meant to run in debug builds where a SIGQUIT takeover and a guard
     * process are acceptable. [anrAllowInRelease] decides what happens when
     * the same code ends up in a non-debuggable build.
     */
    @Volatile
    var anrMode: PylonAnrMode = PylonAnrMode.MAXIMUM

    /**
     * Allows the intrusive ANR techniques in a non-debuggable build.
     *
     * Like LeakCanary, the expensive and process-wide parts of [PylonAnrMode.MAXIMUM]
     * (SIGQUIT takeover, ART trace hook, guard process) are meant for
     * development. When this stays `false` in a release build, the effective
     * mode is downgraded to [PylonAnrMode.ENHANCED] and the downgrade is
     * written to `anr.log`.
     */
    @Volatile
    var anrAllowInRelease: Boolean = false

    /**
     * How many days of `anr_<time>/` archives are kept. This is the only
     * retention knob the host has to think about; log lines inside the live
     * files follow [logTraceDurationSeconds].
     *
     * Values below 1 day are clamped to 1 day.
     */
    @Volatile
    var anrRetentionDays: Long = DEFAULT_ANR_RETENTION_DAYS
        set(value) {
            field = value.coerceAtLeast(1L)
        }

    /**
     * Main-thread silence that is already suspicious in the foreground, in
     * milliseconds. At this point a `long_stall` entry is written.
     *
     * Service ANRs scale this value by 3 and background stalls are not
     * collected in real time at all.
     */
    @Volatile
    var anrStallThresholdMillis: Long = DEFAULT_ANR_STALL_THRESHOLD_MILLIS
        set(value) {
            field = value.coerceAtLeast(100L)
        }

    /**
     * Silence that upgrades the current stall to `suspected`, in milliseconds.
     * Clamped to at least [anrStallThresholdMillis] when read.
     */
    @Volatile
    var anrSuspectThresholdMillis: Long = DEFAULT_ANR_SUSPECT_THRESHOLD_MILLIS
        set(value) {
            field = value.coerceAtLeast(100L)
        }

    /**
     * Whether `Looper.setMessageLogging` is used to record the messages the
     * main thread is about to dispatch.
     *
     * It is the only way to answer "what was it doing", but the platform builds
     * a string for every dispatched message while a printer is installed. Turn
     * it off when a profile shows the cost, at the price of losing the message
     * history in `anr.log`.
     *
     * Read once, when the ANR monitor is installed.
     */
    @Volatile
    var anrMessageLoggingEnabled: Boolean = true

    /**
     * Whether stalls are also collected while the process is in the
     * background.
     *
     * Background ANRs show no dialog and use much longer system budgets, so a
     * production tracker would drop them. Pylon is a development tool and
     * therefore keeps them by default, with background thresholds scaled up
     * and `tier: background` written into the record.
     */
    @Volatile
    var anrIncludeBackground: Boolean = true

    /**
     * Whether a stall is confirmed in-process (`confirmed_a`).
     *
     * Three probes are tried while the main thread is blocked:
     * `getProcessesInErrorState()` (public since API 24), the hidden
     * `RunningAppProcessInfo.notResponding` flag, and the CPU time the ART
     * `Signal Catcher` thread spent dumping a trace. All are best effort, so a
     * negative result never downgrades a record.
     *
     * The binder probe runs at most every [PylonAnrMonitor] confirmation
     * interval, and only after the suspect threshold. Turn it off when even
     * that traffic is unwanted.
     */
    @Volatile
    var anrConfirmInProcess: Boolean = true

    /**
     * Whether `ApplicationExitInfo` is reconciled on the next launch
     * (`confirmed_b`). Android 11+ only; older platforms skip the layer.
     *
     * When the system kills the process for an ANR, the history is the only
     * evidence that survives. Reconciliation writes one `anr.log` record per
     * previously unseen `REASON_ANR` death and saves the platform trace when
     * the device kept one.
     */
    @Volatile
    var anrExitInfoEnabled: Boolean = true

    /**
     * Enables the lightweight destroyed-component watcher (`ml` records).
     *
     * It never forces a GC or dumps the heap: destroyed Activities, Fragments
     * and Fragment views are held through weak references and checked on a
     * background thread after [memoryLeakWatchDelayMillis].
     */
    @Volatile
    var memoryLeakEnabled: Boolean = true

    /** How long a destroyed component stays watched before being reported. */
    @Volatile
    var memoryLeakWatchDelayMillis: Long = DEFAULT_MEMORY_LEAK_WATCH_DELAY_MILLIS
        set(value) {
            field = value.coerceAtLeast(1_000L)
        }

    /** Minimum interval between two `ml_*` archives. */
    @Volatile
    var memoryLeakCooldownMillis: Long = DEFAULT_MEMORY_LEAK_COOLDOWN_MILLIS
        set(value) {
            field = value.coerceAtLeast(0L)
        }

    internal fun reset() {
        logTraceDurationSeconds = DEFAULT_LOG_TRACE_DURATION_SECONDS
        jankThresholdMillis = DEFAULT_JANK_THRESHOLD_MILLIS
        jankFrameMultiplier = DEFAULT_JANK_FRAME_MULTIPLIER
        jankSummaryIntervalSeconds = DEFAULT_JANK_SUMMARY_INTERVAL_SECONDS
        anrMode = PylonAnrMode.MAXIMUM
        anrAllowInRelease = false
        anrRetentionDays = DEFAULT_ANR_RETENTION_DAYS
        anrStallThresholdMillis = DEFAULT_ANR_STALL_THRESHOLD_MILLIS
        anrSuspectThresholdMillis = DEFAULT_ANR_SUSPECT_THRESHOLD_MILLIS
        anrMessageLoggingEnabled = true
        anrIncludeBackground = true
        anrConfirmInProcess = true
        anrExitInfoEnabled = true
        memoryLeakEnabled = true
        memoryLeakWatchDelayMillis = DEFAULT_MEMORY_LEAK_WATCH_DELAY_MILLIS
        memoryLeakCooldownMillis = DEFAULT_MEMORY_LEAK_COOLDOWN_MILLIS
    }
}
