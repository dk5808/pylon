package com.dk.pylon.tracking.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.ReferenceQueue

class PylonLeakRecordTest {

    @Test
    fun recordJsonContainsWatcherContextAndSuspects() {
        val target = Any()
        val queue = ReferenceQueue<Any>()
        val entry = PylonLeakWatcher.Entry(
            referent = target,
            key = "ml-1",
            type = "activity",
            className = "com.dk.demo.LeakyActivity",
            hostActivity = null,
            destroyedAtWallMillis = 1_000L,
            watchedAtUptimeMillis = 500L,
            queue = queue
        )

        val json = PylonLeakRecord.toJson(
            entry = entry,
            checkedAtWallMillis = 2_000L,
            retainedMillis = 1_500L,
            foregroundActivity = "com.dk.demo.MainActivity",
            pageStack = listOf("com.dk.demo.MainActivity"),
            lastClick = "View.click: back",
            suspects = listOf(
                PylonLeakSuspect(
                    kind = "handler",
                    chain = "MainLooper -> Runnable -> LeakyActivity",
                    site = "DetailActivity.kt:88",
                    confidence = "high"
                )
            )
        )

        assertTrue(json.startsWith("{\"v\":1,"))
        assertTrue(json.contains("\"type\":\"activity\""))
        assertTrue(json.contains("\"name\":\"com.dk.demo.LeakyActivity\""))
        assertTrue(json.contains("\"state\":\"suspect\""))
        assertTrue(json.contains("\"retainedMs\":1500"))
        assertTrue(json.contains("\"foreground\":\"com.dk.demo.MainActivity\""))
        assertTrue(json.contains("\"lastClick\":\"View.click: back\""))
        assertTrue(json.contains("\"kind\":\"handler\""))
        assertTrue(json.contains("\"site\":\"DetailActivity.kt:88\""))
        assertTrue(json.endsWith("]}"))
    }

    @Test
    fun watcherTracksAndRemovesEntries() {
        PylonLeakWatcher.resetForTest()
        val target = Any()
        val key = PylonLeakWatcher.watch(
            target = target,
            type = "activity",
            className = "com.dk.demo.LeakyActivity",
            hostActivity = null
        )
        assertNotNull(key)
        assertEquals(1, PylonLeakWatcher.sizeForTest())

        val due = PylonLeakWatcher.dueEntries(Long.MAX_VALUE / 2, 0L)
        assertEquals(1, due.size)
        assertEquals("ml-1", due[0].key)

        PylonLeakWatcher.remove(due[0])
        assertEquals(0, PylonLeakWatcher.sizeForTest())
    }
}
