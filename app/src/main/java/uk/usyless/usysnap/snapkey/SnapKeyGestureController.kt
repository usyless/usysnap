package uk.usyless.usysnap.snapkey

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Real-time gesture state machine for the OPPO Find X9 Pro Snap Key:
 * - Single press (release before [holdThresholdMsProvider]): triggers [onSinglePress] immediately (zero double-tap delay).
 * - Press & hold (still held after [holdThresholdMsProvider]): triggers [onHoldStart] while held, and [onHoldEnd] on release.
 */
class SnapKeyGestureController(
    private val scope: CoroutineScope,
    private val holdThresholdMsProvider: () -> Long,
    private val maxHoldDurationMs: Long = 10 * 60 * 1000L,
    private val minValidEventUptimeMs: Long = 0L,
    private val onSinglePress: suspend () -> Unit,
    private val onHoldStart: suspend () -> Unit,
    private val onHoldEnd: suspend () -> Unit,
) {
    private val lock = Any()
    private var lastHandledDownTimeMs: Long = -1L
    private var lastHandledUpEventTimeMs: Long = -1L
    private var isKeyDown: Boolean = false
    private var isHolding: Boolean = false
    private var holdTimerJob: Job? = null
    private var safetyStopJob: Job? = null

    fun onEvent(event: SnapKeyEvent) {
        if (event.eventTimeMs < minValidEventUptimeMs) return

        when (event.action) {
            SnapKeyAction.DOWN -> handleDown(event)
            SnapKeyAction.UP -> handleUp(event)
        }
    }

    private fun handleDown(event: SnapKeyEvent) {
        val thresholdMs: Long
        synchronized(lock) {
            if (event.downTimeMs == lastHandledDownTimeMs) return
            lastHandledDownTimeMs = event.downTimeMs
            isKeyDown = true
            isHolding = false
            holdTimerJob?.cancel()
            safetyStopJob?.cancel()
            thresholdMs = holdThresholdMsProvider().coerceIn(150L, 600L)
        }

        val job = scope.launch {
            delay(thresholdMs)
            val shouldStartHold = synchronized(lock) {
                if (isKeyDown && !isHolding) {
                    isHolding = true
                    true
                } else {
                    false
                }
            }
            if (shouldStartHold) {
                onHoldStart()
                startSafetyTimer()
            }
        }
        synchronized(lock) {
            holdTimerJob = job
        }
    }

    private fun handleUp(event: SnapKeyEvent) {
        var triggerHoldEnd = false
        var triggerSinglePress = false

        synchronized(lock) {
            if (event.eventTimeMs == lastHandledUpEventTimeMs) return
            lastHandledUpEventTimeMs = event.eventTimeMs
            holdTimerJob?.cancel()
            holdTimerJob = null
            safetyStopJob?.cancel()
            safetyStopJob = null

            when {
                isHolding -> {
                    isHolding = false
                    isKeyDown = false
                    triggerHoldEnd = true
                }
                isKeyDown -> {
                    isKeyDown = false
                    triggerSinglePress = true
                }
                event.downTimeMs != lastHandledDownTimeMs -> {
                    // Fallback if ACTION_DOWN was missed on startup for a brief tap
                    lastHandledDownTimeMs = event.downTimeMs
                    val heldDuration = event.eventTimeMs - event.downTimeMs
                    if (heldDuration in 0 until holdThresholdMsProvider().coerceIn(150L, 600L)) {
                        triggerSinglePress = true
                    }
                }
            }
        }

        if (triggerHoldEnd) {
            scope.launch { onHoldEnd() }
        } else if (triggerSinglePress) {
            scope.launch { onSinglePress() }
        }
    }

    private fun startSafetyTimer() {
        val job = scope.launch {
            delay(maxHoldDurationMs)
            val shouldStop = synchronized(lock) {
                if (isHolding) {
                    isHolding = false
                    isKeyDown = false
                    true
                } else {
                    false
                }
            }
            if (shouldStop) {
                onHoldEnd()
            }
        }
        synchronized(lock) {
            safetyStopJob?.cancel()
            safetyStopJob = job
        }
    }

    fun forceStopHold() {
        val wasHolding = synchronized(lock) {
            holdTimerJob?.cancel()
            holdTimerJob = null
            safetyStopJob?.cancel()
            safetyStopJob = null
            isKeyDown = false
            val active = isHolding
            isHolding = false
            active
        }
        if (wasHolding) {
            scope.launch { onHoldEnd() }
        }
    }

    fun cancelAll() {
        synchronized(lock) {
            holdTimerJob?.cancel()
            holdTimerJob = null
            safetyStopJob?.cancel()
            safetyStopJob = null
            isKeyDown = false
            isHolding = false
        }
    }
}
