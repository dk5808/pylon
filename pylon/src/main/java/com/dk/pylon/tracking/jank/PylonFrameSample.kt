package com.dk.pylon.tracking.jank

import kotlin.math.roundToLong

internal const val NANOS_PER_MILLI: Long = 1_000_000L
internal const val NANOS_PER_SECOND: Long = 1_000_000_000L

internal fun nanosToMillisRounded(nanos: Long): Long =
    (nanos.coerceAtLeast(0L).toDouble() / NANOS_PER_MILLI).roundToLong()

/**
 * Snapshot of one rendered frame, decoupled from Android's [android.view.FrameMetrics]
 * so the classification and aggregation logic stays unit-testable.
 */
internal data class PylonFrameSample(
    val frameStartNanos: Long,
    val unknownNanos: Long = 0L,
    val inputNanos: Long = 0L,
    val animationNanos: Long = 0L,
    val layoutNanos: Long = 0L,
    val drawNanos: Long = 0L,
    val syncNanos: Long = 0L,
    val totalNanos: Long = 0L,
    val commandIssueNanos: Long = 0L,
    val swapBuffersNanos: Long = 0L,
    val gpuNanos: Long = 0L,
    val deadlineNanos: Long = 0L,
    val dropCountSinceLastInvocation: Int = 0,
    val refreshRate: Float = PylonJankClassifier.DEFAULT_REFRESH_RATE,
    val firstDrawFrame: Boolean = false
) {
    /** Stages executed on the UI thread, excluding render-thread backpressure. */
    val uiNanos: Long
        get() = unknownNanos + inputNanos + animationNanos + layoutNanos + drawNanos

    /** UI-thread work plus waiting for the render thread; used for smoothness. */
    val frameUiNanos: Long
        get() = uiNanos + syncNanos
}
