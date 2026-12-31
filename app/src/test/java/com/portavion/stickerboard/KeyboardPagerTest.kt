package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardPagerTest {
    private val slop = 24f

    @Test
    fun motionWithinTouchSlopStaysUnlocked() {
        assertEquals(DragAxis.None, resolveDragAxis(DragAxis.None, dx = 0f, dy = 0f, touchSlop = slop))
        assertEquals(DragAxis.None, resolveDragAxis(DragAxis.None, dx = slop, dy = 0f, touchSlop = slop))
        assertEquals(DragAxis.None, resolveDragAxis(DragAxis.None, dx = -slop, dy = slop, touchSlop = slop))
        assertEquals(DragAxis.None, resolveDragAxis(DragAxis.None, dx = 10f, dy = -20f, touchSlop = slop))
    }

    @Test
    fun horizontalMotionBeyondSlopLocksHorizontalInBothDirections() {
        assertEquals(DragAxis.Horizontal, resolveDragAxis(DragAxis.None, dx = 25f, dy = 0f, touchSlop = slop))
        assertEquals(DragAxis.Horizontal, resolveDragAxis(DragAxis.None, dx = -25f, dy = 12f, touchSlop = slop))
        assertEquals(DragAxis.Horizontal, resolveDragAxis(DragAxis.None, dx = 40f, dy = -39f, touchSlop = slop))
    }

    @Test
    fun verticalAndDiagonalTieBeyondSlopLockVertical() {
        assertEquals(DragAxis.Vertical, resolveDragAxis(DragAxis.None, dx = 0f, dy = 25f, touchSlop = slop))
        assertEquals(DragAxis.Vertical, resolveDragAxis(DragAxis.None, dx = 10f, dy = -30f, touchSlop = slop))
        assertEquals(DragAxis.Vertical, resolveDragAxis(DragAxis.None, dx = 30f, dy = 30f, touchSlop = slop))
        assertEquals(DragAxis.Vertical, resolveDragAxis(DragAxis.None, dx = -30f, dy = 30f, touchSlop = slop))
    }

    @Test
    fun lockedAxisStaysStickyRegardlessOfLaterMovement() {
        assertEquals(DragAxis.Horizontal, resolveDragAxis(DragAxis.Horizontal, dx = 0f, dy = 200f, touchSlop = slop))
        assertEquals(DragAxis.Vertical, resolveDragAxis(DragAxis.Vertical, dx = 200f, dy = 0f, touchSlop = slop))
    }
}
