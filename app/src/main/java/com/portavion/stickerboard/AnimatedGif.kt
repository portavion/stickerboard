package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Pure-Kotlin GIF89a animated encoder for chat apps (such as Signal) that animate `image/gif`
 * via `commitContent` but flatten animated `image/webp` attachments into static images.
 *
 * Builds an adaptive 255-color median-cut palette from the actual frames (index 255 reserved for
 * transparency) and indexes pixels in O(1) via a 5-bit RGB lookup table with clean alpha matting
 * so semi-transparent glow edges never turn into harsh neon fringes.
 */
object AnimatedGif {
    private const val TRANSPARENT_INDEX = 255
    private const val MAX_COLORS = 255
    private const val GIF_MAX_DIM = 360
    private const val ALPHA_CUTOFF = 115

    private val BAYER_2X2 = intArrayOf(
        -6, 2,
        6, -2,
    )

    /**
     * Encodes ARGB [frames] (each of size `[width] x [height]`) into a looping GIF89a byte array
     * with an adaptive 255-color palette, transparency, and [frameDurationMs] delay.
     */
    fun encodeArgbFrames(
        frames: List<IntArray>,
        width: Int,
        height: Int,
        frameDurationMs: Int,
    ): ByteArray {
        require(frames.isNotEmpty() && width > 0 && height > 0)

        val paletteRgb = buildMedianCutPalette(frames)
        val lut = IntArray(32 * 32 * 32) { -1 }
        val pr = IntArray(MAX_COLORS) { (paletteRgb[it] ushr 16) and 0xFF }
        val pg = IntArray(MAX_COLORS) { (paletteRgb[it] ushr 8) and 0xFF }
        val pb = IntArray(MAX_COLORS) { paletteRgb[it] and 0xFF }
        val paletteBytes = ByteArray(256 * 3)
        for (i in 0 until MAX_COLORS) {
            val c = paletteRgb[i]
            paletteBytes[i * 3] = pr[i].toByte()
            paletteBytes[i * 3 + 1] = pg[i].toByte()
            paletteBytes[i * 3 + 2] = pb[i].toByte()
        }

        val out = ByteArrayOutputStream(frames.size * width * height / 4 + 1024)

        // GIF89a header + Logical Screen Descriptor (256-entry Global Color Table)
        out.writeAscii("GIF89a")
        out.writeLe16(width)
        out.writeLe16(height)
        out.write(0xF7)
        out.write(TRANSPARENT_INDEX)
        out.write(0)
        out.write(paletteBytes)

        // NETSCAPE2.0 application extension for infinite looping
        out.write(0x21)
        out.write(0xFF)
        out.write(11)
        out.writeAscii("NETSCAPE2.0")
        out.write(3)
        out.write(1)
        out.writeLe16(0)
        out.write(0)

        val delayCs = ((frameDurationMs + 5) / 10).coerceIn(2, 65535)
        for (argb in frames) {
            val rect = tightVisibleBounds(argb, width, height)
            val indices = ByteArray(rect.width * rect.height)
            quantizeRectWithLut(argb, width, rect, lut, pr, pg, pb, indices)

            // Graphic Control Extension: disposal=2 (restore background), transparent flag=1
            out.write(0x21)
            out.write(0xF9)
            out.write(4)
            out.write(0x09)
            out.writeLe16(delayCs)
            out.write(TRANSPARENT_INDEX)
            out.write(0)

            // Image Descriptor (tight sub-rect; disposal=2 clears prior frame cleanly)
            out.write(0x2C)
            out.writeLe16(rect.x)
            out.writeLe16(rect.y)
            out.writeLe16(rect.width)
            out.writeLe16(rect.height)
            out.write(0)

            writeLzwImageData(out, indices, minCodeSize = 8)
        }

        out.write(0x3B)
        return out.toByteArray()
    }

