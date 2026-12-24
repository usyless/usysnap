package uk.usyless.usysnap.snapkey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SnapKeyLogParserTest {

    @Test
    fun parsesFindX9ProActionDownAndUpWithNanoseconds() {
        val uptimeMs = 5_000_000L
        val downLine =
            "I/KEYLOG_PhoneWindowManagerExtImpl( 1000: 2345): interceptKeyBeforeQueueing KeyEvent { action=ACTION_DOWN, actionCode=0, keyCode=KEYCODE_ACTION_BUTTON_CLICK, scanCode=735, repeatCount=0, eventTime=5000100000000, downTime=5000100000000 }"
        val upLine =
            "I/KEYLOG_PhoneWindowManagerExtImpl( 1000: 2345): interceptKeyBeforeQueueing KeyEvent { action=ACTION_UP, actionCode=1, keyCode=KEYCODE_ACTION_BUTTON_CLICK, scanCode=735, repeatCount=0, eventTime=5000250000000, downTime=5000100000000 }"

        val down = SnapKeyLogParser.parseLine(downLine, uptimeMs)
        assertNotNull(down)
        assertEquals(SnapKeyAction.DOWN, down!!.action)
        assertEquals(5_000_100L, down.downTimeMs)
        assertEquals(5_000_100L, down.eventTimeMs)

        val up = SnapKeyLogParser.parseLine(upLine, uptimeMs)
        assertNotNull(up)
        assertEquals(SnapKeyAction.UP, up!!.action)
        assertEquals(5_000_100L, up.downTimeMs)
        assertEquals(5_000_250L, up.eventTimeMs)
    }

    @Test
    fun rejectsSpoofedLogLineFromNonSystemUid() {
        val spoofed =
            "I/KEYLOG_PhoneWindowManagerExtImpl(10299: 8821): KeyEvent { action=ACTION_DOWN, keyCode=KEYCODE_ACTION_BUTTON_CLICK, eventTime=5000100000000, downTime=5000100000000 }"
        assertNull(SnapKeyLogParser.parseLine(spoofed, 5_000_000L))
    }

    @Test
    fun ignoresKeyRepeatDownEvents() {
        val repeat =
            "I/KEYLOG_PhoneWindowManagerExtImpl(system: 2345): KeyEvent { action=ACTION_DOWN, keyCode=KEYCODE_ACTION_BUTTON_CLICK, repeatCount=2, eventTime=5000600000000, downTime=5000100000000 }"
        assertNull(SnapKeyLogParser.parseLine(repeat, 5_000_000L))
    }

    @Test
    fun supportsMillisecondTimestampsFallback() {
        val uptimeMs = 5_000_000L
        val line =
            "I/KEYLOG_PhoneWindowManagerExtImpl( 1000: 2345): KeyEvent { action=ACTION_UP, keyCode=KEYCODE_ACTION_BUTTON_CLICK, eventTime=5000250, downTime=5000100 }"
        val parsed = SnapKeyLogParser.parseLine(line, uptimeMs)
        assertNotNull(parsed)
        assertEquals(5_000_100L, parsed!!.downTimeMs)
        assertEquals(5_000_250L, parsed.eventTimeMs)
    }
}
