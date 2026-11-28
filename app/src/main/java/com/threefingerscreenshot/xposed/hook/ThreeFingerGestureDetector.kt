package com.threefingerscreenshot.xposed.hook

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import com.threefingerscreenshot.xposed.GestureConfig
import com.threefingerscreenshot.xposed.PrefsContract
import kotlin.math.roundToLong

/**
 * Interprets raw global [MotionEvent] streams inside `system_server` to detect:
 * 1) Three-finger downward swipe -> full-screen screenshot via [onSwipeTriggered].
 * 2) Three-finger touch-and-hold within 24dp slop -> partial screenshot via [onHoldTriggered],
 *    handing off smoothly to downward swipe detection if fingers move past 24dp before firing.
 *
 * All callbacks and event handling are guarded with try/catch so no exception can ever crash
 * `system_server`.
 */
internal class ThreeFingerGestureDetector(
    private val context: Context,
    private val configProvider: () -> GestureConfig,
    private val onThreeFingersDown: () -> Unit,
    private val onSwipeTriggered: () -> Unit,
    private val onHoldTriggered: () -> Unit,
    private val onError: (msg: String, tr: Throwable) -> Unit,
) {
    private val tracker = ThreeFingerTracker()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var activeHoldToken = 0L
    private var pendingHoldRunnable: Runnable? = null

    fun onPointerEvent(event: MotionEvent) {
        try {
            if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return

            val action = event.actionMasked
            val uptimeMs = SystemClock.uptimeMillis()
            var threeFingersJustLanded = false
            var swipeFired = false

            synchronized(lock) {
                when (action) {
                    MotionEvent.ACTION_DOWN -> {
                        cancelHoldTimerLocked("action_down")
                        val config = configProvider()
                        tracker.onTouchDown(
                            pointerId = event.getPointerId(0),
                            x = event.getX(0),
                            y = event.getY(0),
                            eventTimeMs = event.eventTime,
                            uptimeMs = uptimeMs,
                            isEligible = isEligible(config),
                        )
                    }

                    MotionEvent.ACTION_POINTER_DOWN -> {
                        val idx = event.actionIndex
                        val wasCandidate = tracker.isHoldCandidate
                        tracker.onPointerDown(
                            pointerId = event.getPointerId(idx),
                            x = event.getX(idx),
                            y = event.getY(idx),
                            eventTimeMs = event.eventTime,
                            pointerCount = event.pointerCount,
                        )
                        if (tracker.isHoldCandidate && !wasCandidate) {
                            threeFingersJustLanded = true
                            val config = configProvider()
                            if (config.partialScreenshotEnabled) {
                                scheduleHoldTimerLocked(config.partialHoldMs)
                            }
                        } else if (!tracker.isHoldCandidate) {
                            cancelHoldTimerLocked("pointer_down_count_${event.pointerCount}")
                        }
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val density = context.resources.displayMetrics.density
                        if (tracker.isHoldCandidate) {
                            if (event.pointerCount != ThreeFingerTracker.REQUIRED_POINTER_COUNT) {
                                cancelHoldTimerLocked("move_pointer_count_${event.pointerCount}")
                            } else {
                                val holdSlopPx = ThreeFingerTracker.DEFAULT_HOLD_SLOP_DP * density
                                val stillWithinSlop = tracker.evaluateHoldSlop(
                                    pointerCount = event.pointerCount,
                                    holdSlopPx = holdSlopPx,
                                    findIndex = { pointerId -> event.findPointerIndex(pointerId) },
                                    getX = { index -> event.getX(index) },
                                    getY = { index -> event.getY(index) },
                                )
                                if (!stillWithinSlop) {
                                    cancelHoldTimerLocked("moved_past_24dp")
                                }
                            }
                        }

                        val config = configProvider()
                        val thresholdPx = config.swipeThresholdDp * density
                        swipeFired = tracker.onMove(
                            eventTimeMs = event.eventTime,
                            uptimeMs = uptimeMs,
                            pointerCount = event.pointerCount,
                            thresholdPx = thresholdPx,
                            findIndex = { pointerId -> event.findPointerIndex(pointerId) },
                            getX = { index -> event.getX(index) },
                            getY = { index -> event.getY(index) },
                        )
                        if (swipeFired) {
                            cancelHoldTimerLocked("swipe_triggered")
                        }
                    }

                    MotionEvent.ACTION_POINTER_UP -> {
                        cancelHoldTimerLocked("action_pointer_up_count_${event.pointerCount}")
                        tracker.onPointerUp()
                    }

                    MotionEvent.ACTION_UP -> {
                        cancelHoldTimerLocked("action_up")
                        tracker.onTouchEnd()
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        cancelHoldTimerLocked("action_cancel")
                        tracker.onTouchEnd()
                    }
                }
            }

            if (threeFingersJustLanded) {
                try {
                    onThreeFingersDown()
                } catch (t: Throwable) {
                    onError("Exception in onThreeFingersDown", t)
                }
            }

            if (swipeFired) {
                try {
                    onSwipeTriggered()
                } catch (t: Throwable) {
                    onError("Exception in onSwipeTriggered", t)
                }
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                cancelHoldTimerLocked("exception")
                tracker.onTouchEnd()
            }
            onError("Exception in onPointerEvent", t)
        }
    }

    private fun scheduleHoldTimerLocked(partialHoldMs: Float) {
        cancelHoldTimerLocked("reschedule")
        val token = ++activeHoldToken
        val delayMs = partialHoldMs.roundToLong().coerceIn(
            PrefsContract.MIN_PARTIAL_HOLD_MS.toLong(),
            PrefsContract.MAX_PARTIAL_HOLD_MS.toLong(),
        )
        val runnable = Runnable {
            try {
                val triggered = synchronized(lock) {
                    if (token != activeHoldToken) {
                        false
                    } else {
                        pendingHoldRunnable = null
                        tracker.activateHold(SystemClock.uptimeMillis())
                    }
                }
                if (triggered) {
                    Log.i(TAG, "[3FingerHold] Hold timer fired after ${delayMs}ms")
                    onHoldTriggered()
                }
            } catch (t: Throwable) {
                onError("Exception in hold timer callback", t)
            }
        }
        pendingHoldRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
        Log.i(
            TAG,
            "[3FingerHold] Timer started: delay=${delayMs}ms, slop=${ThreeFingerTracker.DEFAULT_HOLD_SLOP_DP}dp",
        )
    }

    private fun cancelHoldTimerLocked(reason: String) {
        activeHoldToken++
        val pending = pendingHoldRunnable
        if (pending != null) {
            mainHandler.removeCallbacks(pending)
            pendingHoldRunnable = null
            Log.i(TAG, "[3FingerHold] Timer cancelled: reason=$reason")
        }
    }

    private fun isEligible(config: GestureConfig): Boolean {
        if (!config.gestureEnabled) return false
        if (config.disableLandscape &&
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        ) {
            return false
        }
        return true
    }

    companion object {
        private const val TAG = "ThreeFingerXposed"
    }
}
