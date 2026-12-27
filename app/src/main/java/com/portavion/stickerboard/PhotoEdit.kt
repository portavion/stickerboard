package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.ExifInterface
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.ulp

private const val FULL_TOLERANCE = 1e-4f

/** A crop shape on offer. [ratio] is width over height in pixels, or null when any shape goes. */
enum class AspectPreset(val ratio: Float?) {
    Free(null),
    Square(1f),
    Wide4x3(4f / 3f),
    Tall3x4(3f / 4f);

    /** The preset this one becomes when the photo makes a quarter turn. */
    fun swapped(): AspectPreset = when (this) {
        Free, Square -> this
        Wide4x3 -> Tall3x4
        Tall3x4 -> Wide4x3
    }
}

/** A rectangle in whole pixels. */
data class PixelRect(val x: Int, val y: Int, val width: Int, val height: Int)

/** The part of the photo to keep, as fractions of the photo as it is currently turned and flipped. */
data class CropRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f)
        require(left < right && top < bottom)
    }

    val width: Float get() = right - left

    val height: Float get() = bottom - top

    /** Whether this keeps the whole photo. */
    val isFull: Boolean
        get() = left <= FULL_TOLERANCE && top <= FULL_TOLERANCE &&
            right >= 1f - FULL_TOLERANCE && bottom >= 1f - FULL_TOLERANCE

    /** The same part of the photo once the photo turns a quarter to the right. */
    fun rotateClockwise(): CropRect = CropRect(1f - bottom, left, 1f - top, right)

    /** The same part of the photo once the photo turns a quarter to the left. */
    fun rotateCounterClockwise(): CropRect = CropRect(top, 1f - right, bottom, 1f - left)

    /** The same part of the photo once the photo is mirrored left to right. */
    fun flipHorizontal(): CropRect = CropRect(1f - right, top, 1f - left, bottom)

    /**
     * This crop reshaped to [targetAspect] around the same center, on a photo shaped [imageAspect].
     * Both are width over height in pixels. The area stays the same where the photo has room, so
     * trying presets doesn't shrink the crop. A crop that spans the photo becomes the largest that fits.
     */
    fun fittedToAspect(
        targetAspect: Float,
        imageAspect: Float,
        minFraction: Float = MIN_CROP_FRACTION,
    ): CropRect {
        val ratio = targetAspect / imageAspect
        val largest = minOf(1f, 1f / ratio)
        val smallest = maxOf(minFraction, minFraction / ratio).coerceAtMost(largest)
        val spansPhoto = maxOf(width, height) >= 1f - FULL_TOLERANCE
        val fitted = if (spansPhoto) largest else sqrt(width * height / ratio).coerceIn(smallest, largest)
        return cropWithin(
            left = (left + right - fitted * ratio) / 2f,
            top = (top + bottom - fitted) / 2f,
            width = fitted * ratio,
            height = fitted,
        )
    }

    /** Whole pixels to keep, rounding from the source image's origin even after a turn or flip. */
    fun pixelRect(imageWidth: Int, imageHeight: Int, orientation: Orientation = Orientation()): PixelRect {
        fun pixels(fraction: Float, size: Int) = ((fraction + 1f.ulp) * size).roundToInt()

        fun offset(start: Float, end: Float, size: Int, span: Int, reversed: Boolean): Int {
            val origin = if (reversed) size - span - pixels(1f - end, size) else pixels(start, size)
            return origin.coerceIn(0, size - span)
        }

        val rotation = orientation.rotation
        val fromRight = rotation == QuarterTurn.Clockwise90 || rotation == QuarterTurn.HalfTurn
        val fromBottom = rotation == QuarterTurn.HalfTurn || rotation == QuarterTurn.CounterClockwise90
        val w = pixels(width, imageWidth).coerceIn(1, imageWidth)
        val h = pixels(height, imageHeight).coerceIn(1, imageHeight)
        val x = offset(left, right, imageWidth, w, fromRight xor orientation.flipHorizontal)
        val y = offset(top, bottom, imageHeight, h, fromBottom)
        return PixelRect(x, y, w, h)
    }

    companion object {
        /** The whole photo. */
        val Full = CropRect(0f, 0f, 1f, 1f)

        /** The smallest side a crop can be dragged to, as a fraction of the photo's side. */
        const val MIN_CROP_FRACTION = 0.12f
    }
}

/** How the photo is turned and mirrored: the original turned by [rotation], then mirrored when [flipHorizontal]. */
data class Orientation(val rotation: QuarterTurn = QuarterTurn.Zero, val flipHorizontal: Boolean = false) {
    /** Whether the photo keeps its original orientation. */
    val isIdentity: Boolean get() = rotation == QuarterTurn.Zero && !flipHorizontal

