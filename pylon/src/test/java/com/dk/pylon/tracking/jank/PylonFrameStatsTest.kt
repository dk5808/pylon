package com.dk.pylon.tracking.jank

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PylonFrameStatsTest {

    @Test
    fun accumulatesFrameStallAndDropCounters() {
        val stats = PylonFrameStats(startedAtNanos = 0L)
        val normalSample = sample(uiMs = 10, totalMs = 10)
        val normal = classify(normalSample, stallThresholdMillis = 200, frameMultiplier = 2f)
        val jankSample = sample(uiMs = 40, totalMs = 40, dropCount = 2)
        val jank = classify(jankSample, stallThresholdMillis = 200, frameMultiplier = 2f)
        val stallSample = sample(uiMs = 250, totalMs = 260, dropCount = 3)
        val stall = classify(stallSample, stallThresholdMillis = 200, frameMultiplier = 2f)

        stats.record(normalSample, normal)
        stats.record(jankSample, jank)
        stats.record(stallSample, stall)
        stats.recordInputStall()

        val summary = stats.snapshot(
            nowNanos = ms(10_000),
            activityName = "com.dk.demo.MainActivity",
            fragmentName = "com.dk.demo.HomeFragment",
            lastClick = "JankDemoButton",
            frameMultiplier = 2f,
            stallThresholdMillis = 200L
        )

        assertEquals(3L, summary.totalFrames)
        assertEquals(2L, summary.jankFrames)
        assertEquals(1L, summary.stallFrames)
        assertEquals(1L, summary.inputStalls)
        assertEquals(5L, summary.systemDrops)
        assertEquals(
            (normal.droppedFrames + jank.droppedFrames + stall.droppedFrames).toLong(),
            summary.droppedFrames
        )
        assertEquals(260L, summary.maxFrameMillis)
        assertEquals(250L, summary.maxUiMillis)
        assertEquals(10_000L, summary.windowMillis)
        assertEquals(40L, summary.p50Millis)
        assertEquals(300L, summary.p90Millis)
        assertEquals(300L, summary.p99Millis)
        assertEquals(17L, summary.budgetMillis)
        assertEquals(2f, summary.frameMultiplier)
        assertEquals(200L, summary.stallThresholdMillis)
        assertTrue(summary.jankRatePercent in 66.0..67.0)

        val message = summary.toLogMessage()
        assertTrue(
            message.startsWith(
                "Frame summary | activity=com.dk.demo.MainActivity" +
                    " | fragment=com.dk.demo.HomeFragment | lastClick=JankDemoButton" +
                    " | windowMs=10000"
            )
        )
        assertTrue(message.contains("| frames=3"))
        assertTrue(message.contains("| jankFrames=2"))
        assertTrue(message.contains("| jankRatePct=66.7"))
        assertTrue(message.contains("| stallFrames=1"))
        assertTrue(message.contains("| inputStalls=1"))
        assertTrue(message.contains("| maxFrameMs=260"))
        assertTrue(message.contains("| maxUiMs=250"))
    }

    @Test
    fun summaryEmissionResetsIntervalFramesButKeepsCumulativeTotals() {
        val stats = PylonFrameStats(startedAtNanos = 0L)
        val sample = sample(uiMs = 10)
        val classification = classify(sample, stallThresholdMillis = 200, frameMultiplier = 2f)

        stats.record(sample, classification)
        assertEquals(1L, stats.framesSinceLastSummary)

        stats.markSummaryEmitted()
        assertEquals(0L, stats.framesSinceLastSummary)
        assertEquals(1L, stats.totalFrames)

        stats.record(sample, classification)
        assertEquals(1L, stats.framesSinceLastSummary)
        assertEquals(2L, stats.totalFrames)
    }

    @Test
    fun handlesEmptyStatsAndInputOnlyStats() {
        val stats = PylonFrameStats(startedAtNanos = 0L)

        assertFalse(stats.hasData())
        val empty = stats.snapshot(
            nowNanos = ms(100),
            activityName = "Activity",
            fragmentName = null,
            lastClick = null,
            frameMultiplier = 2f,
            stallThresholdMillis = 200L
        )
        assertEquals(0L, empty.totalFrames)
        assertEquals(0L, empty.p50Millis)
        assertEquals(0L, empty.p90Millis)
        assertEquals(0L, empty.p99Millis)
        assertEquals(0.0, empty.jankRatePercent, 0.0)

        stats.recordInputStall()
        assertTrue(stats.hasData())
        assertEquals(1L, stats.inputStalls)
    }

    @Test
    fun histogramUsesFixedBucketsForPercentiles() {
        val histogram = PylonFrameHistogram()
        repeat(99) { histogram.record(ms(10)) }
        repeat(2) { histogram.record(ms(300)) }

        assertEquals(10L, histogram.percentile(0.50))
        assertEquals(10L, histogram.percentile(0.90))
        assertEquals(300L, histogram.percentile(0.99))
    }

    private fun classify(
        sample: PylonFrameSample,
        stallThresholdMillis: Long,
        frameMultiplier: Float
    ): PylonJankClassification = PylonJankClassifier.classify(
        sample = sample,
        stallThresholdMillis = stallThresholdMillis,
        frameMultiplier = frameMultiplier
    )

    private fun ms(value: Long): Long = value * NANOS_PER_MILLI

    private fun sample(
        uiMs: Long,
        totalMs: Long = uiMs,
        dropCount: Int = 0
    ): PylonFrameSample = PylonFrameSample(
        frameStartNanos = 1_000_000_000L,
        drawNanos = ms(uiMs),
        totalNanos = ms(totalMs),
        dropCountSinceLastInvocation = dropCount
    )
}
