package com.dk.pylon.tracking

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.FrameMetrics
import android.view.Window
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonDeviceInfo
import com.dk.pylon.log.PylonLog
import com.dk.pylon.tracking.jank.NANOS_PER_SECOND
import com.dk.pylon.tracking.jank.PylonFrameSample
import com.dk.pylon.tracking.jank.PylonFrameStats
import com.dk.pylon.tracking.jank.PylonJankClassification
import com.dk.pylon.tracking.jank.PylonJankClassifier
import com.dk.pylon.tracking.jank.PylonJankStateTracker
import com.dk.pylon.tracking.jank.nanosToMillisRounded
import java.util.WeakHashMap
import kotlin.math.roundToLong

/**
 * Detects main-thread stalls that the user can actually perceive and keeps
 * per-window frame summary statistics.
 *
 * Two rules keep idle screens and pure frame drops out of the stall log:
 *
 * 1. Frame work is read from [FrameMetrics], which only produces data for
 *    frames that were really rendered. An idle screen does not render, so a
 *    long wall-clock gap without frames is not treated as jank.
 * 2. A frame is only a main-thread stall when the UI-thread stages (input,
 *    animation, layout/measure, draw) exceed [PylonConfig.jankThresholdMillis].
 *    A frame that misses its deadline because of GPU/present backpressure is a
 *    dropped frame, not a main-thread stall, and is not logged as a stall.
 *
 * Frame summary statistics separately classify a frame as jank when the UI
 * frame work (including SYNC_DURATION) exceeds the per-frame budget multiplied
 * by [PylonConfig.jankFrameMultiplier]. This adds a smoothness/jank-rate view
 * without changing the main-thread stall definition above.
 *
 * Touch dispatch delay is measured as well: when the main thread is blocked
 * while the screen is idle, no frame is requested, but the first touch after
 * the block is dispatched late. That is the moment the user perceives the
 * stall, so the delay is logged as an input stall.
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

    private val lock = Any()

    /**
     * Windows with an attached listener. Entries only keep strings/counters
     * and a display id, never the Activity or Window, so weak keys remain
     * collectible when a lifecycle callback is skipped.
     */
    private val windows = WeakHashMap<Window, WindowEntry>()

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    @Volatile
    private var lastArchiveAtMillis: Long = -ARCHIVE_COOLDOWN_MILLIS

    private class WindowEntry(
        val activityName: String,
        val displayId: Int,
        @Volatile var refreshRate: Float,
        val listenerAddedNanos: Long
    ) {
        val lock = Any()
        val stats = PylonFrameStats(listenerAddedNanos)
        var lastFrameStartNanos: Long = Long.MIN_VALUE
        var lastSummaryNanos: Long = listenerAddedNanos
        var closed: Boolean = false
    }

    fun start(activity: Activity) {
        val window = activity.window ?: return
        val activityName = activity.javaClass.name
        synchronized(lock) {
            if (windows.containsKey(window)) return
            val callbackHandler = ensureHandlerLocked()
            val display = displayOf(activity)
            val displayId = display?.displayId ?: Display.DEFAULT_DISPLAY
            val refreshRate = PylonJankClassifier.normalizeRefreshRate(
                readRefreshRate(display) ?: 0f
            )
            val listenerAddedNanos = System.nanoTime()
            PylonJankStateTracker.onActivityResumed(window, activityName)
            val attached = runCatching {
                window.addOnFrameMetricsAvailableListener(this, callbackHandler)
            }.isSuccess
            if (!attached) {
                PylonJankStateTracker.clear(window)
                if (windows.isEmpty()) stopHandlerLocked()
                return
            }
            windows[window] = WindowEntry(
                activityName = activityName,
                displayId = displayId,
                refreshRate = refreshRate,
                listenerAddedNanos = listenerAddedNanos
            )
            ensureDisplayListenerLocked(activity)
        }
    }

    fun stop(activity: Activity) {
        val window = activity.window ?: return
        val entry: WindowEntry
        synchronized(lock) {
            entry = windows.remove(window) ?: return
            runCatching { window.removeOnFrameMetricsAvailableListener(this) }
            if (windows.isEmpty()) stopHandlerLocked()
        }
        val summary = finishEntry(entry, window)
        if (summary != null) {
            PylonLog.i(anomaly.tag, summary, fileName = anomaly.code)
        }
        PylonJankStateTracker.clear(window)
    }

    /**
     * Logs a touch that waited too long for the main thread.
     *
     * Called from `Window.Callback.dispatchTouchEvent`; it must stay cheap
     * because it runs on the main thread. Returns `true` when a stall was
     * written, so the caller can report at most one stall per gesture.
     */
    fun reportInputDelay(activity: Activity, eventTimeMillis: Long): Boolean {
        val window = activity.window ?: return false
        val delayMillis = SystemClock.uptimeMillis() - eventTimeMillis
        val thresholdMillis = PylonConfig.jankThresholdMillis
        if (delayMillis < thresholdMillis) return false

        val state = PylonJankStateTracker.snapshotNow(window)
        val activityName = state?.activity ?: activity.javaClass.name
        PylonLog.w(
            anomaly.tag,
            buildString {
                append("Input stall | delayMs=").append(delayMillis)
                append(" | thresholdMs=").append(thresholdMillis)
                append(" | activity=").append(activityName)
                state?.fragment?.let { append(" | fragment=").append(it) }
                state?.lastClick?.let { append(" | lastClick=").append(it) }
            },
            fileName = anomaly.code
        )
        val entry = synchronized(lock) { windows[window] }
        if (entry != null) {
            synchronized(entry.lock) {
                if (!entry.closed) entry.stats.recordInputStall(entry.refreshRate)
            }
        }
        archiveIfDue("input_stall")
        return true
    }

    override fun onFrameMetricsAvailable(
        window: Window,
        frameMetrics: FrameMetrics,
        dropCountSinceLastInvocation: Int
    ) {
        // A tracking callback must never take down the host process.
        runCatching {
            val entry = synchronized(lock) { windows[window] } ?: return
            synchronized(entry.lock) {
                if (entry.closed) return
                handleFrameMetricsLocked(window, entry, frameMetrics, dropCountSinceLastInvocation)
            }
        }
    }

    private fun handleFrameMetricsLocked(
        window: Window,
        entry: WindowEntry,
        frameMetrics: FrameMetrics,
        dropCountSinceLastInvocation: Int
    ) {
        // The first frame of a window starts from a cold pipeline.
        if (frameMetrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) != 0L) return

        val nowNanos = System.nanoTime()
        val totalNanos = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION).coerceAtLeast(0L)
        val frameStartNanos = frameStartNanos(frameMetrics, totalNanos, nowNanos)
        if (frameStartNanos < entry.listenerAddedNanos) return
        if (frameStartNanos <= entry.lastFrameStartNanos) return
        entry.lastFrameStartNanos = frameStartNanos

        val sample = readSample(
            frameMetrics = frameMetrics,
            refreshRate = entry.refreshRate,
            dropCountSinceLastInvocation = dropCountSinceLastInvocation,
            frameStartNanos = frameStartNanos,
            totalNanos = totalNanos
        )
        val classification = PylonJankClassifier.classify(
            sample = sample,
            stallThresholdMillis = PylonConfig.jankThresholdMillis,
            frameMultiplier = PylonConfig.jankFrameMultiplier
        )
        entry.stats.record(sample, classification)

        if (classification.isMainThreadStall) {
            logFrameStall(window, entry, sample, classification)
            archiveIfDue("frame_stall")
        }
        maybeLogPeriodicSummaryLocked(window, entry, nowNanos)
    }

    private fun readSample(
        frameMetrics: FrameMetrics,
        refreshRate: Float,
        dropCountSinceLastInvocation: Int,
        frameStartNanos: Long,
        totalNanos: Long
    ): PylonFrameSample {
        val deadlineNanos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            frameMetrics.getMetric(FrameMetrics.DEADLINE).coerceAtLeast(0L)
        } else {
            0L
        }
        val gpuNanos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            frameMetrics.getMetric(FrameMetrics.GPU_DURATION).coerceAtLeast(0L)
        } else {
            0L
        }
        return PylonFrameSample(
            frameStartNanos = frameStartNanos,
            unknownNanos = frameMetrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION).coerceAtLeast(0L),
            inputNanos = frameMetrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION).coerceAtLeast(0L),
            animationNanos = frameMetrics.getMetric(FrameMetrics.ANIMATION_DURATION).coerceAtLeast(0L),
            layoutNanos = frameMetrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION).coerceAtLeast(0L),
            drawNanos = frameMetrics.getMetric(FrameMetrics.DRAW_DURATION).coerceAtLeast(0L),
            syncNanos = frameMetrics.getMetric(FrameMetrics.SYNC_DURATION).coerceAtLeast(0L),
            totalNanos = totalNanos,
            commandIssueNanos = frameMetrics
                .getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
                .coerceAtLeast(0L),
            swapBuffersNanos = frameMetrics
                .getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
                .coerceAtLeast(0L),
            gpuNanos = gpuNanos,
            deadlineNanos = deadlineNanos,
            dropCountSinceLastInvocation = dropCountSinceLastInvocation.coerceAtLeast(0),
            refreshRate = PylonJankClassifier.normalizeRefreshRate(refreshRate)
        )
    }

    private fun frameStartNanos(
        frameMetrics: FrameMetrics,
        totalNanos: Long,
        nowNanos: Long
    ): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intendedVsync = frameMetrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            if (intendedVsync > 0L) return intendedVsync
            val vsync = frameMetrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
            if (vsync > 0L) return vsync
        }
        return nowNanos - totalNanos
    }

    private fun logFrameStall(
        window: Window,
        entry: WindowEntry,
        sample: PylonFrameSample,
        classification: PylonJankClassification
    ) {
        val thresholdMillis = PylonConfig.jankThresholdMillis
        val frameIntervalMillis = (1_000.0 / sample.refreshRate).roundToLong()
        val state = PylonJankStateTracker.snapshotAt(window, sample.frameStartNanos)
        val activityName = state?.activity ?: entry.activityName

        PylonLog.w(
            anomaly.tag,
            buildString {
                append("Frame stall")
                append(" | uiMs=").append(nanosToMillisRounded(sample.uiNanos))
                append(" | inputMs=").append(nanosToMillisRounded(sample.inputNanos))
                append(" | animationMs=").append(nanosToMillisRounded(sample.animationNanos))
                append(" | layoutMs=").append(nanosToMillisRounded(sample.layoutNanos))
                append(" | drawMs=").append(nanosToMillisRounded(sample.drawNanos))
                append(" | syncMs=").append(nanosToMillisRounded(sample.syncNanos))
                append(" | totalMs=").append(nanosToMillisRounded(sample.totalNanos))
                append(" | frameIntervalMs=").append(frameIntervalMillis)
                append(" | droppedFrames=").append(classification.droppedFrames)
                append(" | systemDrops=").append(sample.dropCountSinceLastInvocation)
                append(" | refreshRate=").append(sample.refreshRate)
                append(" | thresholdMs=").append(thresholdMillis)
                append(" | budgetMs=").append(nanosToMillisRounded(classification.budgetNanos))
                append(" | overrunMs=").append(nanosToMillisRounded(classification.overrunNanos))
                append(" | activity=").append(activityName)
                state?.fragment?.let { append(" | fragment=").append(it) }
                state?.lastClick?.let { append(" | lastClick=").append(it) }
            },
            fileName = anomaly.code
        )
    }

    private fun maybeLogPeriodicSummaryLocked(
        window: Window,
        entry: WindowEntry,
        nowNanos: Long
    ) {
        val intervalSeconds = PylonConfig.jankSummaryIntervalSeconds
        if (intervalSeconds <= 0L) return
        if (entry.stats.framesSinceLastSummary <= 0L) return
        val safeSeconds = intervalSeconds.coerceAtMost(Long.MAX_VALUE / NANOS_PER_SECOND)
        val intervalNanos = safeSeconds * NANOS_PER_SECOND
        if (nowNanos - entry.lastSummaryNanos < intervalNanos) return

        val message = buildSummaryLocked(window, entry, nowNanos)
        entry.stats.markSummaryEmitted()
        entry.lastSummaryNanos = nowNanos
        PylonLog.i(anomaly.tag, message, fileName = anomaly.code)
    }

    private fun finishEntry(entry: WindowEntry, window: Window): String? =
        synchronized(entry.lock) {
            if (entry.closed) {
                null
            } else {
                entry.closed = true
                if (entry.stats.hasData()) {
                    val message = buildSummaryLocked(window, entry, System.nanoTime())
                    entry.stats.markSummaryEmitted()
                    message
                } else {
                    null
                }
            }
        }

    private fun buildSummaryLocked(
        window: Window,
        entry: WindowEntry,
        nowNanos: Long
    ): String {
        val state = PylonJankStateTracker.snapshotNow(window)
        return entry.stats.snapshot(
            nowNanos = nowNanos,
            activityName = state?.activity ?: entry.activityName,
            fragmentName = state?.fragment,
            lastClick = state?.lastClick,
            frameMultiplier = PylonConfig.jankFrameMultiplier,
            stallThresholdMillis = PylonConfig.jankThresholdMillis
        ).toLogMessage()
    }

    private fun archiveIfDue(reason: String) {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            if (now - lastArchiveAtMillis < ARCHIVE_COOLDOWN_MILLIS) return
            lastArchiveAtMillis = now
        }
        // Never do file I/O or device/proc reads on the frame-callback or main thread.
        PylonLog.flushAsync(anomaly.code) {
            PylonDeviceInfo.attachment(anomaly, reason)
        }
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
        val listener = displayListener
        val manager = displayManager
        displayListener = null
        displayManager = null
        if (listener != null && manager != null) {
            runCatching { manager.unregisterDisplayListener(listener) }
        }
    }

    private fun ensureDisplayListenerLocked(activity: Activity) {
        if (displayListener != null) return
        val manager = activity.applicationContext
            .getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) {
                updateRefreshRateForDisplay(displayId, null)
            }

            override fun onDisplayChanged(displayId: Int) {
                val display = runCatching { manager.getDisplay(displayId) }.getOrNull()
                updateRefreshRateForDisplay(displayId, readRefreshRate(display))
            }
        }
        val registered = runCatching {
            manager.registerDisplayListener(listener, Handler(activity.mainLooper))
        }.isSuccess
        if (registered) {
            displayManager = manager
            displayListener = listener
        }
    }

    private fun updateRefreshRateForDisplay(displayId: Int, refreshRate: Float?) {
        val normalized = PylonJankClassifier.normalizeRefreshRate(refreshRate ?: 0f)
        synchronized(lock) {
            windows.values.forEach { entry ->
                if (entry.displayId == displayId) {
                    entry.refreshRate = normalized
                }
            }
        }
    }

    private fun displayOf(activity: Activity): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        }

    @Suppress("DEPRECATION")
    private fun readRefreshRate(display: Display?): Float? {
        if (display == null) return null
        return runCatching {
            display.mode?.refreshRate ?: display.refreshRate
        }.getOrNull()
    }
}
