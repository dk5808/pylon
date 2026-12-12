package com.dk.pylon.tracking.anr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PylonAnrAttributionTest {

    private val dispatch =
        ">>>>> Dispatching to Handler (android.app.ActivityThread\$H) {7509078} null: 159"

    @Test
    fun recognizesDispatchAndFinishLines() {
        assertTrue(PylonAnrMessageParser.isDispatch(dispatch))
        assertTrue(PylonAnrMessageParser.isFinished("<<<<< Finished to Handler (x) {1} null"))
        assertFalse(PylonAnrMessageParser.isDispatch("<<<<< Finished to Handler (x) {1} null"))
        assertFalse(PylonAnrMessageParser.isFinished(dispatch))
    }

    @Test
    fun parsesTheHandlerCallbackAndWhat() {
        val parsed = PylonAnrMessageParser.parseDispatch(dispatch)

        assertEquals("android.app.ActivityThread\$H", parsed?.handler)
        assertNull(parsed?.callback)
        assertEquals("159", parsed?.what)
    }

    @Test
    fun keepsARealCallback() {
        val parsed = PylonAnrMessageParser.parseDispatch(
            ">>>>> Dispatching to Handler (android.os.Handler) {42} com.dk.demo.Tick: 7"
        )

        assertEquals("android.os.Handler", parsed?.handler)
        assertEquals("com.dk.demo.Tick", parsed?.callback)
        assertEquals("7", parsed?.what)
    }

    @Test
    fun toleratesUnknownShapes() {
        assertNull(PylonAnrMessageParser.parseDispatch("not a dispatch line"))

        val minimal = PylonAnrMessageParser.parseDispatch(">>>>> Dispatching to Handler")
        assertEquals("Handler", minimal?.handler)
        assertNull(minimal?.what)
    }

    @Test
    fun mapsKnownDispatchToComponentType() {
        val broadcast = PylonAnrMessageParser.parseDispatch(
            ">>>>> Dispatching to Handler (android.app.ActivityThread\$H) {1} null: 113"
        )
        assertEquals(PylonAnrType.BROADCAST, PylonAnrMessageParser.inferType(broadcast))

        val service = PylonAnrMessageParser.parseDispatch(
            ">>>>> Dispatching to Handler (android.app.ActivityThread\$H) {1} null: 114"
        )
        assertEquals(PylonAnrType.SERVICE, PylonAnrMessageParser.inferType(service))

        val input = PylonAnrMessageParser.parseDispatch(
            ">>>>> Dispatching to Handler (android.view.ViewRootImpl\$ViewRootHandler) {1} null: 1"
        )
        assertEquals(PylonAnrType.INPUT, PylonAnrMessageParser.inferType(input))

        // Unknown `what` values stay unattributed instead of guessing.
        val unknown = PylonAnrMessageParser.parseDispatch(
            ">>>>> Dispatching to Handler (android.app.ActivityThread\$H) {1} null: 999"
        )
        assertEquals(PylonAnrType.UNKNOWN, PylonAnrMessageParser.inferType(unknown))
        assertEquals(PylonAnrType.UNKNOWN, PylonAnrMessageParser.inferType(null))
    }

    @Test
    fun attributesInputStallsFromTheSystemMessage() {
        // Input events never produce a `>>>>>` line, so this is the only
        // attribution available for the most common ANR.
        assertEquals(
            PylonAnrType.INPUT,
            PylonAnrMessageParser.inferTypeFromSystemDetail(
                "ANR Input dispatching timed out (MainActivity is not responding. " +
                    "Waited 5000ms for MotionEvent)"
            )
        )
        assertEquals(
            PylonAnrType.BROADCAST,
            PylonAnrMessageParser.inferTypeFromSystemDetail(
                "Broadcast of Intent { act=com.dk.demo.TRACK_EVENT }"
            )
        )
        assertEquals(
            PylonAnrType.SERVICE,
            PylonAnrMessageParser.inferTypeFromSystemDetail(
                "executing service com.dk.demo/.DemoService"
            )
        )
        assertNull(PylonAnrMessageParser.inferTypeFromSystemDetail("something else"))
        assertNull(PylonAnrMessageParser.inferTypeFromSystemDetail(null))
    }
}
