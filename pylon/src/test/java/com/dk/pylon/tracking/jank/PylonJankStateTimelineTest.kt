package com.dk.pylon.tracking.jank

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PylonJankStateTimelineTest {

    @Test
    fun recordsActivityFragmentAndClickInOrder() {
        val timeline = PylonUiStateTimeline()
        timeline.recordFragment(100L, "com.dk.demo.HomeFragment")
        timeline.recordActivity(200L, "com.dk.demo.MainActivity")
        timeline.recordClick(300L, "JankDemoButton")

        val early = timeline.snapshotAt(150L)
        assertEquals("com.dk.demo.HomeFragment", early?.fragment)
        assertNull(early?.activity)

        val afterActivity = timeline.snapshotAt(250L)
        assertEquals("com.dk.demo.MainActivity", afterActivity?.activity)
        assertEquals("com.dk.demo.HomeFragment", afterActivity?.fragment)

        val afterClick = timeline.snapshotNow()
        assertEquals("JankDemoButton", afterClick?.lastClick)
        assertEquals("com.dk.demo.MainActivity", afterClick?.activity)
    }

    @Test
    fun findsLatestStateAtOrBeforeFrameStart() {
        val timeline = PylonUiStateTimeline()
        timeline.recordActivity(100L, "Activity")
        timeline.recordFragment(200L, "FirstFragment")
        timeline.recordFragment(300L, "SecondFragment")

        assertEquals("FirstFragment", timeline.snapshotAt(250L)?.fragment)
        assertEquals("SecondFragment", timeline.snapshotAt(350L)?.fragment)
        assertEquals("SecondFragment", timeline.snapshotAt(999L)?.fragment)
        assertEquals("Activity", timeline.snapshotAt(50L)?.activity)
    }

    @Test
    fun clearsOnlyTheMatchingFragment() {
        val timeline = PylonUiStateTimeline()
        timeline.recordActivity(100L, "Activity")
        timeline.recordFragment(200L, "Fragment")
        timeline.clearFragment(300L, "OtherFragment")

        assertEquals("Fragment", timeline.snapshotNow()?.fragment)
        timeline.clearFragment(400L, "Fragment")
        assertNull(timeline.snapshotNow()?.fragment)
        assertEquals("Activity", timeline.snapshotNow()?.activity)
    }

    @Test
    fun sanitizesClickLabelsAndBoundsTimelineSize() {
        val timeline = PylonUiStateTimeline(maxEntries = 3)
        timeline.recordActivity(100L, "Activity")
        timeline.recordClick(200L, "Button|with\nnewline")
        assertEquals("Button/with newline", timeline.snapshotNow()?.lastClick)

        val longLabel = "x".repeat(200)
        timeline.recordClick(300L, longLabel)
        val clipped = timeline.snapshotNow()?.lastClick
        assertTrue(clipped != null && clipped.length == 80 && clipped.endsWith("…"))

        timeline.recordFragment(400L, "Fragment")
        timeline.recordClick(500L, "Last")
        assertEquals(3, timeline.size)
        assertEquals("Fragment", timeline.snapshotAt(450L)?.fragment)
    }

    @Test
    fun clearRemovesAllState() {
        val timeline = PylonUiStateTimeline()
        timeline.recordActivity(100L, "Activity")
        timeline.clear()

        assertEquals(0, timeline.size)
        assertNull(timeline.snapshotNow())
        assertNull(timeline.snapshotAt(200L))
    }
}
