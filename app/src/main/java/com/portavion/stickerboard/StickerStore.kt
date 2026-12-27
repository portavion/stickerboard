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
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

enum class ImageFormat(val ext: String) {
    PNG("png"),
    WEBP("webp"),
    GIF("gif"),
    JPEG("jpg");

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
        val written: Int = results.count { it is ImportResult.Saved }
        val failed: Int = results.size - written
    }
    data object NotAZip : RestoreResult
    data object Unreadable : RestoreResult
}

class StickerStore(private val root: File, private val scratch: File) {

    constructor(context: Context) : this(File(context.filesDir, "stickers"), context.cacheDir)

    private val dir: File get() = root.also { it.mkdirs() }
    private val looksDir: File get() = File(dir, "looks").also { it.mkdirs() }
    private val deliveryDir: File get() = File(scratch, "stickers").also { it.mkdirs() }

    /** Lists originals with their current looks and effects, newest first. */
    fun list(): List<Sticker> = synchronized(lookLock) {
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
    }

    /** Copies an image selected or shared by the user into the library. */
    fun import(context: Context, uri: Uri): ImportResult {
        return try {
            context.contentResolver.openInputStream(uri)?.use { import(it) } ?: ImportResult.Unreadable
        } catch (_: SecurityException) {
            ImportResult.Unreadable
        } catch (_: IOException) {
            ImportResult.Unreadable
        }
    }

    /** Imports a single image, leaving [input] open for the caller. */
    internal fun import(input: InputStream): ImportResult = writeOriginal(input, stem = null)

