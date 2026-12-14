package com.dk.pylon.tracking.jank

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToLong

class PylonJankClassifierTest {

    @Test
    fun classifiesJankAgainstTwoFrameBudgetsAt60Hz() {
        val justUnder = PylonJankClassifier.classify(
            sample(uiNanos = ms(33)),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )
        val over = PylonJankClassifier.classify(
            sample(uiNanos = ms(34)),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )

        assertFalse(justUnder.isJank)
        assertTrue(over.isJank)
        assertEquals((1_000_000_000.0 / 60.0).roundToLong(), over.budgetNanos)
    }

    @Test
    fun usesHigherRefreshRateBudgetAt120Hz() {
        val at60 = PylonJankClassifier.classify(
            sample(uiNanos = ms(20), refreshRate = 60f),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )
        val at120 = PylonJankClassifier.classify(
            sample(uiNanos = ms(20), refreshRate = 120f),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )

        assertFalse(at60.isJank)
        assertTrue(at120.isJank)
    }

    @Test
    fun zeroMultiplierMarksEveryFrameAsJank() {
        val result = PylonJankClassifier.classify(
            sample(uiNanos = ms(1)),
            stallThresholdMillis = 200L,
            frameMultiplier = 0f
        )

        assertTrue(result.isJank)
    }

    @Test
    fun invalidMultiplierFallsBackToDefault() {
        val result = PylonJankClassifier.classify(
            sample(uiNanos = ms(34)),
            stallThresholdMillis = 200L,
            frameMultiplier = Float.NaN
        )

        assertTrue(result.isJank)
    }

    @Test
    fun mainThreadStallUsesUiStagesAtThreshold() {
        val atThreshold = PylonJankClassifier.classify(
            sample(uiNanos = ms(200)),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )
        val belowThreshold = PylonJankClassifier.classify(
            sample(uiNanos = ms(199)),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )

        assertTrue(atThreshold.isMainThreadStall)
        assertFalse(belowThreshold.isMainThreadStall)
    }

    @Test
    fun syncBackpressureCountsAsFrameJankButNotMainThreadStall() {
        val result = PylonJankClassifier.classify(
            sample(uiNanos = ms(5), syncNanos = ms(500), totalNanos = ms(520)),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )

        assertFalse(result.isMainThreadStall)
        assertTrue(result.isJank)
        assertEquals(ms(505) - result.budgetNanos, result.overrunNanos)
    }

    @Test
    fun deadlineOverridesRefreshRateBudgetWhenAvailable() {
        val result = PylonJankClassifier.classify(
            sample(
                uiNanos = ms(150),
                refreshRate = 60f,
                deadlineNanos = ms(100)
            ),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )

        assertEquals(ms(100), result.budgetNanos)
        assertFalse(result.isJank)
        assertEquals(ms(50), result.overrunNanos)
    }

    @Test
    fun invalidRefreshRateFallsBackTo60Hz() {
        val result = PylonJankClassifier.classify(
            sample(uiNanos = ms(10), refreshRate = 0f),
            stallThresholdMillis = 200L,
            frameMultiplier = 2f
        )

        assertTrue(result.budgetNanos in ms(16)..ms(17))
    }

    @Test
    fun droppedFramesRoundUpAnyOvershoot() {
        assertEquals(0, PylonJankClassifier.droppedFrames(ms(10), ms(10)))
        assertEquals(1, PylonJankClassifier.droppedFrames(ms(11), ms(10)))
        assertEquals(1, PylonJankClassifier.droppedFrames(ms(20), ms(10)))
        assertEquals(2, PylonJankClassifier.droppedFrames(ms(21), ms(10)))
        assertEquals(0, PylonJankClassifier.droppedFrames(0L, ms(10)))
        assertEquals(0, PylonJankClassifier.droppedFrames(ms(10), 0L))
    }

    private fun ms(value: Long): Long = value * NANOS_PER_MILLI

    private fun sample(
        uiNanos: Long = ms(10),
        syncNanos: Long = 0L,
        totalNanos: Long = uiNanos + syncNanos,
        refreshRate: Float = 60f,
        deadlineNanos: Long = 0L
    ): PylonFrameSample = PylonFrameSample(
        frameStartNanos = 1_000_000_000L,
        drawNanos = uiNanos,
        syncNanos = syncNanos,
        totalNanos = totalNanos,
        deadlineNanos = deadlineNanos,
        refreshRate = refreshRate
    )
}
