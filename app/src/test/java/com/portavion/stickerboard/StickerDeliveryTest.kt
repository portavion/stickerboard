package com.portavion.stickerboard

import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StickerDeliveryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun whatsappGets512SquareWastickerBeforePngFallback() {
        val plans = negotiateDelivery(
            sourceFormat = ImageFormat.PNG,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/gif", "image/jpeg", "image/png", "image/webp.wasticker"),
            targetPackage = "com.whatsapp",
        )
        assertEquals(
            listOf(
                DeliveryPlan(DeliveryVariant.WhatsAppWebp, MIME_WASTICKER),
                DeliveryPlan(DeliveryVariant.Original, MIME_PNG),
            ),
            plans,
        )
    }

    @Test
    fun telegramWildcardNeverTriggersWastickerAndUsesFitWebp512() {
        val plans = negotiateDelivery(
            sourceFormat = ImageFormat.PNG,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/gif", "image/*", "image/jpg", "image/png", "image/webp"),
            targetPackage = "org.telegram.messenger",
        )
        assertEquals(
            listOf(
                DeliveryPlan(DeliveryVariant.FitWebp512, MIME_WEBP),
                DeliveryPlan(DeliveryVariant.Original, MIME_PNG),
            ),
            plans,
        )
    }

    @Test
    fun messengerGetsDualStaticGifAndSquareWebpWhenBothAccepted() {
        for (pkg in listOf("com.facebook.orca", "com.facebook.mlite")) {
            val plans = negotiateDelivery(
                sourceFormat = ImageFormat.PNG,
                isAnimatedWebp = false,
                acceptedMimeTypes = arrayOf("image/png", "image/gif", "image/jpeg", "image/webp"),
                targetPackage = pkg,
            )
            assertEquals(
                pkg,
                listOf(
                    DeliveryPlan(DeliveryVariant.StaticGif, MIME_GIF, secondaryVariant = DeliveryVariant.SquareWebp512),
                    DeliveryPlan(DeliveryVariant.Original, MIME_PNG),
                ),
                plans,
            )
        }
    }

    @Test
    fun messengerWithoutGifUsesSquareWebpAndWithoutWebpUsesStaticGif() {
        val webpOnly = negotiateDelivery(
            sourceFormat = ImageFormat.PNG,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/png", "image/jpeg", "image/webp"),
            targetPackage = "com.facebook.orca",
        )
        assertEquals(
            listOf(
                DeliveryPlan(DeliveryVariant.SquareWebp512, MIME_WEBP),
                DeliveryPlan(DeliveryVariant.Original, MIME_PNG),
            ),
            webpOnly,
        )

        val gifOnly = negotiateDelivery(
            sourceFormat = ImageFormat.PNG,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/png", "image/jpeg", "image/gif"),
            targetPackage = "com.facebook.orca",
        )
        assertEquals(
            listOf(
                DeliveryPlan(DeliveryVariant.StaticGif, MIME_GIF),
                DeliveryPlan(DeliveryVariant.Original, MIME_PNG),
            ),
            gifOnly,
        )

        val pngOnly = negotiateDelivery(
            sourceFormat = ImageFormat.PNG,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/png", "image/jpeg"),
            targetPackage = "com.facebook.orca",
        )
        assertEquals(listOf(DeliveryPlan(DeliveryVariant.Original, MIME_PNG)), pngOnly)
    }

    @Test
    fun instagramDirectUsesTrimmedPngAndNeverSendsGif() {
        val dmMimes = arrayOf("image/png", "image/jpeg", "image/gif")
        for ((format, animated) in listOf(
            ImageFormat.PNG to false,
            ImageFormat.WEBP to false,
            ImageFormat.WEBP to true,
            ImageFormat.GIF to false,
        )) {
            val plans = negotiateDelivery(
                sourceFormat = format,
                isAnimatedWebp = animated,
                acceptedMimeTypes = dmMimes,
                targetPackage = "com.instagram.android",
            )
            assertEquals(
                "$format animated=$animated",
                listOf(DeliveryPlan(DeliveryVariant.TrimmedPng, MIME_PNG)),
                plans,
            )
        }
    }

    @Test
    fun instagramStoriesPreserveTransparencyForStaticAndAnimateWithGif() {
        val storyMimes = arrayOf("image/*")
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.FitWebp512, MIME_WEBP)),
            negotiateDelivery(ImageFormat.PNG, false, storyMimes, "com.instagram.android"),
        )
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.FitWebp512, MIME_WEBP)),
            negotiateDelivery(ImageFormat.WEBP, false, storyMimes, "com.instagram.android"),
        )
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.Original, MIME_GIF)),
            negotiateDelivery(ImageFormat.GIF, false, storyMimes, "com.instagram.android"),
        )
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF)),
            negotiateDelivery(ImageFormat.WEBP, true, storyMimes, "com.instagram.android"),
        )
    }

    @Test
    fun genericPngGifAppStillReceivesGifAndPngUnaffectedByInstagramRules() {
        val mimes = arrayOf("image/png", "image/jpeg", "image/gif")
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.Original, MIME_GIF)),
            negotiateDelivery(ImageFormat.GIF, false, mimes, "com.example.chat"),
        )
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF)),
            negotiateDelivery(ImageFormat.WEBP, true, mimes, "com.example.chat"),
        )
        assertEquals(
            listOf(DeliveryPlan(DeliveryVariant.Png, MIME_PNG)),
            negotiateDelivery(ImageFormat.WEBP, false, mimes, "com.example.chat"),
        )
    }

    @Test
    fun wildcardOnlyEditorGetsFitWebp512() {
        val plans = negotiateDelivery(
            sourceFormat = ImageFormat.PNG,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/*"),
            targetPackage = "com.portavion.stickerboard",
        )
        assertEquals(listOf(DeliveryPlan(DeliveryVariant.FitWebp512, MIME_WEBP)), plans)
    }

    @Test
    fun emptyMimeTypesReturnNoPlans() {
        assertTrue(
            negotiateDelivery(
                sourceFormat = ImageFormat.PNG,
                isAnimatedWebp = false,
                acceptedMimeTypes = emptyArray(),
                targetPackage = "com.example.chat",
            ).isEmpty()
        )
    }

    @Test
    fun gifStaysOriginalGifAndNeverTranscodesToWebp() {
        val plans = negotiateDelivery(
            sourceFormat = ImageFormat.GIF,
            isAnimatedWebp = false,
            acceptedMimeTypes = arrayOf("image/gif", "image/webp.wasticker", "image/webp"),
            targetPackage = "com.whatsapp",
        )
        assertEquals(listOf(DeliveryPlan(DeliveryVariant.Original, MIME_GIF)), plans)
    }

    @Test
    fun animatedWebpPreservesAnimationForWhatsAppAndWebpEditors() {
        val wa = negotiateDelivery(
            sourceFormat = ImageFormat.WEBP,
            isAnimatedWebp = true,
            acceptedMimeTypes = arrayOf("image/png", "image/webp.wasticker"),
            targetPackage = "com.whatsapp",
        )
        assertEquals(listOf(DeliveryPlan(DeliveryVariant.WhatsAppWebp, MIME_WASTICKER)), wa)

        val tg = negotiateDelivery(
            sourceFormat = ImageFormat.WEBP,
            isAnimatedWebp = true,
            acceptedMimeTypes = arrayOf("image/*", "image/png", "image/webp"),
            targetPackage = "org.telegram.messenger",
        )
        assertEquals(listOf(DeliveryPlan(DeliveryVariant.Original, MIME_WEBP)), tg)

        val signal = negotiateDelivery(
            sourceFormat = ImageFormat.WEBP,
            isAnimatedWebp = true,
            acceptedMimeTypes = arrayOf("image/gif", "image/png", "image/webp"),
            targetPackage = "org.thoughtcrime.securesms",
        )
        assertEquals(
            listOf(
                DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF),
                DeliveryPlan(DeliveryVariant.Original, MIME_WEBP),
            ),
            signal,
        )

        for (pkg in listOf("com.facebook.orca", "com.facebook.mlite")) {
            val messenger = negotiateDelivery(
                sourceFormat = ImageFormat.WEBP,
                isAnimatedWebp = true,
                acceptedMimeTypes = arrayOf("image/png", "image/gif", "image/jpeg", "image/webp"),
                targetPackage = pkg,
            )
            assertEquals(
                pkg,
                listOf(DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF)),
                messenger,
            )
        }

        val gifOnlyFallback = negotiateDelivery(
            sourceFormat = ImageFormat.WEBP,
            isAnimatedWebp = true,
            acceptedMimeTypes = arrayOf("image/png", "image/gif"),
            targetPackage = "com.example.gifchat",
        )
        assertEquals(listOf(DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF)), gifOnlyFallback)

        val pngOnly = negotiateDelivery(
            sourceFormat = ImageFormat.WEBP,
            isAnimatedWebp = true,
            acceptedMimeTypes = arrayOf("image/png"),
            targetPackage = "com.example.static",
        )
        assertTrue(pngOnly.isEmpty())
    }

    @Test
    fun animatedWebpHeaderSniffingDetectsVp8xAnimFlag() {
        assertTrue(isAnimatedWebp(vp8xHeader(flags = 0x12)))
        assertFalse(isAnimatedWebp(vp8xHeader(flags = 0x10)))
        assertFalse(isAnimatedWebp(byteArrayOf(0x52, 0x49, 0x46, 0x46)))
        assertTrue(isStaticExtendedAlphaWebp(vp8xHeader(flags = 0x10)))
        assertFalse(isStaticExtendedAlphaWebp(vp8xHeader(flags = 0x12)))
        assertFalse(isStaticExtendedAlphaWebp(vp8xHeader(flags = 0x00)))
    }

    @Test
    fun deliveryCacheIsExcludedFromBackupAndSweptOnClearAndDelete() {
        val stickers = tmp.newFolder("stickers")
        val scratch = tmp.newFolder("cache")
        val store = StickerStore(root = stickers, scratch = scratch)
        val sticker = (store.import(PNG.inputStream()) as ImportResult.Saved).sticker
        val cacheDir = File(scratch, "stickers").apply { mkdirs() }
        val cached = File(cacheDir, "${sticker.stem}-orig-16-0-sq512.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val current = File(cacheDir, "${sticker.stem}-orig-16-${sticker.original.file.lastModified()}-sq512a.webp")
        current.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(current, store.cachedDelivery(sticker, DeliveryVariant.SquareWebp512))
        val other = File(cacheDir, "${sticker.stem}-copy-orig-16-0-sq512a.webp").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val zip = tmp.newFile("backup.zip")
        zip.outputStream().use { store.export(it) }
        val names = ZipInputStream(zip.inputStream()).use { zis ->
            generateSequence { zis.nextEntry }.map { it.name }.toList()
        }
        assertEquals(listOf(sticker.original.file.name), names)

        store.clearLook(sticker)
        assertFalse(cached.exists())
        assertFalse(current.exists())
        assertTrue(other.exists())

        cached.writeBytes(byteArrayOf(1, 2, 3))
        store.delete(sticker)
        assertFalse(cached.exists())
        assertTrue(other.exists())
    }

    private fun vp8xHeader(flags: Int): ByteArray =
        ByteArray(21).apply {
            "RIFF".toByteArray().copyInto(this, 0)
            "WEBP".toByteArray().copyInto(this, 8)
            "VP8X".toByteArray().copyInto(this, 12)
            this[20] = flags.toByte()
        }
}

internal val PNG: ByteArray
    get() = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        1, 2, 3, 4, 5, 6, 7, 8,
    )
