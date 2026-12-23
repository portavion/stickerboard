package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StickerDeliveryDeviceTest {
    @Test
    fun webpVariantsPreserveAlphaSizeAndProviderMimeTypes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = StickerStore(context)
        val source = Bitmap.createBitmap(900, 400, Bitmap.Config.ARGB_8888)
        for (y in 80 until 320) {
            for (x in 150 until 750) {
                source.setPixel(x, y, Color.argb(255, (x * 255) / 900, (y * 255) / 400, 180))
            }
        }
        // Soft drop-shadow band below the opaque subject.
        for (y in 320 until 350) {
            for (x in 160 until 740) {
                source.setPixel(x, y, Color.argb(90, 0, 0, 0))
            }
        }
        val tmpPng = File(context.cacheDir, "delivery-test-source.png")
        tmpPng.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        source.recycle()

        val imported = (tmpPng.inputStream().use { store.import(it) } as ImportResult.Saved).sticker
        tmpPng.delete()
        try {
            val waFile = store.prepareDelivery(imported, DeliveryVariant.WhatsAppWebp)
            assertNotNull(waFile)
            waFile!!
            assertTrue("expected <= 100 KB, got ${waFile.length()}", waFile.length() <= MAX_SQUARE_WEBP_BYTES)
            assertEquals("wasticker", waFile.extension)
            assertEquals(ImageFormat.WEBP, ImageFormat.sniff(waFile.readBytes().copyOf(12)))
            val waBitmap = BitmapFactory.decodeFile(waFile.path)!!
            assertEquals(512, waBitmap.width)
            assertEquals(512, waBitmap.height)
            assertEquals(0, Color.alpha(waBitmap.getPixel(4, 4)))
            assertEquals(255, Color.alpha(waBitmap.getPixel(256, 256)))
            val shadowAlpha = Color.alpha(waBitmap.getPixel(256, 330))
            assertTrue("expected preserved semi-transparent shadow, got alpha=$shadowAlpha", shadowAlpha in 1..254)
            waBitmap.recycle()

            val waUri = store.contentUri(context, waFile)
            assertTrue("Signal requires 'sticker' in URI: $waUri", waUri.toString().contains("sticker"))
            assertEquals(MIME_WASTICKER, context.contentResolver.getType(waUri))
            assertArrayEquals(arrayOf(MIME_WASTICKER), context.contentResolver.getStreamTypes(waUri, "image/*"))
            assertArrayEquals(arrayOf(MIME_WASTICKER), context.contentResolver.getStreamTypes(waUri, MIME_WASTICKER))
            assertEquals(waFile, store.cachedDelivery(imported, DeliveryVariant.WhatsAppWebp))

            val sqFile = store.prepareDelivery(imported, DeliveryVariant.SquareWebp512)!!
            assertTrue("expected <= 100 KB, got ${sqFile.length()}", sqFile.length() <= MAX_SQUARE_WEBP_BYTES)
            assertEquals("webp", sqFile.extension)
            assertTrue("Messenger requires VP8X with alpha (not bare VP8L)", isStaticExtendedAlphaWebp(sqFile.readBytes()))
            val sqUri = store.contentUri(context, sqFile)
            assertTrue(sqUri.toString().contains("sticker"))
            assertEquals(MIME_WEBP, context.contentResolver.getType(sqUri))
            assertArrayEquals(arrayOf(MIME_WEBP), context.contentResolver.getStreamTypes(sqUri, MIME_WEBP))

            val fitFile = store.prepareDelivery(imported, DeliveryVariant.FitWebp512)!!
            assertTrue("expected <= 150 KB, got ${fitFile.length()}", fitFile.length() <= MAX_FIT_WEBP_BYTES)
            val fitBitmap = BitmapFactory.decodeFile(fitFile.path)!!
            assertEquals(512, fitBitmap.width)
            assertEquals(228, fitBitmap.height)
            assertEquals(0, Color.alpha(fitBitmap.getPixel(2, 2)))
            assertEquals(255, Color.alpha(fitBitmap.getPixel(256, 114)))
            fitBitmap.recycle()

            store.delete(imported)
            assertFalse(waFile.exists())
            assertFalse(sqFile.exists())
            assertFalse(fitFile.exists())
        } finally {
            store.delete(imported)
        }
    }

    @Test
    fun fitWebpDoesNotUpscaleSmallStickers() {
        val small = Bitmap.createBitmap(200, 120, Bitmap.Config.ARGB_8888)
        val rendered = renderForVariant(small, DeliveryVariant.FitWebp512)
        assertEquals(200, rendered.width)
        assertEquals(120, rendered.height)
        small.recycle()
    }
}
