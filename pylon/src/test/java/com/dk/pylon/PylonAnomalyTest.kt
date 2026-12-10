package com.dk.pylon

import org.junit.Assert.assertEquals
import org.junit.Test

class PylonAnomalyTest {

    @Test
    fun codesAreStableAndUnique() {
        assertEquals("je", PylonAnomaly.JAVA_EXCEPTION.code)
        assertEquals("ne", PylonAnomaly.NATIVE_EXCEPTION.code)
        assertEquals("anr", PylonAnomaly.ANR.code)
        assertEquals("ml", PylonAnomaly.MEMORY_LEAK.code)
        assertEquals("jank", PylonAnomaly.JANK.code)

        val codes = PylonAnomaly.entries.map { it.code }
        assertEquals(codes.size, codes.distinct().size)
    }

    @Test
    fun tagsAreHumanReadable() {
        assertEquals("JavaException", PylonAnomaly.JAVA_EXCEPTION.tag)
        assertEquals("NativeException", PylonAnomaly.NATIVE_EXCEPTION.tag)
        assertEquals("ANR", PylonAnomaly.ANR.tag)
        assertEquals("MemoryLeak", PylonAnomaly.MEMORY_LEAK.tag)
        assertEquals("Jank", PylonAnomaly.JANK.tag)
    }
}
