package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin GIF89a animated encoder for chat apps (such as Signal and Messenger) that animate
 * `image/gif` via `commitContent` but flatten animated `image/webp` attachments.
 *
 * Uses per-frame 255-color Local Color Tables (median-cut in RGB565), ordered 4x4 Bayer alpha
 * dithering with unmatted edge colors so glows and soft shadows survive on both light and dark
 * chat themes, ordered 4x4 Bayer color dithering through an RGB565 lookup table, and exact
 * inter-frame transparency delta encoding (`disposal=1`) whenever no opaque pixel clears back to
 * transparent.
 */
object AnimatedGif {
    private const val TRANSPARENT_INDEX = 255
    private const val MAX_COLORS = 255
    private const val GIF_MAX_DIM = 448
    private const val ALPHA_MIN = 18
    private const val ALPHA_SOLID = 240
    private const val RGB565_SIZE = 32 * 64 * 32

    private val BAYER_4X4 = intArrayOf(
        0, 8, 2, 10,
        12, 4, 14, 6,
        3, 11, 1, 9,
        15, 7, 13, 5,
    )

    private val COLOR_DITHER_RB = IntArray(16) { i -> ((BAYER_4X4[i] - 7.5f) * 0.9f).roundToInt() }
    private val COLOR_DITHER_G = IntArray(16) { i -> ((BAYER_4X4[i] - 7.5f) * 0.5f).roundToInt() }