    /** This orientation, then a quarter turn to the right as seen on screen. */
    fun rotateClockwise(): Orientation =
        copy(rotation = if (flipHorizontal) rotation.counterClockwise() else rotation.clockwise())

    /** This orientation, then a quarter turn to the left as seen on screen. */
    fun rotateCounterClockwise(): Orientation =
        copy(rotation = if (flipHorizontal) rotation.clockwise() else rotation.counterClockwise())

    /** This orientation, then a left to right mirror as seen on screen. */
    fun flipHorizontal(): Orientation = copy(flipHorizontal = !flipHorizontal)

    /** Width and height of a [sourceWidth] by [sourceHeight] photo in this orientation. */
    fun outputDimensions(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> = when (rotation) {
        QuarterTurn.Zero, QuarterTurn.HalfTurn -> sourceWidth to sourceHeight
        QuarterTurn.Clockwise90, QuarterTurn.CounterClockwise90 -> sourceHeight to sourceWidth
    }

    companion object {
        /** The orientation that turns a photo upright, given its EXIF orientation [tag]. */
        fun fromExif(tag: Int): Orientation = when (tag) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Orientation(QuarterTurn.Zero, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_180 -> Orientation(QuarterTurn.HalfTurn)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Orientation(QuarterTurn.HalfTurn, flipHorizontal = true)
            ExifInterface.ORIENTATION_TRANSPOSE -> Orientation(QuarterTurn.Clockwise90, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_90 -> Orientation(QuarterTurn.Clockwise90)
            ExifInterface.ORIENTATION_TRANSVERSE -> Orientation(QuarterTurn.CounterClockwise90, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_270 -> Orientation(QuarterTurn.CounterClockwise90)
            else -> Orientation()
        }
    }
}

/** Everything done to a photo before its cutout: [orientation] first, then [crop]. [aspect] is the shape [crop] is held to. */
data class PhotoEdit(
    val orientation: Orientation = Orientation(),
    val crop: CropRect = CropRect.Full,
    val aspect: AspectPreset = AspectPreset.Free,
) {
    /** Whether the photo comes out unchanged. */
    val isIdentity: Boolean get() = orientation.isIdentity && crop.isFull

    /** Turns the photo a quarter to the right, keeping the same part of it. */
    fun rotateClockwise(): PhotoEdit =
        PhotoEdit(orientation.rotateClockwise(), crop.rotateClockwise(), aspect.swapped())

    /** Turns the photo a quarter to the left, keeping the same part of it. */
    fun rotateCounterClockwise(): PhotoEdit =
        PhotoEdit(orientation.rotateCounterClockwise(), crop.rotateCounterClockwise(), aspect.swapped())

    /** Mirrors the photo left to right, keeping the same part of it. */
    fun flipHorizontal(): PhotoEdit =
        copy(orientation = orientation.flipHorizontal(), crop = crop.flipHorizontal())

    /** Holds the crop to [preset] on a [sourceWidth] by [sourceHeight] original. */
    fun withAspect(preset: AspectPreset, sourceWidth: Int, sourceHeight: Int): PhotoEdit {
        val ratio = preset.ratio ?: return copy(aspect = preset)
        val (width, height) = orientation.outputDimensions(sourceWidth, sourceHeight)
        return copy(crop = crop.fittedToAspect(ratio, width.toFloat() / height), aspect = preset)
    }

    /** Keeps [crop] of the photo as it is currently turned and flipped. */
    fun withCrop(crop: CropRect): PhotoEdit = copy(crop = crop)

    /** The untouched photo. */
    fun reset(): PhotoEdit = PhotoEdit()

    /** The pixels of [raster] with this edit applied. */
    fun apply(raster: Raster): Raster {
        val turned = raster.rotate(orientation.rotation)
        val oriented = if (orientation.flipHorizontal) turned.flipHorizontal() else turned
        val kept = crop.pixelRect(oriented.width, oriented.height, orientation)
        return oriented.crop(kept.x, kept.y, kept.width, kept.height)
    }
}

/** What a finger on the crop frame drags. [x] and [y] are the sides that move: -1 for left or top, 1 for right or bottom. */
enum class CropHandle(val x: Int, val y: Int) {
    TopLeft(-1, -1),
    TopRight(1, -1),
    BottomLeft(-1, 1),
    BottomRight(1, 1),
    Top(0, -1),
    Bottom(0, 1),
    Left(-1, 0),
    Right(1, 0),
    Move(0, 0),
}

/**
 * The handle under a touch, or null when the touch is more than [handleRadius] outside the frame.
 * Inside a small frame the corners and edges reach in less than [handleRadius], so its middle still moves it.
 */
fun hitTestCropHandle(
    touchX: Float,
    touchY: Float,
    rectLeft: Float,
    rectTop: Float,
    rectRight: Float,
    rectBottom: Float,
    handleRadius: Float,
): CropHandle? {
    if (touchX < rectLeft - handleRadius || touchX > rectRight + handleRadius) return null
    if (touchY < rectTop - handleRadius || touchY > rectBottom + handleRadius) return null
    val reachX = minOf(handleRadius, (rectRight - rectLeft) / 4f)
    val reachY = minOf(handleRadius, (rectBottom - rectTop) / 4f)
    val x = when {
        touchX <= rectLeft + reachX -> -1
        touchX >= rectRight - reachX -> 1
        else -> 0
    }
    val y = when {
        touchY <= rectTop + reachY -> -1
        touchY >= rectBottom - reachY -> 1
        else -> 0
    }
    return CropHandle.entries.first { it.x == x && it.y == y }
}

/**
 * The crop after dragging [handle] by [deltaNormX], [deltaNormY] from [start], in fractions of the photo.
 * With [lockedAspect] the crop keeps that shape in pixels on a photo shaped [imageAspect]: a corner
 * holds the opposite corner still, and an edge holds the opposite edge still and grows evenly along it.
 */
fun dragCropRect(
    start: CropRect,
    handle: CropHandle,
    deltaNormX: Float,
    deltaNormY: Float,
    imageAspect: Float,
    lockedAspect: Float?,
    minFraction: Float = CropRect.MIN_CROP_FRACTION,
): CropRect {
    if (handle == CropHandle.Move) {
        return cropWithin(start.left + deltaNormX, start.top + deltaNormY, start.width, start.height)
    }
    if (lockedAspect == null) {
        val minWidth = minOf(minFraction, start.width)
        val minHeight = minOf(minFraction, start.height)
        return CropRect(
            left = if (handle.x < 0) (start.left + deltaNormX).coerceAtMost(start.right - minWidth).coerceAtLeast(0f) else start.left,
            top = if (handle.y < 0) (start.top + deltaNormY).coerceAtMost(start.bottom - minHeight).coerceAtLeast(0f) else start.top,
            right = if (handle.x > 0) (start.right + deltaNormX).coerceAtLeast(start.left + minWidth).coerceAtMost(1f) else start.right,
            bottom = if (handle.y > 0) (start.bottom + deltaNormY).coerceAtLeast(start.top + minHeight).coerceAtMost(1f) else start.bottom,
        )
    }
    val ratio = lockedAspect / imageAspect
    val draggedWidth = start.width + handle.x * deltaNormX
    val draggedHeight = start.height + handle.y * deltaNormY
    val wanted = when {
        handle.x == 0 -> draggedHeight
        handle.y == 0 -> draggedWidth / ratio
        else -> (draggedWidth * imageAspect * lockedAspect + draggedHeight) / (lockedAspect * lockedAspect + 1f)
    }
    val roomX = when (handle.x) {
        -1 -> start.right
        1 -> 1f - start.left
        else -> 1f
    }
    val roomY = when (handle.y) {
        -1 -> start.bottom
        1 -> 1f - start.top
        else -> 1f
    }
    val smallest = minOf(maxOf(minFraction, minFraction / ratio), start.height)
    val height = wanted.coerceAtLeast(smallest).coerceAtMost(minOf(roomY, roomX / ratio))
    val width = height * ratio
    return cropWithin(
        left = when (handle.x) {
            -1 -> start.right - width
            1 -> start.left
            else -> (start.left + start.right - width) / 2f
        },
        top = when (handle.y) {
            -1 -> start.bottom - height
            1 -> start.top
            else -> (start.top + start.bottom - height) / 2f
        },
        width = width,
        height = height,
    )
}

private fun cropWithin(left: Float, top: Float, width: Float, height: Float): CropRect {
    val x = left.coerceAtMost(1f - width).coerceAtLeast(0f)
    val y = top.coerceAtMost(1f - height).coerceAtLeast(0f)
    return CropRect(x, y, (x + width).coerceAtMost(1f), (y + height).coerceAtMost(1f))
}

/** This photo turned and mirrored by [orientation], pixel for pixel. */
fun Bitmap.applyOrientation(orientation: Orientation): Bitmap {
    if (orientation.isIdentity) return this
    val matrix = Matrix().apply {
        postRotate(orientation.rotation.degrees.toFloat())
        if (orientation.flipHorizontal) postScale(-1f, 1f)
    }
    return Bitmap.createBitmap(this, 0, 0, width, height, matrix, false)
}

/** The part of this photo inside [crop]. */
fun Bitmap.applyCrop(crop: CropRect, orientation: Orientation): Bitmap {
    if (crop.isFull) return this
    val kept = crop.pixelRect(width, height, orientation)
    return Bitmap.createBitmap(this, kept.x, kept.y, kept.width, kept.height)
}
