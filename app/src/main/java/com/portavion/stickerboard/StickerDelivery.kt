package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

internal const val MIME_WASTICKER = "image/webp.wasticker"
internal const val MIME_WEBP = "image/webp"
internal const val MIME_PNG = "image/png"
internal const val MIME_GIF = "image/gif"
internal const val MIME_JPEG = "image/jpeg"

internal const val STICKER_SIZE_PX = 512
internal const val MAX_SQUARE_WEBP_BYTES = 100_000
internal const val MAX_FIT_WEBP_BYTES = 150_000
internal const val STATIC_GIF_FRAME_MS = 10_000

// Messenger advertises plain image/webp rather than a vendor sticker MIME, so package name is the
// only signal that it expects a 512x512 square sticker payload for static stickers.
private val MESSENGER_PACKAGES = setOf("com.facebook.orca", "com.facebook.mlite")

// Signal and Messenger advertise image/webp via commitContent, but flatten animated WebP to a
// static white-background photo (or oversized attachment), whereas image/gif animates inline with
// transparency.
private val SIGNAL_PACKAGES = setOf("org.thoughtcrime.securesms", "org.thoughtcrime.securesms.staging")
private val ANIMATED_GIF_PREFERRED_PACKAGES = SIGNAL_PACKAGES + MESSENGER_PACKAGES

// Instagram Direct advertises image/png, image/jpeg, image/gif, rejects image/gif with a toast
// while still returning commitContent=true, and flattens non-GIF images onto an opaque white
// canvas. Instagram Stories advertises image/* and animates image/gif via a dedicated GIF path
// while decoding animated WebP to a single still frame.
private val INSTAGRAM_PACKAGES = setOf("com.instagram.android")

/** Outbound image representation derived from a sticker's stored file. */
enum class DeliveryVariant(val tag: String, val ext: String) {
    Original("orig", ""),
    WhatsAppWebp("wa512", "wasticker"),
    SquareWebp512("sq512a", "webp"),
    StaticGif("sgif512", "gif"),
    FitWebp512("fit512", "webp"),
    AnimatedGif("anim448", "gif"),
    TrimmedPng("trimpng", "png"),
    Png("png", "png"),
}

/**
 * A candidate representation and MIME type to commit to an editor. When [secondaryVariant] is set,
 * [StickerFileProvider] serves [variant] on the first read and [secondaryVariant] on subsequent
 * reads (used for Messenger where non-E2EE reads once into its GIF pipeline while E2EE hashes the
 * first read and converts the second read into a native custom sticker).
 */
data class DeliveryPlan(
    val variant: DeliveryVariant,
    val mime: String,
    val secondaryVariant: DeliveryVariant? = null,
)

/** Outbound representation produced when baking a send-time [StickerFx]. */
enum class FxDeliveryKind(val tag: String, val ext: String, val sizePx: Int) {
    WhatsAppAnimatedWebp("wa512v2", "wasticker", STICKER_SIZE_PX),
    AnimatedWebp("anim512hq", "webp", STICKER_SIZE_PX),
    AnimatedGif("anim448", "gif", 448),
    StaticPng("static512", "png", STICKER_SIZE_PX),
}

/** A candidate FX representation and MIME type to commit to an editor. */
data class FxDeliveryPlan(val kind: FxDeliveryKind, val mime: String)

/**
 * Chooses ordered delivery candidates for a send-time [StickerFx] given the target editor's
 * [acceptedMimeTypes] and [targetPackage]. Routes WhatsApp to animated `.wasticker`, Signal,
 * Messenger, Instagram Stories, and GIF-only apps to animated GIF89a (so animations play inline
 * with transparency), Instagram Direct to static PNG (Direct rejects keyboard GIFs while still
 * returning true), and WebP-capable apps to animated WebP.
 */
