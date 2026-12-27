package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Scores the shipped cutout path on photos with known subjects. `scripts/cutout/bench.sh` fetches the photos,
 * pushes them to [PHOTOS] as `name.jpg` with an upright `name.png` mask, and prints the summary.
 */
@RunWith(AndroidJUnit4::class)
class CutoutBenchmarkTest {
    private class Score(val iou: Double, val frame: Double, val inferMs: Double, val refineMs: Double)

    @Test
    fun scoreLabelledPhotos() = runBlocking {
        val photos = File(PHOTOS).listFiles { f -> f.extension == "jpg" }.orEmpty().sortedBy { it.name }
        assumeTrue("No photos in $PHOTOS; run scripts/cutout/bench.sh", photos.isNotEmpty())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val outDir = File(context.getExternalFilesDir(null), "cutouts").apply { mkdirs() }

        val pssBefore = Debug.getPss() / 1024
        val holder = launch { CutoutModel.keepLoaded(context) }
        val scores = photos.map { photo ->
            val source = StickerStore.decode(ImageFile(photo, ImageFormat.JPEG), maxPx = 1024)!!
            val cut = when (val result = CutoutModel.segment(context, source)) {
                is Segmentation.Cut -> result.raster
                Segmentation.Failure.NoSubject -> null
                else -> error("${photo.name}: $result")
            }
            val mask = BitmapFactory.decodeFile(File(PHOTOS, "${photo.nameWithoutExtension}.png").path)
            val score = score(cut, Bitmap.createScaledBitmap(mask, source.width, source.height, false))
            if (cut != null) {
                val sticker = Look.DieCut.render(cut)
                File(outDir, "${photo.nameWithoutExtension}.png").outputStream().use {
                    Bitmap.createBitmap(sticker.argb, sticker.width, sticker.height, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            Log.i(TAG, "%s iou=%.3f frame=%.3f infer=%.0fms refine=%.0fms"
                .format(photo.name, score.iou, score.frame, score.inferMs, score.refineMs))
            score
        }
        val pssLoaded = Debug.getPss() / 1024
        holder.cancel()
        holder.join()

        val infer = scores.map { it.inferMs }.sorted()
        val summary = "photos=%d meanIoU=%.3f missed=%.1f%% badFrame=%.1f%% infer[median=%.0f p90=%.0f]ms refine=%.0fms pss[before=%d loaded=%d released=%d]MB"
            .format(
                scores.size,
                scores.map { it.iou }.average(),
                100.0 * scores.count { it.iou < 0.5 } / scores.size,
                100.0 * scores.count { it.frame < 0.7 } / scores.size,
                infer[infer.size / 2],
                infer[infer.size * 9 / 10],
                scores.map { it.refineMs }.sorted()[scores.size / 2],
                pssBefore, pssLoaded, Debug.getPss() / 1024,
            )
        Log.i(TAG, summary)
        File(outDir, "summary.txt").writeText(summary + "\n")
    }

    /** IoU of the solid cut against the subject, and IoU of the box the sticker is cropped to against the subject's box. */
    private fun score(cut: Raster?, mask: Bitmap): Score {
        val w = mask.width
        val h = mask.height
        val truth = IntArray(w * h).also { mask.getPixels(it, 0, w, 0, 0, w, h) }
        var both = 0
        var either = 0
        val cutBox = Box()
        val truthBox = Box()
        for (i in truth.indices) {
            val inTruth = Color.red(truth[i]) > 127
            val alpha = cut?.alpha(i) ?: 0
            if (inTruth && alpha > 127) both++
            if (inTruth || alpha > 127) either++
            if (inTruth) truthBox.add(i % w, i / w)
            if (alpha > 0) cutBox.add(i % w, i / w)
        }
        return Score(both.toDouble() / either, cutBox.iou(truthBox), CutoutModel.lastInferenceMs, CutoutModel.lastRefineMs)
    }

    private class Box {
        private var left = Int.MAX_VALUE
        private var top = Int.MAX_VALUE
        private var right = -1
        private var bottom = -1
        private val area: Double get() = (right - left + 1.0) * (bottom - top + 1.0)

        fun add(x: Int, y: Int) {
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x)
            bottom = maxOf(bottom, y)
        }

        fun iou(other: Box): Double {
            if (right < 0 || other.right < 0) return 0.0
            val w = (minOf(right, other.right) - maxOf(left, other.left) + 1).coerceAtLeast(0)
            val h = (minOf(bottom, other.bottom) - maxOf(top, other.top) + 1).coerceAtLeast(0)
            val shared = w.toDouble() * h
            return shared / (area + other.area - shared)
        }
    }

    private companion object {
        const val TAG = "CutoutBench"
        const val PHOTOS = "/data/local/tmp/cutout-bench"
    }
}
