package com.dk.pylon.tracking.anr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PylonAnrRecordTest {

    private fun record(messages: List<String>) = PylonAnrRecord(
        confidence = PylonAnrConfidence.LONG_STALL,
        stallMillis = 3_000L,
        tier = PylonAnrTier.FOREGROUND,
        type = PylonAnrType.UNKNOWN,
        screenOn = true,
        focusedActivity = null,
        processName = "com.dk.demo",
        messages = messages,
        wallMillis = 123L
    )

    @Test
    fun writesTheStableSchema() {
        val json = record(emptyList()).toJson()

        assertTrue(json.startsWith("{\"v\":1,"))
        assertTrue(json.contains("\"confidence\":\"long_stall\""))
        assertTrue(json.contains("\"type\":\"unknown\""))
        assertTrue(json.contains("\"tier\":\"foreground\""))
        assertTrue(json.contains("\"stallMs\":3000"))
        assertTrue(json.contains("\"wallMs\":123"))
        assertTrue(json.contains("\"focused\":null"))
        assertTrue(json.contains("\"messages\":[]"))
        assertTrue(json.endsWith("}"))
    }

    @Test
    fun escapesQuotesAndNewlinesInsideMessages() {
        val json = record(listOf("a\"b", "line\nbreak")).toJson()

        assertTrue(json.contains("a\\\"b"))
        assertTrue(json.contains("line\\nbreak"))
        assertFalse(json.contains('\n'))
    }

    @Test
    fun keepsMessageOrder() {
        val json = record(listOf("first", "second")).toJson()

        assertTrue(json.contains("[\"first\",\"second\"]"))
    }

    @Test
    fun writesTheTracePathOrNull() {
        assertTrue(record(emptyList()).toJson().contains("\"trace\":null"))

        val withTrace = record(emptyList()).copy(trace = "anr_trace/anr_1_2.txt").toJson()
        assertTrue(withTrace.contains("\"trace\":\"anr_trace/anr_1_2.txt\""))
    }

    @Test
    fun writesThePendingMessageAttribution() {
        val withPending = record(emptyList()).copy(
            pending = PylonAnrPending(
                message = ">>>>> Dispatching to Handler (H) {1} null: 159",
                handler = "android.app.ActivityThread\$H",
                callback = null,
                what = "159",
                sinceUptimeMillis = 1_000L,
                elapsedMillis = 5_000L
            ),
            type = PylonAnrType.BROADCAST
        ).toJson()

        assertTrue(withPending.contains("\"type\":\"broadcast\""))
        assertTrue(withPending.contains("\"pending\":{\"handler\":\"android.app.ActivityThread\$H\""))
        assertTrue(withPending.contains("\"callback\":null"))
        assertTrue(withPending.contains("\"what\":\"159\""))
        assertTrue(withPending.contains("\"sinceUptimeMs\":1000"))
        assertTrue(withPending.contains("\"elapsedMs\":5000"))
    }

    @Test
    fun writesTheQueueSnapshot() {
        val json = record(emptyList()).copy(
            queue = listOf("what=113 when=1", "what=114 when=2"),
            queueSize = 2
        ).toJson()

        assertTrue(json.contains("\"queueSize\":2"))
        assertTrue(json.contains("\"queue\":[\"what=113 when=1\",\"what=114 when=2\"]"))
    }

    @Test
    fun writesTheExitInfoReconciliationFields() {
        val json = record(emptyList()).copy(
            confidence = PylonAnrConfidence.CONFIRMED_B,
            systemTrace = "anr_trace/system_exit_99.txt",
            exitReason = "anr",
            exitStatus = 9,
            exitDescription = "Input dispatching timed out",
            pssKb = 12_345L,
            rssKb = 67_890L
        ).toJson()

        assertTrue(json.contains("\"confidence\":\"confirmed_b\""))
        assertTrue(json.contains("\"systemTrace\":\"anr_trace/system_exit_99.txt\""))
        assertTrue(json.contains("\"exitReason\":\"anr\""))
        assertTrue(json.contains("\"exitStatus\":9"))
        assertTrue(json.contains("\"pss\":12345"))
        assertTrue(json.contains("\"rss\":67890"))
    }

    @Test
    fun writesTheBlockerAndMainThreadEvidence() {
        val json = record(emptyList()).copy(
            blocker = PylonAnrBlocker.JAVA_LOCK,
            mainState = "S",
            mainWchan = "futex_wait",
            mainCpuMs = 1_030L,
            processCpuMs = 250L
        ).toJson()

        assertTrue(json.contains("\"blocker\":\"java_lock\""))
        assertTrue(json.contains("\"mainState\":\"S\""))
        assertTrue(json.contains("\"mainWchan\":\"futex_wait\""))
        assertTrue(json.contains("\"mainCpuMs\":1030"))
        assertTrue(json.contains("\"processCpuMs\":250"))
        assertTrue(record(emptyList()).toJson().contains("\"blocker\":null"))
        assertTrue(record(emptyList()).toJson().contains("\"processCpuMs\":null"))
    }

    @Test
    fun writesTheConfirmationSource() {
        val json = record(emptyList()).copy(
            confidence = PylonAnrConfidence.CONFIRMED_A,
            confirmSource = "processes_in_error_state",
            confirmDetail = "Input dispatching timed out",
            importance = 100
        ).toJson()

        assertTrue(json.contains("\"confidence\":\"confirmed_a\""))
        assertTrue(json.contains("\"confirm\":\"processes_in_error_state\""))
        assertTrue(json.contains("\"confirmDetail\":\"Input dispatching timed out\""))
        assertTrue(json.contains("\"importance\":100"))
    }
}
