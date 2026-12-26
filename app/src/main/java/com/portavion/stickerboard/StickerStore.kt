package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.core.content.FileProvider
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

enum class ImageFormat(val ext: String, val mime: String) {
    PNG("png", "image/png"),
    WEBP("webp", "image/webp"),
    GIF("gif", "image/gif"),
    JPEG("jpg", "image/jpeg");

    companion object {
        fun sniff(header: ByteArray): ImageFormat? = when {
            header.startsMagic(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> PNG
            header.startsMagic(0, 0x47, 0x49, 0x46, 0x38) -> GIF
            header.startsMagic(0, 0xFF, 0xD8, 0xFF) -> JPEG
            header.startsMagic(0, 0x52, 0x49, 0x46, 0x46) &&
                header.startsMagic(8, 0x57, 0x45, 0x42, 0x50) -> WEBP
            else -> null
        }

        fun fromExtension(ext: String): ImageFormat? = when (ext.lowercase()) {
            "png" -> PNG
            "webp" -> WEBP
            "gif" -> GIF
            "jpg", "jpeg" -> JPEG
            else -> null
        }
    }
}

private fun ByteArray.startsMagic(offset: Int, vararg bytes: Int): Boolean {
    if (size < offset + bytes.size) return false
    return bytes.indices.all { this[offset + it] == bytes[it].toByte() }
}

private fun peek(input: InputStream, header: ByteArray): Pair<InputStream, Int>? {
    val source = if (input.markSupported()) input else BufferedInputStream(input)
    return try {
        source.mark(header.size)
        var filled = 0
        while (filled < header.size) {
            val nread = source.read(header, filled, header.size - filled)
            if (nread <= 0) break
            filled += nread
        }
        source.reset()
        source to filled
    } catch (_: IOException) {
        null
    }
}

private fun isZipMagic(header: ByteArray): Boolean =
    header.startsMagic(0, 0x50, 0x4B, 0x03, 0x04) ||
        header.startsMagic(0, 0x50, 0x4B, 0x05, 0x06)

data class ImageFile(val file: File, val format: ImageFormat)

data class Sticker(val original: ImageFile, val look: ImageFile?, val fx: StickerFx = StickerFx.None) {
    val sent: ImageFile get() = look ?: original
    val stem: String get() = original.file.nameWithoutExtension
    val editable: Boolean get() = original.format != ImageFormat.GIF
}

sealed interface ImportResult {
    data class Saved(val sticker: Sticker) : ImportResult
    data object NotAnImage : ImportResult
    data object Unreadable : ImportResult
}

sealed interface RestoreResult {
    data class Done(val results: List<ImportResult>) : RestoreResult {
        val written: Int get() = results.count { it is ImportResult.Saved }
    }
    data object NotAZip : RestoreResult
    data object Unreadable : RestoreResult
}

class StickerStore(private val root: File, private val scratch: File) {

    constructor(context: Context) : this(File(context.filesDir, "stickers"), context.cacheDir)

    private val dir: File get() = root.also { it.mkdirs() }
    private val looksDir: File get() = File(dir, "looks").also { it.mkdirs() }
    private val deliveryDir: File get() = File(scratch, "stickers").also { it.mkdirs() }

    fun list(): List<Sticker> =
        dir.listFiles()
            ?.filter { it.isFile }
            ?.mapNotNull { file ->
                ImageFormat.fromExtension(file.extension)?.let { ImageFile(file, it) }
            }
            ?.sortedByDescending { it.file.lastModified() }
            ?.map { original ->
                val stem = original.file.nameWithoutExtension
                val webpLook = File(looksDir, "$stem.webp")
                val pngLook = File(looksDir, "$stem.png")
                val look = when {
                    webpLook.isFile -> ImageFile(webpLook, ImageFormat.WEBP)
                    pngLook.isFile -> ImageFile(pngLook, ImageFormat.PNG)
                    else -> null
                }
                val fxFile = File(looksDir, "$stem.fx")
                val fx = if (fxFile.isFile) {
                    try {
                        StickerFx.fromId(fxFile.readText().trim())
                    } catch (_: IOException) {
                        StickerFx.None
                    }
                } else {
                    StickerFx.None
                }
                Sticker(original, look, fx)
            }
            ?: emptyList()