    /**
     * Saves [pixels] as the sticker's lossless PNG look and persists its [fx] recipe metadata so
     * every chat app can bake fresh output directly from lossless pixels.
     */
    fun saveLook(sticker: Sticker, pixels: Bitmap, fx: StickerFx = StickerFx.None): Sticker? =
        writeLook(sticker, ImageFormat.PNG, fx) { out ->
            if (!pixels.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("compress")
        }

    /** Restores saved PNG and WebP looks, including animated WebP from older backups. */
    internal fun saveLook(sticker: Sticker, lookStream: InputStream, fx: StickerFx = StickerFx.None): Sticker? {
        val header = ByteArray(12)
        val (input, filled) = peek(lookStream, header) ?: return null
        val format = ImageFormat.sniff(header.copyOf(filled))
        if (format != ImageFormat.PNG && format != ImageFormat.WEBP) return null
        return writeLook(sticker, format, fx) { input.copyTo(it) }
    }

    /** Removes the saved pixels and effect together, returning false if the change failed. */
    fun clearLook(sticker: Sticker): Boolean = replaceLook(sticker.stem, emptyList())

    /** Removes a sticker and its associated looks and cached deliveries. */
    fun delete(sticker: Sticker) {
        if (clearLook(sticker)) sticker.original.file.delete()
    }

    /** Returns a FileProvider content URI for [file] under the sticker or sticker-cache roots. */
    fun contentUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /** Returns the already-cached send-time FX file for [sticker] + [fx] + [kind], or null on a miss. */
    fun cachedFxDelivery(sticker: Sticker, fx: StickerFx, kind: FxDeliveryKind): File? {
        if (fx == StickerFx.None) return null
        val file = fxDeliveryFile(sticker, fx, kind)
        if (!file.isFile) return null
        return when (kind) {
            FxDeliveryKind.WhatsAppAnimatedWebp -> file.takeIf { it.length() <= MAX_ANIMATED_WEBP_BYTES }
            FxDeliveryKind.AnimatedWebp -> file.takeIf { it.length() <= MAX_HIGH_RES_ANIMATED_WEBP_BYTES }
            else -> file
        }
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
        cachedFxDelivery(sticker, fx, kind)?.let { return it }
        val dest = fxDeliveryFile(sticker, fx, kind)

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
                baker.bakeArgbFrames(decoded, fx, size = kind.sizePx)
            } finally {
                decoded.recycle()
            } ?: return null
            val bakeMs = SystemClock.uptimeMillis() - t0
            val tEnc = SystemClock.uptimeMillis()
            val bytes = AnimatedGif.encodeArgbFrames(
                frames = argbFrames,
                width = kind.sizePx,
                height = kind.sizePx,
                frameDurationMs = fx.frameDurationMs,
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
                baker.bakeRgbaFrames(decoded, fx, size = kind.sizePx)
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

        val still = try {
            baker.bakePreviewFrame(decoded, fx, size = kind.sizePx, loopT = 0f)
        } finally {
            decoded.recycle()
        } ?: return null
        val bakeMs = SystemClock.uptimeMillis() - t0

        val tEnc = SystemClock.uptimeMillis()
        return try {
            val file = writeDelivery(dest) { out ->
                if (!still.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("compress")
            }
            val encMs = SystemClock.uptimeMillis() - tEnc
            Log.d(
                "stickerboard-fx",
                "fx=${fx.id} kind=${kind.tag} frames=1 bakeMs=$bakeMs encMs=$encMs totalMs=${bakeMs + encMs} bytes=${file?.length() ?: -1}",
            )
            file
        } finally {
            still.recycle()
        }
    }

    /** Returns the already-cached file for [variant] of [sticker] without encoding, or null on a miss. */
    fun cachedDelivery(sticker: Sticker, variant: DeliveryVariant): File? {
        if (variant == DeliveryVariant.Original) return sticker.sent.file
        val file = deliveryFile(sticker, variant)
        if (!file.isFile) return null
        val limit = when (variant) {
            DeliveryVariant.WhatsAppWebp -> if (sticker.sent.format == ImageFormat.WEBP && isAnimatedWebp(sticker.sent.file)) {
                MAX_ANIMATED_WEBP_BYTES
            } else {
                MAX_SQUARE_WEBP_BYTES
            }
            DeliveryVariant.SquareWebp512 -> MAX_SQUARE_WEBP_BYTES
            DeliveryVariant.FitWebp512 -> MAX_FIT_WEBP_BYTES
            else -> return file
        }
        return file.takeIf { it.length() <= limit }
    }

    /**
     * Returns a shareable file for [variant] of [sticker], transcoding into the sticker cache on
     * demand and reusing cached results while [Sticker.sent] is unchanged.
     */
    fun prepareDelivery(sticker: Sticker, variant: DeliveryVariant): File? {
        cachedDelivery(sticker, variant)?.let { return it }
        val dest = deliveryFile(sticker, variant)

        val sent = sticker.sent
        if (variant == DeliveryVariant.WhatsAppWebp &&
            sent.format == ImageFormat.WEBP &&
            isAnimatedWebp(sent.file)
        ) {
            if (sent.file.length() > MAX_ANIMATED_WEBP_BYTES) return null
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
                    val size = STICKER_SIZE_PX
                    val pixels = IntArray(size * size)
                    rendered.getPixels(pixels, 0, size, 0, 0, size, size)
                    val bytes = AnimatedGif.encodeArgbFrames(listOf(pixels, pixels), size, size, STATIC_GIF_FRAME_MS)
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

    /** Writes a complete backup, returning the number of originals only after all files succeed. */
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

    /** Returns the exported sticker count or null if the backup could not be completed. */
    fun export(context: Context, uri: Uri): Int? =
        try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { export(it) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

    /** Unpacks [zip] into a temporary directory before importing any stickers. */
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

    /** Restores the selected backup, reporting failed stickers separately from successful ones. */
    fun restore(context: Context, uri: Uri): RestoreResult {
        return try {
            context.contentResolver.openInputStream(uri)?.use { restore(it) } ?: RestoreResult.Unreadable
        } catch (_: SecurityException) {
            RestoreResult.Unreadable
        } catch (_: IOException) {
            RestoreResult.Unreadable
        }
    }

    private fun absorb(other: StickerStore): List<ImportResult> {
        val taken = stemsOnDisk()
        return other.list().asReversed().map { s ->
            val stem = if (s.stem in taken || !free(s.stem)) freshStem(taken) else s.stem
            taken += stem
            adopt(s, stem)
        }
    }

    private fun adopt(source: Sticker, stem: String): ImportResult {
        val original = try {
            source.original.file.inputStream().use { writeOriginal(it, stem) }
        } catch (_: IOException) {
            return ImportResult.Unreadable
        }
        if (original !is ImportResult.Saved) return original
        val sticker = original.sticker
        sticker.original.file.setLastModified(source.original.file.lastModified())
        val look = source.look ?: return original
        val saved = try {
            look.file.inputStream().use { saveLook(sticker, it, fx = source.fx) }
        } catch (_: IOException) {
            null
        }
        if (saved == null) {
            sticker.original.file.delete()
            return ImportResult.Unreadable
        }
        saved.look?.file?.setLastModified(look.file.lastModified())
        return ImportResult.Saved(saved)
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
            stem = "${System.currentTimeMillis()}-${nextId.getAndIncrement()}"
        } while (stem in taken || !free(stem))
        return stem
    }

    private fun writeOriginal(input: InputStream, stem: String?): ImportResult {
        val header = ByteArray(12)
        val (peeked, filled) = peek(input, header) ?: return ImportResult.Unreadable
        val format = ImageFormat.sniff(header.copyOf(filled))
            ?: return ImportResult.NotAnImage
        val chosen = stem ?: freshStem(emptySet())
        val dest = File(dir, "$chosen.${format.ext}")
        val tmp = File(dir, "${dest.name}.tmp")
        return try {
            tmp.outputStream().use { peeked.copyTo(it) }
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                return ImportResult.Unreadable
            }
            ImportResult.Saved(Sticker(ImageFile(dest, format), look = null))
        } catch (_: IOException) {
            tmp.delete()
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
        val tmp = File(looksDir, "${dest.name}.tmp")
        val fxTmp = File(looksDir, "${sticker.stem}.fx.tmp")
        return try {
            tmp.outputStream().use(write)
            val staged = mutableListOf(tmp)
            if (fx != StickerFx.None) {
                fxTmp.writeText(fx.id)
                staged += fxTmp
            }
            if (!replaceLook(sticker.stem, staged)) return null
            Sticker(sticker.original, ImageFile(dest, format), fx)
        } catch (_: IOException) {
            null
        } finally {
            if (tmp.isFile) tmp.delete()
            if (fxTmp.isFile) fxTmp.delete()
        }
    }

    private fun replaceLook(stem: String, staged: List<File>): Boolean = synchronized(lookLock) {
        val previous = mutableMapOf<File, File>()
        val installed = mutableListOf<File>()
        try {
            for (ext in lookExtensions) {
                val file = File(looksDir, "$stem.$ext")
                if (!file.exists()) continue
                if (!file.isFile) throw IOException("Not a file: $file")
                val backup = File(looksDir, "${file.name}.bak")
                Files.move(file.toPath(), backup.toPath())
                previous[file] = backup
            }
            for (temp in staged) {
                val file = File(looksDir, temp.nameWithoutExtension)
                Files.move(temp.toPath(), file.toPath())
                installed += file
            }
        } catch (_: IOException) {
            installed.forEach { it.delete() }
            previous.forEach { (file, backup) -> Files.move(backup.toPath(), file.toPath()) }
            return@synchronized false
        }
        previous.values.forEach { it.delete() }
        sweepTmp(stem)
        sweepDelivery(stem)
        true
    }

    private fun free(stem: String): Boolean =
        originalExtensions.none { File(dir, "$stem.$it").exists() } &&
            lookExtensions.none { File(looksDir, "$stem.$it").exists() }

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
            if (!file.name.startsWith("$stem-")) return@forEach
            val owner = deliveryName.matchEntire(file.name)?.groupValues?.get(1)
            if (owner == stem && file.isFile) file.delete()
        }
    }

    private fun sweepTmp(stem: String) {
        for ((folder, extensions) in listOf(dir to originalExtensions, looksDir to lookExtensions)) {
            for (ext in extensions) {
                val tmp = File(folder, "$stem.$ext.tmp")
                if (tmp.isFile) tmp.delete()
            }
        }
    }

    companion object {
        private val nextId = AtomicInteger()
        private val lookLock = Any()
        private val originalExtensions = ImageFormat.entries.map { it.ext }
        private val lookExtensions = listOf("png", "webp", "fx")
        private val deliveryName = Regex("""(.*)-(?:orig|look)-\d+--?\d+-.+""", RegexOption.DOT_MATCHES_ALL)

        /**
         * Decodes [image] upright, halving only while the longer side would stay at least [maxPx].
         * Phone cameras save portrait JPEGs sideways with an EXIF tag that [BitmapFactory] ignores.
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
