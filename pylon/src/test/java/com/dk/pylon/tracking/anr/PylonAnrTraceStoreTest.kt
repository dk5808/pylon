package com.dk.pylon.tracking.anr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PylonAnrTraceStoreTest {

    @Test
    fun findsTheNativeTraceClosestToTheDeath() {
        val root = Files.createTempDirectory("pylon-anr-trace").toFile()
        try {
            val early = PylonAnrTraceStore.create(root, 1_000L, 10L).first
            early.writeText("early")
            val late = PylonAnrTraceStore.create(root, 200_000L, 20L).first
            late.writeText("late")

            assertEquals(
                "anr_trace/anr_1000_10.txt",
                PylonAnrTraceStore.findNativeNear(root, wallMillis = 1_100L)
            )
            assertEquals(
                "anr_trace/anr_200000_20.txt",
                PylonAnrTraceStore.findNativeNear(root, wallMillis = 199_000L)
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pathDoesNoFileIoAndSidecarMatchesTheTrace() {
        val root = Files.createTempDirectory("pylon-anr-trace").toFile()
        try {
            val (file, relative) = PylonAnrTraceStore.path(root, 1_000L, 10L)

            assertEquals("anr_trace/anr_1000_10.txt", relative)
            assertFalse(file.parentFile!!.exists())

            val sidecar = PylonAnrTraceStore.sidecarFile(root, relative)
            assertEquals("anr_1000_10.meta.json", sidecar.name)
            assertEquals("anr_trace", sidecar.parentFile!!.name)
            assertEquals(PylonAnrTraceStore.sidecarFile(file), sidecar)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pruneCountsSidecarsTowardRetentionAndSize() {
        val root = Files.createTempDirectory("pylon-anr-trace").toFile()
        try {
            val trace = PylonAnrTraceStore.create(root, 1_000L, 10L).first
            trace.writeText("trace")
            val sidecar = PylonAnrTraceStore.sidecarFile(trace)
            sidecar.writeText("{}")
            val old = 1_000L
            trace.setLastModified(old)
            sidecar.setLastModified(old)
            val removed = PylonAnrTraceStore.prune(root, retentionDays = 7, now = 60L * 24 * 60 * 60 * 1000)

            assertTrue(removed >= 2)
            assertFalse(trace.exists())
            assertFalse(sidecar.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ignoresSystemTracesAndOldDumps() {
        val root = Files.createTempDirectory("pylon-anr-trace").toFile()
        try {
            PylonAnrTraceStore.createSystem(root, 1_000L, 10L).first.writeText("system")
            PylonAnrTraceStore.create(root, 1_000L, 10L).first.writeText("native")

            // Only the native file may match.
            assertEquals(
                "anr_trace/anr_1000_10.txt",
                PylonAnrTraceStore.findNativeNear(root, wallMillis = 1_000L)
            )
            // Outside the tolerance window nothing is attached.
            assertNull(PylonAnrTraceStore.findNativeNear(root, wallMillis = 500_000L))
        } finally {
            root.deleteRecursively()
        }
    }
}
