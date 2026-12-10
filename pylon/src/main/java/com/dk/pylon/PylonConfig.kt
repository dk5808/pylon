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
     * jank, in milliseconds. Values below 1 ms are clamped to 1 ms.
     *
     * Frame drops caused only by GPU/present backpressure stay below this
     * threshold, so they are not reported as main-thread jank.
     */
    @Volatile
    var jankThresholdMillis: Long = DEFAULT_JANK_THRESHOLD_MILLIS
        set(value) {
            field = value.coerceAtLeast(1L)
        }

    internal fun reset() {
        logTraceDurationSeconds = DEFAULT_LOG_TRACE_DURATION_SECONDS
        jankThresholdMillis = DEFAULT_JANK_THRESHOLD_MILLIS
    }
}
