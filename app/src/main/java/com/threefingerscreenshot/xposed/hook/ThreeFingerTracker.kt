package com.threefingerscreenshot.xposed.hook

import kotlin.math.abs

/**
 * Pure state machine for tracking both simultaneous three-finger downward swipes
 * and three-finger touch-and-hold partial screenshot triggers.
 *
 * Kept free of Android framework types so its timing, pointer-count, slop,
 * direction, and cooldown rules can be verified directly on the JVM.
 */
internal class ThreeFingerTracker(
    private val maxLandingWindowMs: Long = MAX_FINGER_LANDING_WINDOW_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val verticalDominanceRatio: Float = VERTICAL_DOMINANCE_RATIO,
) {
    private enum class State {
        IDLE,
        TRACKING,
        REJECTED,
    }

    private var state = State.IDLE
    private var trackedCount = 0
    private var firstDownTimeMs = 0L
    private var lastTriggerUptimeMs = Long.MIN_VALUE
    private var holdEligible = false

    private val pointerIds = IntArray(REQUIRED_POINTER_COUNT)
    private val startX = FloatArray(REQUIRED_POINTER_COUNT)
    private val startY = FloatArray(REQUIRED_POINTER_COUNT)

    val isHoldCandidate: Boolean
        get() = state == State.TRACKING && trackedCount == REQUIRED_POINTER_COUNT && holdEligible

    fun onTouchDown(
        pointerId: Int,
        x: Float,
        y: Float,
        eventTimeMs: Long,
        uptimeMs: Long,
        isEligible: Boolean,
    ) {
        trackedCount = 0
        holdEligible = false
        if (!isEligible || isInCooldown(uptimeMs)) {
            state = State.REJECTED
            return
        }
        state = State.TRACKING
        firstDownTimeMs = eventTimeMs
        recordPointer(pointerId, x, y)
    }

    fun onPointerDown(
        pointerId: Int,
        x: Float,
        y: Float,
        eventTimeMs: Long,
        pointerCount: Int,
    ) {
        if (state != State.TRACKING) return

        if (pointerCount > REQUIRED_POINTER_COUNT || trackedCount >= REQUIRED_POINTER_COUNT) {
            holdEligible = false
            state = State.REJECTED
            return
        }
        if (eventTimeMs - firstDownTimeMs > maxLandingWindowMs) {
            holdEligible = false
            state = State.REJECTED
            return
        }

        recordPointer(pointerId, x, y)
        if (trackedCount == REQUIRED_POINTER_COUNT) {
            holdEligible = true
        }
    }

    /**
     * Checks whether all 3 tracked pointers remain within [holdSlopPx] of their landing
     * positions. Returns `true` if hold remains eligible, `false` if hold must be cancelled
     * (handing off seamlessly to the normal downward swipe detector).
     */
    fun evaluateHoldSlop(
        pointerCount: Int,
        holdSlopPx: Float,
        findIndex: (pointerId: Int) -> Int,
        getX: (index: Int) -> Float,
        getY: (index: Int) -> Float,
    ): Boolean {
        if (!isHoldCandidate) return false
        if (pointerCount != REQUIRED_POINTER_COUNT) {
            holdEligible = false
            return false
        }

        val maxDistSq = holdSlopPx * holdSlopPx
        for (i in 0 until REQUIRED_POINTER_COUNT) {
            val index = findIndex(pointerIds[i])
            if (index < 0) {
                holdEligible = false
                return false
            }
            val dx = getX(index) - startX[i]
            val dy = getY(index) - startY[i]
            if (dx * dx + dy * dy > maxDistSq) {
                holdEligible = false
                return false
            }
        }
        return true
    }

    /**
     * Attempts to consume the hold candidate when the hold timer fires.
     * Transitions the sequence to [State.REJECTED] and updates cooldown so a subsequent
     * downward swipe in the same gesture cannot also fire.
     */
    fun activateHold(uptimeMs: Long): Boolean {
        if (!isHoldCandidate || isInCooldown(uptimeMs)) {
            holdEligible = false
            return false
        }
        holdEligible = false
        lastTriggerUptimeMs = uptimeMs
        state = State.REJECTED
        return true
    }

    fun onMove(
        eventTimeMs: Long,
        uptimeMs: Long,
        pointerCount: Int,
        thresholdPx: Float,
        findIndex: (pointerId: Int) -> Int,
        getX: (index: Int) -> Float,
        getY: (index: Int) -> Float,
    ): Boolean {
        if (state != State.TRACKING) return false

        if (trackedCount < REQUIRED_POINTER_COUNT) {
            if (eventTimeMs - firstDownTimeMs > maxLandingWindowMs) {
                holdEligible = false
                state = State.REJECTED
            }
            return false
        }

        if (pointerCount != REQUIRED_POINTER_COUNT) {
            holdEligible = false
            state = State.REJECTED
            return false
        }

        for (i in 0 until REQUIRED_POINTER_COUNT) {
            val index = findIndex(pointerIds[i])
            if (index < 0) {
                holdEligible = false
                state = State.REJECTED
                return false
            }
            val totalDeltaX = getX(index) - startX[i]
            val totalDeltaY = getY(index) - startY[i]
            if (totalDeltaY < thresholdPx || totalDeltaY <= abs(totalDeltaX) * verticalDominanceRatio) {
                return false
            }
        }

        if (isInCooldown(uptimeMs)) {
            holdEligible = false
            state = State.REJECTED
            return false
        }

        holdEligible = false
        lastTriggerUptimeMs = uptimeMs
        state = State.REJECTED
        return true
    }

    fun onPointerUp() {
        if (state == State.TRACKING) {
            holdEligible = false
            state = State.REJECTED
        }
    }

    fun onTouchEnd() {
        state = State.IDLE
        trackedCount = 0
        holdEligible = false
    }

    private fun recordPointer(pointerId: Int, x: Float, y: Float) {
        pointerIds[trackedCount] = pointerId
        startX[trackedCount] = x
        startY[trackedCount] = y
        trackedCount++
    }

    private fun isInCooldown(uptimeMs: Long): Boolean {
        return lastTriggerUptimeMs != Long.MIN_VALUE && (uptimeMs - lastTriggerUptimeMs) < cooldownMs
    }

    companion object {
        const val REQUIRED_POINTER_COUNT = 3
        const val MAX_FINGER_LANDING_WINDOW_MS = 180L
        const val COOLDOWN_MS = 600L
        const val VERTICAL_DOMINANCE_RATIO = 1.5f
        const val DEFAULT_HOLD_SLOP_DP = 24f
    }
}