    /**
     * Encodes ARGB [frames] (each of size `[width] x [height]`) into a looping GIF89a byte array
     * with per-frame 255-color Local Color Tables, alpha-dithered transparency, and
     * [frameDurationMs] delay.
     */
    fun encodeArgbFrames(
        frames: List<IntArray>,
        width: Int,
        height: Int,
        frameDurationMs: Int,
    ): ByteArray {
        require(frames.isNotEmpty() && width > 0 && height > 0)

        val out = ByteArrayOutputStream(frames.size * width * height / 5 + 4096)

        // GIF89a header + Logical Screen Descriptor (minimal 2-entry Global Color Table; each
        // frame carries its own 256-entry Local Color Table).
        out.writeAscii("GIF89a")
        out.writeLe16(width)
        out.writeLe16(height)
        out.write(0xF0)
        out.write(0)
        out.write(0)
        out.write(ByteArray(6))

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
        val n = width * height

        val visibility = frames.map { argb ->
            BooleanArray(n).also { vis ->
                for (y in 0 until height) {
                    val row = y * width
                    val bRow = (y and 3) shl 2
                    for (x in 0 until width) {
                        vis[row + x] = isPixelVisible(argb[row + x] ushr 24, bRow or (x and 3))
                    }
                }
            }
        }

        // Frame i can keep its pixels on canvas (disposal=1) only if frame i+1 never turns any
        // currently-visible canvas pixel back to transparent.
        val keepForNext = BooleanArray(frames.size)
        for (i in 0 until frames.size - 1) {
            val curVis = visibility[i]
            val nextVis = visibility[i + 1]
            var clearsAny = false
            for (p in 0 until n) {
                if (curVis[p] && !nextVis[p]) {
                    clearsAny = true
                    break
                }
            }
            keepForNext[i] = !clearsAny
        }

        val hist = IntArray(RGB565_SIZE)
        val lut = IntArray(RGB565_SIZE)
        val lutStamp = IntArray(RGB565_SIZE)
        var stamp = 0
        val paletteBytes = ByteArray(256 * 3)
        val pr = IntArray(MAX_COLORS)
        val pg = IntArray(MAX_COLORS)
        val pb = IntArray(MAX_COLORS)
        val canvasRgb = IntArray(n)
        val canvasValid = BooleanArray(n)
        val frameIndices = ByteArray(n)

        for (i in frames.indices) {
            val argb = frames[i]
            val vis = visibility[i]
            val preservePrev = i > 0 && keepForNext[i - 1]
            if (!preservePrev) {
                canvasValid.fill(false)
            }

            val paletteRgb = buildFramePalette(argb, vis, hist)
            for (cIdx in 0 until MAX_COLORS) {
                val c = paletteRgb[cIdx]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                pr[cIdx] = r
                pg[cIdx] = g
                pb[cIdx] = b
                paletteBytes[cIdx * 3] = r.toByte()
                paletteBytes[cIdx * 3 + 1] = g.toByte()
                paletteBytes[cIdx * 3 + 2] = b.toByte()
            }

            stamp++
            var minX = width
            var minY = height
            var maxX = -1
            var maxY = -1

            for (y in 0 until height) {
                val row = y * width
                val bRow = (y and 3) shl 2
                for (x in 0 until width) {
                    val p = row + x
                    if (!vis[p]) {
                        frameIndices[p] = TRANSPARENT_INDEX.toByte()
                        continue
                    }
                    val c = argb[p]
                    val bIdx = bRow or (x and 3)
                    val dRb = COLOR_DITHER_RB[bIdx]
                    val dG = COLOR_DITHER_G[bIdx]
                    val r = (((c ushr 16) and 0xFF) + dRb).coerceIn(0, 255)
                    val g = (((c ushr 8) and 0xFF) + dG).coerceIn(0, 255)
                    val b = ((c and 0xFF) + dRb).coerceIn(0, 255)
                    val r5 = r ushr 3
                    val g6 = g ushr 2
                    val b5 = b ushr 3
                    val key = (r5 shl 11) or (g6 shl 5) or b5
                    val idx = if (lutStamp[key] == stamp) {
                        lut[key]
                    } else {
                        val rr = (r5 shl 3) or (r5 ushr 2)
                        val gg = (g6 shl 2) or (g6 ushr 4)
                        val bb = (b5 shl 3) or (b5 ushr 2)
                        var best = 0
                        var bestDist = Int.MAX_VALUE
                        for (k in 0 until MAX_COLORS) {
                            val dr = rr - pr[k]
                            val dg = gg - pg[k]
                            val db = bb - pb[k]
                            val dist = dr * dr * 2 + dg * dg * 4 + db * db
                            if (dist < bestDist) {
                                bestDist = dist
                                best = k
                            }
                        }
                        lut[key] = best
                        lutStamp[key] = stamp
                        best
                    }
                    val chosenRgb = paletteRgb[idx]
                    if (preservePrev && canvasValid[p] && rgbClose(canvasRgb[p], chosenRgb)) {
                        frameIndices[p] = TRANSPARENT_INDEX.toByte()
                    } else {
                        frameIndices[p] = idx.toByte()
                        canvasRgb[p] = chosenRgb
                        canvasValid[p] = true
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }

            val rect = if (maxX < 0) {
                FrameRect(0, 0, 1, 1)
            } else {
                FrameRect(minX, minY, maxX - minX + 1, maxY - minY + 1)
            }

            val rectIndices = ByteArray(rect.width * rect.height)
            for (row in 0 until rect.height) {
                frameIndices.copyInto(
                    rectIndices,
                    destinationOffset = row * rect.width,
                    startIndex = (rect.y + row) * width + rect.x,
                    endIndex = (rect.y + row) * width + rect.x + rect.width,
                )
            }

            // Graphic Control Extension: disposal=1 (leave) if next frame preserves canvas or this
            // frame is a 1x1 transparent no-op, else disposal=2 (restore to background); transparent flag=1.
            val gceFlags = if (keepForNext[i] || maxX < 0) 0x05 else 0x09
            out.write(0x21)
            out.write(0xF9)
            out.write(4)
            out.write(gceFlags)
            out.writeLe16(delayCs)
            out.write(TRANSPARENT_INDEX)
            out.write(0)

            // Image Descriptor with 256-entry Local Color Table (packed = 0x87)
            out.write(0x2C)
            out.writeLe16(rect.x)
            out.writeLe16(rect.y)
            out.writeLe16(rect.width)
            out.writeLe16(rect.height)
            out.write(0x87)
            out.write(paletteBytes)

            writeLzwImageData(out, rectIndices, minCodeSize = 8)
        }

        out.write(0x3B)
        return out.toByteArray()
    }

    /** Encodes Android [Bitmap] frames, scaling down to [maxDim] when larger. */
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

    private fun isPixelVisible(alpha: Int, bayerIdx: Int): Boolean {
        if (alpha >= ALPHA_SOLID) return true
        if (alpha < ALPHA_MIN) return false
        return alpha >= ALPHA_MIN + BAYER_4X4[bayerIdx] * 14
    }

    private fun rgbClose(a: Int, b: Int): Boolean {
        val dr = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
        val dg = abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return dr <= 3 && dg <= 3 && db <= 3
    }

    private fun buildFramePalette(argb: IntArray, vis: BooleanArray, hist: IntArray): IntArray {
        hist.fill(0)
        var distinct = 0
        for (i in argb.indices) {
            if (!vis[i]) continue
            val c = argb[i]
            val key = (((c ushr 19) and 31) shl 11) or
                (((c ushr 10) and 63) shl 5) or
                ((c ushr 3) and 31)
            if (hist[key] == 0) distinct++
            hist[key]++
        }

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
            for (i in 0 until distinct) palette[i] = key565ToRgb8(keys[i])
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

    private fun key565ToRgb8(key: Int): Int {
        val r5 = (key ushr 11) and 31
        val g6 = (key ushr 5) and 63
        val b5 = key and 31
        val r = (r5 shl 3) or (r5 ushr 2)
        val g = (g6 shl 2) or (g6 ushr 4)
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
            var gMin = 63; var gMax = 0
            var bMin = 31; var bMax = 0
            var total = 0L
            for (i in start until end) {
                val k = keys[i]
                val r = (k ushr 11) and 31
                val g = (k ushr 5) and 63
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
            val rSpan = (rMax - rMin) * 4
            val gSpan = (gMax - gMin) * 3
            val bSpan = (bMax - bMin) * 2
            splitChannel = when {
                gSpan >= rSpan && gSpan >= bSpan -> 1
                rSpan >= bSpan -> 0
                else -> 2
            }
            range = maxOf(rSpan, gSpan, bSpan)
        }

        fun split(): Pair<ColorBox, ColorBox> {
            val shift: Int
            val mask: Int
            when (splitChannel) {
                0 -> { shift = 11; mask = 31 }
                1 -> { shift = 5; mask = 63 }
                else -> { shift = 0; mask = 31 }
            }
            val slice = keys.copyOfRange(start, end)
            val boxed = slice.sortedBy { (it ushr shift) and mask }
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
                val rgb = key565ToRgb8(k)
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
