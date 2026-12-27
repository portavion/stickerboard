package com.portavion.stickerboard

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoEditBitmapTest {
    @Test
    fun bitmapEditsMoveTheSamePixelsAsRasterEdits() {
        val raster = Raster(37, 20, IntArray(37 * 20) { 0xFF000000.toInt() or (it * 7919) })
        val bitmap = Bitmap.createBitmap(raster.argb, raster.width, raster.height, Bitmap.Config.ARGB_8888)
        for (turn in QuarterTurn.entries) for (flip in listOf(false, true)) {
            for (crop in listOf(CropRect.Full, CropRect(0.1f, 0.3f, 0.65f, 0.95f))) {
                val edit = PhotoEdit(Orientation(turn, flip), crop)
                val edited = bitmap.applyOrientation(edit.orientation).applyCrop(edit.crop, edit.orientation)
                val pixels = IntArray(edited.width * edited.height)
                edited.getPixels(pixels, 0, edited.width, 0, 0, edited.width, edited.height)
                assertEquals("$edit", edit.apply(raster), Raster(edited.width, edited.height, pixels))
            }
        }
    }
}