    /** Encodes Android [Bitmap] frames, scaling down to [maxDim] when larger to keep GIFs fast and crisp. */
    fun encodeBitmaps(
        frames: List<Bitmap>,
        frameDurationMs: Int,
        maxDim: Int = GIF_MAX_DIM,
    ): ByteArray? {
        if (frames.isEmpty()) return null
        val srcW = frames.first().width
        val srcH = frames.first().height
        val longest = maxOf(srcW, srcH)
        val scale = if (longest <= maxDim) 1f else maxDim.toFloat() / longest
        val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val scratch = if (dstW != srcW || dstH != srcH) {
            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        } else {
            null
        }
        val scratchCanvas = scratch?.let { Canvas(it) }
        val dstRect = Rect(0, 0, dstW, dstH)
        return try {
            val argbFrames = frames.map { bmp ->
                val src = if (scratch != null && scratchCanvas != null) {
                    scratch.eraseColor(0)
                    scratchCanvas.drawBitmap(bmp, null, dstRect, paint)
                    scratch
                } else {
                    bmp
                }
                IntArray(dstW * dstH).also { src.getPixels(it, 0, dstW, 0, 0, dstW, dstH) }
            }
            encodeArgbFrames(argbFrames, dstW, dstH, frameDurationMs)
        } finally {
            scratch?.recycle()
        }
    }

    /**
     * Transcodes a stored animated WebP byte array into a looping GIF89a byte array using
     * [demuxAnimatedWebp] and [BitmapFactory].
     */
    fun transcodeAnimatedWebp(webpBytes: ByteArray, maxDim: Int = GIF_MAX_DIM): ByteArray? {
        val demuxed = demuxAnimatedWebp(webpBytes) ?: return null
        val canvasW = demuxed.canvasWidth
        val canvasH = demuxed.canvasHeight
        val longest = maxOf(canvasW, canvasH)
        val scale = if (longest <= maxDim) 1f else maxDim.toFloat() / longest
        val dstW = (canvasW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (canvasH * scale).roundToInt().coerceAtLeast(1)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val frameCanvasBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frameCanvasBmp)
        val argbFrames = ArrayList<IntArray>(demuxed.frames.size)
        return try {
            for (frame in demuxed.frames) {
                val decoded = BitmapFactory.decodeByteArray(
                    frame.singleFrameWebp,
                    0,
                    frame.singleFrameWebp.size,
                ) ?: continue
                try {
                    frameCanvasBmp.eraseColor(0)
                    val left = (frame.x * scale).roundToInt()
                    val top = (frame.y * scale).roundToInt()
                    val right = ((frame.x + frame.width) * scale).roundToInt().coerceAtLeast(left + 1)
                    val bottom = ((frame.y + frame.height) * scale).roundToInt().coerceAtLeast(top + 1)
                    canvas.drawBitmap(decoded, null, Rect(left, top, right, bottom), paint)
                    argbFrames += IntArray(dstW * dstH).also {
                        frameCanvasBmp.getPixels(it, 0, dstW, 0, 0, dstW, dstH)
                    }
                } finally {
                    decoded.recycle()
                }
            }
            if (argbFrames.isEmpty()) return null
            val durationMs = demuxed.frames.first().durationMs
            encodeArgbFrames(argbFrames, dstW, dstH, durationMs)
        } finally {
            frameCanvasBmp.recycle()
        }
    }

