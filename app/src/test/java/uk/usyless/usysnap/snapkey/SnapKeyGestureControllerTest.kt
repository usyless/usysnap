package uk.usyless.usysnap.snapkey

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SnapKeyGestureControllerTest {

    @Test
    fun shortPressTriggersSinglePressAfterMultiPressWindow() = runTest {
        var singleCount = 0
        var doubleCount = 0
        var tripleCount = 0
        var holdStarts = 0
        var holdEnds = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 300L },
            multiPressWindowMsProvider = { 280L },
            minValidEventUptimeMs = 1_000L,
            onSinglePress = { singleCount++ },
            onDoublePress = { doubleCount++ },
            onTriplePress = { tripleCount++ },
            onHoldStart = { holdStarts++ },
            onHoldEnd = { holdEnds++ },
        )

        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 2_000L, eventTimeMs = 2_000L))
        // Duplicate DOWN line logged by ColorOS should be ignored
        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 2_000L, eventTimeMs = 2_005L))
        advanceTimeBy(120L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 2_000L, eventTimeMs = 2_120L))
        // Duplicate UP line should be ignored
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 2_000L, eventTimeMs = 2_120L))
        runCurrent()

        assertEquals(0, singleCount)
        advanceTimeBy(280L)
        runCurrent()

        assertEquals(1, singleCount)
        assertEquals(0, doubleCount)
        assertEquals(0, tripleCount)
        assertEquals(0, holdStarts)
        assertEquals(0, holdEnds)
    }

    @Test
    fun doublePressTriggersFlashlightAndNotSingle() = runTest {
        var singleCount = 0
        var doubleCount = 0
        var tripleCount = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 300L },
            multiPressWindowMsProvider = { 280L },
            minValidEventUptimeMs = 1_000L,
            onSinglePress = { singleCount++ },
            onDoublePress = { doubleCount++ },
            onTriplePress = { tripleCount++ },
            onHoldStart = {},
            onHoldEnd = {},
        )

        // Tap 1
        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 2_000L, eventTimeMs = 2_000L))
        advanceTimeBy(80L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 2_000L, eventTimeMs = 2_080L))
        advanceTimeBy(120L)

        // Tap 2
        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 2_200L, eventTimeMs = 2_200L))
        advanceTimeBy(80L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 2_200L, eventTimeMs = 2_280L))
        advanceTimeBy(280L)
        runCurrent()

        assertEquals(0, singleCount)
        assertEquals(1, doubleCount)
        assertEquals(0, tripleCount)
    }

    @Test
    fun triplePressFiresImmediatelyWithoutWaitingAndSinglePressStopsHandsFree() = runTest {
        var singleCount = 0
        var doubleCount = 0
        var tripleCount = 0
        var handsFreeActive = false
        var handsFreeStops = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 300L },
            multiPressWindowMsProvider = { 300L },
            minValidEventUptimeMs = 1_000L,
            isHandsFreeRecordingProvider = { handsFreeActive },
            onSinglePress = { singleCount++ },
            onDoublePress = { doubleCount++ },
            onTriplePress = {
                tripleCount++
                handsFreeActive = true
            },
            onHoldStart = {},
            onHoldEnd = {},
            onHandsFreeStop = {
                handsFreeStops++
                handsFreeActive = false
            },
        )

        // 3 rapid taps
        for (i in 0 until 3) {
            val base = 2_000L + i * 200L
            controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = base, eventTimeMs = base))
            advanceTimeBy(70L)
            controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = base, eventTimeMs = base + 70L))
            if (i < 2) advanceTimeBy(130L)
        }
        runCurrent()

        // Fired immediately on 3rd release!
        assertEquals(1, tripleCount)
        assertEquals(0, singleCount)
        assertEquals(0, doubleCount)

        // Next press immediately stops hands-free recording without firing screenshot
        advanceTimeBy(1_000L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 4_000L, eventTimeMs = 4_000L))
        advanceTimeBy(80L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 4_000L, eventTimeMs = 4_080L))
        advanceTimeBy(400L)
        runCurrent()

        assertEquals(1, handsFreeStops)
        assertEquals(0, singleCount)
    }

    @Test
    fun pressAndHoldStartsImmediatelyAtThresholdAndStopsOnRelease() = runTest {
        var singleCount = 0
        var holdStarts = 0
        var holdEnds = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 280L },
            multiPressWindowMsProvider = { 300L },
            minValidEventUptimeMs = 1_000L,
            onSinglePress = { singleCount++ },
            onHoldStart = { holdStarts++ },
            onHoldEnd = { holdEnds++ },
        )

        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 3_000L, eventTimeMs = 3_000L))
        advanceTimeBy(280L)
        runCurrent()

        assertEquals(0, singleCount)
        assertEquals(1, holdStarts)
        assertEquals(0, holdEnds)

        advanceTimeBy(2_000L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 3_000L, eventTimeMs = 5_280L))
        runCurrent()

        assertEquals(0, singleCount)
        assertEquals(1, holdStarts)
        assertEquals(1, holdEnds)
    }

    @Test
    fun ignoresStaleBufferedEventsBeforeServiceStart() = runTest {
        var singleCount = 0
        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 280L },
            multiPressWindowMsProvider = { 300L },
            minValidEventUptimeMs = 10_000L,
            onSinglePress = { singleCount++ },
            onHoldStart = {},
            onHoldEnd = {},
        )

        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 9_000L, eventTimeMs = 9_000L))
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 9_000L, eventTimeMs = 9_100L))
        advanceTimeBy(500L)
        runCurrent()

        assertEquals(0, singleCount)
    }

    @Test
    fun releaseDuringSlowHoldStartDoesNotScheduleStaleSafetyTimer() = runTest {
        var holdStarts = 0
        var holdEnds = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 280L },
            multiPressWindowMsProvider = { 300L },
            maxHoldDurationMs = 5_000L,
            minValidEventUptimeMs = 1_000L,
            onSinglePress = {},
            onHoldStart = {
                holdStarts++
                // Simulate suspension during settings read while key is released
                kotlinx.coroutines.delay(50L)
            },
            onHoldEnd = { holdEnds++ },
        )

        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 3_000L, eventTimeMs = 3_000L))
        advanceTimeBy(280L)
        runCurrent()
        assertEquals(1, holdStarts)

        // User releases 10ms after hold started (while onHoldStart is still suspended)
        advanceTimeBy(10L)
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 3_000L, eventTimeMs = 3_290L))
        runCurrent()
        assertEquals(1, holdEnds)

        // Advance well past maxHoldDurationMs: no duplicate safety-timer onHoldEnd should fire
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(1, holdEnds)
    }
}
