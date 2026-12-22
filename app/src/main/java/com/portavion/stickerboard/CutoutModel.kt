package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Build
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * On-device salient subject segmentation backed by a bundled Apache-2.0 IS-Net (`DIS`) 512x512
 * quantized LiteRT model. Runs on the device GPU when supported, falling back to XNNPACK CPU.
 * Holds one warm compiled instance for the process so repeated cutouts pay zero load overhead.
 */
object CutoutModel {
    private const val TAG = "stickerboard"
    private const val ASSET_NAME = "isnet_512_wi8.tflite"
    internal const val INPUT_SIZE = 512

    private val lock = Mutex()
    private var engine: Engine? = null

    /** Whether the currently loaded engine runs fully on a non-CPU accelerator (GPU/NPU). */
    val isHardwareAccelerated: Boolean
        get() = engine?.gpuAccelerated == true

    /** Pure model inference duration of the last [segment] call, in milliseconds. */
    @Volatile
    var lastInferenceMs: Double = 0.0
        private set

    /** Edge-guided matte refinement duration of the last [segment] call, in milliseconds. */
    @Volatile
    var lastRefineMs: Double = 0.0
        private set

    /** Pre-loads and compiles the model in the background so the first cutout starts warm. */
    suspend fun warmUp(context: Context) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (engine == null) {
                    runCatching { engine = Engine.open(context.applicationContext) }
                        .onFailure { Log.w(TAG, "cutout warmup failed", it) }
                }
            }
        }
    }

    /** Cuts the foreground subject out of [source], returning refined RGBA pixels or a failure. */
    suspend fun segment(context: Context, source: Bitmap): Segmentation = withContext(Dispatchers.Default) {
        try {
            val tInfer0 = System.nanoTime()
            val rawMask = lock.withLock {
                val active = engine ?: Engine.open(context.applicationContext).also { engine = it }
                active.predictMask(source)
            }
            lastInferenceMs = (System.nanoTime() - tInfer0) / 1e6

            val tRef0 = System.nanoTime()
            val src = if (source.config == Bitmap.Config.ARGB_8888) {
                source
            } else {
                source.copy(Bitmap.Config.ARGB_8888, false) ?: source
            }
            val w = src.width
            val h = src.height
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)
            val raster = refineMatte(pixels, w, h, rawMask, INPUT_SIZE, INPUT_SIZE)
                ?: return@withContext Segmentation.Failure.NoSubject
            lastRefineMs = (System.nanoTime() - tRef0) / 1e6
            Segmentation.Cut(raster)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cutout inference failed", e)
            Segmentation.Failure.Crashed
        }
    }

    private class Engine private constructor(
        private val model: CompiledModel,
        private val inputBuffers: List<TensorBuffer>,
        private val outputBuffers: List<TensorBuffer>,
        val gpuAccelerated: Boolean,
    ) {
        private val inputFloat = FloatArray(INPUT_SIZE * INPUT_SIZE * 3)
        private val inputPixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        private val scaled = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(scaled)
        private val matrix = Matrix()
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        fun predictMask(source: Bitmap): FloatArray {
            matrix.setScale(
                INPUT_SIZE.toFloat() / source.width,
                INPUT_SIZE.toFloat() / source.height,
            )
            canvas.drawBitmap(source, matrix, paint)
            scaled.getPixels(inputPixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            val inv255 = 1f / 255f
            var dst = 0
            for (i in inputPixels.indices) {
                val p = inputPixels[i]
                inputFloat[dst++] = ((p ushr 16) and 0xFF) * inv255 - 0.5f
                inputFloat[dst++] = ((p ushr 8) and 0xFF) * inv255 - 0.5f
                inputFloat[dst++] = (p and 0xFF) * inv255 - 0.5f
            }
            inputBuffers[0].writeFloat(inputFloat)
            model.run(inputBuffers, outputBuffers)
            return outputBuffers[0].readFloat()
        }

        companion object {
            fun open(context: Context): Engine {
                val cacheDir = File(context.codeCacheDir, "litert_cutout").apply { mkdirs() }
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val cpuOptions = CompiledModel.CpuOptions(
                    numThreads = threads,
                    xnnPackWeightCachePath = File(cacheDir, "isnet_512_wi8_v1.xnnpack").absolutePath,
                )
                val gpuOptions = CompiledModel.GpuOptions(
                    allowSrcQuantizedFcConvOps = true,
                    precision = CompiledModel.GpuOptions.Precision.FP16,
                    serializationDir = cacheDir.absolutePath,
                    modelCacheKey = "isnet_512_wi8_v1",
                    serializeProgramCache = true,
                )
                val model = if (!isSoftwareGpuDevice()) {
                    try {
                        val opts = CompiledModel.Options(Accelerator.GPU, Accelerator.CPU).apply {
                            this.cpuOptions = cpuOptions
                            this.gpuOptions = gpuOptions
                        }
                        CompiledModel.create(context.assets, ASSET_NAME, opts)
                    } catch (e: Exception) {
                        Log.i(TAG, "GPU delegate unavailable, using CPU XNNPACK: ${e.message}")
                        val opts = CompiledModel.Options(Accelerator.CPU).apply {
                            this.cpuOptions = cpuOptions
                        }
                        CompiledModel.create(context.assets, ASSET_NAME, opts)
                    }
                } else {
                    val opts = CompiledModel.Options(Accelerator.CPU).apply {
                        this.cpuOptions = cpuOptions
                    }
                    CompiledModel.create(context.assets, ASSET_NAME, opts)
                }
                val inBufs = model.createInputBuffers()
                val outBufs = model.createOutputBuffers()
                val gpu = runCatching { model.isNonCpuFullyAccelerated() }.getOrDefault(false)
                Log.i(TAG, "CutoutModel ready (gpu=$gpu, threads=$threads)")
                return Engine(model, inBufs, outBufs, gpu)
            }

            // Android emulator SwiftShader exposes GLES 3.1 on CPU, making GPU shaders far slower than XNNPACK.
            private fun isSoftwareGpuDevice(): Boolean =
                Build.HARDWARE.contains("ranchu") ||
                    Build.HARDWARE.contains("goldfish") ||
                    Build.PRODUCT.startsWith("sdk_") ||
                    Build.FINGERPRINT.startsWith("generic")
        }
    }
}

