package com.dk.pylon.tracking.anr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PylonAnrEpisodeTest {

    private val episode = PylonAnrEpisode(dedupMillis = 15_000L)

    private fun evaluate(nowMillis: Long, silenceMillis: Long): PylonAnrConfidence? =
        episode.evaluate(
            nowMillis = nowMillis,
            silenceMillis = silenceMillis,
            stallMillis = 3_000L,
            suspectMillis = 5_000L
        )

    @Test
    fun silenceBelowTheStallThresholdIsIgnored() {
        assertNull(evaluate(nowMillis = 10_000L, silenceMillis = 2_999L))
    }

    @Test
    fun crossingTheStallThresholdEmitsLongStall() {
        assertEquals(
            PylonAnrConfidence.LONG_STALL,
            evaluate(nowMillis = 10_000L, silenceMillis = 3_000L)
        )
    }

    @Test
    fun theSameEpisodeIsNotReportedTwice() {
        evaluate(nowMillis = 10_000L, silenceMillis = 3_000L)

        assertNull(evaluate(nowMillis = 11_000L, silenceMillis = 4_000L))
    }

    @Test
    fun reachingTheSuspectThresholdUpgradesTheSameEpisode() {
        assertEquals(
            PylonAnrConfidence.LONG_STALL,
            evaluate(nowMillis = 10_000L, silenceMillis = 3_000L)
        )
        assertEquals(
            PylonAnrConfidence.SUSPECTED,
            evaluate(nowMillis = 12_000L, silenceMillis = 5_000L)
        )
        assertNull(evaluate(nowMillis = 15_000L, silenceMillis = 8_000L))
    }

    @Test
    fun aNewEpisodeInsideTheDedupWindowIsDropped() {
        evaluate(nowMillis = 3_000L, silenceMillis = 3_000L)
        // Main thread recovered, then stalled again quickly: the system would
        // still be inside the same ANR window.
        assertNull(evaluate(nowMillis = 4_000L, silenceMillis = 500L))
        assertNull(evaluate(nowMillis = 7_000L, silenceMillis = 3_500L))
    }

    @Test
    fun aNewEpisodeAfterTheDedupWindowIsReported() {
        evaluate(nowMillis = 3_000L, silenceMillis = 3_000L)
        assertNull(evaluate(nowMillis = 4_000L, silenceMillis = 500L))

        assertEquals(
            PylonAnrConfidence.LONG_STALL,
            evaluate(nowMillis = 19_000L, silenceMillis = 3_000L)
        )
    }

    @Test
    fun aFreshEpisodeUpgradesDirectlyToSuspect() {
        assertEquals(
            PylonAnrConfidence.SUSPECTED,
            evaluate(nowMillis = 10_000L, silenceMillis = 6_000L)
        )
    }

    @Test
    fun confirmationClosesTheLadder() {
        evaluate(nowMillis = 10_000L, silenceMillis = 3_000L)

        assertTrue(episode.confirm(nowMillis = 12_000L))
        // A later tick must not downgrade or duplicate the confirmed entry.
        assertNull(
            episode.evaluate(
                nowMillis = 13_000L,
                silenceMillis = 6_000L,
                stallMillis = 3_000L,
                suspectMillis = 5_000L
            )
        )
        assertNull(
            episode.evaluate(
                nowMillis = 14_000L,
                silenceMillis = 7_000L,
                stallMillis = 3_000L,
                suspectMillis = 5_000L
            )
        )
        assertFalse(episode.confirm(nowMillis = 15_000L))
    }

    @Test
    fun aFastConfirmationBecomesConfirmedAWithoutAnEarlierEntry() {
        assertTrue(episode.confirm(nowMillis = 10_000L))

        // The confirmation itself is the entry, so no later tick may add one.
        assertNull(
            episode.evaluate(
                nowMillis = 10_000L,
                silenceMillis = 6_000L,
                stallMillis = 3_000L,
                suspectMillis = 5_000L
            )
        )
    }

    @Test
    fun confirmationOfADeduplicatedEpisodeIsDropped() {
        evaluate(nowMillis = 3_000L, silenceMillis = 3_000L)
        evaluate(nowMillis = 4_000L, silenceMillis = 500L)

        // The new episode is inside the 15s window, so confirming it must not
        // produce a second entry for the same user-visible freeze.
        assertFalse(episode.confirm(nowMillis = 7_000L))
    }

    @Test
    fun isConfirmedTracksTheCurrentEpisode() {
        assertFalse(episode.isConfirmed)
        evaluate(nowMillis = 10_000L, silenceMillis = 3_000L)
        assertFalse(episode.isConfirmed)

        assertTrue(episode.confirm(nowMillis = 12_000L))
        assertTrue(episode.isConfirmed)

        // A new episode closes the confirmation again.
        evaluate(nowMillis = 30_000L, silenceMillis = 500L)
        assertFalse(episode.isConfirmed)
    }
}
