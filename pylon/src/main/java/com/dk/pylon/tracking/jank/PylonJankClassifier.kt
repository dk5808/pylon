package com.dk.pylon.tracking.jank

import kotlin.math.roundToLong

internal data class PylonJankClassification(
    val isMainThreadStall: Boolean,
    val isJank: Boolean,
    val budgetNanos: Long,
    val overrunNanos: Long,
    val droppedFrames: Int
)

/**
 * Pure jank classification.
 *
 * Two separate rules are kept on purpose:
 * - main-thread stall: UI stages only ([PylonFrameSample.uiNanos]) exceed the
 *   absolute stall threshold, so pure GPU/render-thread drops are not logged as
 *   main-thread stalls;
 * - frame jank: UI stages plus SYNC_DURATION exceed the per-frame budget
 *   multiplied by the heuristic multiplier, which gives a JankStats-like
 *   smoothness signal without mixing it into the stall log.
 */
internal object PylonJankClassifier {

    const val DEFAULT_REFRESH_RATE: Float = 60f
    const val DEFAULT_FRAME_MULTIPLIER: Float = 2f

    fun classify(
        sample: PylonFrameSample,
        stallThresholdMillis: Long,
        frameMultiplier: Float
    ): PylonJankClassification {
        val budgetNanos = frameBudgetNanos(sample)
        val multiplier = when {
            !frameMultiplier.isFinite() -> DEFAULT_FRAME_MULTIPLIER
            frameMultiplier < 0f -> DEFAULT_FRAME_MULTIPLIER
            else -> frameMultiplier
        }
        val uiNanos = sample.uiNanos
        val frameUiNanos = sample.frameUiNanos
        val isJank = if (multiplier == 0f) {
            true
        } else {
            frameUiNanos.toDouble() > budgetNanos.toDouble() * multiplier
        }
        val thresholdNanos = stallThresholdMillis.coerceAtLeast(1L) * NANOS_PER_MILLI
        val isMainThreadStall = uiNanos >= thresholdNanos
        val overrunNanos = (frameUiNanos - budgetNanos).coerceAtLeast(0L)
        val droppedFrames = droppedFrames(
            totalNanos = sample.totalNanos.coerceAtLeast(0L),
            budgetNanos = budgetNanos
        )
        return PylonJankClassification(
            isMainThreadStall = isMainThreadStall,
            isJank = isJank,
            budgetNanos = budgetNanos,
            overrunNanos = overrunNanos,
            droppedFrames = droppedFrames
        )
    }

    fun frameBudgetNanos(sample: PylonFrameSample): Long {
        if (sample.deadlineNanos > 0L) return sample.deadlineNanos
        val refreshRate = normalizeRefreshRate(sample.refreshRate)
        return (NANOS_PER_SECOND.toDouble() / refreshRate)
            .roundToLong()
            .coerceAtLeast(1L)
    }

    /**
     * Frames missed relative to the frame budget. A frame that finishes exactly
     * on budget misses none; any overshoot costs at least one frame.
     */
    fun droppedFrames(totalNanos: Long, budgetNanos: Long): Int {
        if (totalNanos <= 0L || budgetNanos <= 0L) return 0
        val intervals = ((totalNanos - 1L) / budgetNanos) + 1L
        return (intervals - 1L)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
    }

    fun normalizeRefreshRate(refreshRate: Float): Float =
        if (refreshRate.isFinite() && refreshRate > 1f) refreshRate else DEFAULT_REFRESH_RATE
}
