package com.dk.pylon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class PylonConfigTest {

    @After
    fun tearDown() {
        PylonConfig.reset()
    }

    @Test
    fun jankFrameMultiplierClampsAndRejectsInvalidValues() {
        PylonConfig.jankFrameMultiplier = 1.5f
        assertEquals(1.5f, PylonConfig.jankFrameMultiplier)

        PylonConfig.jankFrameMultiplier = 0f
        assertEquals(0f, PylonConfig.jankFrameMultiplier)

        PylonConfig.jankFrameMultiplier = -1f
        assertEquals(
            PylonConfig.DEFAULT_JANK_FRAME_MULTIPLIER,
            PylonConfig.jankFrameMultiplier
        )

        PylonConfig.jankFrameMultiplier = Float.NaN
        assertEquals(
            PylonConfig.DEFAULT_JANK_FRAME_MULTIPLIER,
            PylonConfig.jankFrameMultiplier
        )

        PylonConfig.jankFrameMultiplier = 1000f
        assertEquals(100f, PylonConfig.jankFrameMultiplier)
    }

    @Test
    fun jankSummaryIntervalClampsNegativeValuesAndResets() {
        PylonConfig.jankSummaryIntervalSeconds = -5L
        assertEquals(0L, PylonConfig.jankSummaryIntervalSeconds)

        PylonConfig.jankSummaryIntervalSeconds = 30L
        assertEquals(30L, PylonConfig.jankSummaryIntervalSeconds)

        PylonConfig.reset()
        assertEquals(
            PylonConfig.DEFAULT_JANK_SUMMARY_INTERVAL_SECONDS,
            PylonConfig.jankSummaryIntervalSeconds
        )
        assertEquals(
            PylonConfig.DEFAULT_JANK_FRAME_MULTIPLIER,
            PylonConfig.jankFrameMultiplier
        )
    }
}
