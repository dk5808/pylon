package com.dk.pylon.tracking

import android.app.Activity
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonLog
import java.util.WeakHashMap
import kotlin.math.roundToLong

/**
 * Detects main-thread stalls that the user can actually perceive.
 *
 * Two rules keep idle screens and pure frame drops out of the jank log:
 *
 * 1. Frame work is read from [FrameMetrics], which only produces data for
 *    frames that were really rendered. An idle screen does not render, so a
 *    long wall-clock gap without frames is not treated as jank.
 * 2. A frame is only a main-thread stall when the UI-thread stages (input,
 *    animation, layout/measure, draw) exceed [PylonConfig.jankThresholdMillis].
 *    A frame that misses its deadline because of GPU/present backpressure is a
 *    dropped frame, not a main-thread stall, and is not logged as jank.
 *
 * Touch dispatch delay is measured as well: when the main thread is blocked
 * while the screen is idle, no frame is requested, but the first touch after
 * the block is dispatched late. That is the moment the user perceives the
 * stall, so the delay is logged as a jank.
 *
 * Frames are reported on a dedicated handler thread; the main thread only
 * registers and unregisters the window listeners. A detected stall writes
 * `jank.log` and archives the current logs into `pylon_log/jank_<time>/`;
 * archiving runs on the log executor because [PylonLog.flush] performs file
 * I/O.
 */
internal object PylonJankMonitor : Window.OnFrameMetricsAvailableListener {

    private val anomaly = PylonAnomaly.JANK

    /** Avoid archiving on every frame during a sustained slow period. */
    private const val ARCHIVE_COOLDOWN_MILLIS = 10_000L

    private const val DEFAULT_REFRESH_RATE = 60f
    private const val NANOS_PER_MILLI = 1_000_000.0

    private val lock = Any()

    /**
     * Windows with an attached listener, mapped to their refresh rate.
     * Weak keys make sure a destroyed Activity cannot be retained when the
     * platform skips a lifecycle callback.
     */
    private val windows = WeakHashMap<Window, Float>()

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var lastArchiveAtMillis: Long = -ARCHIVE_COOLDOWN_MILLIS

    fun start(activity: Activity) {
        val window = activity.window ?: return
        synchronized(lock) {
            if (windows.containsKey(window)) return
            val callbackHandler = ensureHandlerLocked()
            val refreshRate = refreshRateOf(activity)
            val attached = runCatching {
                window.addOnFrameMetricsAvailableListener(this, callbackHandler)
            }.isSuccess
            if (!attached) {
                if (windows.isEmpty()) stopHandlerLocked()
                return
            }
            windows[window] = refreshRate
        }
    }

    fun stop(activity: Activity) {
        val window = activity.window ?: return
        synchronized(lock) {
            if (windows.remove(window) == null) return
            runCatching { window.removeOnFrameMetricsAvailableListener(this) }
            if (windows.isEmpty()) stopHandlerLocked()
        }
    }

    /**
     * Logs a touch that waited too long for the main thread.
     *
     * Called from `Window.Callback.dispatchTouchEvent`; it must stay cheap
     * because it runs on the main thread. Returns `true` when a stall was
     * written, so the caller can report at most one stall per gesture.
     */
    fun reportInputDelay(eventTimeMillis: Long, activityName: String): Boolean {
        val delayMillis = SystemClock.uptimeMillis() - eventTimeMillis
        val thresholdMillis = PylonConfig.jankThresholdMillis
        if (delayMillis < thresholdMillis) return false

        PylonLog.w(
            anomaly.tag,
            "Input stall | delayMs=$delayMillis | thresholdMs=$thresholdMillis" +
                " | activity=$activityName",
            fileName = anomaly.code
        )
        archiveIfDue()
        return true
    }

    override fun onFrameMetricsAvailable(
        window: Window,
        frameMetrics: FrameMetrics,
        dropCountSinceLastInvocation: Int
    ) {
        // A tracking callback must never take down the host process.
        runCatching {
            handleFrameMetrics(window, frameMetrics, dropCountSinceLastInvocation)
        }
    }

    private fun handleFrameMetrics(
        window: Window,
        frameMetrics: FrameMetrics,
        dropCountSinceLastInvocation: Int
    ) {
        val refreshRate = synchronized(lock) { windows[window] } ?: return
        // The first frame of a window starts from a cold pipeline.
        if (frameMetrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) != 0L) return

        val inputNanos = frameMetrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
        val animationNanos = frameMetrics.getMetric(FrameMetrics.ANIMATION_DURATION)
        val layoutNanos = frameMetrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
        val drawNanos = frameMetrics.getMetric(FrameMetrics.DRAW_DURATION)
        val unknownNanos = frameMetrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)
        val syncNanos = frameMetrics.getMetric(FrameMetrics.SYNC_DURATION)
        val totalNanos = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)

        // Stages that run on the UI thread. SYNC_DURATION is deliberately not
        // included: it is mainly backpressure from the render thread and would
        // turn pure dropped frames into fake main-thread jank.
        val uiNanos = unknownNanos + inputNanos + animationNanos + layoutNanos + drawNanos
        val uiMillis = uiNanos / NANOS_PER_MILLI
        val thresholdMillis = PylonConfig.jankThresholdMillis
        if (uiMillis < thresholdMillis) return

        val totalMillis = totalNanos / NANOS_PER_MILLI
        val frameIntervalMillis = 1_000.0 / refreshRate
        val droppedFrames = (totalMillis / frameIntervalMillis).toInt() - 1

        PylonLog.w(
            anomaly.tag,
            buildString {
                append("Frame stall")
                append(" | uiMs=").append(uiMillis.roundToLong())
                append(" | inputMs=").append((inputNanos / NANOS_PER_MILLI).roundToLong())
                append(" | animationMs=").append((animationNanos / NANOS_PER_MILLI).roundToLong())
                append(" | layoutMs=").append((layoutNanos / NANOS_PER_MILLI).roundToLong())
                append(" | drawMs=").append((drawNanos / NANOS_PER_MILLI).roundToLong())
                append(" | syncMs=").append((syncNanos / NANOS_PER_MILLI).roundToLong())
                append(" | totalMs=").append(totalMillis.roundToLong())
                append(" | frameIntervalMs=").append(frameIntervalMillis.roundToLong())
                append(" | droppedFrames=").append(droppedFrames.coerceAtLeast(0))
                append(" | systemDrops=").append(dropCountSinceLastInvocation)
                append(" | refreshRate=").append(refreshRate)
                append(" | thresholdMs=").append(thresholdMillis)
            },
            fileName = anomaly.code
        )
        archiveIfDue()
    }

    private fun archiveIfDue() {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            if (now - lastArchiveAtMillis < ARCHIVE_COOLDOWN_MILLIS) return
            lastArchiveAtMillis = now
        }
        // Never do file I/O on the frame-callback or main thread.
        PylonLog.flushAsync(anomaly.code)
    }

    private fun ensureHandlerLocked(): Handler {
        handler?.let { return it }
        val thread = HandlerThread("pylon-jank").apply { start() }
        handlerThread = thread
        return Handler(thread.looper).also { handler = it }
    }

    private fun stopHandlerLocked() {
        handler = null
        handlerThread?.quitSafely()
        handlerThread = null
    }

    private fun refreshRateOf(activity: Activity): Float {
        val rate = runCatching {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.refreshRate
        }.getOrDefault(DEFAULT_REFRESH_RATE)
        return if (rate.isFinite() && rate > 1f) rate else DEFAULT_REFRESH_RATE
    }
}
