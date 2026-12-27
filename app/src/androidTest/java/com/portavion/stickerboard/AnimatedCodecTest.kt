package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AnimatedCodecTest {
    @Test
    @SdkSuppress(minSdkVersion = 30)
    @Suppress("DEPRECATION")
    fun webpUpdatesPreservePixelsTimingAndDisposalOnGifDelivery() {
        fun frame(x: Int, size: Int, color: Int, delay: Int): AnimatedWebpFrame {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            assertTrue(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, bytes))
            return AnimatedWebpFrame(x, 0, size, size, delay, bytes.toByteArray())
        }

        val webp = muxAnimatedWebp(
            4, 4,
            listOf(
                frame(0, 4, Color.RED, 100),
                frame(2, 2, 0x800000FF.toInt(), 200),
                frame(0, 2, Color.GREEN, 300),
            ),
        )!!
        val data = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN)
        val first = 44
        val second = first + 8 + data.getInt(first + 4)
        data.putInt(38, Color.YELLOW)
        webp[first + 23] = 2
        webp[second + 23] = 1

        val gif = AnimatedGif.transcodeAnimatedWebp(webp)!!
        val movie = Movie.decodeByteArray(gif, 0, gif.size)!!
        assertEquals(600, movie.duration())
        val result = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        movie.setTime(150)
        movie.draw(canvas, 0f, 0f)
        assertEquals(Color.RED, result.getPixel(0, 3))
        val blended = result.getPixel(3, 0)
        assertTrue(Color.red(blended) in 115..140 && Color.blue(blended) in 115..140)
        movie.setTime(350)
        movie.draw(canvas, 0f, 0f)
        assertEquals(Color.GREEN, result.getPixel(0, 0))
        assertEquals(Color.YELLOW, result.getPixel(3, 0))
        assertEquals(Color.RED, result.getPixel(3, 3))

        webp.fill(0, second + 24, second + 8 + data.getInt(second + 4))
        assertNull(AnimatedGif.transcodeAnimatedWebp(webp))
    }

    @Test
    fun bitmapEncoderCropsWithTheCanvasStrideAndRejectsAnImpossibleBudget() {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        for (y in 4..6) for (x in 2..5) bitmap.setPixel(x, y, Color.RED)
        val bytes = encodeAnimatedWebpWithin(listOf(bitmap), 8, 8, 100)!!
        val frame = demuxAnimatedWebp(bytes)!!.frames.single()
        assertEquals(2 to 4, frame.x to frame.y)
        val image = BitmapFactory.decodeByteArray(frame.singleFrameWebp, 0, frame.singleFrameWebp.size)!!
        assertEquals(4 to 3, image.width to image.height)
        assertTrue(Color.red(image.getPixel(3, 2)) > 240)
        assertNull(encodeAnimatedWebpWithin(listOf(bitmap), 8, 8, 100, maxBytes = 1))

        val rgba = listOf(ByteArray(8 * 8 * 4) { -1 }, ByteArray(8 * 8 * 4))
        assertNotNull(encodeAnimatedWebpRgbaWithin(rgba, 8, 8, 100))
        assertNull(encodeAnimatedWebpRgbaWithin(rgba, 8, 8, 100, maxBytes = 1))
    }
}
