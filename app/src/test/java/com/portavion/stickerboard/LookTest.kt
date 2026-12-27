package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookTest {
    @Test
    fun dieCutAddsWhiteBorderAroundOpaqueSquare() {
        val cut = Raster.filled(64, 64, 0x00000000).withRect(16, 16, 48, 48, 0xFF2020FF.toInt())
        val out = Look.DieCut.render(cut)
        assertTrue(out.width > 32 && out.width < 64)
        val r = Look.DieCut.borderRadius(cut.width, cut.height)
        val y = 1 + Look.DieCut.shadowDy(r)
        assertEquals(0xFFFFFFFF.toInt(), out.argb[out.index(out.width / 2, y)])
    }

    @Test
    fun cutoutIsIdempotent() {
        val cut = Raster.filled(64, 64, 0x00000000).withRect(16, 16, 48, 48, 0xFF2020FF.toInt())
        val once = Look.Cutout.render(cut)
        assertEquals(once, Look.Cutout.render(once))
        assertEquals(32, once.width)
        assertEquals(32, once.height)
    }

    @Test
    fun emptyRasterDoesNotCrash() {
        val empty = Raster.filled(8, 8, 0)
        val cutout = Look.Cutout.render(empty)
        val die = Look.DieCut.render(empty)
        assertEquals(0, cutout.alpha(0))
        assertEquals(0, die.alpha(0))
    }

    @Test
    fun fourQuarterTurnsEitherWayComeBackToZero() {
        val right = generateSequence(QuarterTurn.Zero) { it.clockwise() }.take(5).map { it.degrees }.toList()
        val left = generateSequence(QuarterTurn.Zero) { it.counterClockwise() }.take(5).map { it.degrees }.toList()
        assertEquals(listOf(0, 90, 180, 270, 0), right)
        assertEquals(listOf(0, 270, 180, 90, 0), left)
    }

    @Test
    fun oppositeQuarterTurnsCancelOut() {
        QuarterTurn.entries.forEach { turn ->
            assertEquals(turn, turn.clockwise().counterClockwise())
            assertEquals(turn, turn.counterClockwise().clockwise())
        }
    }

    @Test
    fun rotateMovesEveryPixelClockwise() {
        val upright = Raster(2, 3, intArrayOf(1, 2, 3, 4, 5, 6))
        assertEquals(upright, upright.rotate(QuarterTurn.Zero))
        assertEquals(Raster(3, 2, intArrayOf(5, 3, 1, 6, 4, 2)), upright.rotate(QuarterTurn.Clockwise90))
        assertEquals(Raster(2, 3, intArrayOf(6, 5, 4, 3, 2, 1)), upright.rotate(QuarterTurn.HalfTurn))
        assertEquals(Raster(3, 2, intArrayOf(2, 4, 6, 1, 3, 5)), upright.rotate(QuarterTurn.CounterClockwise90))
    }

    @Test
    fun rotationsUndoEachOther() {
        val upright = Raster(2, 3, intArrayOf(1, 2, 3, 4, 5, 6))
        val right = QuarterTurn.Clockwise90
        assertEquals(upright, upright.rotate(right).rotate(right).rotate(right).rotate(right))
        assertEquals(upright, upright.rotate(right).rotate(QuarterTurn.CounterClockwise90))
    }

    @Test
    fun flipHorizontalMirrorsEveryRow() {
        val upright = Raster(3, 2, intArrayOf(1, 2, 3, 4, 5, 6))
        assertEquals(Raster(3, 2, intArrayOf(3, 2, 1, 6, 5, 4)), upright.flipHorizontal())
        assertEquals(upright, upright.flipHorizontal().flipHorizontal())
    }

    @Test
    fun cropKeepsOnlyThePixelsInsideTheRect() {
        val upright = Raster(4, 3, IntArray(12) { it })
        assertEquals(Raster(2, 2, intArrayOf(5, 6, 9, 10)), upright.crop(1, 1, 2, 2))
        assertEquals(Raster(1, 3, intArrayOf(3, 7, 11)), upright.crop(3, 0, 1, 3))
        assertEquals(upright, upright.crop(0, 0, 4, 3))
    }

    @Test
    fun availableLooksListCutoutBeforeDieCut() {
        assertEquals(listOf(Look.Cutout, Look.DieCut), Look.all)
    }

    @Test
    fun dieCutShadowFallsDownwardAtEveryTurn() {
        val body = 0xFF2020FF.toInt()
        val corner = 0xFFFF2020.toInt()
        val cut = Raster.filled(40, 20, body).withRect(0, 0, 1, 1, corner)
        val topBorderInset = 6
        val sideShadowInset = 8
        val bottomShadowInset = 11
        val expected = mapOf(
            QuarterTurn.Zero to Placed(
                width = 40 + 2 * sideShadowInset,
                height = 20 + topBorderInset + bottomShadowInset,
                cornerX = sideShadowInset,
                cornerY = topBorderInset,
            ),
            QuarterTurn.Clockwise90 to Placed(
                width = 20 + 2 * sideShadowInset,
                height = 40 + topBorderInset + bottomShadowInset,
                cornerX = sideShadowInset + 20 - 1,
                cornerY = topBorderInset,
            ),
            QuarterTurn.HalfTurn to Placed(
                width = 40 + 2 * sideShadowInset,
                height = 20 + topBorderInset + bottomShadowInset,
                cornerX = sideShadowInset + 40 - 1,
                cornerY = topBorderInset + 20 - 1,
            ),
            QuarterTurn.CounterClockwise90 to Placed(
                width = 20 + 2 * sideShadowInset,
                height = 40 + topBorderInset + bottomShadowInset,
                cornerX = sideShadowInset,
                cornerY = topBorderInset + 40 - 1,
            ),
        )
        QuarterTurn.entries.forEach { turn ->
            val out = Look.DieCut.render(cut.rotate(turn))
            val at = out.argb.indexOf(corner)
            assertEquals("$turn", expected[turn], Placed(out.width, out.height, at % out.width, at / out.width))
            val top = out.argb[out.index(out.width / 2, 0)]
            val bottom = out.argb[out.index(out.width / 2, out.height - 1)]
            assertEquals("$turn top edge is border", 0xFFFFFF, top and 0xFFFFFF)
            assertEquals("$turn bottom edge is shadow", 0x000000, bottom and 0xFFFFFF)
            assertTrue("$turn shadow is translucent", bottom ushr 24 in 1..254)
        }
    }

    @Test
    fun dieCutAddsWhiteBorderAboveTheOpaqueSubject() {
        val cut = Raster.filled(48, 36, 0x00000000)
            .withRect(10, 8, 22, 24, 0xFFDD3344.toInt())
            .withRect(26, 14, 38, 28, 0x8022AA44.toInt())
        val out = Look.DieCut.render(cut)
        assertTrue(out.width > 28 && out.height > 20)
        val r = Look.DieCut.borderRadius(cut.width, cut.height)
        val firstOpaque = out.argb.indexOfFirst { it == 0xFFDD3344.toInt() }
        assertTrue("Opaque subject pixel present", firstOpaque >= 0)
        val ox = firstOpaque % out.width
        val oy = firstOpaque / out.width
        assertTrue("White border directly above subject", out.argb[out.index(ox + 4, (oy - r / 2).coerceAtLeast(0))] == 0xFFFFFFFF.toInt())
    }

    @Test
    fun whiteOverTranslucentWhiteStaysWhiteOnTheDieCutEdge() {
        val body = 0xFFFF0000.toInt()
        val cut = Raster.filled(2, 7, 0)
            .withRect(0, 6, 1, 7, body)
            .withRect(1, 0, 2, 1, 0x0BFFFFFF)
        val out = Look.DieCut.render(cut)
        val edge = out.argb.indexOf(body) - 6 * out.width + 1
        assertEquals(0x70FFFFFF, out.argb[edge])
    }

    @Test
    fun squaredDistancesMatchTheNearestOpaquePixelAcrossStripBoundaries() {
        val w = 37
        val h = 11
        val pixels = IntArray(w * h)
        val points = listOf(0 to 4, 9 to 8, 31 to 1, 36 to 9)
        for ((x, y) in points) pixels[y * w + x] = 0x80000000.toInt()
        pixels[5 * w + 19] = 0x7FFFFFFF
        val distances = squaredEuclideanDistanceTransform(pixels, w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val expected = points.minOf { (px, py) -> (x - px) * (x - px) + (y - py) * (y - py) }
            assertEquals("at ($x,$y)", expected, distances[y * w + x])
        }
    }

    private data class Placed(val width: Int, val height: Int, val cornerX: Int, val cornerY: Int)
}
