package uk.usyless.usysnap.snapkey

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Real-time gesture state machine for the OPPO Find X9 Pro Snap Key:
 * - Single press: [onSinglePress] (after [multiPressWindowMsProvider] confirms no follow-up tap)
 * - Double press: [onDoublePress] (after [multiPressWindowMsProvider] confirms no 3rd tap)
 * - Triple press: [onTriplePress] (fires immediately on 3rd release — zero extra wait)
 * - Press & hold: [onHoldStart] as soon as [holdThresholdMsProvider] elapses while held, [onHoldEnd] on release
 * - Hands-free recording active: any press immediately stops hands-free recording via [onHandsFreeStop]
 */
class SnapKeyGestureController(
    private val scope: CoroutineScope,
    private val holdThresholdMsProvider: () -> Long,
    private val multiPressWindowMsProvider: () -> Long = { 300L },
    private val maxHoldDurationMs: Long = 10 * 60 * 1000L,
    private val minValidEventUptimeMs: Long = 0L,
    private val isHandsFreeRecordingProvider: () -> Boolean = { false },
    private val onSinglePress: suspend () -> Unit,
    private val onDoublePress: suspend () -> Unit = {},
    private val onTriplePress: suspend () -> Unit = {},
    private val onHoldStart: suspend () -> Unit,
    private val onHoldEnd: suspend () -> Unit,
    private val onHandsFreeStop: suspend () -> Unit = onHoldEnd,
) {
    private val lock = Any()
    private var lastHandledDownTimeMs: Long = -1L
    private var lastHandledUpEventTimeMs: Long = -1L
    private var isKeyDown: Boolean = false
    private var isHolding: Boolean = false
    private var holdGeneration: Long = 0L
    private var suppressNextUp: Boolean = false
    private var tapCount: Int = 0
    private var holdTimerJob: Job? = null
    private var tapTimerJob: Job? = null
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
        var stopHandsFreeNow = false

        synchronized(lock) {
            if (event.downTimeMs == lastHandledDownTimeMs) return
            lastHandledDownTimeMs = event.downTimeMs

            // If hands-free recording is active, pressing the Snap Key immediately stops & saves it
            if (isHandsFreeRecordingProvider()) {
                tapTimerJob?.cancel()
                tapTimerJob = null
                holdTimerJob?.cancel()
                holdTimerJob = null
                tapCount = 0
                isKeyDown = false
                isHolding = false
                holdGeneration += 1
                suppressNextUp = true
                stopHandsFreeNow = true
                thresholdMs = 0L
            } else {
                // Cancel pending tap dispatch while user is pressing the next tap
                tapTimerJob?.cancel()
                tapTimerJob = null
                holdTimerJob?.cancel()
                safetyStopJob?.cancel()
                isKeyDown = true
                isHolding = false
                holdGeneration += 1
                suppressNextUp = false
                thresholdMs = holdThresholdMsProvider().coerceIn(150L, 600L)
            }
        }

        if (stopHandsFreeNow) {
            scope.launch { onHandsFreeStop() }
            return
        }

        val job = scope.launch {
            delay(thresholdMs)
            val activeGen = synchronized(lock) {
                if (isKeyDown && !isHolding) {
                    isHolding = true
                    tapCount = 0 // A hold cancels any prior short tap series
                    holdGeneration += 1
                    holdGeneration
                } else {
                    -1L
                }
            }
            if (activeGen >= 0L) {
                onHoldStart()
                startSafetyTimer(activeGen)
            }
        }
        synchronized(lock) {
            holdTimerJob = job
        }
    }

    private fun handleUp(event: SnapKeyEvent) {
        var triggerHoldEnd = false
        var immediateTapCount = 0
        var scheduleWindowMs = 0L

        synchronized(lock) {
            if (event.eventTimeMs == lastHandledUpEventTimeMs) return
            lastHandledUpEventTimeMs = event.eventTimeMs
            holdTimerJob?.cancel()
            holdTimerJob = null
            safetyStopJob?.cancel()
            safetyStopJob = null

            if (suppressNextUp) {
                suppressNextUp = false
                return
            }

            when {
                isHolding -> {
                    isHolding = false
                    isKeyDown = false
                    holdGeneration += 1
                    tapCount = 0
                    triggerHoldEnd = true
                }

                isKeyDown -> {
                    isKeyDown = false
                    tapCount += 1
                    if (tapCount >= 3) {
                        immediateTapCount = 3
                        tapCount = 0
                    } else {
                        scheduleWindowMs = multiPressWindowMsProvider().coerceIn(200L, 450L)
                    }
                }

                event.downTimeMs != lastHandledDownTimeMs -> {
                    // Fallback if ACTION_DOWN was missed on startup for a brief tap
                    lastHandledDownTimeMs = event.downTimeMs
                    val heldDuration = event.eventTimeMs - event.downTimeMs
                    if (heldDuration in 0 until holdThresholdMsProvider().coerceIn(150L, 600L)) {
                        tapCount += 1
                        if (tapCount >= 3) {
                            immediateTapCount = 3
                            tapCount = 0
                        } else {
                            scheduleWindowMs = multiPressWindowMsProvider().coerceIn(200L, 450L)
                        }
                    }
                }
            }
        }

        if (triggerHoldEnd) {
            scope.launch { onHoldEnd() }
            return
        }

        if (immediateTapCount > 0) {
            dispatchTapCount(immediateTapCount)
            return
        }

        if (scheduleWindowMs > 0L) {
            val job = scope.launch {
                delay(scheduleWindowMs)
                val finalCount = synchronized(lock) {
                    if (isKeyDown || isHolding) {
                        0
                    } else {
                        val c = tapCount
                        tapCount = 0
                        c
                    }
                }
                if (finalCount > 0) {
                    dispatchTapCount(finalCount)
                }
            }
            synchronized(lock) {
                tapTimerJob?.cancel()
                tapTimerJob = job
            }
        }
    }

    private fun dispatchTapCount(count: Int) {
        scope.launch {
            when (count) {
                1 -> onSinglePress()
                2 -> onDoublePress()
                else -> onTriplePress()
            }
        }
    }

    private fun startSafetyTimer(expectedGen: Long) {
        val stillActive = synchronized(lock) { isHolding && holdGeneration == expectedGen }
        if (!stillActive) return

        val job = scope.launch {
            delay(maxHoldDurationMs)
            val shouldStop = synchronized(lock) {
                if (isHolding && holdGeneration == expectedGen) {
                    isHolding = false
                    isKeyDown = false
                    holdGeneration += 1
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
            if (isHolding && holdGeneration == expectedGen) {
                safetyStopJob?.cancel()
                safetyStopJob = job
            } else {
                job.cancel()
            }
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
            holdGeneration += 1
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
            tapTimerJob?.cancel()
            tapTimerJob = null
            safetyStopJob?.cancel()
            safetyStopJob = null
            isKeyDown = false
            isHolding = false
            holdGeneration += 1
            suppressNextUp = false
            tapCount = 0
        }
    }
}
