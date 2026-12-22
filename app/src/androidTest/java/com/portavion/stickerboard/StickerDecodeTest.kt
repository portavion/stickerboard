package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StickerDecodeTest {
    /** [ImageDecoder] honours the EXIF tag by itself, so it says where each corner belongs. */
    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun sidewaysPhonePhotosDecodeUpright() {
        val corners = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE)
        val stored = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until 32) for (x in 0 until 64) {
            stored.setPixel(x, y, corners[(if (x < 32) 0 else 1) + (if (y < 16) 0 else 2)])
        }
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "exif.jpg")
        for (tag in ExifInterface.ORIENTATION_NORMAL..ExifInterface.ORIENTATION_ROTATE_270) {
            file.outputStream().use { stored.compress(Bitmap.CompressFormat.JPEG, 100, it) }
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, tag.toString())
                saveAttributes()
            }
            val expected = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            assertEquals("tag $tag", cornerColors(expected), cornerColors(StickerStore.decode(ImageFile(file, ImageFormat.JPEG))!!))
        }
        file.delete()
    }

    private fun cornerColors(b: Bitmap): List<Any> =
        listOf(b.width, b.height) + listOf(4 to 4, b.width - 5 to 4, 4 to b.height - 5, b.width - 5 to b.height - 5).map { (x, y) ->
            val p = b.getPixel(x, y)
            Triple(Color.red(p) > 127, Color.green(p) > 127, Color.blue(p) > 127)
        }
}
