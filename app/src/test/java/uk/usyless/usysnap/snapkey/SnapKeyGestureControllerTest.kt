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
    fun shortPressTriggersSinglePressImmediatelyAndNotHold() = runTest {
        var singleCount = 0
        var holdStarts = 0
        var holdEnds = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 300L },
            minValidEventUptimeMs = 1_000L,
            onSinglePress = { singleCount++ },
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

        assertEquals(1, singleCount)
        assertEquals(0, holdStarts)
        assertEquals(0, holdEnds)
    }

    @Test
    fun pressAndHoldStartsWhileHeldAndStopsOnRelease() = runTest {
        var singleCount = 0
        var holdStarts = 0
        var holdEnds = 0

        val controller = SnapKeyGestureController(
            scope = this,
            holdThresholdMsProvider = { 280L },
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
            minValidEventUptimeMs = 10_000L,
            onSinglePress = { singleCount++ },
            onHoldStart = {},
            onHoldEnd = {},
        )

        controller.onEvent(SnapKeyEvent(SnapKeyAction.DOWN, downTimeMs = 9_000L, eventTimeMs = 9_000L))
        controller.onEvent(SnapKeyEvent(SnapKeyAction.UP, downTimeMs = 9_000L, eventTimeMs = 9_100L))
        runCurrent()

        assertEquals(0, singleCount)
    }
}
