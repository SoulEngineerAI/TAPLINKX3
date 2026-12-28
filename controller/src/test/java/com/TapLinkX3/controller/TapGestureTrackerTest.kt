package com.TapLinkX3.controller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TapGestureTrackerTest {
    private val tracker = TapGestureTracker(28f)

    @Test
    fun stationaryTouchIsTap() {
        tracker.onDown(100f, 100f)
        tracker.onMove(100f, 100f)
        assertTrue(tracker.isTap)
    }

    @Test
    fun jitterLongerThanSlopInTotalIsStillTap() {
        tracker.onDown(100f, 100f)
        // 80 px of total travel, never more than 8 px from the start
        repeat(5) {
            tracker.onMove(108f, 100f)
            tracker.onMove(100f, 100f)
        }
        assertTrue(tracker.isTap)
        assertFalse(tracker.isDragging)
    }

    @Test
    fun leavingSlopIsDragEvenAfterReturning() {
        tracker.onDown(100f, 100f)
        tracker.onMove(140f, 100f)
        tracker.onMove(100f, 100f)
        assertTrue(tracker.isDragging)
        assertFalse(tracker.isTap)
    }

    @Test
    fun slopIsCircular() {
        tracker.onDown(0f, 0f)
        tracker.onMove(25f, 25f) // 35 px diagonally
        assertFalse(tracker.isTap)
    }

    @Test
    fun exactlyAtSlopIsTap() {
        tracker.onDown(0f, 0f)
        tracker.onMove(28f, 0f)
        assertTrue(tracker.isTap)
    }

    @Test
    fun secondFingerIsNeverTap() {
        tracker.onDown(100f, 100f)
        tracker.onMove(100f, 100f, pointerCount = 2)
        tracker.onMove(100f, 100f, pointerCount = 1)
        assertFalse(tracker.isTap)
        assertTrue(tracker.isDragging)
    }

    @Test
    fun nextTouchStartsClean() {
        tracker.onDown(0f, 0f)
        tracker.onMove(200f, 0f, pointerCount = 2)
        tracker.onDown(200f, 0f)
        assertTrue(tracker.isTap)
    }
}
