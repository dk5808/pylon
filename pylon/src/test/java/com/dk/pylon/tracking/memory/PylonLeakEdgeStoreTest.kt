package com.dk.pylon.tracking.memory

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PylonLeakEdgeStoreTest {

    private class LeakyTarget
    private class Holder {
        @JvmField
        var ref: Any? = null
    }

    private object StaticHolder {
        @JvmField
        var ref: Any? = null
    }

    private class CapturingRunnable(
        @JvmField
        val target: Any
    ) : Runnable {
        override fun run() = Unit
    }

    @Before
    fun setUp() {
        PylonLeakEdgeStore.clearForTest()
    }

    @After
    fun tearDown() {
        StaticHolder.ref = null
        PylonLeakEdgeStore.clearForTest()
    }

    @Test
    fun staticFieldEdgeIsVerifiedAndReportedAsHighConfidence() {
        val target = LeakyTarget()
        StaticHolder.ref = target
        PylonLeakEdgeStore.recordStaticField(
            owner = StaticHolder::class.java.name,
            field = "ref",
            value = target,
            site = "Test.kt:10"
        )

        val suspects = PylonLeakEdgeStore.findSuspects(target)

        assertTrue(suspects.any {
            it.kind == "static_field" &&
                it.confidence == "high" &&
                it.chain.contains("StaticHolder.ref") &&
                it.site == "Test.kt:10"
        })
    }

    @Test
    fun staleStaticFieldEdgeIsNotReported() {
        val target = LeakyTarget()
        StaticHolder.ref = target
        PylonLeakEdgeStore.recordStaticField(
            owner = StaticHolder::class.java.name,
            field = "ref",
            value = target,
            site = "Test.kt:20"
        )
        StaticHolder.ref = null

        val suspects = PylonLeakEdgeStore.findSuspects(target)

        assertFalse(suspects.any { it.kind == "static_field" })
    }

    @Test
    fun instanceFieldEdgeIsVerified() {
        val target = LeakyTarget()
        val holder = Holder().apply { ref = target }
        PylonLeakEdgeStore.recordInstanceField(
            holder = holder,
            owner = Holder::class.java.name,
            field = "ref",
            value = target,
            site = "Test.kt:30"
        )

        val suspects = PylonLeakEdgeStore.findSuspects(target)

        assertTrue(suspects.any {
            it.kind == "instance_field" &&
                it.chain.contains("Holder.ref") &&
                it.site == "Test.kt:30"
        })
    }

    @Test
    fun callbackEdgeReflectivelyFindsCapturedTarget() {
        val target = LeakyTarget()
        val runnable = CapturingRunnable(target)
        PylonLeakEdgeStore.recordCallback(
            kind = "handler",
            holder = null,
            sourceLabel = "MainLooper",
            target = runnable,
            site = "Test.kt:40"
        )

        val suspects = PylonLeakEdgeStore.findSuspects(target)

        assertTrue(suspects.any {
            it.kind == "handler" &&
                it.confidence == "high" &&
                it.chain.contains("MainLooper") &&
                it.chain.contains("CapturingRunnable.target") &&
                it.site == "Test.kt:40"
        })
    }
}