/**
 * Refines a coarse [maskW]x[maskH] probability matte onto the full [width]x[height] [argb] image:
 * bilinear upsample, half-resolution edge-guided filter, distant haze suppression, foreground
 * color decontamination on semi-transparent edges, and isolated speck removal.
 * Returns null when no foreground pixels remain.
 */
internal fun refineMatte(
    argb: IntArray,
    width: Int,
    height: Int,
    mask: FloatArray,
    maskW: Int,
    maskH: Int,
): Raster? {
    val n = width * height
    val sw = maskW
    val sh = maskH
    val sn = sw * sh
    val luma = FloatArray(n)
    val invLuma = 1f / (256f * 255f)
    for (i in 0 until n) {
        val p = argb[i]
        val r = (p ushr 16) and 0xFF
        val g = (p ushr 8) and 0xFF
        val b = p and 0xFF
        luma[i] = (77 * r + 150 * g + 29 * b) * invLuma
    }

    val iSub = if (width == sw && height == sh) luma else downsampleBilinear(luma, width, height, sw, sh)
    val pSub = FloatArray(sn) { i -> mask[i].coerceIn(0f, 1f) }
    val guided = fastGuidedFilterFromSub(luma, iSub, pSub, width, height, sw, sh, radiusSub = 3, eps = 2e-4f)
    val upMask = if (width == sw && height == sh) pSub else upsampleBilinear(pSub, sw, sh, width, height)

    val alpha = FloatArray(n)
    val lo = 0.14f
    val invSpan = 1f / (0.80f - lo)
    var hasSubject = false
    for (i in 0 until n) {
        val m = upMask[i]
        val blended = if (m > 0.02f && m < 0.98f) 0.7f * guided[i] + 0.3f * m else m
        val a = ((blended - lo) * invSpan).coerceIn(0f, 1f)
        val clean = if (a < 0.04f) 0f else a
        alpha[i] = clean
        if (clean > 0.1f) hasSubject = true
    }
    if (!hasSubject) return null

    val dsw = (width / 2).coerceAtLeast(1)
    val dsh = (height / 2).coerceAtLeast(1)
    val dsn = dsw * dsh
    val fgW = FloatArray(dsn)
    val fgR = FloatArray(dsn)
    val fgG = FloatArray(dsn)
    val fgB = FloatArray(dsn)
    for (sy in 0 until dsh) {
        val y0 = (sy * 2).coerceAtMost(height - 1)
        val y1 = (y0 + 1).coerceAtMost(height - 1)
        val r0 = y0 * width
        val r1 = y1 * width
        val dRow = sy * dsw
        for (sx in 0 until dsw) {
            val x0 = (sx * 2).coerceAtMost(width - 1)
            val x1 = (x0 + 1).coerceAtMost(width - 1)
            var swAcc = 0f
            var srAcc = 0f
            var sgAcc = 0f
            var sbAcc = 0f
            for (k in 0..3) {
                val idx = when (k) {
                    0 -> r0 + x0
                    1 -> r0 + x1
                    2 -> r1 + x0
                    else -> r1 + x1
                }
                val a = alpha[idx]
                if (a > 0.85f) {
                    val w = ((a - 0.85f) / 0.15f).coerceIn(0f, 1f)
                    val p = argb[idx]
                    swAcc += w
                    srAcc += ((p ushr 16) and 0xFF) * w
                    sgAcc += ((p ushr 8) and 0xFF) * w
                    sbAcc += (p and 0xFF) * w
                }
            }
            val di = dRow + sx
            fgW[di] = swAcc * 0.25f
            fgR[di] = srAcc * 0.25f
            fgG[di] = sgAcc * 0.25f
            fgB[di] = sbAcc * 0.25f
        }
    }
    val wSum = boxFilter(fgW, dsw, dsh, radius = 2)
    val rSum = boxFilter(fgR, dsw, dsh, radius = 2)
    val gSum = boxFilter(fgG, dsw, dsh, radius = 2)
    val bSum = boxFilter(fgB, dsw, dsh, radius = 2)

    val out = IntArray(n)
    var anyVisible = false
    for (y in 0 until height) {
        val row = y * width
        val sRow = (y / 2).coerceAtMost(dsh - 1) * dsw
        for (x in 0 until width) {
            val i = row + x
            val a = alpha[i]
            val aByte = (a * 255f + 0.5f).toInt().coerceIn(0, 255)
            if (aByte == 0) continue
            anyVisible = true
            val p = argb[i]
            if (aByte >= 235) {
                out[i] = (aByte shl 24) or (p and 0x00FFFFFF)
                continue
            }
            val si = sRow + (x / 2).coerceAtMost(dsw - 1)
            val ws = wSum[si]
            if (ws <= 0.05f) {
                out[i] = (aByte shl 24) or (p and 0x00FFFFFF)
                continue
            }
            val invW = 1f / ws
            val blend = 1f - a / 0.92f
            val keep = 1f - blend
            val sr = (p ushr 16) and 0xFF
            val sg = (p ushr 8) and 0xFF
            val sb = p and 0xFF
            val nr = (sr * keep + rSum[si] * invW * blend + 0.5f).toInt().coerceIn(0, 255)
            val ng = (sg * keep + gSum[si] * invW * blend + 0.5f).toInt().coerceIn(0, 255)
            val nb = (sb * keep + bSum[si] * invW * blend + 0.5f).toInt().coerceIn(0, 255)
            out[i] = (aByte shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
    }
    if (!anyVisible) return null
    return Raster(width, height, out)
}

private fun downsampleBilinear(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray =
    upsampleBilinear(src, sw, sh, dw, dh)

private fun fastGuidedFilterFromSub(
    guide: FloatArray,
    iSub: FloatArray,
    pSub: FloatArray,
    w: Int,
    h: Int,
    sw: Int,
    sh: Int,
    radiusSub: Int,
    eps: Float,
): FloatArray {
    val sn = sw * sh
    val ip = FloatArray(sn) { idx -> iSub[idx] * pSub[idx] }
    val ii = FloatArray(sn) { idx -> iSub[idx] * iSub[idx] }
    val meanI = boxFilter(iSub, sw, sh, radiusSub)
    val meanP = boxFilter(pSub, sw, sh, radiusSub)
    val meanIp = boxFilter(ip, sw, sh, radiusSub)
    val meanIi = boxFilter(ii, sw, sh, radiusSub)
    val a = FloatArray(sn)
    val b = FloatArray(sn)
    for (idx in 0 until sn) {
        val mi = meanI[idx]
        val mp = meanP[idx]
        val cov = meanIp[idx] - mi * mp
        val varI = (meanIi[idx] - mi * mi).coerceAtLeast(0f)
        val ai = cov / (varI + eps)
        a[idx] = ai
        b[idx] = mp - ai * mi
    }
    val meanA = boxFilter(a, sw, sh, radiusSub)
    val meanB = boxFilter(b, sw, sh, radiusSub)
    val upA = if (w == sw && h == sh) meanA else upsampleBilinear(meanA, sw, sh, w, h)
    val upB = if (w == sw && h == sh) meanB else upsampleBilinear(meanB, sw, sh, w, h)
    return FloatArray(w * h) { idx -> (upA[idx] * guide[idx] + upB[idx]).coerceIn(0f, 1f) }
}

private fun upsampleBilinear(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
    val dst = FloatArray(dw * dh)
    val scaleX = if (dw > 1) (sw - 1).toFloat() / (dw - 1) else 0f
    val scaleY = if (dh > 1) (sh - 1).toFloat() / (dh - 1) else 0f
    val x0s = IntArray(dw)
    val x1s = IntArray(dw)
    val fxs = FloatArray(dw)
    for (x in 0 until dw) {
        val sx = x * scaleX
        val x0 = sx.toInt().coerceIn(0, sw - 1)
        x0s[x] = x0
        x1s[x] = (x0 + 1).coerceAtMost(sw - 1)
        fxs[x] = sx - x0
    }
    for (y in 0 until dh) {
        val sy = y * scaleY
        val y0 = sy.toInt().coerceIn(0, sh - 1)
        val y1 = (y0 + 1).coerceAtMost(sh - 1)
        val fy = sy - y0
        val oneMinusFy = 1f - fy
        val row0 = y0 * sw
        val row1 = y1 * sw
        val dstRow = y * dw
        for (x in 0 until dw) {
            val x0 = x0s[x]
            val x1 = x1s[x]
            val fx = fxs[x]
            val top = src[row0 + x0] + (src[row0 + x1] - src[row0 + x0]) * fx
            val bot = src[row1 + x0] + (src[row1 + x1] - src[row1 + x0]) * fx
            dst[dstRow + x] = (top * oneMinusFy + bot * fy).coerceIn(0f, 1f)
        }
    }
    return dst
}

private fun boxFilter(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
    val tmp = FloatArray(w * h)
    val inv = 1f / (2 * radius + 1)
    for (y in 0 until h) {
        val row = y * w
        var sum = src[row] * (radius + 1)
        for (x in 1..radius) {
            sum += src[row + x.coerceAtMost(w - 1)]
        }
        tmp[row] = sum * inv
        for (x in 1 until w) {
            val addIdx = (x + radius).coerceAtMost(w - 1)
            val remIdx = (x - radius - 1).coerceAtLeast(0)
            sum += src[row + addIdx] - src[row + remIdx]
            tmp[row + x] = sum * inv
        }
    }
    val dst = FloatArray(w * h)
    val colSum = FloatArray(w)
    for (x in 0 until w) {
        colSum[x] = tmp[x] * (radius + 1)
    }
    for (y in 1..radius) {
        val row = y.coerceAtMost(h - 1) * w
        for (x in 0 until w) {
            colSum[x] += tmp[row + x]
        }
    }
    for (x in 0 until w) {
        dst[x] = colSum[x] * inv
    }
    for (y in 1 until h) {
        val addRow = (y + radius).coerceAtMost(h - 1) * w
        val remRow = (y - radius - 1).coerceAtLeast(0) * w
        val dstRow = y * w
        for (x in 0 until w) {
            val s = colSum[x] + tmp[addRow + x] - tmp[remRow + x]
            colSum[x] = s
            dst[dstRow + x] = s * inv
        }
    }
    return dst
}
