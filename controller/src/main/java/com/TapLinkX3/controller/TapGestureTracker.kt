package com.TapLinkX3.controller

import kotlin.math.hypot

/**
 * Decides whether one touch gesture is a tap or a drag.
 *
 * Distance is measured from where the finger landed, not summed along its path, so the small
 * back-and-forth roll of a normal fingertip tap does not turn it into a drag.
 */
class TapGestureTracker(private val slopPx: Float) {
    private var startX = 0f
    private var startY = 0f

    /** True once the finger has left the slop circle or a second finger has joined. */
    var isDragging = false
        private set

    private var isMultiTouch = false

    val isTap: Boolean
        get() = !isDragging && !isMultiTouch

    fun onDown(x: Float, y: Float) {
        startX = x
        startY = y
        isDragging = false
        isMultiTouch = false
    }

    fun onMove(x: Float, y: Float, pointerCount: Int = 1) {
        if (pointerCount > 1) {
            isMultiTouch = true
            isDragging = true
        }
        if (!isDragging && hypot(x - startX, y - startY) > slopPx) {
            isDragging = true
        }
    }
}
