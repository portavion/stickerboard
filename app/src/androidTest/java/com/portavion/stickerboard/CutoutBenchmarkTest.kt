package com.portavion.stickerboard

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.system.measureNanoTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CutoutBenchmarkTest {
    @Test
    fun benchmarkCutoutPipeline() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = StickerStore(context)
        val stickers = store.list().sortedBy { it.stem }
        assertTrue("Expected stickers on device", stickers.isNotEmpty())

        val outDir = File(context.cacheDir, "bench_new").apply { mkdirs() }
        val sb = StringBuilder()

        val warmUpMs = measureNanoTime { CutoutModel.warmUp(context) } / 1e6
        val header = "=== NEW LITERT IS-NET 512 BENCHMARK (${stickers.size} stickers, gpu=${CutoutModel.isHardwareAccelerated}, warmup=%.1fms) ==="
            .format(warmUpMs)
        sb.appendLine(header)
        Log.i("CutoutBench", header)

        val decodeTimes = mutableListOf<Double>()
        val inferTimes = mutableListOf<Double>()
        val refineTimes = mutableListOf<Double>()
        val segTimes = mutableListOf<Double>()
        val cutoutTimes = mutableListOf<Double>()
        val dieCutTimes = mutableListOf<Double>()
        val totalTimes = mutableListOf<Double>()

        for ((idx, sticker) in stickers.withIndex()) {
            var bmp: Bitmap? = null
            val decodeMs = measureNanoTime {
                bmp = StickerStore.decode(sticker.original, maxPx = 1024)
            } / 1e6
            val source = bmp!!

            var segResult: Segmentation? = null
            val segMs = measureNanoTime {
                segResult = segment(context, source)
            } / 1e6
            assertTrue("Expected Cut for ${sticker.stem}, got $segResult", segResult is Segmentation.Cut)
            val cut = (segResult as Segmentation.Cut).raster
            val inferMs = CutoutModel.lastInferenceMs
            val refineMs = CutoutModel.lastRefineMs

            var cutoutBmp: Bitmap? = null
            val cutoutMs = measureNanoTime {
                cutoutBmp = Look.Cutout.render(cut).let {
                    Bitmap.createBitmap(it.argb, it.width, it.height, Bitmap.Config.ARGB_8888)
                }
            } / 1e6

            var dieCutBmp: Bitmap? = null
            val dieCutMs = measureNanoTime {
                dieCutBmp = Look.DieCut.render(cut).let {
                    Bitmap.createBitmap(it.argb, it.width, it.height, Bitmap.Config.ARGB_8888)
                }
            } / 1e6

            val totalMs = decodeMs + segMs + cutoutMs + dieCutMs
            if (idx > 0) {
                decodeTimes += decodeMs
                inferTimes += inferMs
                refineTimes += refineMs
                segTimes += segMs
                cutoutTimes += cutoutMs
                dieCutTimes += dieCutMs
                totalTimes += totalMs
            }

            File(outDir, "${sticker.stem}_cutout.png").outputStream().use {
                cutoutBmp!!.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            File(outDir, "${sticker.stem}_diecut.png").outputStream().use {
                dieCutBmp!!.compress(Bitmap.CompressFormat.PNG, 100, it)
            }

            val line = "${sticker.stem} (${source.width}x${source.height}): decode=%.1fms infer=%.1fms refine=%.1fms cutout=%.1fms dieCut=%.1fms total=%.1fms"
                .format(decodeMs, inferMs, refineMs, cutoutMs, dieCutMs, totalMs)
            sb.appendLine(line)
            Log.i("CutoutBench", line)
        }

        val summary = "Warm avg (n=${segTimes.size}): decode=%.1fms infer=%.1fms refine=%.1fms seg=%.1fms cutout=%.1fms dieCut=%.1fms total=%.1fms | min_infer=%.1fms min_refine=%.1fms min_dieCut=%.1fms"
            .format(
                decodeTimes.average(),
                inferTimes.average(),
                refineTimes.average(),
                segTimes.average(),
                cutoutTimes.average(),
                dieCutTimes.average(),
                totalTimes.average(),
                inferTimes.min(),
                refineTimes.min(),
                dieCutTimes.min(),
            )
        sb.appendLine(summary)
        Log.i("CutoutBench", summary)
        File(outDir, "results.txt").writeText(sb.toString())
    }
}