fun negotiateFxDelivery(
    acceptedMimeTypes: Array<out String>,
    targetPackage: String? = null,
): List<FxDeliveryPlan> {
    val accepted = acceptedMimeTypes.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (accepted.isEmpty()) return emptyList()

    val hasWildcard = accepted.any { it == "image/*" || it == "*/*" }
    fun hasExact(mime: String) = accepted.any { it == mime }
    fun accepts(mime: String) = hasExact(mime) || hasWildcard

    val isMessenger = targetPackage in MESSENGER_PACKAGES
    val isInstagram = targetPackage in INSTAGRAM_PACKAGES
    val isInstagramStory = isInstagram && hasWildcard
    val isInstagramDm = isInstagram && !hasWildcard
    val preferGif = targetPackage in ANIMATED_GIF_PREFERRED_PACKAGES || isInstagramStory
    return buildList {
        if (hasExact(MIME_WASTICKER)) {
            add(FxDeliveryPlan(FxDeliveryKind.WhatsAppAnimatedWebp, MIME_WASTICKER))
        }
        if (!isInstagramDm && preferGif && accepts(MIME_GIF)) {
            add(FxDeliveryPlan(FxDeliveryKind.AnimatedGif, MIME_GIF))
        }
        if (!isMessenger && !isInstagram && accepts(MIME_WEBP)) {
            add(FxDeliveryPlan(FxDeliveryKind.AnimatedWebp, MIME_WEBP))
        }
        if (!isInstagramDm && !preferGif && accepts(MIME_GIF)) {
            add(FxDeliveryPlan(FxDeliveryKind.AnimatedGif, MIME_GIF))
        }
        if (hasExact(MIME_PNG) || (isEmpty() && accepts(MIME_PNG))) {
            add(FxDeliveryPlan(FxDeliveryKind.StaticPng, MIME_PNG))
        }
    }
}

/** Returns true when [header] begins with a `VP8X` extended WebP chunk matching [requiredMask] and excluding [forbiddenMask]. */
private fun hasVp8xFlags(header: ByteArray, length: Int, requiredMask: Int, forbiddenMask: Int = 0): Boolean {
    if (length < 21) return false
    val isWebp = header[0] == 'R'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() &&
        header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() &&
        header[11] == 'P'.code.toByte()
    val isVp8x = header[12] == 'V'.code.toByte() &&
        header[13] == 'P'.code.toByte() &&
        header[14] == '8'.code.toByte() &&
        header[15] == 'X'.code.toByte()
    val flags = header[20].toInt() and 0xFF
    return isWebp && isVp8x && (flags and requiredMask) == requiredMask && (flags and forbiddenMask) == 0
}

/** Returns true when [header] begins with an extended WebP (`VP8X`) header with the animation bit set. */
fun isAnimatedWebp(header: ByteArray, length: Int = header.size): Boolean =
    hasVp8xFlags(header, length, requiredMask = 0x02)

/** Returns true when [header] begins with a static extended WebP (`VP8X`) header with the alpha bit set. */
fun isStaticExtendedAlphaWebp(header: ByteArray, length: Int = header.size): Boolean =
    hasVp8xFlags(header, length, requiredMask = 0x10, forbiddenMask = 0x02)

/** Reads the header of [file] and reports whether it is an animated WebP. */
fun isAnimatedWebp(file: File): Boolean {
    val header = ByteArray(21)
    return try {
        file.inputStream().use { input ->
            var filled = 0
            while (filled < header.size) {
                val n = input.read(header, filled, header.size - filled)
                if (n <= 0) break
                filled += n
            }
            isAnimatedWebp(header, filled)
        }
    } catch (_: IOException) {
        false
    }
}

/**
 * Chooses ordered delivery candidates for a sticker given the target editor's [acceptedMimeTypes]
 * and [targetPackage]. Exact MIME matches take precedence over wildcard image types so vendor
 * sticker types like WhatsApp's `image/webp.wasticker` are never sent to wildcard-only editors.
 */
