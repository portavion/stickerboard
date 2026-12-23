package com.portavion.stickerboard

import kotlin.math.sqrt

/** How far a sticker is turned clockwise from its original, in quarter turns. */
enum class QuarterTurn(val degrees: Int) {
    Zero(0),
    Clockwise90(90),
    HalfTurn(180),
    CounterClockwise90(270);

    /** This turn plus one more quarter to the right. */
    fun clockwise(): QuarterTurn = entries[(ordinal + 1) % entries.size]

    /** This turn plus one more quarter to the left. */
    fun counterClockwise(): QuarterTurn = entries[(ordinal + entries.size - 1) % entries.size]
}

class Raster(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(argb.size == width * height)
    }

    fun index(x: Int, y: Int): Int = y * width + x

    fun alpha(i: Int): Int = argb[i] ushr 24

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Raster) return false
        return width == other.width && height == other.height && argb.contentEquals(other.argb)
    }

    override fun hashCode(): Int = 31 * (31 * width + height) + argb.contentHashCode()

    companion object {
        fun filled(width: Int, height: Int, color: Int): Raster =
            Raster(width, height, IntArray(width * height) { color })
    }

    fun withRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int): Raster {
        val next = argb.copyOf()
        for (y in y0 until y1) {
            val row = y * width
            for (x in x0 until x1) next[row + x] = color
        }
        return Raster(width, height, next)
    }

    fun cropToAlpha(): Raster {
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (argb[row + x] ushr 24 != 0) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return Raster(1, 1, intArrayOf(0))
        val w = maxX - minX + 1
        val h = maxY - minY + 1
        if (w == width && h == height) return this
        val next = IntArray(w * h)
        for (y in 0 until h) {
            argb.copyInto(next, y * w, (y + minY) * width + minX, (y + minY) * width + minX + w)
        }
        return Raster(w, h, next)
    }

    /** These pixels turned by [turn]. A quarter turn swaps width and height. */
    fun rotate(turn: QuarterTurn): Raster = when (turn) {
        QuarterTurn.Zero -> this
        QuarterTurn.Clockwise90 -> remap(height, width) { x, y -> index(y, height - 1 - x) }
        QuarterTurn.HalfTurn -> remap(width, height) { x, y -> index(width - 1 - x, height - 1 - y) }
        QuarterTurn.CounterClockwise90 -> remap(height, width) { x, y -> index(width - 1 - y, x) }
    }

    /** These pixels mirrored left to right. */
    fun flipHorizontal(): Raster = remap(width, height) { x, y -> index(width - 1 - x, y) }

    /** The [w] by [h] pixels whose top left corner is at [x], [y]. */
    fun crop(x: Int, y: Int, w: Int, h: Int): Raster = remap(w, h) { cx, cy -> index(x + cx, y + cy) }

    private inline fun remap(w: Int, h: Int, source: (x: Int, y: Int) -> Int): Raster =
        Raster(w, h, IntArray(w * h) { i -> argb[source(i % w, i / w)] })
}

sealed interface Look {
    fun render(cut: Raster): Raster

    /** Renders [cut] turned by [turn]. The cut turns first, so a drop shadow still falls downward. */
    fun render(cut: Raster, turn: QuarterTurn): Raster = render(cut.rotate(turn))

    data object Cutout : Look {
        override fun render(cut: Raster): Raster = cut.cropToAlpha()
    }

    data object DieCut : Look {
        internal const val BORDER_FRACTION = 0.03f
        internal const val RADIUS_MIN = 6
        internal const val RADIUS_MAX = 24
        internal const val SHADOW_ALPHA = 0.30f

        internal fun borderRadius(width: Int, height: Int): Int =
            kotlin.math.round(BORDER_FRACTION * maxOf(width, height)).toInt()
                .coerceIn(RADIUS_MIN, RADIUS_MAX)

        internal fun shadowDy(radius: Int): Int = radius / 2

        internal fun shadowSoft(radius: Int): Int = radius / 2

        override fun render(cut: Raster): Raster {
            val r = borderRadius(cut.width, cut.height)
            val tight = cut.cropToAlpha()
            if (tight.width == 1 && tight.height == 1 && tight.alpha(0) == 0) return tight
            val shadowDy = shadowDy(r)
            val shadowSoft = shadowSoft(r)
            val padX = r + shadowSoft + 1
            val padTop = r + 1
            val padBottom = r + shadowDy + shadowSoft + 1
            val w = tight.width + 2 * padX
            val h = tight.height + padTop + padBottom
            val canvas = IntArray(w * h)
            for (y in 0 until tight.height) {
                val srcRow = y * tight.width
                val dstRow = (y + padTop) * w + padX
                tight.argb.copyInto(canvas, dstRow, srcRow, srcRow + tight.width)
            }
            val distSq = squaredEuclideanDistanceTransform(canvas, w, h)
            val out = IntArray(w * h)
            val rPlus = r + 0.5f
            val rPlusSq = rPlus * rPlus
            val shadowReach = (r + shadowSoft).toFloat()
            val shadowReachSq = shadowReach * shadowReach
            val soft = shadowSoft.toFloat().coerceAtLeast(1f)
            val invSoft = SHADOW_ALPHA / soft
            for (y in 0 until h) {
                val row = y * w
                val sy = y - shadowDy
                val sRow = if (sy in 0 until h) sy * w else -1
                for (x in 0 until w) {
                    val i = row + x
                    val fg = canvas[i]
                    val fgA = fg ushr 24
                    if (fgA == 255) {
                        out[i] = fg
                        continue
                    }
                    val dSq = distSq[i]
                    val sdSq = if (sRow >= 0) distSq[sRow + x] else EDT_INF
                    val hasBorder = dSq < rPlusSq
                    val hasShadow = sdSq < shadowReachSq
                    if (!hasBorder && !hasShadow) {
                        out[i] = fg
                        continue
                    }
                    val border = if (hasBorder) {
                        val borderA = (rPlus - sqrt(dSq.toFloat())).coerceIn(0f, 1f)
                        alphaColor(0xFFFFFF, borderA)
                    } else 0
                    val shadow = if (hasShadow) {
                        val shadowA = invSoft * (shadowReach - sqrt(sdSq.toFloat())).coerceIn(0f, soft)
                        alphaColor(0x000000, shadowA)
                    } else 0
                    out[i] = srcOver(fg, srcOver(border, shadow))
                }
            }
            return Raster(w, h, out).cropToAlpha()
        }
    }

