package com.portavion.stickerboard

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StickerFxTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun launchRosterContainsEightDistinctEffectsWithValidShaders() {
        val fxList = StickerFx.effects
        assertEquals(8, fxList.size)
        assertEquals(fxList.size, fxList.map { it.id }.toSet().size)
        for (fx in fxList) {
            assertEquals(fx, StickerFx.fromId(fx.id))
            assertTrue("${fx.id} must have multiple frames", fx.frameCount >= 20)
            assertTrue("${fx.id} frame duration >= 40ms", fx.frameDurationMs >= 40)
            assertEquals("${fx.id} GIF duration is centisecond-aligned", 0, fx.gifFrameDurationMs % 10)
            assertEquals("${fx.id} GIF frames cover loopMs exactly", fx.loopMs, fx.gifFrameCount * fx.gifFrameDurationMs)
            assertTrue("${fx.id} padMaxW in (0, 1]", fx.padMaxW in 0.6f..1.0f)
            assertTrue("${fx.id} padMaxH in (0, 1]", fx.padMaxH in 0.6f..1.0f)
            val src = fx.fragmentShader()
            assertTrue("${fx.id} shader version", src.startsWith("#version 300 es"))
            assertTrue("${fx.id} shader main", src.contains("void main()"))
        }
        assertTrue(StickerFx.Polychrome.padMaxW > StickerFx.Hellfire.padMaxW)
        assertTrue(StickerFx.Intensifies.padMaxH > StickerFx.Hellfire.padMaxH)
        assertTrue(StickerFx.SadRain.needsSdf)
        assertTrue(StickerFx.SadRain.padTopBias > 0.7f)
        assertEquals(StickerFx.None, StickerFx.fromId("unknown_id"))
    }

    @Test
    fun buildFxSdfEncodesOuterAndInnerEuclideanDistances() {
        val w = 64
        val h = 64
        val argb = IntArray(w * h)
        for (y in 20 until 44) {
            for (x in 20 until 44) {
                argb[y * w + x] = 0xFFFFFFFF.toInt()
            }
        }
        val rgba = buildFxSdfRgba(argb, w, h, outerRadiusPx = 32f, innerRadiusPx = 16f)
        val center = (32 * w + 32) * 4
        assertEquals(0, rgba[center].toInt() and 0xFF)
        assertTrue((rgba[center + 1].toInt() and 0xFF) > 150)
        assertTrue((rgba[0].toInt() and 0xFF) > 150)
        assertEquals(0, rgba[1].toInt() and 0xFF)
    }

    @Test
    fun negotiateFxDeliveryRoutesWhatsAppToWastickerAndSignalToGif() {
        val wa = negotiateFxDelivery(
            acceptedMimeTypes = arrayOf("image/gif", "image/png", "image/webp.wasticker"),
            targetPackage = "com.whatsapp",
        )
        assertEquals(FxDeliveryPlan(FxDeliveryKind.WhatsAppAnimatedWebp, MIME_WASTICKER), wa.first())

        val signal = negotiateFxDelivery(
            acceptedMimeTypes = arrayOf("image/gif", "image/png", "image/webp"),
            targetPackage = "org.thoughtcrime.securesms",
        )
        assertEquals(FxDeliveryPlan(FxDeliveryKind.AnimatedGif, MIME_GIF), signal.first())

        for (pkg in listOf("com.facebook.orca", "com.facebook.mlite")) {
            val messenger = negotiateFxDelivery(
                acceptedMimeTypes = arrayOf("image/png", "image/gif", "image/jpeg", "image/webp"),
                targetPackage = pkg,
            )
            assertEquals(
                pkg,
                listOf(
                    FxDeliveryPlan(FxDeliveryKind.AnimatedGif, MIME_GIF),
                    FxDeliveryPlan(FxDeliveryKind.StaticPng, MIME_PNG),
                ),
                messenger,
            )
        }

        val tg = negotiateFxDelivery(
            acceptedMimeTypes = arrayOf("image/*", "image/png", "image/webp"),
            targetPackage = "org.telegram.messenger",
        )
        assertEquals(FxDeliveryPlan(FxDeliveryKind.AnimatedWebp, MIME_WEBP), tg.first())

        val igDm = negotiateFxDelivery(
            acceptedMimeTypes = arrayOf("image/png", "image/jpeg", "image/gif"),
            targetPackage = "com.instagram.android",
        )
        assertEquals(listOf(FxDeliveryPlan(FxDeliveryKind.StaticPng, MIME_PNG)), igDm)

        val igStory = negotiateFxDelivery(
            acceptedMimeTypes = arrayOf("image/*"),
            targetPackage = "com.instagram.android",
        )
        assertEquals(listOf(FxDeliveryPlan(FxDeliveryKind.AnimatedGif, MIME_GIF)), igStory)
    }

    @Test
    fun resolveSaveActionHandlesSavedFxAndChanges() {
        assertEquals(
            SaveAction.Write(Style.Original),
            resolveSaveAction(hasSavedLook = false, chosen = Style.Original, photoEdited = false, fx = StickerFx.Hellfire),
        )
        assertEquals(
            SaveAction.Write(Style.Saved),
            resolveSaveAction(hasSavedLook = true, chosen = Style.Saved, photoEdited = false, fx = StickerFx.Glitch),
        )
        assertEquals(
            SaveAction.None,
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Saved,
                photoEdited = false,
                fx = StickerFx.Hellfire,
                savedFx = StickerFx.Hellfire,
            ),
        )
        assertEquals(
            SaveAction.Write(Style.Saved),
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Saved,
                photoEdited = false,
                fx = StickerFx.None,
                savedFx = StickerFx.Hellfire,
            ),
        )
        assertEquals(
            SaveAction.ClearLook,
            resolveSaveAction(
                hasSavedLook = true,
                chosen = Style.Original,
                photoEdited = false,
                fx = StickerFx.None,
                savedFx = StickerFx.Hellfire,
            ),
        )
    }

    @Test
    fun savedLookFxRecipePersistsRoundTripsThroughZipAndClearsCleanly() {
        val stickers = tmp.newFolder("stickers")
        val scratch = tmp.newFolder("cache")
        val store = StickerStore(root = stickers, scratch = scratch)
        val imported = (store.import(PNG.inputStream()) as ImportResult.Saved).sticker

        val saved = store.saveLook(imported, PNG.inputStream(), fx = StickerFx.Polychrome)
        assertNotNull(saved)
        assertEquals(StickerFx.Polychrome, saved!!.fx)
        assertEquals(StickerFx.Polychrome, store.list().single().fx)

        val zip = ByteArrayOutputStream().also { store.export(it) }.toByteArray()
        val restoredStore = StickerStore(root = tmp.newFolder("restored-fx"), scratch = tmp.newFolder("rcache-fx"))
        val restored = restoredStore.restore(zip.inputStream()) as RestoreResult.Done
        assertEquals(1, restored.written)
        val restoredSticker = restoredStore.list().single()
        assertEquals(ImageFormat.PNG, restoredSticker.look?.format)
        assertEquals(StickerFx.Polychrome, restoredSticker.fx)

        val clearedFx = store.saveLook(saved, PNG.inputStream(), fx = StickerFx.None)
        assertEquals(StickerFx.None, clearedFx!!.fx)
        assertEquals(StickerFx.None, store.list().single().fx)

        val reSaved = store.saveLook(clearedFx, PNG.inputStream(), fx = StickerFx.Hellfire)!!
        store.clearLook(reSaved)
        assertEquals(StickerFx.None, store.list().single().fx)
        assertNull(store.list().single().look)
    }

    @Test
    fun animatedWebpLookSavesPrewarmsGifCacheRestoresFromZipAndClearsCleanly() {
        val stickers = tmp.newFolder("stickers")
        val scratch = tmp.newFolder("cache")
        val store = StickerStore(root = stickers, scratch = scratch)
        val imported = (store.import(PNG.inputStream()) as ImportResult.Saved).sticker

        val animWebp = sampleAnimatedWebp()
        val fakeGif = "GIF89a1234".toByteArray()
        val saved = store.saveAnimatedLook(imported, animWebp, prebakedGifBytes = fakeGif)
        assertNotNull(saved)
        saved!!
        assertEquals(ImageFormat.WEBP, saved.look?.format)
        assertTrue(isAnimatedWebp(saved.sent.file))

        // Pre-warmed GIF cache is immediately ready for instant Signal delivery
        val cachedGif = store.cachedDelivery(saved, DeliveryVariant.AnimatedGif)
        assertNotNull(cachedGif)
        assertEquals(fakeGif.size.toLong(), cachedGif!!.length())

        // Export & restore preserves the animated WebP look
        val zip = ByteArrayOutputStream().also { store.export(it) }.toByteArray()
        val restoredStore = StickerStore(root = tmp.newFolder("restored"), scratch = tmp.newFolder("rcache"))
        val restored = restoredStore.restore(zip.inputStream()) as RestoreResult.Done
        assertEquals(1, restored.written)
        val restoredSticker = restoredStore.list().single()
        assertEquals(ImageFormat.WEBP, restoredSticker.look?.format)
        assertTrue(isAnimatedWebp(restoredSticker.sent.file))

        // Clearing the look deletes the .webp look and sweeps cached GIF
        store.clearLook(saved)
        assertNull(store.list().single().look)
        assertFalse(cachedGif.exists())
    }

    private fun sampleAnimatedWebp(): ByteArray {
        val frame = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray())
            val payload = ByteArrayOutputStream().apply {
                write("WEBP".toByteArray())
                write("VP8L".toByteArray())
                write(byteArrayOf(4, 0, 0, 0, 0x2F, 1, 2, 3))
            }.toByteArray()
            write(byteArrayOf(payload.size.toByte(), 0, 0, 0))
            write(payload)
        }.toByteArray()
        return muxAnimatedWebp(64, 64, listOf(AnimatedWebpFrame(0, 0, 64, 64, 100, frame)))!!
    }

    companion object {
        private val PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            1, 2, 3, 4, 5, 6, 7, 8,
        )
    }
}