    fun import(context: Context, uri: Uri): ImportResult {
        val raw = try {
            context.contentResolver.openInputStream(uri)
        } catch (_: SecurityException) {
            return ImportResult.Unreadable
        } catch (_: IOException) {
            return ImportResult.Unreadable
        } ?: return ImportResult.Unreadable

        return raw.use { import(it) }
    }

    internal fun import(input: InputStream): ImportResult = writeOriginal(input, stem = null)

    /**
     * Saves [pixels] as the sticker's lossless PNG look and persists its [fx] recipe metadata so
     * every chat app can bake fresh output directly from lossless pixels.
     */
    fun saveLook(sticker: Sticker, pixels: Bitmap, fx: StickerFx = StickerFx.None): Sticker? =
        writeLook(sticker, ImageFormat.PNG, fx) { out ->
            if (!pixels.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("compress")
        }

    /**
     * Saves an animated WebP [webpBytes] as the sticker's look and optionally pre-populates the
     * [DeliveryVariant.AnimatedGif] cache with [prebakedGifBytes] for instant Signal delivery.
     */
    fun saveAnimatedLook(
        sticker: Sticker,
        webpBytes: ByteArray,
        prebakedGifBytes: ByteArray? = null,
    ): Sticker? {
        val saved = writeLook(sticker, ImageFormat.WEBP, StickerFx.None) { it.write(webpBytes) } ?: return null
        if (prebakedGifBytes != null) {
            writeDelivery(deliveryFile(saved, DeliveryVariant.AnimatedGif)) { it.write(prebakedGifBytes) }
        }
        return saved
    }

    internal fun saveLook(sticker: Sticker, lookStream: InputStream, fx: StickerFx = StickerFx.None): Sticker? {
        val header = ByteArray(12)
        val (input, filled) = peek(lookStream, header) ?: return null
        val format = ImageFormat.sniff(header.copyOf(filled))
        if (format != ImageFormat.PNG && format != ImageFormat.WEBP) return null
        return writeLook(sticker, format, fx) { input.copyTo(it) }
    }

    fun clearLook(sticker: Sticker): Sticker {
        File(looksDir, "${sticker.stem}.png").delete()
        File(looksDir, "${sticker.stem}.webp").delete()
        File(looksDir, "${sticker.stem}.fx").delete()
        sweepDelivery(sticker.stem)
        return Sticker(sticker.original, look = null, fx = StickerFx.None)
    }

    fun delete(sticker: Sticker) {
        File(looksDir, "${sticker.stem}.png").delete()
        File(looksDir, "${sticker.stem}.webp").delete()
        File(looksDir, "${sticker.stem}.fx").delete()
        sticker.original.file.delete()
        sweepTmp(sticker.stem)
        sweepDelivery(sticker.stem)
    }

    fun contentUri(context: Context, sticker: Sticker): Uri =
        contentUri(context, sticker.sent.file)

    /** Returns a FileProvider content URI for [file] under the sticker or sticker-cache roots. */
    fun contentUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /** Returns the already-cached send-time FX file for [sticker] + [fx] + [kind], or null on a miss. */
    fun cachedFxDelivery(sticker: Sticker, fx: StickerFx, kind: FxDeliveryKind): File? {
        if (fx == StickerFx.None) return null
        return fxDeliveryFile(sticker, fx, kind).takeIf { it.isFile }
    }

    /**
     * Renders and caches a send-time [fx] variant of [sticker] directly at [FxDeliveryKind.sizePx]
     * using [baker]. Animated WebP variants share encoded bytes between `.webp` and `.wasticker`.
     */
    fun prepareFxDelivery(
        sticker: Sticker,
        fx: StickerFx,
        kind: FxDeliveryKind,
        baker: FxBaker,
    ): File? {
        if (fx == StickerFx.None) return null
        val dest = fxDeliveryFile(sticker, fx, kind)
        if (dest.isFile) return dest

        if (kind == FxDeliveryKind.WhatsAppAnimatedWebp) {
            val hqSibling = fxDeliveryFile(sticker, fx, FxDeliveryKind.AnimatedWebp)
            if (hqSibling.isFile && hqSibling.length() <= MAX_ANIMATED_WEBP_BYTES) {
                return writeDelivery(dest) { out -> hqSibling.inputStream().use { it.copyTo(out) } }
            }
        }

        val t0 = SystemClock.uptimeMillis()
        val decoded = decode(sticker.sent, maxPx = kind.sizePx) ?: return null
        if (kind == FxDeliveryKind.AnimatedGif) {
            val argbFrames = try {
                baker.bakeArgbFrames(decoded, fx, size = kind.sizePx, frameCount = fx.gifFrameCount)
            } finally {
                decoded.recycle()
            } ?: return null
            val bakeMs = SystemClock.uptimeMillis() - t0
            val tEnc = SystemClock.uptimeMillis()
            val bytes = AnimatedGif.encodeArgbFrames(
                frames = argbFrames,
                width = kind.sizePx,
                height = kind.sizePx,
                frameDurationMs = fx.gifFrameDurationMs,
            )
            val file = writeDelivery(dest) { it.write(bytes) }
            val encMs = SystemClock.uptimeMillis() - tEnc
            Log.d(
                "stickerboard-fx",
                "fx=${fx.id} kind=${kind.tag} frames=${argbFrames.size} bakeMs=$bakeMs encMs=$encMs totalMs=${bakeMs + encMs} bytes=${file?.length() ?: -1}",
            )
            return file
        }

        if (kind == FxDeliveryKind.WhatsAppAnimatedWebp || kind == FxDeliveryKind.AnimatedWebp) {
            val rgbaFrames = try {
                baker.bakeRgbaFrames(decoded, fx, size = kind.sizePx, frameCount = fx.frameCount)
            } finally {
                decoded.recycle()
            } ?: return null
            val bakeMs = SystemClock.uptimeMillis() - t0
            val tEnc = SystemClock.uptimeMillis()
            val maxBytes = if (kind == FxDeliveryKind.WhatsAppAnimatedWebp) {
                MAX_ANIMATED_WEBP_BYTES
            } else {
                MAX_HIGH_RES_ANIMATED_WEBP_BYTES
            }
            val bytes = encodeAnimatedWebpRgbaWithin(
                rgbaFrames = rgbaFrames,
                canvasWidth = kind.sizePx,
                canvasHeight = kind.sizePx,
                frameDurationMs = fx.frameDurationMs,
                maxBytes = maxBytes,
            ) ?: return null
            val file = writeDelivery(dest) { it.write(bytes) }
            val encMs = SystemClock.uptimeMillis() - tEnc
            Log.d(
                "stickerboard-fx",
                "fx=${fx.id} kind=${kind.tag} native=${NativeWebpAnim.isAvailable} frames=${rgbaFrames.size} bakeMs=$bakeMs encMs=$encMs totalMs=${bakeMs + encMs} bytes=${file?.length() ?: -1}",
            )
            return file
        }

        val frames = try {
            baker.bakeFrames(decoded, fx, size = kind.sizePx, frameCount = 1)
        } finally {
            decoded.recycle()
        } ?: return null
        val bakeMs = SystemClock.uptimeMillis() - t0

        val tEnc = SystemClock.uptimeMillis()
        return try {
            val still = frames.first()
            val file = writeDelivery(dest) { out ->
                if (!still.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("compress")
            }
            val encMs = SystemClock.uptimeMillis() - tEnc
            Log.d(
                "stickerboard-fx",
                "fx=${fx.id} kind=${kind.tag} frames=${frames.size} bakeMs=$bakeMs encMs=$encMs totalMs=${bakeMs + encMs} bytes=${file?.length() ?: -1}",
            )
            file
        } finally {
            frames.forEach { it.recycle() }
        }
    }

    /** Returns the already-cached file for [variant] of [sticker] without encoding, or null on a miss. */
    fun cachedDelivery(sticker: Sticker, variant: DeliveryVariant): File? {
        if (variant == DeliveryVariant.Original) return sticker.sent.file
        val dest = deliveryFile(sticker, variant)
        return dest.takeIf { it.isFile }
    }

    /**
     * Returns a shareable file for [variant] of [sticker], transcoding into the sticker cache on
     * demand and reusing cached results while [Sticker.sent] is unchanged.
     */
    fun prepareDelivery(sticker: Sticker, variant: DeliveryVariant): File? {
        if (variant == DeliveryVariant.Original) return sticker.sent.file
        val dest = deliveryFile(sticker, variant)
        if (dest.isFile) return dest

        val sent = sticker.sent
        if (variant == DeliveryVariant.WhatsAppWebp &&
            sent.format == ImageFormat.WEBP &&
            isAnimatedWebp(sent.file)
        ) {
            return writeDelivery(dest) { out -> sent.file.inputStream().use { it.copyTo(out) } }
        }

        if (variant == DeliveryVariant.AnimatedGif &&
            sent.format == ImageFormat.WEBP &&
            isAnimatedWebp(sent.file)
        ) {
            val gifBytes = try {
                AnimatedGif.transcodeAnimatedWebp(sent.file.readBytes())
            } catch (_: IOException) {
                null
            } ?: return null
            return writeDelivery(dest) { it.write(gifBytes) }
        }

        val decoded = decode(sent, maxPx = 1024) ?: return null
        val rendered = renderForVariant(decoded, variant)
        return try {
            when (variant) {
                DeliveryVariant.WhatsAppWebp -> {
                    val bytes = compressWebpWithin(rendered, MAX_SQUARE_WEBP_BYTES) ?: return null
                    writeDelivery(dest) { it.write(bytes) }
                }
                DeliveryVariant.SquareWebp512 -> {
                    val bytes = compressWebpWithin(rendered, MAX_SQUARE_WEBP_BYTES, allowLossless = false) ?: return null
                    writeDelivery(dest) { it.write(bytes) }
                }
                DeliveryVariant.StaticGif -> {
                    val bytes = AnimatedGif.encodeBitmaps(
                        frames = listOf(rendered, rendered),
                        frameDurationMs = STATIC_GIF_FRAME_MS,
                        maxDim = STICKER_SIZE_PX,
                    ) ?: return null
                    writeDelivery(dest) { it.write(bytes) }
                }
                DeliveryVariant.FitWebp512 -> {
                    val bytes = compressWebpWithin(rendered, MAX_FIT_WEBP_BYTES) ?: return null
                    writeDelivery(dest) { it.write(bytes) }
                }
                DeliveryVariant.Png, DeliveryVariant.TrimmedPng -> writeDelivery(dest) { out ->
                    if (!rendered.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("compress")
                }
                DeliveryVariant.Original, DeliveryVariant.AnimatedGif -> sent.file
            }
        } finally {
            if (rendered !== decoded) rendered.recycle()
            decoded.recycle()
        }
    }

    internal fun export(out: OutputStream): Int {
        val stickers = list()
        val files = stickers.flatMap { sticker ->
            listOfNotNull(
                sticker.original.file,
                sticker.look?.file,
                File(looksDir, "${sticker.stem}.fx").takeIf { it.isFile },
            )
        }
        zipFiles(root, files, out)
        return stickers.size
    }

    fun export(context: Context, uri: Uri): Int? =
        try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { export(it) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

    internal fun restore(zip: InputStream): RestoreResult {
        val header = ByteArray(4)
        val (input, filled) = peek(zip, header) ?: return RestoreResult.Unreadable
        // ZipInputStream treats a non-zip as an empty archive instead of throwing.
        if (filled < 4 || !isZipMagic(header)) return RestoreResult.NotAZip

        val staging = File(scratch, "restore-${System.currentTimeMillis()}")
        return try {
            unzipInto(input, staging)
            RestoreResult.Done(absorb(StickerStore(staging, scratch)))
        } catch (_: IOException) {
            RestoreResult.Unreadable
        } finally {
            staging.deleteRecursively()
        }
    }

    fun restore(context: Context, uri: Uri): RestoreResult {
        val raw = try {
            context.contentResolver.openInputStream(uri)
        } catch (_: SecurityException) {
            return RestoreResult.Unreadable
        } catch (_: IOException) {
            return RestoreResult.Unreadable
        } ?: return RestoreResult.Unreadable
        return try {
            raw.use { restore(it) }
        } catch (_: IOException) {
            RestoreResult.Unreadable
        }
    }

    internal fun absorb(other: StickerStore): List<ImportResult> {
        val taken = stemsOnDisk()
        return other.list().asReversed().map { s ->
            val stem = if (s.stem in taken || !free(s.stem)) freshStem(taken) else s.stem
            taken += stem
            adopt(s, stem)
        }
    }

    private fun adopt(source: Sticker, stem: String): ImportResult {
        val r = source.original.file.inputStream().use { writeOriginal(it, stem) }
        if (r !is ImportResult.Saved) return r
        r.sticker.original.file.setLastModified(source.original.file.lastModified())
        val look = source.look?.let { l ->
            l.file.inputStream().use { saveLook(r.sticker, it, fx = source.fx) }?.also { saved ->
                saved.look?.file?.setLastModified(l.file.lastModified())
            }
        }
        return ImportResult.Saved(look ?: r.sticker)
    }

    private fun stemsOnDisk(): MutableSet<String> {
        val stems = mutableSetOf<String>()
        dir.listFiles()?.forEach { if (it.isFile) stems += it.nameWithoutExtension }
        looksDir.listFiles()?.forEach { if (it.isFile) stems += it.nameWithoutExtension }
        return stems
    }

    private fun freshStem(taken: Set<String>): String {
        var stem: String
        do {
            stem = "${System.currentTimeMillis()}-$n"
        } while (stem in taken || !free(stem))
        return stem
    }

    private fun writeOriginal(input: InputStream, stem: String?): ImportResult {
        val header = ByteArray(12)
        val (peeked, filled) = peek(input, header) ?: return ImportResult.Unreadable
        if (filled <= 0) return ImportResult.NotAnImage
        val format = ImageFormat.sniff(header.copyOf(filled))
            ?: return ImportResult.NotAnImage
        val chosen = stem ?: run {
            var s: String
            do {
                s = "${System.currentTimeMillis()}-$n"
            } while (!free(s))
            s
        }
        val dest = File(dir, "$chosen.${format.ext}")
        val tmp = File(dir, "${dest.name}.tmp")
        return try {
            tmp.outputStream().use { peeked.copyTo(it) }
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                dest.delete()
                return ImportResult.Unreadable
            }
            ImportResult.Saved(Sticker(ImageFile(dest, format), look = null))
        } catch (_: IOException) {
            tmp.delete()
            dest.delete()
            ImportResult.Unreadable
        }
    }

    private fun writeLook(
        sticker: Sticker,
        format: ImageFormat,
        fx: StickerFx,
        write: (OutputStream) -> Unit,
    ): Sticker? {
        if (!sticker.original.file.isFile) return null
        val dest = File(looksDir, "${sticker.stem}.${format.ext}")
        val stale = File(looksDir, "${sticker.stem}.${if (format == ImageFormat.PNG) "webp" else "png"}")
        val fxFile = File(looksDir, "${sticker.stem}.fx")
        val tmp = File(looksDir, "${dest.name}.tmp")
        return try {
            tmp.outputStream().use { write(it) }
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                return null
            }
            if (fx != StickerFx.None) {
                val fxTmp = File(looksDir, "${fxFile.name}.tmp")
                fxTmp.writeText(fx.id)
                if (!fxTmp.renameTo(fxFile)) {
                    fxTmp.delete()
                    return null
                }
            } else {
                fxFile.delete()
            }
            stale.delete()
            sweepTmp(sticker.stem)
            sweepDelivery(sticker.stem)
            Sticker(sticker.original, ImageFile(dest, format), fx)
        } catch (_: IOException) {
            tmp.delete()
            null
        }
    }

    private fun free(stem: String): Boolean =
        !File(dir, "$stem.png").exists() &&
            !File(dir, "$stem.webp").exists() &&
            !File(dir, "$stem.gif").exists() &&
            !File(dir, "$stem.jpg").exists() &&
            !File(looksDir, "$stem.png").exists() &&
            !File(looksDir, "$stem.webp").exists() &&
            !File(looksDir, "$stem.fx").exists()

    private fun deliveryFile(sticker: Sticker, variant: DeliveryVariant): File {
        val sent = sticker.sent.file
        val kind = if (sticker.look != null) "look" else "orig"
        return File(deliveryDir, "${sticker.stem}-$kind-${sent.length()}-${sent.lastModified()}-${variant.tag}.${variant.ext}")
    }

    private fun fxDeliveryFile(sticker: Sticker, fx: StickerFx, fxKind: FxDeliveryKind): File {
        val sent = sticker.sent.file
        val kind = if (sticker.look != null) "look" else "orig"
        return File(
            deliveryDir,
            "${sticker.stem}-$kind-${sent.length()}-${sent.lastModified()}-fx-${fx.id}-${fxKind.tag}.${fxKind.ext}",
        )
    }

    private fun writeDelivery(dest: File, write: (OutputStream) -> Unit): File? {
        val tmp = File(deliveryDir, "${dest.name}.tmp")
        return try {
            tmp.outputStream().use(write)
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                return null
            }
            dest
        } catch (_: IOException) {
            tmp.delete()
            null
        }
    }

    private fun sweepDelivery(stem: String) {
        val folder = File(scratch, "stickers")
        if (!folder.isDirectory) return
        folder.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("$stem-")) file.delete()
        }
    }