    companion object {
        val all: List<Look> get() = listOf(Cutout, DieCut)
    }
}

private const val EDT_INF = 1 shl 28

private fun alphaColor(rgb: Int, alpha: Float): Int {
    val a = (alpha * 255f).toInt().coerceIn(0, 255)
    if (a == 0) return 0
    return (a shl 24) or (rgb and 0x00FFFFFF)
}

private fun srcOver(src: Int, dst: Int): Int {
    val sa = src ushr 24
    if (sa == 0) return dst
    if (sa == 255) return src
    val da = dst ushr 24
    if (da == 0) return src
    val inv = 255 - sa
    val outA = sa + (da * inv + 127) / 255
    if (outA == 0) return 0
    val daInv = da * inv
    val half = outA / 2
    val sr = (src ushr 16) and 0xFF
    val sg = (src ushr 8) and 0xFF
    val sb = src and 0xFF
    val dr = (dst ushr 16) and 0xFF
    val dg = (dst ushr 8) and 0xFF
    val db = dst and 0xFF
    val r = (sr * sa + dr * daInv / 255 + half) / outA
    val g = (sg * sa + dg * daInv / 255 + half) / outA
    val b = (sb * sa + db * daInv / 255 + half) / outA
    return (outA shl 24) or (r shl 16) or (g shl 8) or b
}

internal fun squaredEuclideanDistanceTransform(canvas: IntArray, width: Int, height: Int): IntArray {
    val n = width * height
    val rowDistSq = IntArray(n)
    val maxRowDist = width + height
    for (y in 0 until height) {
        val row = y * width
        var d = maxRowDist
        for (x in 0 until width) {
            if ((canvas[row + x] ushr 24) > 127) d = 0 else d++
            rowDistSq[row + x] = d
        }
        d = maxRowDist
        for (x in width - 1 downTo 0) {
            val cur = rowDistSq[row + x]
            if (cur == 0) {
                d = 0
            } else {
                d++
                val best = if (d < cur) d else cur
                rowDistSq[row + x] = if (best >= maxRowDist) EDT_INF else best * best
            }
        }
    }
    val tileW = 32
    val strip = IntArray(tileW * height)
    val stripOut = IntArray(tileW * height)
    val v = IntArray(height)
    val z = FloatArray(height + 1)
    var x0 = 0
    while (x0 < width) {
        val cols = minOf(tileW, width - x0)
        for (y in 0 until height) {
            val srcRow = y * width + x0
            for (c in 0 until cols) {
                strip[c * height + y] = rowDistSq[srcRow + c]
            }
        }
        for (c in 0 until cols) {
            val colOff = c * height
            var anyFinite = false
            for (y in 0 until height) {
                if (strip[colOff + y] < EDT_INF) {
                    anyFinite = true
                    break
                }
            }
            if (!anyFinite) {
                stripOut.fill(EDT_INF, colOff, colOff + height)
                continue
            }
            var k = 0
            v[0] = 0
            z[0] = Float.NEGATIVE_INFINITY
            z[1] = Float.POSITIVE_INFINITY
            for (q in 1 until height) {
                val fq = strip[colOff + q]
                if (fq >= EDT_INF) continue
                val qq = q * q
                var p = v[k]
                var fp = strip[colOff + p]
                var s = if (fp >= EDT_INF) Float.NEGATIVE_INFINITY else ((fq + qq) - (fp + p * p)) / (2f * (q - p))
                while (k > 0 && s <= z[k]) {
                    k--
                    p = v[k]
                    fp = strip[colOff + p]
                    s = if (fp >= EDT_INF) Float.NEGATIVE_INFINITY else ((fq + qq) - (fp + p * p)) / (2f * (q - p))
                }
                if (k == 0 && fp >= EDT_INF) {
                    v[0] = q
                    z[0] = Float.NEGATIVE_INFINITY
                    z[1] = Float.POSITIVE_INFINITY
                } else {
                    k++
                    v[k] = q
                    z[k] = s
                    z[k + 1] = Float.POSITIVE_INFINITY
                }
            }
            var idx = 0
            for (q in 0 until height) {
                while (z[idx + 1] < q) idx++
                val best = v[idx]
                val dy = q - best
                stripOut[colOff + q] = dy * dy + strip[colOff + best]
            }
        }
        for (y in 0 until height) {
            val dstRow = y * width + x0
            for (c in 0 until cols) {
                rowDistSq[dstRow + c] = stripOut[c * height + y]
            }
        }
        x0 += tileW
    }
    return rowDistSq
}
