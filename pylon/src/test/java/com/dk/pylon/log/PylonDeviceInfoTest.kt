package com.dk.pylon.log

import com.dk.pylon.PylonAnomaly
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

class PylonDeviceInfoTest {

    @After
    fun tearDown() {
        PylonDeviceInfo.resetForTest()
    }

    @Test
    fun collectJsonContainsStableTopLevelSections() {
        val json = PylonDeviceInfo.collectJson(PylonAnomaly.MEMORY_LEAK, "destroyed_retained")

        assertTrue(json.startsWith("{\"v\":1,"))
        assertTrue(json.contains("\"meta\":{"))
        assertTrue(json.contains("\"anomaly\":\"ml\""))
        assertTrue(json.contains("\"reason\":\"destroyed_retained\""))
        assertTrue(json.contains("\"app\":{"))
        assertTrue(json.contains("\"device\":{"))
        assertTrue(json.contains("\"cpu\":{"))
        assertTrue(json.contains("\"display\":{"))
        assertTrue(json.contains("\"memory\":{"))
        assertTrue(json.contains("\"gc\":{"))
        assertTrue(json.contains("\"runtime\":{"))
        assertTrue(json.contains("\"storage\":{"))
        assertTrue(json.contains("\"pylon\":{"))
        assertTrue(json.endsWith("}"))
    }

    @Test
    fun attachmentUsesInfoLogFileName() {
        val attachments = PylonDeviceInfo.attachment(PylonAnomaly.JANK, "frame_stall")

        assertTrue(attachments.containsKey(PylonDeviceInfo.FILE_NAME))
        assertTrue(attachments.getValue(PylonDeviceInfo.FILE_NAME).contains("\"anomaly\":\"jank\""))
    }
}