fun negotiateDelivery(
    sourceFormat: ImageFormat,
    isAnimatedWebp: Boolean,
    acceptedMimeTypes: Array<out String>,
    targetPackage: String?,
): List<DeliveryPlan> {
    val accepted = acceptedMimeTypes.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (accepted.isEmpty()) return emptyList()

    val hasWildcard = accepted.any { it == "image/*" || it == "*/*" }
    fun hasExact(mime: String) = accepted.any { it == mime }
    fun accepts(mime: String) = hasExact(mime) || hasWildcard

    val isMessenger = targetPackage in MESSENGER_PACKAGES
    val isInstagram = targetPackage in INSTAGRAM_PACKAGES
    val isInstagramStory = isInstagram && hasWildcard
    val isInstagramDm = isInstagram && !hasWildcard

    if (sourceFormat == ImageFormat.GIF) {
        if (isInstagramDm) {
            return if (accepts(MIME_PNG)) listOf(DeliveryPlan(DeliveryVariant.TrimmedPng, MIME_PNG)) else emptyList()
        }
        return if (accepts(MIME_GIF)) listOf(DeliveryPlan(DeliveryVariant.Original, MIME_GIF)) else emptyList()
    }

    if (sourceFormat == ImageFormat.WEBP && isAnimatedWebp) {
        if (isInstagramDm) {
            return if (accepts(MIME_PNG)) listOf(DeliveryPlan(DeliveryVariant.TrimmedPng, MIME_PNG)) else emptyList()
        }
        val preferGif = targetPackage in ANIMATED_GIF_PREFERRED_PACKAGES || isInstagramStory
        return buildList {
            if (hasExact(MIME_WASTICKER)) {
                add(DeliveryPlan(DeliveryVariant.WhatsAppWebp, MIME_WASTICKER))
            }
            if (preferGif && accepts(MIME_GIF)) {
                add(DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF))
            }
            if (!isMessenger && !isInstagramStory && accepts(MIME_WEBP)) {
                add(DeliveryPlan(DeliveryVariant.Original, MIME_WEBP))
            }
            if (isEmpty() && accepts(MIME_GIF)) {
                add(DeliveryPlan(DeliveryVariant.AnimatedGif, MIME_GIF))
            }
        }
    }

    val plans = mutableListOf<DeliveryPlan>()
    when {
        hasExact(MIME_WASTICKER) -> plans += DeliveryPlan(DeliveryVariant.WhatsAppWebp, MIME_WASTICKER)
        isInstagramDm && accepts(MIME_PNG) -> plans += DeliveryPlan(DeliveryVariant.TrimmedPng, MIME_PNG)
        isMessenger && accepts(MIME_GIF) && accepts(MIME_WEBP) ->
            plans += DeliveryPlan(DeliveryVariant.StaticGif, MIME_GIF, secondaryVariant = DeliveryVariant.SquareWebp512)
        isMessenger && accepts(MIME_WEBP) ->
            plans += DeliveryPlan(DeliveryVariant.SquareWebp512, MIME_WEBP)
        isMessenger && accepts(MIME_GIF) ->
            plans += DeliveryPlan(DeliveryVariant.StaticGif, MIME_GIF)
        hasExact(MIME_WEBP) || hasWildcard -> plans += DeliveryPlan(DeliveryVariant.FitWebp512, MIME_WEBP)
    }

    if (!isInstagramDm && (hasExact(MIME_PNG) || (plans.isEmpty() && accepts(MIME_PNG)))) {
        val pngVariant = if (sourceFormat == ImageFormat.PNG) DeliveryVariant.Original else DeliveryVariant.Png
        plans += DeliveryPlan(pngVariant, MIME_PNG)
    }

    if (plans.isEmpty() && sourceFormat == ImageFormat.JPEG && (hasExact(MIME_JPEG) || hasExact("image/jpg"))) {
        plans += DeliveryPlan(DeliveryVariant.Original, MIME_JPEG)
    }

    return plans
}

