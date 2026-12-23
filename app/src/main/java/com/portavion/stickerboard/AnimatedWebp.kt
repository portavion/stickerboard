package com.portavion.stickerboard

import android.graphics.Bitmap
import android.os.Build
import java.io.ByteArrayOutputStream

internal const val MAX_ANIMATED_WEBP_BYTES = 500_000

/** A single encoded WebP frame positioned on an animated WebP canvas. */
data class AnimatedWebpFrame(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val durationMs: Int,
    val webpBytes: ByteArray,
)

/** Even-aligned opaque bounding box inside a frame of size `[width] x [height]`. */
data class FrameRect(val x: Int, val y: Int, val width: Int, val height: Int)

/**
 * Finds the tight bounding box of non-transparent pixels in [argb] (`width x height`), snapped
 * to even `[x, y]` origins as required by RFC 9649 `ANMF` frame offsets.
 */
fun tightEvenBounds(argb: IntArray, width: Int, height: Int): FrameRect {
    var minX = width
    var minY = height
    var maxX = -1
    var maxY = -1
    for (y in 0 until height) {
        val row = y * width
        for (x in 0 until width) {
            if ((argb[row + x] ushr 24) != 0) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
    }
    if (maxX < 0) return FrameRect(0, 0, minOf(2, width), minOf(2, height))
    val evenX = minX and 1.inv()
    val evenY = minY and 1.inv()
    return FrameRect(
        x = evenX,
        y = evenY,
        width = (maxX - evenX + 1).coerceAtLeast(1),
        height = (maxY - evenY + 1).coerceAtLeast(1),
    )
}

/**
 * Extracts the raw image-data chunks (`ALPH`, `VP8 `, `VP8L`) from a single-frame RIFF WebP file
 * so they can be embedded directly inside an `ANMF` animation frame chunk.
 */
fun extractWebpFramePayload(webp: ByteArray): ByteArray? {
    if (webp.size < 20) return null
    if (!matchesAscii(webp, 0, "RIFF") || !matchesAscii(webp, 8, "WEBP")) return null
    val out = ByteArrayOutputStream(webp.size)
    var pos = 12
    var hasImageChunk = false
    while (pos + 8 <= webp.size) {
        val chunkSize = readLe32(webp, pos + 4)
        if (chunkSize < 0) return null
        val payloadEnd = pos + 8 + chunkSize
        if (payloadEnd > webp.size) return null
        val paddedEnd = (payloadEnd + (chunkSize and 1)).coerceAtMost(webp.size)
        val isAlph = matchesAscii(webp, pos, "ALPH")
        val isVp8 = matchesAscii(webp, pos, "VP8 ")
        val isVp8l = matchesAscii(webp, pos, "VP8L")
        if (isAlph || isVp8 || isVp8l) {
            out.write(webp, pos, paddedEnd - pos)
            if (payloadEnd == paddedEnd && (chunkSize and 1) != 0) out.write(0)
            if (isVp8 || isVp8l) hasImageChunk = true
        }
        pos = paddedEnd
    }
    return if (hasImageChunk) out.toByteArray() else null
}

/**
 * Muxes single-frame WebP payloads into an RFC 9649 animated WebP container (`VP8X` + `ANIM` +
 * `ANMF` chunks) with transparent disposal (`D=1, B=1`) and infinite looping.
 */
fun muxAnimatedWebp(
    canvasWidth: Int,
    canvasHeight: Int,
    frames: List<AnimatedWebpFrame>,
): ByteArray? {
    if (canvasWidth !in 1..0x1000000 || canvasHeight !in 1..0x1000000 || frames.isEmpty()) return null

    val body = ByteArrayOutputStream(frames.sumOf { it.webpBytes.size + 32 } + 64)
    body.writeAscii("WEBP")

    // VP8X: alpha (0x10) + animation (0x02)
    body.writeAscii("VP8X")
    body.writeLe32(10)
    body.write(0x12)
    body.write(0)
    body.write(0)
    body.write(0)
    body.writeLe24(canvasWidth - 1)
    body.writeLe24(canvasHeight - 1)

    // ANIM: transparent background (0x00000000), infinite loops (0)
    body.writeAscii("ANIM")
    body.writeLe32(6)
    body.writeLe32(0)
    body.writeLe16(0)

    for (frame in frames) {
        require(frame.x >= 0 && (frame.x and 1) == 0) { "ANMF x must be even: ${frame.x}" }
        require(frame.y >= 0 && (frame.y and 1) == 0) { "ANMF y must be even: ${frame.y}" }
        require(frame.width > 0 && frame.height > 0)
        val payload = extractWebpFramePayload(frame.webpBytes) ?: return null
        val anmfSize = 16 + payload.size
        body.writeAscii("ANMF")
        body.writeLe32(anmfSize)
        body.writeLe24(frame.x ushr 1)
        body.writeLe24(frame.y ushr 1)
        body.writeLe24(frame.width - 1)
        body.writeLe24(frame.height - 1)
        body.writeLe24(frame.durationMs.coerceIn(1, 0xFFFFFF))
        body.write(0x03)
        body.write(payload)
        if ((anmfSize and 1) != 0) body.write(0)
    }

    val bodyBytes = body.toByteArray()
    val riff = ByteArrayOutputStream(bodyBytes.size + 8)
    riff.writeAscii("RIFF")
    riff.writeLe32(bodyBytes.size)
    riff.write(bodyBytes)
    return riff.toByteArray()
}

/** A demuxed frame from an animated WebP file ready for decoding with [android.graphics.BitmapFactory]. */
data class DemuxedWebpFrame(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val durationMs: Int,
    val singleFrameWebp: ByteArray,
)

/** Parsed canvas dimensions and frames of an animated WebP container. */
data class DemuxedAnimatedWebp(
    val canvasWidth: Int,
    val canvasHeight: Int,
    val frames: List<DemuxedWebpFrame>,
)

/**
 * Splits an RFC 9649 animated WebP container into individual decodable single-frame WebP payloads.
 * Returns null if [webp] is not a valid animated WebP.
 */
fun demuxAnimatedWebp(webp: ByteArray): DemuxedAnimatedWebp? {
    if (!isAnimatedWebp(webp) || webp.size < 30) return null
    val canvasW = readLe24(webp, 24) + 1
    val canvasH = readLe24(webp, 27) + 1
    val frames = mutableListOf<DemuxedWebpFrame>()
    var pos = 12
    while (pos + 8 <= webp.size) {
        val chunkSize = readLe32(webp, pos + 4)
        if (chunkSize < 0) return null
        val payloadStart = pos + 8
        val payloadEnd = payloadStart + chunkSize
        if (payloadEnd > webp.size) return null
        val paddedEnd = (payloadEnd + (chunkSize and 1)).coerceAtMost(webp.size)
        if (matchesAscii(webp, pos, "ANMF") && chunkSize > 16) {
            val fx = readLe24(webp, payloadStart) shl 1
            val fy = readLe24(webp, payloadStart + 3) shl 1
            val fw = readLe24(webp, payloadStart + 6) + 1
            val fh = readLe24(webp, payloadStart + 9) + 1
            val dur = readLe24(webp, payloadStart + 12)
            val subData = webp.copyOfRange(payloadStart + 16, payloadEnd)
            val wrapped = wrapSingleFrameWebp(subData, fw, fh)
            frames += DemuxedWebpFrame(fx, fy, fw, fh, dur.coerceAtLeast(20), wrapped)
        }
        pos = paddedEnd
    }
    return if (frames.isEmpty()) null else DemuxedAnimatedWebp(canvasW, canvasH, frames)
}

private fun wrapSingleFrameWebp(chunks: ByteArray, width: Int, height: Int): ByteArray {
    val hasAlph = chunks.size >= 4 && matchesAscii(chunks, 0, "ALPH")
    val body = ByteArrayOutputStream(chunks.size + 32)
    body.writeAscii("WEBP")
    if (hasAlph) {
        body.writeAscii("VP8X")
        body.writeLe32(10)
        body.write(0x10)
        body.write(0)
        body.write(0)
        body.write(0)
        body.writeLe24(width - 1)
        body.writeLe24(height - 1)
    }
    body.write(chunks)
    if ((chunks.size and 1) != 0) body.write(0)
    val bodyBytes = body.toByteArray()
    val riff = ByteArrayOutputStream(bodyBytes.size + 8)
    riff.writeAscii("RIFF")
    riff.writeLe32(bodyBytes.size)
    riff.write(bodyBytes)
    return riff.toByteArray()
}

/**
 * Encodes [frames] (all sized `[canvasWidth] x [canvasHeight]`) into an animated WebP that stays
 * within [maxBytes], pruning invisible faint alpha noise, tightening frame crops, and stepping
 * WebP lossy quality down as needed.
 */
fun encodeAnimatedWebpWithin(
    frames: List<Bitmap>,
    canvasWidth: Int,
    canvasHeight: Int,
    frameDurationMs: Int,
    maxBytes: Int = MAX_ANIMATED_WEBP_BYTES,
): ByteArray? {
    if (frames.isEmpty()) return null
    val pixels = IntArray(canvasWidth * canvasHeight)
    val cropped = frames.map { bmp ->
        bmp.getPixels(pixels, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        var clearedAny = false
        for (i in pixels.indices) {
            val a = pixels[i] ushr 24
            if (a in 1..ALPHA_CUTOFF) {
                pixels[i] = 0
                clearedAny = true
            }
        }
        val rect = tightEvenBounds(pixels, canvasWidth, canvasHeight)
        val sub = if (!clearedAny && rect.x == 0 && rect.y == 0 && rect.width == canvasWidth && rect.height == canvasHeight) {
            bmp
        } else {
            val subPx = IntArray(rect.width * rect.height)
            for (row in 0 until rect.height) {
                pixels.copyInto(
                    subPx,
                    destinationOffset = row * rect.width,
                    startIndex = (rect.y + row) * canvasWidth + rect.x,
                    endIndex = (rect.y + row) * canvasWidth + rect.x + rect.width,
                )
            }
            Bitmap.createBitmap(subPx, rect.width, rect.height, Bitmap.Config.ARGB_8888)
        }
        rect to sub
    }
    return try {
        var last: ByteArray? = null
        val scratch = ByteArrayOutputStream()
        for (quality in ANIM_QUALITIES) {
            val encoded = ArrayList<AnimatedWebpFrame>(cropped.size)
            var ok = true
            for ((rect, bmp) in cropped) {
                scratch.reset()
                if (!compressLossyWebp(bmp, quality, scratch)) {
                    ok = false
                    break
                }
                encoded += AnimatedWebpFrame(
                    x = rect.x,
                    y = rect.y,
                    width = rect.width,
                    height = rect.height,
                    durationMs = frameDurationMs,
                    webpBytes = scratch.toByteArray(),
                )
            }
            if (!ok) continue
            val muxed = muxAnimatedWebp(canvasWidth, canvasHeight, encoded) ?: continue
            last = muxed
            if (muxed.size <= maxBytes) return muxed
        }
        last
    } finally {
        for ((index, pair) in cropped.withIndex()) {
            if (pair.second !== frames[index]) pair.second.recycle()
        }
    }
}

private fun compressLossyWebp(bitmap: Bitmap, quality: Int, out: ByteArrayOutputStream): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, out)
    } else {
        @Suppress("DEPRECATION")
        bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)
    }

private const val ALPHA_CUTOFF = 5
private val ANIM_QUALITIES = intArrayOf(72, 54, 38, 25, 16)

private fun readLe24(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16)

private fun matchesAscii(bytes: ByteArray, offset: Int, tag: String): Boolean {
    if (offset + tag.length > bytes.size) return false
    for (i in tag.indices) {
        if (bytes[offset + i] != tag[i].code.toByte()) return false
    }
    return true
}

private fun readLe32(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun ByteArrayOutputStream.writeAscii(s: String) {
    for (ch in s) write(ch.code)
}

private fun ByteArrayOutputStream.writeLe16(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
}

private fun ByteArrayOutputStream.writeLe24(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
    write((v ushr 16) and 0xFF)
}

private fun ByteArrayOutputStream.writeLe32(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 24) and 0xFF)
}