    private fun sweepTmp(stem: String) {
        sweepTmpIn(dir, stem)
        sweepTmpIn(looksDir, stem)
    }

    private fun sweepTmpIn(folder: File, stem: String) {
        folder.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(stem) && file.name.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    companion object {
        private var n = 0
            get() = field++

        /**
         * Decodes [image] upright, halved until both sides fit [maxPx]. Phone cameras save a portrait
         * JPEG sideways with an EXIF tag, and [BitmapFactory] ignores that tag.
         */
        fun decode(image: ImageFile, maxPx: Int = 256): Bitmap? {
            val path = image.file.absolutePath
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val w = bounds.outWidth.coerceAtLeast(1)
            val h = bounds.outHeight.coerceAtLeast(1)
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= maxPx) sample *= 2
            val stored = BitmapFactory.decodeFile(
                path,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            if (image.format != ImageFormat.JPEG) return stored
            val tag = try {
                ExifInterface(path)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (_: IOException) {
                return stored
            }
            return stored.applyOrientation(Orientation.fromExif(tag))
        }
    }
}

@Composable
fun StickerThumb(sticker: Sticker, modifier: Modifier = Modifier) {
    val bitmap = remember(sticker.sent.file.path, sticker.sent.file.lastModified()) {
        StickerStore.decode(sticker.sent)
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = sticker.stem,
            modifier = modifier,
            contentScale = ContentScale.Fit
        )
    }
}
