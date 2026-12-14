package com.dk.pylon.log

import com.dk.pylon.PylonConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

class PylonLogTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Before
    fun setUp() {
        PylonConfig.logTraceDurationSeconds =
            PylonConfig.DEFAULT_LOG_TRACE_DURATION_SECONDS
        PylonLog.init(temporaryFolder.root)
    }

    @After
    fun tearDown() {
        PylonUncaughtExceptionHandler.resetForTest()
        PylonLog.resetForTest()
    }

    @Test
    fun writesToTheExplicitFileNameInsteadOfTheTag() {
        PylonLog.i("Api", "request", fileName = "network")
        PylonLog.i("Db", "query", fileName = "network")
        PylonLog.w("Api", "miss", fileName = "cache")
        PylonLog.flushPending()

        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val network = File(live, "network.log").readText()
        val cache = File(live, "cache.log").readText()

        assertTrue(network.contains("[I] [Api] request"))
        assertTrue(network.contains("[I] [Db] query"))
        assertTrue(cache.contains("[W] [Api] miss"))
        assertFalse(File(live, "Api.log").exists())
    }

    @Test
    fun defaultsToTheDefaultLogFileWhenFileNameIsOmitted() {
        PylonLog.i("Api", "no explicit file")
        PylonLog.flushPending()

        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val defaultFile = File(live, "${PylonLog.DEFAULT_FILE_NAME}.log")

        assertTrue(defaultFile.readText().contains("[I] [Api] no explicit file"))
        assertFalse(File(live, "Api.log").exists())
    }

    @Test
    fun buffersWritesUntilFlushPendingIsCalled() {
        PylonLog.i("Api", "buffered")

        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val defaultFile = File(live, "${PylonLog.DEFAULT_FILE_NAME}.log")
        assertFalse(defaultFile.exists())

        PylonLog.flushPending()

        assertTrue(defaultFile.readText().contains("buffered"))
    }

    @Test
    fun spillsToPendingFileWhenBufferExceedsMemoryLimit() {
        val chunk = "x".repeat(1024)
        repeat(PylonLog.MAX_PENDING_CHARS / chunk.length + 2) {
            PylonLog.i("Bulk", chunk)
        }

        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val pending = temporaryFolder.root
            .resolve(PylonLog.PENDING_DIR_NAME)
            .resolve("${PylonLog.DEFAULT_FILE_NAME}.log")

        assertTrue(pending.exists())
        assertTrue(pending.length() > 0L)
        assertFalse(File(live, "${PylonLog.DEFAULT_FILE_NAME}.log").exists())

        PylonLog.flushPending()

        assertTrue(File(live, "${PylonLog.DEFAULT_FILE_NAME}.log").readText().contains("Bulk"))
        assertFalse(pending.exists())
    }

    @Test
    fun flushPendingDropsEntriesOlderThanConfiguredTraceDuration() {
        PylonConfig.logTraceDurationSeconds = 60

        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val oldTimestamp = timeFormat.format(Date(System.currentTimeMillis() - 2 * 60 * 1000L))
        File(live, "${PylonLog.DEFAULT_FILE_NAME}.log")
            .writeText("$oldTimestamp [I] [Old] expired\n")

        PylonLog.i("New", "kept")
        PylonLog.flushPending()

        val text = File(live, "${PylonLog.DEFAULT_FILE_NAME}.log").readText()
        assertFalse(text.contains("expired"))
        assertTrue(text.contains("kept"))
    }

    @Test
    fun traceDurationIsClampedToOneSecond() {
        PylonConfig.logTraceDurationSeconds = 0
        assertEquals(1L, PylonConfig.logTraceDurationSeconds)
    }

    @Test
    fun jankThresholdIsClampedToOneMillisecond() {
        PylonConfig.jankThresholdMillis = 0
        assertEquals(1L, PylonConfig.jankThresholdMillis)
    }

    @Test
    fun flushAsyncArchivesWhenNoSchedulerIsRunning() {
        PylonLog.i("Event", "jank", fileName = "jank")
        PylonLog.flushAsync("jank")

        val archive = temporaryFolder.root.listFiles()
            .orEmpty()
            .firstOrNull { it.isDirectory && it.name.startsWith("jank_") }
        assertNotNull(archive)
        assertTrue(File(archive, "jank.log").readText().contains("jank"))
    }

    @Test
    fun flushWritesAttachmentsDirectlyIntoArchiveFolder() {
        PylonLog.i("Event", "leak context", fileName = "event")
        val info = "{\"v\":1,\"meta\":{\"anomaly\":\"ml\"}}"

        val archive = PylonLog.flush("ml", mapOf("info.log" to info))

        assertNotNull(archive)
        assertTrue(archive!!.name.startsWith("ml_"))
        assertEquals(info, File(archive, "info.log").readText())
        assertTrue(File(archive, "event.log").readText().contains("leak context"))
    }

    @Test
    fun flushAsyncCollectsLazyAttachmentsAndWritesInfoLog() {
        PylonLog.i("Event", "jank context", fileName = "jank")
        PylonLog.flushAsync("jank") {
            mapOf("info.log" to "{\"v\":1,\"reason\":\"frame_stall\"}")
        }

        val archive = temporaryFolder.root.listFiles()
            .orEmpty()
            .firstOrNull { it.isDirectory && it.name.startsWith("jank_") }
        assertNotNull(archive)
        assertTrue(File(archive, "info.log").readText().contains("frame_stall"))
    }

    @Test
    fun attachmentOnlyArchiveStillCreatesFolderWhenLiveLogsAreEmpty() {
        val info = "{\"v\":1}"

        val archive = PylonLog.flush("ml", mapOf("info.log" to info))

        assertNotNull(archive)
        assertEquals(info, File(archive!!, "info.log").readText())
    }

    @Test
    fun uncaughtExceptionArchivesLogsIntoCrashFolder() {
        val delegated = AtomicReference<Throwable?>()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
                delegated.set(throwable)
            }
            PylonUncaughtExceptionHandler.install()

            PylonLog.i("Event", "before crash", fileName = "event")
            PylonUncaughtExceptionHandler.uncaughtException(
                Thread.currentThread(),
                IllegalStateException("boom")
            )

            val jeFolder = temporaryFolder.root.listFiles()
                .orEmpty()
                .firstOrNull { it.isDirectory && it.name.startsWith("je_") }
            assertNotNull(jeFolder)
            assertTrue(File(jeFolder, "event.log").readText().contains("before crash"))
            assertTrue(File(jeFolder, "je.log").readText().contains("boom"))
            val info = File(jeFolder, "info.log")
            assertTrue(info.isFile)
            assertTrue(info.readText().contains("\"v\":1"))
            assertTrue(info.readText().contains("\"anomaly\":\"je\""))
            assertEquals("boom", delegated.get()?.message)
        } finally {
            PylonUncaughtExceptionHandler.resetForTest()
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test
    fun flushDropsOldEntriesAndArchivesRecentOnes() {
        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val oldTimestamp = timeFormat.format(Date(System.currentTimeMillis() - 6 * 60 * 1000L))
        File(live, "Legacy.log").writeText("$oldTimestamp [I] [Legacy] too old\n")

        PylonLog.i("Network", "recent", fileName = "network")

        val archive = PylonLog.flush("manual")

        assertNotNull(archive)
        assertTrue(archive!!.name.startsWith("manual_"))
        assertTrue(File(archive, "network.log").readText().contains("recent"))
        assertFalse(File(archive, "Legacy.log").exists())
        assertFalse(File(live, "network.log").exists())
        assertFalse(File(live, "Legacy.log").exists())
    }

    @Test
    fun flushReturnsNullWhenEverythingIsExpired() {
        val live = temporaryFolder.root.resolve(PylonLog.LIVE_DIR_NAME)
        val oldTimestamp = timeFormat.format(Date(System.currentTimeMillis() - 10 * 60 * 1000L))
        File(live, "Legacy.log").writeText("$oldTimestamp [I] [Legacy] too old\n")

        assertNull(PylonLog.flush("empty"))
        assertFalse(File(live, "Legacy.log").exists())
    }

    @Test
    fun anrArchivesOlderThanTheRetentionWindowAreDeleted() {
        PylonConfig.anrRetentionDays = 7
        val expired = temporaryFolder.root.resolve("anr_20200101_000000").apply {
            mkdirs()
            resolve("anr.log").writeText("expired\n")
        }
        val recent = temporaryFolder.root.resolve("anr_${folderStamp()}").apply {
            mkdirs()
            resolve("anr.log").writeText("recent\n")
        }

        // init() is the maintenance entry point, so a restart cleans up.
        PylonLog.init(temporaryFolder.root)

        assertFalse(expired.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun retentionDaysBelowOneDayAreClamped() {
        PylonConfig.anrRetentionDays = 0
        assertEquals(1L, PylonConfig.anrRetentionDays)
    }

    @Test
    fun archivesOfTypesWithoutRetentionAreKept() {
        val old = temporaryFolder.root.resolve("jank_20200101_000000").apply {
            mkdirs()
            resolve("jank.log").writeText("old\n")
        }

        PylonLog.init(temporaryFolder.root)

        assertTrue(old.exists())
    }

    private fun folderStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}
