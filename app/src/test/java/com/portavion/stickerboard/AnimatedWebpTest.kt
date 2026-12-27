package com.portavion.stickerboard

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimatedWebpTest {
    @Test
    fun tightEvenBoundsSnapsOddOriginsDownToEven() {
        val w = 16
        val h = 16
        val pixels = IntArray(w * h)
        pixels[5 * w + 7] = 0xFFFF0000.toInt()
        pixels[11 * w + 12] = 0x8000FF00.toInt()
        val rect = tightEvenBounds(pixels, w, h)
        assertEquals(FrameRect(x = 6, y = 4, width = 7, height = 8), rect)
    }

    @Test
    fun tightEvenBoundsHandlesFullyTransparentFrame() {
        val rect = tightEvenBounds(IntArray(64), 8, 8)
        assertEquals(FrameRect(0, 0, 2, 2), rect)
    }

    @Test
    fun extractWebpFramePayloadStripsVp8xAndMetadataAndPadsOddChunks() {
        val singleFrame = riffWebp(
            chunk("VP8X", ByteArray(10)),
            chunk("EXIF", byteArrayOf(1, 2, 3, 4)),
            chunk("ALPH", byteArrayOf(9, 8, 7)),
            chunk("VP8 ", byteArrayOf(1, 2, 3, 4, 5)),
        )
        val payload = extractWebpFramePayload(singleFrame)
        assertNotNull(payload)
        payload!!
        assertEquals("ALPH", String(payload, 0, 4))
        assertEquals(3, le32(payload, 4))
        assertEquals("VP8 ", String(payload, 12, 4))
        assertEquals(5, le32(payload, 16))
        assertEquals(12 + 8 + 6, payload.size)
        val missingPad = singleFrame.copyOf(singleFrame.size - 1)
        assertArrayEquals(payload, extractWebpFramePayload(missingPad))
    }

    @Test
    fun extractWebpFramePayloadRejectsNonWebpOrMissingImageChunk() {
        assertNull(extractWebpFramePayload(byteArrayOf(1, 2, 3)))
        assertNull(extractWebpFramePayload(riffWebp(chunk("VP8X", ByteArray(10)))))
    }

    @Test
    fun muxAnimatedWebpWritesValidRfc9649ContainerDetectedAsAnimated() {
        val f1 = riffWebp(chunk("VP8L", byteArrayOf(0x2F, 1, 2, 3, 4)))
        val f2 = riffWebp(chunk("ALPH", byteArrayOf(0, 1)), chunk("VP8 ", byteArrayOf(5, 6, 7, 8)))
        val muxed = muxAnimatedWebp(
            canvasWidth = 512,
            canvasHeight = 512,
            frames = listOf(
                AnimatedWebpFrame(x = 12, y = 20, width = 300, height = 340, durationMs = 120, webpBytes = f1),
                AnimatedWebpFrame(x = 0, y = 4, width = 512, height = 500, durationMs = 120, webpBytes = f2),
            ),
        )
        assertNotNull(muxed)
        muxed!!
        assertTrue("Header must sniff as animated WebP", isAnimatedWebp(muxed))
        assertEquals("RIFF", String(muxed, 0, 4))
        assertEquals(muxed.size - 8, le32(muxed, 4))
        assertEquals("WEBP", String(muxed, 8, 4))

        // VP8X at offset 12: flags = 0x12, canvas = 511 x 511
        assertEquals("VP8X", String(muxed, 12, 4))
        assertEquals(10, le32(muxed, 16))
        assertEquals(0x12, muxed[20].toInt() and 0xFF)
        assertEquals(511, le24(muxed, 24))
        assertEquals(511, le24(muxed, 27))

        // ANIM at offset 30: bg = 0, loops = 0
        assertEquals("ANIM", String(muxed, 30, 4))
        assertEquals(6, le32(muxed, 34))
        assertEquals(0, le32(muxed, 38))
        assertEquals(0, (muxed[42].toInt() and 0xFF) or ((muxed[43].toInt() and 0xFF) shl 8))

        // First ANMF at offset 44
        assertEquals("ANMF", String(muxed, 44, 4))
        val anmf1Size = le32(muxed, 48)
        assertEquals(6, le24(muxed, 52)) // x/2 = 12/2
        assertEquals(10, le24(muxed, 55)) // y/2 = 20/2
        assertEquals(299, le24(muxed, 58)) // width - 1
        assertEquals(339, le24(muxed, 61)) // height - 1
        assertEquals(120, le24(muxed, 64)) // durationMs
        assertEquals(0x03, muxed[67].toInt() and 0xFF) // D=1, B=1

        // Second ANMF follows immediately (with even padding if needed)
        val anmf2Off = 44 + 8 + anmf1Size + (anmf1Size and 1)
        assertEquals("ANMF", String(muxed, anmf2Off, 4))
        assertEquals(0, le24(muxed, anmf2Off + 8))
        assertEquals(2, le24(muxed, anmf2Off + 11)) // y/2 = 4/2
        assertEquals(511, le24(muxed, anmf2Off + 14))
        assertEquals(499, le24(muxed, anmf2Off + 17))
        assertNull(demuxAnimatedWebp(muxed.copyOf(anmf2Off)))

        val demuxed = demuxAnimatedWebp(muxed)
        assertNotNull(demuxed)
        demuxed!!
        assertEquals(512, demuxed.canvasWidth)
        assertEquals(512, demuxed.canvasHeight)
        assertEquals(2, demuxed.frames.size)
        assertEquals(12, demuxed.frames[0].x)
        assertEquals(20, demuxed.frames[0].y)
        assertEquals(300, demuxed.frames[0].width)
        assertEquals(340, demuxed.frames[0].height)
        assertEquals("RIFF", String(demuxed.frames[0].singleFrameWebp, 0, 4))
        assertEquals("VP8X", String(demuxed.frames[1].singleFrameWebp, 12, 4))

        muxed[38] = 0x7F
        muxed[67] = 0
        muxed[anmf2Off + 20] = 90
        val imported = demuxAnimatedWebp(muxed)!!
        assertEquals(0x7F, imported.backgroundArgb)
        assertEquals(listOf(120, 90), imported.frames.map { it.durationMs })
        assertEquals(listOf(true, false), imported.frames.map { it.blend })
        assertEquals(listOf(false, true), imported.frames.map { it.disposeToBackground })
    }

    @Test
    fun animatedGifEncodesPerFrameLctDeltaDisposalAndAlphaDitheredGlow() {
        val w = 32
        val h = 32
        val frame1 = IntArray(w * h)
        val frame2 = IntArray(w * h)
        val frame3 = IntArray(w * h)
        for (y in 4 until 28) {
            for (x in 4 until 28) {
                frame1[y * w + x] = 0xFFFF2020.toInt()
                frame2[y * w + x] = 0xFF2040FF.toInt()
            }
        }
        // Frame 3 shrinks the opaque box (forcing disposal=2 on frame 2) and adds a soft alpha=70 glow.
        for (y in 8 until 24) {
            for (x in 8 until 24) {
                frame3[y * w + x] = 0xFF20FF40.toInt()
            }
        }
        for (y in 2 until 8) {
            for (x in 8 until 24) {
                frame3[y * w + x] = 0x46FFAA00
            }
        }

        val gif = AnimatedGif.encodeArgbFrames(listOf(frame1, frame2, frame3), w, h, frameDurationMs = 50)
        assertEquals("GIF89a", String(gif, 0, 6))
        assertEquals(w, (gif[6].toInt() and 0xFF) or ((gif[7].toInt() and 0xFF) shl 8))
        assertEquals(h, (gif[8].toInt() and 0xFF) or ((gif[9].toInt() and 0xFF) shl 8))
        assertEquals(0xF0, gif[10].toInt() and 0xFF)
        assertEquals(0x3B, gif.last().toInt() and 0xFF)

        val decoded = decodeFrames(gif)
        assertEquals(listOf(0x05, 0x09, 0x09), decoded.map { it.flags })
        assertEquals(FrameRect(4, 4, 24, 24), decoded[0].rect)
        assertEquals(FrameRect(4, 4, 24, 24), decoded[1].rect)
        val last = decoded[2]
        assertTrue("Expected glow above y=8, got ${last.rect}", last.rect.y < 8)
        val glowPixels = last.indices.count { (it.toInt() and 0xFF) != 255 } - 16 * 16
        assertTrue("Expected partial glow, got $glowPixels pixels", glowPixels in 1 until 16 * 6)
    }

    @Test
    fun disposalClearsInheritedPixelsEvenWhenOnlyOneOrNoPixelsChange() {
        val red = IntArray(16) { 0xFFFF0000.toInt() }
        val partial = red.copyOf().apply { this[5] = 0xFF00FF00.toInt() }
        for (middle in listOf(red, partial)) {
            val gif = AnimatedGif.encodeArgbFrames(listOf(red, middle, IntArray(16)), 4, 4, 50)
            val frames = decodeFrames(gif)
            assertEquals(0x05, frames[0].flags)
            assertEquals(0x09, frames[1].flags)
            assertEquals(FrameRect(0, 0, 4, 4), frames[1].rect)
            assertTrue(frames[2].indices.all { it == 255.toByte() })
        }
    }

    private data class GifFrame(val flags: Int, val rect: FrameRect, val indices: ByteArray)

    private fun decodeFrames(gif: ByteArray): List<GifFrame> {
        var p = 13 + 6
        assertEquals(0x21, gif[p].toInt() and 0xFF)
        assertEquals(0xFF, gif[p + 1].toInt() and 0xFF)
        assertEquals("NETSCAPE2.0", String(gif, p + 3, 11))
        p += 19

        val frames = mutableListOf<GifFrame>()
        while (p < gif.size && (gif[p].toInt() and 0xFF) != 0x3B) {
            assertEquals(0x21, gif[p].toInt() and 0xFF)
            assertEquals(0xF9, gif[p + 1].toInt() and 0xFF)
            val flags = gif[p + 3].toInt() and 0xFF
            assertEquals(5, (gif[p + 4].toInt() and 0xFF) or ((gif[p + 5].toInt() and 0xFF) shl 8))
            assertEquals(255, gif[p + 6].toInt() and 0xFF)
            p += 8

            assertEquals(0x2C, gif[p].toInt() and 0xFF)
            val fx = (gif[p + 1].toInt() and 0xFF) or ((gif[p + 2].toInt() and 0xFF) shl 8)
            val fy = (gif[p + 3].toInt() and 0xFF) or ((gif[p + 4].toInt() and 0xFF) shl 8)
            val fw = (gif[p + 5].toInt() and 0xFF) or ((gif[p + 6].toInt() and 0xFF) shl 8)
            val fh = (gif[p + 7].toInt() and 0xFF) or ((gif[p + 8].toInt() and 0xFF) shl 8)
            assertEquals(0x87, gif[p + 9].toInt() and 0xFF)
            p += 10
            p += 256 * 3 // skip 256-entry Local Color Table

            val minCodeSize = gif[p++].toInt() and 0xFF
            assertEquals(8, minCodeSize)
            val lzw = ByteArrayOutputStream()
            while (true) {
                val len = gif[p++].toInt() and 0xFF
                if (len == 0) break
                lzw.write(gif, p, len)
                p += len
            }
            frames += GifFrame(flags, FrameRect(fx, fy, fw, fh), decodeGifLzw(lzw.toByteArray(), minCodeSize, fw * fh))
        }
        return frames
    }

    private fun decodeGifLzw(data: ByteArray, minCodeSize: Int, expectedPixels: Int): ByteArray {
        val clear = 1 shl minCodeSize
        val eoi = clear + 1
        var codeSize = minCodeSize + 1
        val table = ArrayList<ByteArray>(4096)
        fun reset() {
            table.clear()
            for (i in 0 until clear) table += byteArrayOf(i.toByte())
            table += ByteArray(0) // clear
            table += ByteArray(0) // eoi
            codeSize = minCodeSize + 1
        }
        reset()

        var bitPos = 0
        fun nextCodeVal(): Int {
            var v = 0
            for (b in 0 until codeSize) {
                val idx = bitPos ushr 3
                val bit = (data[idx].toInt() ushr (bitPos and 7)) and 1
                v = v or (bit shl b)
                bitPos++
            }
            return v
        }

        val out = ByteArrayOutputStream(expectedPixels)
        var prev: ByteArray? = null
        while (true) {
            val code = nextCodeVal()
            if (code == clear) {
                reset()
                prev = null
                continue
            }
            if (code == eoi) break
            val entry = when {
                code < table.size -> table[code]
                code == table.size && prev != null -> prev + prev[0]
                else -> error("Invalid LZW code $code (table=${table.size})")
            }
            out.write(entry)
            if (prev != null && table.size < 4096) {
                table += prev + entry[0]
                if (table.size == (1 shl codeSize) && codeSize < 12) codeSize++
            }
            prev = entry
        }
        val pixels = out.toByteArray()
        assertEquals(expectedPixels, pixels.size)
        return pixels
    }

    private fun chunk(fourcc: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + data.size + 1)
        out.write(fourcc.toByteArray(Charsets.US_ASCII))
        out.write(data.size and 0xFF)
        out.write((data.size ushr 8) and 0xFF)
        out.write((data.size ushr 16) and 0xFF)
        out.write((data.size ushr 24) and 0xFF)
        out.write(data)
        if ((data.size and 1) != 0) out.write(0)
        return out.toByteArray()
    }

    private fun riffWebp(vararg chunks: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        for (c in chunks) body.write(c)
        return chunk("RIFF", body.toByteArray())
    }

    private fun le24(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16)

    private fun le32(b: ByteArray, o: Int): Int =
        le24(b, o) or ((b[o + 3].toInt() and 0xFF) shl 24)
}
