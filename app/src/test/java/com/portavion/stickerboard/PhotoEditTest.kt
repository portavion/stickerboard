package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoEditTest {
    private val photo = Raster(8, 4, IntArray(32) { it })
    private val steps: List<Pair<(PhotoEdit) -> PhotoEdit, (Raster) -> Raster>> = listOf(
        { e: PhotoEdit -> e.rotateClockwise() } to { r: Raster -> r.rotate(QuarterTurn.Clockwise90) },
        { e: PhotoEdit -> e.rotateCounterClockwise() } to { r: Raster -> r.rotate(QuarterTurn.CounterClockwise90) },
        { e: PhotoEdit -> e.flipHorizontal() } to { r: Raster -> r.flipHorizontal() },
    )
    private val sizes = listOf(1000 to 500, 600 to 900, 800 to 800)
    private val presets = listOf(AspectPreset.Square, AspectPreset.Wide4x3, AspectPreset.Tall3x4)

    @Test
    fun everySequenceOfTurnsAndFlipsMatchesDoingThemOnePixelStepAtATime() {
        val reached = mutableSetOf<Orientation>()
        fun walk(edit: PhotoEdit, expected: Raster, depth: Int) {
            reached += edit.orientation
            assertEquals("${edit.orientation}", expected, edit.apply(photo))
            assertEquals(
                "${edit.orientation}",
                expected.width to expected.height,
                edit.orientation.outputDimensions(photo.width, photo.height),
            )
            if (depth == 0) return
            steps.forEach { (change, onPixels) -> walk(change(edit), onPixels(expected), depth - 1) }
        }
        walk(PhotoEdit(), photo, depth = 5)
        assertEquals(8, reached.size)
    }

    @Test
    fun turningAndFlippingKeepTheCroppedPixels() {
        fun walk(edit: PhotoEdit, expected: Raster, depth: Int) {
            assertEquals("$edit", expected, edit.apply(photo))
            if (depth == 0) return
            steps.forEach { (change, onPixels) -> walk(change(edit), onPixels(expected), depth - 1) }
        }
        val cropped = PhotoEdit(crop = CropRect(0.125f, 0.25f, 0.5f, 0.75f))
        walk(cropped, Raster(3, 2, intArrayOf(9, 10, 11, 17, 18, 19)), depth = 4)
        val halfPixel = PhotoEdit(crop = CropRect(0.1875f, 0.125f, 0.5625f, 0.625f))
        walk(halfPixel, Raster(3, 2, intArrayOf(10, 11, 12, 18, 19, 20)), depth = 4)
    }

    @Test
    fun mirroredCropDoesNotRoundDownAfterSubtractingAFractionFromOne() {
        val source = Raster(10, 1, IntArray(10) { it })
        val edit = PhotoEdit(crop = CropRect(0.15f, 0f, 0.45f, 1f))
        assertEquals(Raster(3, 1, intArrayOf(2, 3, 4)), edit.apply(source))
        assertEquals(Raster(3, 1, intArrayOf(4, 3, 2)), edit.flipHorizontal().apply(source))
    }

    @Test
    fun quarterTurnSwapsTheAspectSoTheCropStaysLocked() {
        val wide = PhotoEdit().withAspect(AspectPreset.Wide4x3, 1000, 500)
        assertEquals(AspectPreset.Tall3x4, wide.rotateClockwise().aspect)
        assertEquals(AspectPreset.Tall3x4, wide.rotateCounterClockwise().aspect)
        assertEquals(AspectPreset.Wide4x3, wide.flipHorizontal().aspect)
        val turned = wide.rotateClockwise().crop.pixelRect(500, 1000)
        assertEquals(3f / 4f, turned.width.toFloat() / turned.height, 0.01f)
        assertEquals(AspectPreset.Square, PhotoEdit(aspect = AspectPreset.Square).rotateClockwise().aspect)
        assertEquals(AspectPreset.Free, PhotoEdit().rotateClockwise().aspect)
    }

    @Test
    fun onlyAnUntouchedPhotoIsTheIdentity() {
        assertTrue(PhotoEdit().isIdentity)
        assertTrue(PhotoEdit(aspect = AspectPreset.Square).isIdentity)
        assertTrue(PhotoEdit().withCrop(CropRect(0.00005f, 0f, 1f, 0.99995f)).isIdentity)
        assertFalse(PhotoEdit().withCrop(CropRect(0f, 0f, 1f, 0.99f)).isIdentity)
        assertFalse(PhotoEdit().rotateClockwise().isIdentity)
        assertFalse(PhotoEdit().flipHorizontal().isIdentity)
        assertTrue(PhotoEdit().flipHorizontal().flipHorizontal().isIdentity)
        assertEquals(PhotoEdit(), PhotoEdit().flipHorizontal().withCrop(CropRect(0f, 0f, 0.5f, 1f)).reset())
    }

    @Test
    fun cropRectRejectsEmptyAndOutOfBounds() {
        assertThrows(IllegalArgumentException::class.java) { CropRect(0.5f, 0f, 0.5f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { CropRect(0f, 0.6f, 1f, 0.5f) }
        assertThrows(IllegalArgumentException::class.java) { CropRect(-0.1f, 0f, 1f, 1f) }
        assertThrows(IllegalArgumentException::class.java) { CropRect(0f, 0f, 1f, 1.1f) }
        assertThrows(IllegalArgumentException::class.java) { CropRect(Float.NaN, 0f, 1f, 1f) }
    }

    @Test
    fun pixelRectStaysInsideThePhotoAndNeverEmpties() {
        assertEquals(PixelRect(0, 0, 1024, 683), CropRect.Full.pixelRect(1024, 683))
        assertEquals(PixelRect(250, 125, 500, 250), CropRect(0.25f, 0.25f, 0.75f, 0.75f).pixelRect(1000, 500))
        assertEquals(PixelRect(2, 0, 1, 1), CropRect(0.95f, 0f, 1f, 0.05f).pixelRect(3, 3))
    }

    @Test
    fun aspectPresetTakesTheLargestCenteredCropOfAnUncroppedPhoto() {
        val expected = mapOf(
            (1000 to 500) to listOf(PixelRect(250, 0, 500, 500), PixelRect(167, 0, 667, 500), PixelRect(313, 0, 375, 500)),
            (600 to 900) to listOf(PixelRect(0, 150, 600, 600), PixelRect(0, 225, 600, 450), PixelRect(0, 50, 600, 800)),
            (800 to 800) to listOf(PixelRect(0, 0, 800, 800), PixelRect(0, 100, 800, 600), PixelRect(100, 0, 600, 800)),
        )
        sizes.forEach { (w, h) ->
            val actual = presets.map { PhotoEdit().withAspect(it, w, h).crop.pixelRect(w, h) }
            assertEquals("${w}x$h", expected[w to h], actual)
        }
    }

    @Test
    fun aspectPresetFollowsTheTurnedPhoto() {
        val edit = PhotoEdit().rotateClockwise().withAspect(AspectPreset.Wide4x3, 1000, 500)
        assertEquals(PixelRect(0, 313, 500, 375), edit.crop.pixelRect(500, 1000))
    }

    @Test
    fun switchingPresetsDoesNotShrinkTheCrop() {
        sizes.forEach { (w, h) ->
            val direct = PhotoEdit().withAspect(AspectPreset.Wide4x3, w, h)
            val roundabout = presets.fold(PhotoEdit()) { edit, preset -> edit.withAspect(preset, w, h) }
                .withAspect(AspectPreset.Wide4x3, w, h)
            assertEquals(direct.crop.pixelRect(w, h), roundabout.crop.pixelRect(w, h))
        }
        val small = CropRect(0.4f, 0.4f, 0.6f, 0.6f)
        val back = small.fittedToAspect(4f / 3f, 1f).fittedToAspect(1f, 1f)
        assertRect(small, back)
    }

    @Test
    fun fittingACropInTheCornerSlidesItBackInside() {
        val fitted = CropRect(0f, 0.8f, 0.2f, 1f).fittedToAspect(4f / 3f, 1f)
        assertEquals(0f, fitted.left, 0f)
        assertEquals(4f / 3f, fitted.width / fitted.height, 1e-3f)
        assertEquals(0.9f, (fitted.top + fitted.bottom) / 2f, 1e-4f)
        val panorama = CropRect.Full.fittedToAspect(1f, 10f)
        assertRect(CropRect(0.45f, 0f, 0.55f, 1f), panorama)
    }

    @Test
    fun choosingFreeKeepsTheCrop() {
        val square = PhotoEdit().withAspect(AspectPreset.Square, 1000, 500)
        assertEquals(square.copy(aspect = AspectPreset.Free), square.withAspect(AspectPreset.Free, 1000, 500))
    }

    @Test
    fun touchFindsCornersThenEdgesThenTheMiddle() {
        fun hit(x: Float, y: Float) = hitTestCropHandle(x, y, 100f, 100f, 400f, 300f, handleRadius = 20f)
        assertEquals(CropHandle.TopLeft, hit(85f, 85f))
        assertEquals(CropHandle.TopLeft, hit(115f, 115f))
        assertEquals(CropHandle.TopRight, hit(410f, 95f))
        assertEquals(CropHandle.BottomLeft, hit(95f, 310f))
        assertEquals(CropHandle.BottomRight, hit(400f, 300f))
        assertEquals(CropHandle.Top, hit(250f, 90f))
        assertEquals(CropHandle.Bottom, hit(180f, 315f))
        assertEquals(CropHandle.Left, hit(110f, 200f))
        assertEquals(CropHandle.Right, hit(419f, 200f))
        assertEquals(CropHandle.Move, hit(250f, 200f))
        assertNull(hit(250f, 79f))
        assertNull(hit(421f, 200f))
        assertNull(hit(79f, 79f))
    }

    @Test
    fun aFrameSmallerThanTheHandlesCanStillBeMoved() {
        assertEquals(CropHandle.Move, hitTestCropHandle(120f, 120f, 100f, 100f, 140f, 140f, handleRadius = 30f))
        assertEquals(CropHandle.TopLeft, hitTestCropHandle(105f, 105f, 100f, 100f, 140f, 140f, handleRadius = 30f))
    }

    @Test
    fun freeDragMovesOnlyTheGrabbedSides() {
        val start = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        val expected = mapOf(
            CropHandle.TopLeft to CropRect(0.3f, 0.25f, 0.8f, 0.8f),
            CropHandle.TopRight to CropRect(0.2f, 0.25f, 0.9f, 0.8f),
            CropHandle.BottomLeft to CropRect(0.3f, 0.2f, 0.8f, 0.85f),
            CropHandle.BottomRight to CropRect(0.2f, 0.2f, 0.9f, 0.85f),
            CropHandle.Top to CropRect(0.2f, 0.25f, 0.8f, 0.8f),
            CropHandle.Bottom to CropRect(0.2f, 0.2f, 0.8f, 0.85f),
            CropHandle.Left to CropRect(0.3f, 0.2f, 0.8f, 0.8f),
            CropHandle.Right to CropRect(0.2f, 0.2f, 0.9f, 0.8f),
            CropHandle.Move to CropRect(0.3f, 0.25f, 0.9f, 0.85f),
        )
        CropHandle.entries.forEach { assertRect(expected.getValue(it), dragCropRect(start, it, 0.1f, 0.05f, 2f, null)) }
    }

    @Test
    fun freeDragStopsAtThePhotoAndAtTheSmallestCrop() {
        val start = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        assertRect(CropRect(0f, 0f, 0.8f, 0.8f), dragCropRect(start, CropHandle.TopLeft, -5f, -5f, 1f, null))
        assertRect(CropRect(0.2f, 0.2f, 1f, 1f), dragCropRect(start, CropHandle.BottomRight, 5f, 5f, 1f, null))
        assertRect(CropRect(0.68f, 0.68f, 0.8f, 0.8f), dragCropRect(start, CropHandle.TopLeft, 5f, 5f, 1f, null))
        assertRect(CropRect(0.2f, 0.2f, 0.32f, 0.8f), dragCropRect(start, CropHandle.Right, -5f, 0f, 1f, null))
        assertRect(CropRect(0.4f, 0f, 1f, 0.6f), dragCropRect(start, CropHandle.Move, 5f, -5f, 1f, null))
        val sliver = CropRect(0f, 0f, 0.05f, 1f)
        assertRect(sliver, dragCropRect(sliver, CropHandle.Right, -1f, 0f, 1f, null))
    }

    @Test
    fun lockedDragKeepsThePixelShapeAndTheOppositeSideOnEveryPhoto() {
        val deltas = listOf(-2f, -0.3f, -0.05f, 0f, 0.07f, 0.4f, 2f)
        for ((w, h) in sizes) for (preset in presets) {
            val imageAspect = w.toFloat() / h
            val start = CropRect(0.3f, 0.3f, 0.7f, 0.7f).fittedToAspect(preset.ratio!!, imageAspect)
            for (handle in CropHandle.entries) for (dx in deltas) for (dy in deltas) {
                val next = dragCropRect(start, handle, dx, dy, imageAspect, preset.ratio)
                val at = "${w}x$h $preset $handle $dx,$dy"
                assertEquals(at, preset.ratio, next.width * w / (next.height * h), 1e-3f)
                assertTrue(at, minOf(next.width, next.height) >= CropRect.MIN_CROP_FRACTION - 1e-4f)
                if (handle.x < 0) assertEquals(at, start.right, next.right, 1e-4f)
                if (handle.x > 0) assertEquals(at, start.left, next.left, 1e-4f)
                if (handle.y < 0) assertEquals(at, start.bottom, next.bottom, 1e-4f)
                if (handle.y > 0) assertEquals(at, start.top, next.top, 1e-4f)
            }
        }
    }

    @Test
    fun lockedDragFollowsTheFinger() {
        val start = CropRect(0.2f, 0.2f, 0.6f, 0.6f)
        assertRect(CropRect(0.2f, 0.2f, 0.7f, 0.7f), dragCropRect(start, CropHandle.BottomRight, 0.1f, 0.1f, 1f, 1f))
        assertRect(CropRect(0.2f, 0.2f, 0.5f, 0.5f), dragCropRect(start, CropHandle.BottomRight, -0.2f, 0f, 1f, 1f))
        assertRect(CropRect(0.2f, 0.15f, 0.7f, 0.65f), dragCropRect(start, CropHandle.Right, 0.1f, 0f, 1f, 1f))
        assertRect(CropRect(0.2f, 0.2f, 1f, 1f), dragCropRect(start, CropHandle.BottomRight, 3f, 3f, 1f, 1f))
        assertRect(CropRect(0f, 0.2f, 0.8f, 1f), dragCropRect(start, CropHandle.Bottom, 0f, 3f, 1f, 1f))
    }

    private fun assertRect(expected: CropRect, actual: CropRect) {
        val message = "expected $expected but was $actual"
        assertEquals(message, expected.left, actual.left, 1e-4f)
        assertEquals(message, expected.top, actual.top, 1e-4f)
        assertEquals(message, expected.right, actual.right, 1e-4f)
        assertEquals(message, expected.bottom, actual.bottom, 1e-4f)
    }
}
