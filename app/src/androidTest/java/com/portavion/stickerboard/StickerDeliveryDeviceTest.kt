package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
            assertEquals("stickers-cache", waUri.pathSegments.first())
            assertEquals(MIME_WASTICKER, context.contentResolver.getType(waUri))
            assertArrayEquals(arrayOf(MIME_WASTICKER), context.contentResolver.getStreamTypes(waUri, "image/*"))
            assertArrayEquals(arrayOf(MIME_WASTICKER), context.contentResolver.getStreamTypes(waUri, MIME_WASTICKER))
            assertEquals(waFile, store.cachedDelivery(imported, DeliveryVariant.WhatsAppWebp))

            val sqFile = store.prepareDelivery(imported, DeliveryVariant.SquareWebp512)!!
            assertTrue("expected <= 100 KB, got ${sqFile.length()}", sqFile.length() <= MAX_SQUARE_WEBP_BYTES)
            assertEquals("webp", sqFile.extension)
            assertTrue("Messenger requires VP8X with alpha (not bare VP8L)", isStaticExtendedAlphaWebp(sqFile.readBytes()))
            val sqUri = store.contentUri(context, sqFile)
            assertEquals("stickers-cache", sqUri.pathSegments.first())
            assertEquals(MIME_WEBP, context.contentResolver.getType(sqUri))
            assertArrayEquals(arrayOf(MIME_WEBP), context.contentResolver.getStreamTypes(sqUri, MIME_WEBP))

            val gifFile = store.prepareDelivery(imported, DeliveryVariant.StaticGif)!!
            assertEquals("gif", gifFile.extension)
            val gifBytes = gifFile.readBytes()
            assertEquals("GIF89a", String(gifBytes, 0, 6))
            val gifW = (gifBytes[6].toInt() and 0xFF) or ((gifBytes[7].toInt() and 0xFF) shl 8)
            val gifH = (gifBytes[8].toInt() and 0xFF) or ((gifBytes[9].toInt() and 0xFF) shl 8)
            assertEquals(512, gifW)
            assertEquals(512, gifH)
            val gifBitmap = BitmapFactory.decodeByteArray(gifBytes, 0, gifBytes.size)!!
            assertEquals(0, Color.alpha(gifBitmap.getPixel(4, 4)))
            assertEquals(255, Color.alpha(gifBitmap.getPixel(256, 256)))
            gifBitmap.recycle()

            val dualUri = StickerFileProvider.registerAlternate(store.contentUri(context, gifFile), gifFile, sqFile)
            assertEquals(MIME_GIF, context.contentResolver.getType(dualUri))
            assertArrayEquals(arrayOf(MIME_GIF), context.contentResolver.getStreamTypes(dualUri, "image/*"))
            val otherUri = waUri.buildUpon().encodedQuery(dualUri.encodedQuery).build()
            assertArrayEquals(waFile.readBytes(), context.contentResolver.openInputStream(otherUri)!!.use { it.readBytes() })
            val firstRead = context.contentResolver.openInputStream(dualUri)!!.use { it.readBytes() }
            val secondRead = context.contentResolver.openInputStream(dualUri)!!.use { it.readBytes() }
            val thirdRead = context.contentResolver.openInputStream(dualUri)!!.use { it.readBytes() }
            assertArrayEquals(gifBytes, firstRead)
            assertArrayEquals(sqFile.readBytes(), secondRead)
            assertArrayEquals(sqFile.readBytes(), thirdRead)

            val secondSendUri = StickerFileProvider.registerAlternate(store.contentUri(context, gifFile), gifFile, sqFile)
            val nextSendFirstRead = context.contentResolver.openInputStream(secondSendUri)!!.use { it.readBytes() }
            assertArrayEquals(gifBytes, nextSendFirstRead)

            val fitFile = store.prepareDelivery(imported, DeliveryVariant.FitWebp512)!!
            assertTrue("expected <= 150 KB, got ${fitFile.length()}", fitFile.length() <= MAX_FIT_WEBP_BYTES)
            val fitBitmap = BitmapFactory.decodeFile(fitFile.path)!!
            assertEquals(512, fitBitmap.width)
            assertEquals(228, fitBitmap.height)
            assertEquals(0, Color.alpha(fitBitmap.getPixel(2, 2)))
            assertEquals(255, Color.alpha(fitBitmap.getPixel(256, 114)))
            fitBitmap.recycle()

            val trimFile = store.prepareDelivery(imported, DeliveryVariant.TrimmedPng)!!
            assertEquals("png", trimFile.extension)
            assertEquals(MIME_PNG, context.contentResolver.getType(store.contentUri(context, trimFile)))
            val trimBitmap = BitmapFactory.decodeFile(trimFile.path)!!
            assertEquals(512, trimBitmap.width)
            assertEquals(251, trimBitmap.height)
            assertEquals(0, Color.alpha(trimBitmap.getPixel(1, 1)))
            assertEquals(255, Color.alpha(trimBitmap.getPixel(256, 125)))
            trimBitmap.recycle()

            store.delete(imported)
            assertFalse(waFile.exists())
            assertFalse(sqFile.exists())
            assertFalse(gifFile.exists())
            assertFalse(fitFile.exists())
            assertFalse(trimFile.exists())
        } finally {
            store.delete(imported)
        }
    }

    @Test
    fun fitWebpDoesNotUpscaleSmallStickers() {
        val small = Bitmap.createBitmap(200, 120, Bitmap.Config.ARGB_8888)
        assertNull(compressWebpWithin(small, maxBytes = 1))
        val rendered = renderForVariant(small, DeliveryVariant.FitWebp512)
        assertEquals(200, rendered.width)
        assertEquals(120, rendered.height)
        small.recycle()
    }

    @Test
    fun trimmedPngCropsTransparentMarginWithoutUpscaling() {
        val padded = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        for (y in 106 until 406) {
            for (x in 156 until 356) {
                padded.setPixel(x, y, Color.argb(255, 220, 40, 80))
            }
        }
        val trimmed = renderForVariant(padded, DeliveryVariant.TrimmedPng)
        assertEquals(224, trimmed.width)
        assertEquals(324, trimmed.height)
        assertEquals(0, Color.alpha(trimmed.getPixel(0, 0)))
        assertEquals(255, Color.alpha(trimmed.getPixel(112, 162)))
        trimmed.recycle()
        padded.recycle()

        val opaque = Bitmap.createBitmap(200, 120, Bitmap.Config.ARGB_8888)
        opaque.eraseColor(Color.RED)
        val unchanged = renderForVariant(opaque, DeliveryVariant.TrimmedPng)
        assertEquals(200, unchanged.width)
        assertEquals(120, unchanged.height)
        opaque.recycle()
    }

    @Test
    fun nativeLibwebpAndHighResGifEncodeFxWithinBudgets() {
        assertTrue("Native libwebp JNI library must load on device", NativeWebpAnim.isAvailable)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = StickerStore(context)
        val source = Bitmap.createBitmap(560, 560, Bitmap.Config.ARGB_8888)
        for (y in 40 until 520) {
            for (x in 40 until 520) {
                val dx = x - 280
                val dy = y - 280
                if (dx * dx + dy * dy <= 220 * 220) {
                    val r = ((x * 255) / 560).coerceIn(0, 255)
                    val g = ((y * 255) / 560).coerceIn(0, 255)
                    val b = (((x + y) * 127) / 560).coerceIn(0, 255)
                    source.setPixel(x, y, Color.argb(255, r, g, b))
                }
            }
        }
        val tmpPng = File(context.cacheDir, "fx-device-test.png")
        tmpPng.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        source.recycle()

        val imported = (tmpPng.inputStream().use { store.import(it) } as ImportResult.Saved).sticker
        tmpPng.delete()
        val baker = FxBaker()
        try {
            val decoded = StickerStore.decode(imported.sent, maxPx = STICKER_SIZE_PX)!!
            assertEquals(560, decoded.width)
            for (fx in StickerFx.effects) {
                val frames = baker.bakeRgbaFrames(decoded, fx, size = 128, frameCount = 4)!!
                assertTrue("${fx.id} has no visible pixels", frames.all { frame ->
                    (3 until frame.size step 4).any { frame[it] != 0.toByte() }
                })
                assertTrue("${fx.id} has no motion", frames.drop(1).any { !it.contentEquals(frames.first()) })
                val waFile = store.prepareFxDelivery(imported, fx, FxDeliveryKind.WhatsAppAnimatedWebp, baker)
                assertNotNull("WhatsApp WebP bake failed for ${fx.id}", waFile)
                waFile!!
                assertTrue("${fx.id} WhatsApp WebP must be <= 500KB, got ${waFile.length()}", waFile.length() <= MAX_ANIMATED_WEBP_BYTES)
                assertTrue("${fx.id} WhatsApp WebP must sniff as animated WebP", isAnimatedWebp(waFile))

                val hqFile = store.prepareFxDelivery(imported, fx, FxDeliveryKind.AnimatedWebp, baker)
                assertNotNull("HQ WebP bake failed for ${fx.id}", hqFile)
                hqFile!!
                assertTrue("${fx.id} HQ WebP must be <= 1.8MB, got ${hqFile.length()}", hqFile.length() <= MAX_HIGH_RES_ANIMATED_WEBP_BYTES)
                assertTrue("${fx.id} HQ WebP must sniff as animated WebP", isAnimatedWebp(hqFile))

                val gifFile = store.prepareFxDelivery(imported, fx, FxDeliveryKind.AnimatedGif, baker)
                assertNotNull("GIF bake failed for ${fx.id}", gifFile)
                gifFile!!
                val header = gifFile.readBytes().copyOf(10)
                assertEquals("GIF89a", String(header, 0, 6))
                val gifW = (header[6].toInt() and 0xFF) or ((header[7].toInt() and 0xFF) shl 8)
                assertEquals(448, gifW)

                Log.i(
                    "StickerDeliveryDeviceTest",
                    "fx=${fx.id} wa=${waFile.length()}B hq=${hqFile.length()}B gif=${gifFile.length()}B",
                )
            }
            decoded.recycle()
        } finally {
            baker.release()
            store.delete(imported)
        }
    }
}