    private fun buildMedianCutPalette(frames: List<IntArray>): IntArray {
        val hist = IntArray(32 * 32 * 32)
        val frameStep = maxOf(1, frames.size / 6)
        var fIdx = 0
        while (fIdx < frames.size) {
            val px = frames[fIdx]
            var i = 0
            while (i < px.size) {
                val c = px[i]
                val a = c ushr 24
                if (a >= ALPHA_CUTOFF) {
                    val m = mattePixel(c, a)
                    val key = (((m ushr 19) and 31) shl 10) or
                        (((m ushr 11) and 31) shl 5) or
                        ((m ushr 3) and 31)
                    hist[key]++
                }
                i += 2
            }
            fIdx += frameStep
        }

        var distinct = 0
        for (count in hist) if (count > 0) distinct++
        val palette = IntArray(MAX_COLORS)
        if (distinct == 0) {
            palette[0] = 0xFFFFFF
            return palette
        }

        val keys = IntArray(distinct)
        var k = 0
        for (idx in hist.indices) {
            if (hist[idx] > 0) keys[k++] = idx
        }

        if (distinct <= MAX_COLORS) {
            for (i in 0 until distinct) palette[i] = keyToRgb8(keys[i])
            return palette
        }

        val boxes = ArrayList<ColorBox>(MAX_COLORS)
        boxes += ColorBox(keys, 0, distinct, hist)
        while (boxes.size < MAX_COLORS) {
            var bestIdx = -1
            var bestScore = -1L
            for (i in boxes.indices) {
                val b = boxes[i]
                if (b.count > 1) {
                    val score = b.range * b.weight
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = i
                    }
                }
            }
            if (bestIdx < 0) break
            val box = boxes.removeAt(bestIdx)
            val split = box.split()
            boxes += split.first
            boxes += split.second
        }
        for (i in boxes.indices) {
            palette[i] = boxes[i].averageRgb()
        }
        return palette
    }

    private fun tightVisibleBounds(argb: IntArray, width: Int, height: Int): FrameRect {
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if ((argb[row + x] ushr 24) >= ALPHA_CUTOFF) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return FrameRect(0, 0, 1, 1)
        return FrameRect(minX, minY, maxX - minX + 1, maxY - minY + 1)
    }

    private fun quantizeRectWithLut(
        argb: IntArray,
        stride: Int,
        rect: FrameRect,
        lut: IntArray,
        pr: IntArray,
        pg: IntArray,
        pb: IntArray,
        out: ByteArray,
    ) {
        var dst = 0
        for (y in rect.y until rect.y + rect.height) {
            val row = y * stride
            val bRow = (y and 1) shl 1
            for (x in rect.x until rect.x + rect.width) {
                val c = argb[row + x]
                val a = c ushr 24
                if (a < ALPHA_CUTOFF) {
                    out[dst++] = TRANSPARENT_INDEX.toByte()
                    continue
                }
                val m = mattePixel(c, a)
                val d = BAYER_2X2[bRow or (x and 1)]
                val r = (((m ushr 16) and 0xFF) + d).coerceIn(0, 255)
                val g = (((m ushr 8) and 0xFF) + d).coerceIn(0, 255)
                val b = ((m and 0xFF) + d).coerceIn(0, 255)
                val r5 = r ushr 3
                val g5 = g ushr 3
                val b5 = b ushr 3
                val key = (r5 shl 10) or (g5 shl 5) or b5
                var idx = lut[key]
                if (idx < 0) {
                    val rr = (r5 shl 3) or (r5 ushr 2)
                    val gg = (g5 shl 3) or (g5 ushr 2)
                    val bb = (b5 shl 3) or (b5 ushr 2)
                    var best = 0
                    var bestDist = Int.MAX_VALUE
                    for (p in 0 until MAX_COLORS) {
                        val dr = rr - pr[p]
                        val dg = gg - pg[p]
                        val db = bb - pb[p]
                        val dist = dr * dr * 2 + dg * dg * 4 + db * db
                        if (dist < bestDist) {
                            bestDist = dist
                            best = p
                        }
                    }
                    lut[key] = best
                    idx = best
                }
                out[dst++] = idx.toByte()
            }
        }
    }

    // Softly premultiplies semi-transparent pixels over a neutral dark matte so 1-bit GIF
    // transparency never leaves bright neon glow crusts around soft edges.
    private fun mattePixel(c: Int, a: Int): Int {
        if (a >= 250) return c
        val inv = 255 - a
        val r = (((c ushr 16) and 0xFF) * a + 24 * inv) / 255
        val g = (((c ushr 8) and 0xFF) * a + 26 * inv) / 255
        val b = ((c and 0xFF) * a + 38 * inv) / 255
        return (r shl 16) or (g shl 8) or b
    }

    private fun keyToRgb8(key: Int): Int {
        val r5 = (key ushr 10) and 31
        val g5 = (key ushr 5) and 31
        val b5 = key and 31
        val r = (r5 shl 3) or (r5 ushr 2)
        val g = (g5 shl 3) or (g5 ushr 2)
        val b = (b5 shl 3) or (b5 ushr 2)
        return (r shl 16) or (g shl 8) or b
    }

    private class ColorBox(
        private val keys: IntArray,
        private val start: Int,
        private val end: Int,
        private val hist: IntArray,
    ) {
        val count: Int get() = end - start
        val weight: Long
        val range: Int
        private val splitChannel: Int

        init {
            var rMin = 31; var rMax = 0
            var gMin = 31; var gMax = 0
            var bMin = 31; var bMax = 0
            var total = 0L
            for (i in start until end) {
                val k = keys[i]
                val r = (k ushr 10) and 31
                val g = (k ushr 5) and 31
                val b = k and 31
                if (r < rMin) rMin = r
                if (r > rMax) rMax = r
                if (g < gMin) gMin = g
                if (g > gMax) gMax = g
                if (b < bMin) bMin = b
                if (b > bMax) bMax = b
                total += hist[k]
            }
            weight = total
            val rSpan = (rMax - rMin) * 2
            val gSpan = (gMax - gMin) * 3
            val bSpan = bMax - bMin
            splitChannel = when {
                gSpan >= rSpan && gSpan >= bSpan -> 1
                rSpan >= bSpan -> 0
                else -> 2
            }
            range = maxOf(rSpan, gSpan, bSpan)
        }

        fun split(): Pair<ColorBox, ColorBox> {
            val shift = when (splitChannel) {
                0 -> 10
                1 -> 5
                else -> 0
            }
            val slice = keys.copyOfRange(start, end)
            val boxed = slice.sortedBy { (it ushr shift) and 31 }
            for (i in boxed.indices) keys[start + i] = boxed[i]

            val half = weight / 2L
            var acc = 0L
            var mid = start + 1
            for (i in start until end - 1) {
                acc += hist[keys[i]]
                mid = i + 1
                if (acc >= half) break
            }
            return ColorBox(keys, start, mid, hist) to ColorBox(keys, mid, end, hist)
        }

        fun averageRgb(): Int {
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var wSum = 0L
            for (i in start until end) {
                val k = keys[i]
                val w = hist[k].toLong()
                val rgb = keyToRgb8(k)
                rSum += ((rgb ushr 16) and 0xFF) * w
                gSum += ((rgb ushr 8) and 0xFF) * w
                bSum += (rgb and 0xFF) * w
                wSum += w
            }
            if (wSum == 0L) return 0
            val r = (rSum / wSum).toInt().coerceIn(0, 255)
            val g = (gSum / wSum).toInt().coerceIn(0, 255)
            val b = (bSum / wSum).toInt().coerceIn(0, 255)
            return (r shl 16) or (g shl 8) or b
        }
    }

    private fun writeLzwImageData(out: ByteArrayOutputStream, indices: ByteArray, minCodeSize: Int) {
        out.write(minCodeSize)
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1

        val tableSize = 5003
        val keys = IntArray(tableSize) { -1 }
        val vals = IntArray(tableSize)

        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        val maxCode = 4096

        val subBlock = ByteArray(255)
        var subLen = 0
        var bitBuf = 0
        var bitCount = 0

        fun flushSubBlock() {
            if (subLen > 0) {
                out.write(subLen)
                out.write(subBlock, 0, subLen)
                subLen = 0
            }
        }

        fun emit(code: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                subBlock[subLen++] = (bitBuf and 0xFF).toByte()
                if (subLen == 255) flushSubBlock()
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        fun resetTable() {
            keys.fill(-1)
            nextCode = eoiCode + 1
            codeSize = minCodeSize + 1
        }

        emit(clearCode)
        var prefix = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val k = indices[i].toInt() and 0xFF
            val key = (prefix shl 8) or k
            var slot = ((key * 2654435761L).toInt() and 0x7FFFFFFF) % tableSize
            var found = -1
            while (keys[slot] != -1) {
                if (keys[slot] == key) {
                    found = vals[slot]
                    break
                }
                slot++
                if (slot == tableSize) slot = 0
            }
            if (found != -1) {
                prefix = found
            } else {
                emit(prefix)
                if (nextCode < maxCode) {
                    keys[slot] = key
                    vals[slot] = nextCode++
                    if (nextCode > (1 shl codeSize) && codeSize < 12) {
                        codeSize++
                    }
                } else {
                    emit(clearCode)
                    resetTable()
                }
                prefix = k
            }
        }
        emit(prefix)
        emit(eoiCode)
        if (bitCount > 0) {
            subBlock[subLen++] = (bitBuf and 0xFF).toByte()
        }
        flushSubBlock()
        out.write(0)
    }

    private fun ByteArrayOutputStream.writeAscii(s: String) {
        for (ch in s) write(ch.code)
    }

    private fun ByteArrayOutputStream.writeLe16(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }
}
