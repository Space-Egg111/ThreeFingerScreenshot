package com.threefingerscreenshot.xposed.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeFingerTrackerTest {

    @Test
    fun triggersWhenThreeFingersSwipeDownWithinWindowAndCooldown() {
        val tracker = ThreeFingerTracker()
        val ids = intArrayOf(0, 1, 2)
        val x = floatArrayOf(100f, 300f, 500f)
        val y = floatArrayOf(200f, 210f, 205f)

        tracker.onTouchDown(0, x[0], y[0], eventTimeMs = 1000L, uptimeMs = 1000L, isEligible = true)
        tracker.onPointerDown(1, x[1], y[1], eventTimeMs = 1040L, pointerCount = 2)
        tracker.onPointerDown(2, x[2], y[2], eventTimeMs = 1090L, pointerCount = 3)

        // Move past 300px downward with tiny horizontal drift
        y[0] += 320f
        y[1] += 320f
        y[2] += 320f
        x[0] += 20f

        val fired = tracker.onMove(
            eventTimeMs = 1150L,
            uptimeMs = 1150L,
            pointerCount = 3,
            thresholdPx = 300f,
            findIndex = { id -> ids.indexOf(id) },
            getX = { i -> x[i] },
            getY = { i -> y[i] },
        )
        assertTrue(fired)

        // Does not double-fire on subsequent moves
        y[0] += 100f
        y[1] += 100f
        y[2] += 100f
        assertFalse(
            tracker.onMove(
                eventTimeMs = 1180L,
                uptimeMs = 1180L,
                pointerCount = 3,
                thresholdPx = 300f,
                findIndex = { id -> ids.indexOf(id) },
                getX = { i -> x[i] },
                getY = { i -> y[i] },
            ),
        )
        tracker.onTouchEnd()

        // Rejected during 600ms cooldown
        tracker.onTouchDown(0, 100f, 200f, eventTimeMs = 1400L, uptimeMs = 1400L, isEligible = true)
        tracker.onPointerDown(1, 300f, 200f, eventTimeMs = 1420L, pointerCount = 2)
        tracker.onPointerDown(2, 500f, 200f, eventTimeMs = 1440L, pointerCount = 3)
        assertFalse(
            tracker.onMove(
                eventTimeMs = 1500L,
                uptimeMs = 1500L,
                pointerCount = 3,
                thresholdPx = 300f,
                findIndex = { it },
                getX = { 100f + it * 200f },
                getY = { 600f },
            ),
        )
    }

    @Test
    fun rejectsFourthPointerAndSlowLandingWindow() {
        val tracker = ThreeFingerTracker()
        tracker.onTouchDown(0, 100f, 100f, eventTimeMs = 1000L, uptimeMs = 1000L, isEligible = true)
        tracker.onPointerDown(1, 200f, 100f, eventTimeMs = 1050L, pointerCount = 2)
        tracker.onPointerDown(2, 300f, 100f, eventTimeMs = 1080L, pointerCount = 3)
        tracker.onPointerDown(3, 400f, 100f, eventTimeMs = 1100L, pointerCount = 4)

        assertFalse(
            tracker.onMove(
                eventTimeMs = 1150L,
                uptimeMs = 1150L,
                pointerCount = 4,
                thresholdPx = 100f,
                findIndex = { it },
                getX = { 100f + it * 100f },
                getY = { 500f },
            ),
        )
        tracker.onTouchEnd()

        // > 180ms landing window between finger 1 and finger 3
        tracker.onTouchDown(0, 100f, 100f, eventTimeMs = 2000L, uptimeMs = 2000L, isEligible = true)
        tracker.onPointerDown(1, 200f, 100f, eventTimeMs = 2050L, pointerCount = 2)
        tracker.onPointerDown(2, 300f, 100f, eventTimeMs = 2200L, pointerCount = 3)
        assertFalse(
            tracker.onMove(
                eventTimeMs = 2250L,
                uptimeMs = 2250L,
                pointerCount = 3,
                thresholdPx = 100f,
                findIndex = { it },
                getX = { 100f + it * 100f },
                getY = { 500f },
            ),
        )
    }

    @Test
    fun rejectsDiagonalSwipeAndPointerLiftBeforeThreshold() {
        val tracker = ThreeFingerTracker()
        tracker.onTouchDown(0, 100f, 100f, eventTimeMs = 1000L, uptimeMs = 1000L, isEligible = true)
        tracker.onPointerDown(1, 200f, 100f, eventTimeMs = 1020L, pointerCount = 2)
        tracker.onPointerDown(2, 300f, 100f, eventTimeMs = 1040L, pointerCount = 3)

        // deltaY = 200, deltaX = 200 -> 200 > 200*1.5 is false
        assertFalse(
            tracker.onMove(
                eventTimeMs = 1100L,
                uptimeMs = 1100L,
                pointerCount = 3,
                thresholdPx = 150f,
                findIndex = { it },
                getX = { 300f + it * 100f },
                getY = { 300f },
            ),
        )

        // Lifting one finger rejects remaining sequence
        tracker.onPointerUp()
        assertFalse(
            tracker.onMove(
                eventTimeMs = 1140L,
                uptimeMs = 1140L,
                pointerCount = 2,
                thresholdPx = 150f,
                findIndex = { it },
                getX = { 100f + it * 100f },
                getY = { 500f },
            ),
        )
    }

    @Test
    fun holdCandidateActivatesWithinSlopAndPreventsDoubleSwipe() {
        val tracker = ThreeFingerTracker()
        val ids = intArrayOf(10, 11, 12)
        val x = floatArrayOf(100f, 300f, 500f)
        val y = floatArrayOf(400f, 400f, 400f)

        tracker.onTouchDown(10, x[0], y[0], eventTimeMs = 1000L, uptimeMs = 1000L, isEligible = true)
        assertFalse(tracker.isHoldCandidate)
        tracker.onPointerDown(11, x[1], y[1], eventTimeMs = 1050L, pointerCount = 2)
        assertFalse(tracker.isHoldCandidate)
        tracker.onPointerDown(12, x[2], y[2], eventTimeMs = 1100L, pointerCount = 3)
        assertTrue(tracker.isHoldCandidate)

        // Small jitter within 72px (24dp * 3) slop keeps hold candidate valid
        x[0] += 18f
        y[1] += 20f
        assertEquals(24f, ThreeFingerTracker.DEFAULT_HOLD_SLOP_DP)
        assertTrue(
            tracker.evaluateHoldSlop(
                pointerCount = 3,
                holdSlopPx = 72f,
                findIndex = { id -> ids.indexOf(id) },
                getX = { i -> x[i] },
                getY = { i -> y[i] },
            ),
        )
        assertTrue(tracker.isHoldCandidate)

        assertTrue(tracker.activateHold(uptimeMs = 1550L))
        assertFalse(tracker.isHoldCandidate)
        assertFalse(tracker.activateHold(uptimeMs = 1560L))

        // Downward swipe must NOT fire once hold has activated
        y[0] += 400f
        y[1] += 400f
        y[2] += 400f
        assertFalse(
            tracker.onMove(
                eventTimeMs = 1600L,
                uptimeMs = 1600L,
                pointerCount = 3,
                thresholdPx = 200f,
                findIndex = { id -> ids.indexOf(id) },
                getX = { i -> x[i] },
                getY = { i -> y[i] },
            ),
        )
        tracker.onTouchEnd()
    }

    @Test
    fun movingPastHoldSlopCancelsHoldAndHandsOffToDownwardSwipe() {
        val tracker = ThreeFingerTracker()
        val ids = intArrayOf(0, 1, 2)
        val x = floatArrayOf(100f, 300f, 500f)
        val y = floatArrayOf(200f, 200f, 200f)

        tracker.onTouchDown(0, x[0], y[0], eventTimeMs = 1000L, uptimeMs = 1000L, isEligible = true)
        tracker.onPointerDown(1, x[1], y[1], eventTimeMs = 1040L, pointerCount = 2)
        tracker.onPointerDown(2, x[2], y[2], eventTimeMs = 1080L, pointerCount = 3)
        assertTrue(tracker.isHoldCandidate)

        // Move 90px down (> 72px hold slop, < 300px swipe threshold)
        y[0] += 90f
        y[1] += 90f
        y[2] += 90f
        assertFalse(
            tracker.evaluateHoldSlop(
                pointerCount = 3,
                holdSlopPx = 72f,
                findIndex = { id -> ids.indexOf(id) },
                getX = { i -> x[i] },
                getY = { i -> y[i] },
            ),
        )
        assertFalse(tracker.isHoldCandidate)
        assertFalse(tracker.activateHold(uptimeMs = 1500L))

        // Downward swipe continues seamlessly and fires once threshold is reached
        y[0] += 260f
        y[1] += 260f
        y[2] += 260f
        assertTrue(
            tracker.onMove(
                eventTimeMs = 1200L,
                uptimeMs = 1200L,
                pointerCount = 3,
                thresholdPx = 300f,
                findIndex = { id -> ids.indexOf(id) },
                getX = { i -> x[i] },
                getY = { i -> y[i] },
            ),
        )
    }

    @Test
    fun fourthFingerOrEarlyLiftCancelsHoldCandidate() {
        val tracker = ThreeFingerTracker()
        tracker.onTouchDown(0, 100f, 100f, eventTimeMs = 1000L, uptimeMs = 1000L, isEligible = true)
        tracker.onPointerDown(1, 200f, 100f, eventTimeMs = 1020L, pointerCount = 2)
        tracker.onPointerDown(2, 300f, 100f, eventTimeMs = 1040L, pointerCount = 3)
        assertTrue(tracker.isHoldCandidate)

        // 4th finger cancels hold
        tracker.onPointerDown(3, 400f, 100f, eventTimeMs = 1060L, pointerCount = 4)
        assertFalse(tracker.isHoldCandidate)
        assertFalse(tracker.activateHold(uptimeMs = 1600L))
        tracker.onTouchEnd()

        // Early pointer lift cancels hold
        tracker.onTouchDown(0, 100f, 100f, eventTimeMs = 2000L, uptimeMs = 2000L, isEligible = true)
        tracker.onPointerDown(1, 200f, 100f, eventTimeMs = 2020L, pointerCount = 2)
        tracker.onPointerDown(2, 300f, 100f, eventTimeMs = 2040L, pointerCount = 3)
        assertTrue(tracker.isHoldCandidate)
        tracker.onPointerUp()
        assertFalse(tracker.isHoldCandidate)
        assertFalse(tracker.activateHold(uptimeMs = 2600L))
    }
}