internal fun renderForVariant(source: Bitmap, variant: DeliveryVariant): Bitmap {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    return when (variant) {
        DeliveryVariant.WhatsAppWebp, DeliveryVariant.SquareWebp512, DeliveryVariant.StaticGif -> {
            val scale = minOf(
                STICKER_SIZE_PX.toFloat() / source.width,
                STICKER_SIZE_PX.toFloat() / source.height,
            )
            val dstW = (source.width * scale).roundToInt().coerceIn(1, STICKER_SIZE_PX)
            val dstH = (source.height * scale).roundToInt().coerceIn(1, STICKER_SIZE_PX)
            val left = (STICKER_SIZE_PX - dstW) / 2
            val top = (STICKER_SIZE_PX - dstH) / 2
            Bitmap.createBitmap(STICKER_SIZE_PX, STICKER_SIZE_PX, Bitmap.Config.ARGB_8888).also { out ->
                Canvas(out).drawBitmap(source, null, Rect(left, top, left + dstW, top + dstH), paint)
            }
        }
        DeliveryVariant.FitWebp512 -> {
            val longest = maxOf(source.width, source.height)
            if (longest <= STICKER_SIZE_PX) {
                source
            } else {
                val scale = STICKER_SIZE_PX.toFloat() / longest
                val dstW = (source.width * scale).roundToInt().coerceIn(1, STICKER_SIZE_PX)
                val dstH = (source.height * scale).roundToInt().coerceIn(1, STICKER_SIZE_PX)
                Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).also { out ->
                    Canvas(out).drawBitmap(source, null, Rect(0, 0, dstW, dstH), paint)
                }
            }
        }
        DeliveryVariant.TrimmedPng -> {
            val w = source.width
            val h = source.height
            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if ((pixels[row + x] ushr 24) > 0) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            val srcRect = if (maxX >= minX) {
                val pad = (maxOf(maxX - minX + 1, maxY - minY + 1) * 0.04f).roundToInt().coerceIn(8, 24)
                Rect(
                    (minX - pad).coerceAtLeast(0),
                    (minY - pad).coerceAtLeast(0),
                    (maxX + 1 + pad).coerceAtMost(w),
                    (maxY + 1 + pad).coerceAtMost(h),
                )
            } else {
                Rect(0, 0, w, h)
            }
            val cropW = srcRect.width()
            val cropH = srcRect.height()
            val longest = maxOf(cropW, cropH)
            if (cropW == w && cropH == h && longest <= STICKER_SIZE_PX) {
                source
            } else {
                val scale = if (longest <= STICKER_SIZE_PX) 1f else STICKER_SIZE_PX.toFloat() / longest
                val dstW = (cropW * scale).roundToInt().coerceIn(1, STICKER_SIZE_PX)
                val dstH = (cropH * scale).roundToInt().coerceIn(1, STICKER_SIZE_PX)
                Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).also { out ->
                    Canvas(out).drawBitmap(source, srcRect, Rect(0, 0, dstW, dstH), paint)
                }
            }
        }
        DeliveryVariant.Png, DeliveryVariant.Original, DeliveryVariant.AnimatedGif -> source
    }
}

internal fun compressWebpWithin(
    bitmap: Bitmap,
    maxBytes: Int,
    allowLossless: Boolean = true,
): ByteArray? {
    val out = ByteArrayOutputStream()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        // Messenger's Fresco format check rejects bare VP8L lossless WebP from its sticker converter
        // and only accepts VP8X-with-alpha (produced by WEBP_LOSSY when transparent pixels exist).
        if (allowLossless &&
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, out) &&
            out.size() <= maxBytes
        ) {
            return out.toByteArray()
        }
        var last: ByteArray? = null
        for (quality in LOSSY_QUALITIES) {
            out.reset()
            if (!bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, out)) continue
            val bytes = out.toByteArray()
            last = bytes
            if (bytes.size <= maxBytes) return bytes
        }
        return last
    }
    var last: ByteArray? = null
    val qualities = if (allowLossless) LEGACY_QUALITIES else LOSSY_QUALITIES
    for (quality in qualities) {
        out.reset()
        @Suppress("DEPRECATION")
        if (!bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)) continue
        val bytes = out.toByteArray()
        last = bytes
        if (bytes.size <= maxBytes) return bytes
    }
    return last
}

private val LOSSY_QUALITIES = intArrayOf(90, 80, 70, 60, 50, 35, 20, 10)
private val LEGACY_QUALITIES = intArrayOf(100, 90, 80, 70, 60, 50, 35, 20, 10)
