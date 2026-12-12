package com.dk.pylon.tracking.anr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
