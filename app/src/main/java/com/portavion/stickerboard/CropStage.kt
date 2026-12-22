package com.portavion.stickerboard

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * [bitmap] with a crop frame over it. Dragging a corner, an edge or the middle reports the new crop
 * through [onCropChange]. With [aspectRatio], width over height in pixels, the frame keeps that shape.
 */
@Composable
fun CropStage(
    bitmap: Bitmap,
    crop: CropRect,
    aspectRatio: Float?,
    enabled: Boolean,
    onCropChange: (CropRect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    var stage by remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableStateOf(false) }
    val currentCrop by rememberUpdatedState(crop)
    val currentAspect by rememberUpdatedState(aspectRatio)
    val currentOnCropChange by rememberUpdatedState(onCropChange)
    val photo = remember(bitmap) { bitmap.asImageBitmap() }
    val imageRect = remember(bitmap, stage, density) {
        with(density) {
            val scale = minOf(
                (stage.width - 48.dp.toPx()) / bitmap.width,
                (stage.height - 64.dp.toPx()) / bitmap.height,
            ).coerceAtLeast(0f)
            val fitted = Size(bitmap.width * scale, bitmap.height * scale)
            Rect(
                Offset((stage.width - fitted.width) / 2f, (stage.height - fitted.height) / 2f),
                fitted,
            )
        }
    }

    Box(
        modifier
            .clip(RoundedCornerShape(24.dp))
            .background(colorResource(R.color.sb_crop_stage))
            .onSizeChanged { stage = it }
            .pointerInput(enabled, bitmap, imageRect) {
                if (!enabled || imageRect.isEmpty) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val startCrop = currentCrop
                    val frame = startCrop.within(imageRect)
                    val handle = hitTestCropHandle(
                        down.position.x, down.position.y,
                        frame.left, frame.top, frame.right, frame.bottom,
                        handleRadius = 24.dp.toPx(),
                    ) ?: return@awaitEachGesture
                    var moved = Offset.Zero
                    val report = {
                        currentOnCropChange(
                            dragCropRect(
                                startCrop,
                                handle,
                                moved.x / imageRect.width,
                                moved.y / imageRect.height,
                                bitmap.width.toFloat() / bitmap.height,
                                currentAspect,
                            )
                        )
                    }
                    try {
                        dragging = true
                        val first = awaitTouchSlopOrCancellation(down.id) { change, overSlop ->
                            change.consume()
                            moved = overSlop
                        } ?: return@awaitEachGesture
                        report()
                        drag(first.id) { change ->
                            moved += change.positionChange()
                            change.consume()
                            report()
                        }
                    } finally {
                        dragging = false
                    }
                }
            }
    ) {
        Box(
            Modifier.fillMaxSize().drawBehind {
                if (imageRect.isEmpty) return@drawBehind
                drawCheckerboard(colors.surfaceContainerLowest, colors.surfaceContainer, imageRect)
                drawImage(
                    photo,
                    dstOffset = IntOffset(imageRect.left.roundToInt(), imageRect.top.roundToInt()),
                    dstSize = IntSize(imageRect.width.roundToInt(), imageRect.height.roundToInt()),
                )
                drawCropFrame(imageRect, crop.within(imageRect), dragging)
            }
        )
        if (dragging || !crop.isFull) {
            val kept = crop.pixelRect(bitmap.width, bitmap.height)
            Text(
                stringResource(R.string.editor_crop_size, kept.width, kept.height),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 4.dp)
                    .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
    }
}

/** Fills [area] with the checkerboard that stands for transparency. */
internal fun DrawScope.drawCheckerboard(light: Color, dark: Color, area: Rect = Rect(Offset.Zero, size)) {
    clipRect(area.left, area.top, area.right, area.bottom) {
        drawRect(light, area.topLeft, area.size)
        val tile = 11.dp.toPx()
        var row = 0
        while (row * tile < area.height) {
            var col = row and 1
            while (col * tile < area.width) {
                drawRect(dark, area.topLeft + Offset(col * tile, row * tile), Size(tile, tile))
                col += 2
            }
            row++
        }
    }
}

private fun CropRect.within(image: Rect): Rect = Rect(
    left = image.left + left * image.width,
    top = image.top + top * image.height,
    right = image.left + right * image.width,
    bottom = image.top + bottom * image.height,
)

private fun DrawScope.drawCropFrame(image: Rect, frame: Rect, dragging: Boolean) {
    clipRect(frame.left, frame.top, frame.right, frame.bottom, ClipOp.Difference) {
        drawRect(Color.Black.copy(alpha = 0.6f), image.topLeft, image.size)
    }
    val grid = Color.White.copy(alpha = if (dragging) 0.75f else 0.3f)
    for (third in 1..2) {
        val x = frame.left + frame.width * third / 3f
        val y = frame.top + frame.height * third / 3f
        drawLine(grid, Offset(x, frame.top), Offset(x, frame.bottom), 1.dp.toPx())
        drawLine(grid, Offset(frame.left, y), Offset(frame.right, y), 1.dp.toPx())
    }
    drawRect(Color.Black.copy(alpha = 0.3f), frame.topLeft, frame.size, style = Stroke(3.dp.toPx()))
    drawRect(Color.White, frame.topLeft, frame.size, style = Stroke(1.5.dp.toPx()))

    val shortSide = minOf(frame.width, frame.height)
    val arm = minOf(20.dp.toPx(), shortSide / 3f)
    val halfBar = minOf(9.dp.toPx(), shortSide / 8f)
    val handles = Path().apply {
        for (handle in CropHandle.entries) {
            if (handle == CropHandle.Move) continue
            val at = Offset(
                frame.center.x + handle.x * frame.width / 2f,
                frame.center.y + handle.y * frame.height / 2f,
            )
            if (handle.x != 0 && handle.y != 0) {
                moveTo(at.x - handle.x * arm, at.y)
                lineTo(at.x, at.y)
                lineTo(at.x, at.y - handle.y * arm)
            } else {
                val along = Offset(if (handle.x == 0) halfBar else 0f, if (handle.y == 0) halfBar else 0f)
                moveTo(at.x - along.x, at.y - along.y)
                lineTo(at.x + along.x, at.y + along.y)
            }
        }
    }
    drawPath(handles, Color.Black.copy(alpha = 0.35f), style = Stroke(6.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawPath(handles, Color.White, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}
