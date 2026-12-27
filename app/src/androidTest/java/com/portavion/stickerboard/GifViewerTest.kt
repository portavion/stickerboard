package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GifViewerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "gif-viewer-test-${System.nanoTime()}")
    private val prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val hintSeenBefore = prefs.getBoolean("hint_seen", false)

    @Before
    fun setUp() {
        dir.mkdirs()
        prefs.edit().putBoolean("hint_seen", false).commit()
    }

    @After
    fun tearDown() {
        prefs.edit().putBoolean("hint_seen", hintSeenBefore).commit()
        dir.deleteRecursively()
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun multiFrameGifDecodesToAnEndlessAnimation() {
        val bytes = gifBytes(64, 48)
        assertEquals("NETSCAPE2.0", String(bytes, 22, 11))
        bytes[35] = 2
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        val original = ImageDecoder.decodeDrawable(source) as AnimatedImageDrawable
        assertTrue(original.repeatCount > 0)
        val drawable = decodeAnimated(bytes)

        assertEquals(AnimatedImageDrawable.REPEAT_INFINITE, drawable.repeatCount)
        assertEquals(64 to 48, drawable.intrinsicWidth to drawable.intrinsicHeight)
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun oversizedGifIsScaledDownInProportion() {
        val drawable = decodeAnimated(gifBytes(1536, 768))

        assertEquals(1024 to 512, drawable.intrinsicWidth to drawable.intrinsicHeight)
    }

    @Test
    fun damagedAndMissingFilesDecodeToNull() {
        val damaged = File(dir, "damaged.gif").apply { writeBytes(gifBytes(16, 16).copyOf(10)) }

        assertNull(decodeAnimatedMedia(ImageFile(damaged, ImageFormat.GIF)))
        assertNull(decodeAnimatedMedia(ImageFile(File(dir, "missing.gif"), ImageFormat.GIF)))
    }

    @Test
    fun gifsOpenInTheViewerAndOtherStickersInTheEditor() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val store = StickerStore(File(dir, "stickers"), File(dir, "cache"))
            val gif = (store.import(gifBytes(16, 16).inputStream()) as ImportResult.Saved).sticker
            val png = (store.import(pngBytes().inputStream()) as ImportResult.Saved).sticker
            val library = LibraryState(context)

            library.open(scope, gif)
            assertEquals(LibraryOverlay.ViewingGif(gif), library.overlay)
            assertFalse(library.needsCutoutModel)
            assertFalse(library.hintSeen)

            library.open(scope, png)
            assertEquals(LibraryOverlay.ViewingGif(gif), library.overlay)

            library.overlay = null
            library.open(scope, png)
            assertEquals(png, (library.overlay as LibraryOverlay.Editing).session.sticker)
            assertTrue(library.needsCutoutModel)
            assertTrue(library.hintSeen)
        } finally {
            scope.cancel()
        }
    }

    private fun decodeAnimated(bytes: ByteArray): AnimatedImageDrawable {
        val file = File(dir, "animated.gif").apply { writeBytes(bytes) }
        val media = decodeAnimatedMedia(ImageFile(file, ImageFormat.GIF)) as AnimatedMedia.DrawableMedia
        return media.drawable as AnimatedImageDrawable
    }

    private fun gifBytes(width: Int, height: Int): ByteArray =
        AnimatedGif.encodeArgbFrames(
            frames = listOf(Color.RED, Color.BLUE).map { color -> IntArray(width * height) { color } },
            width = width,
            height = height,
            frameDurationMs = 100,
        )

    private fun pngBytes(): ByteArray =
        ByteArrayOutputStream().apply {
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(Color.GREEN) }
                .compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
}
