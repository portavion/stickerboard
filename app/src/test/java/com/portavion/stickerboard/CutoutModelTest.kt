package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CutoutModelTest {
    @Test
    fun emptyMaskReturnsNull() {
        val w = 32
        val h = 32
        val argb = IntArray(w * h) { 0xFF336699.toInt() }
        val mask = FloatArray(16 * 16) { 0.02f }
        assertNull(refineMatte(argb, w, h, mask, 16, 16))
    }

    @Test
    fun lowAlphaNoiseBelowFloorIsClearedWhileSubjectStaysSolid() {
        val w = 64
        val h = 64
        val argb = IntArray(w * h) { 0xFF228822.toInt() }
        val mask = FloatArray(w * h) { 0f }
        for (y in 8 until 24) {
            for (x in 8 until 24) {
                argb[y * w + x] = 0xFFFF4422.toInt()
                mask[y * w + x] = 0.98f
            }
        }
        for (y in 44 until 58) {
            for (x in 44 until 58) {
                mask[y * w + x] = 0.08f
            }
        }
        val cut = refineMatte(argb, w, h, mask, w, h)
        assertNotNull(cut)
        cut!!
        assertEquals(255, cut.alpha(cut.index(16, 16)))
        assertEquals(0, cut.alpha(cut.index(50, 50)))
    }

    @Test
    fun semiTransparentEdgeDecontaminatesBackgroundColor() {
        val w = 32
        val h = 32
        val argb = IntArray(w * h) { i ->
            val x = i % w
            when {
                x < 16 -> 0xFFFF1010.toInt()
                x == 16 -> 0xFF808010.toInt()
                else -> 0xFF10FF10.toInt()
            }
        }
        val mask = FloatArray(w * h) { i ->
            val x = i % w
            when {
                x < 16 -> 1.0f
                x == 16 -> 0.5f
                else -> 0.0f
            }
        }
        val cut = refineMatte(argb, w, h, mask, w, h)!!
        val edge = cut.argb[cut.index(16, 16)]
        val r = (edge ushr 16) and 0xFF
        val g = (edge ushr 8) and 0xFF
        assertTrue("Expected edge pixel to shift toward red foreground (r=$r, g=$g)", r > g)
    }
}
