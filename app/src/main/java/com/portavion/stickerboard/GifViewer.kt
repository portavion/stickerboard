package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface AnimatedMedia {
    data class DrawableMedia(val drawable: Drawable) : AnimatedMedia

    /** An animation on API 26 and 27, which have no [AnimatedImageDrawable]. */
    @Suppress("DEPRECATION")
    data class MovieMedia(val movie: Movie) : AnimatedMedia

    data class StaticBitmap(val bitmap: Bitmap) : AnimatedMedia
}

internal sealed interface GifViewerState {
    data object Loading : GifViewerState

    data class Ready(val media: AnimatedMedia) : GifViewerState

    data object Unreadable : GifViewerState
}

internal fun fitWithinMaxPx(width: Int, height: Int, maxPx: Int): Pair<Int, Int> {
    val longest = maxOf(width, height)
    if (longest <= maxPx) return width to height
    val scale = maxPx.toDouble() / longest
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

private const val MAX_GIF_PX = 1024

@Suppress("DEPRECATION")
internal fun decodeAnimatedMedia(image: ImageFile): AnimatedMedia? {
    if (!image.file.isFile) return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val drawable = try {
            ImageDecoder.decodeDrawable(ImageDecoder.createSource(image.file)) { decoder, info, _ ->
                val (width, height) = fitWithinMaxPx(info.size.width, info.size.height, MAX_GIF_PX)
                decoder.setTargetSize(width, height)
            }
        } catch (_: IOException) {
            return null
        }
        if (drawable is AnimatedImageDrawable) drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        return AnimatedMedia.DrawableMedia(drawable)
    }
    val movie: Movie? = Movie.decodeFile(image.file.absolutePath)
    if (movie != null && movie.width() > 0 && movie.height() > 0 && movie.duration() > 0) {
        return AnimatedMedia.MovieMedia(movie)
    }
    return StickerStore.decode(image, MAX_GIF_PX)?.let(AnimatedMedia::StaticBitmap)
}

/** The full-screen viewer that plays [sticker] in a loop. Close and back call [onClose]. */
@Composable
fun GifViewerRoute(sticker: Sticker, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val state by produceState<GifViewerState>(
        GifViewerState.Loading,
        sticker.sent.file.path,
        sticker.sent.file.lastModified(),
    ) {
        val media = withContext(Dispatchers.IO) { decodeAnimatedMedia(sticker.sent) }
        value = if (media == null) GifViewerState.Unreadable else GifViewerState.Ready(media)
    }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .safeDrawingPadding()
    ) {
        TopBar(
            title = R.string.gif_viewer_title,
            navigation = {
                IconButton(onClick = onClose) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.look_close))
                }
            },
            action = {},
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = if (state is GifViewerState.Unreadable) 0.dp else 16.dp,
                )
                .clip(RoundedCornerShape(24.dp))
                .drawBehind { drawCheckerboard(colors.surfaceContainerLowest, colors.surfaceContainer) },
            contentAlignment = Alignment.Center,
        ) {
            val fitted = Modifier.fillMaxSize().padding(28.dp)
            when (val media = (state as? GifViewerState.Ready)?.media) {
                is AnimatedMedia.DrawableMedia -> {
                    AndroidView(
                        factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                        update = { view ->
                            view.contentDescription = sticker.stem
                            view.setImageDrawable(media.drawable)
                        },
                        onRelease = { it.setImageDrawable(null) },
                        modifier = fitted,
                    )
                    LifecycleStartEffect(media) {
                        val animation = media.drawable as? Animatable
                        animation?.start()
                        onStopOrDispose { animation?.stop() }
                    }
                }
                is AnimatedMedia.MovieMedia -> AndroidView(
                    factory = { MovieView(it) },
                    update = { view ->
                        view.contentDescription = sticker.stem
                        view.movie = media.movie
                    },
                    modifier = fitted,
                )
                is AnimatedMedia.StaticBitmap -> Image(
                    bitmap = media.bitmap.asImageBitmap(),
                    contentDescription = sticker.stem,
                    modifier = fitted,
                    contentScale = ContentScale.Fit,
                )
                null -> Unit
            }
        }
        if (state is GifViewerState.Unreadable) {
            FailureCard(R.string.look_unreadable, R.string.look_unreadable_body) {
                TextButton(onClick = onClose) { Text(stringResource(R.string.look_close)) }
            }
        }
    }
}

@Suppress("DEPRECATION")
private class MovieView(context: Context) : View(context) {
    var movie: Movie? = null
        set(value) {
            field = value
            invalidate()
        }

    private var onScreen = false
    private val startedAt = SystemClock.uptimeMillis()

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        onScreen = isVisible
        if (isVisible) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val movie = movie ?: return
        movie.setTime(((SystemClock.uptimeMillis() - startedAt) % movie.duration()).toInt())
        val scale = minOf(width.toFloat() / movie.width(), height.toFloat() / movie.height())
        canvas.translate((width - movie.width() * scale) / 2, (height - movie.height() * scale) / 2)
        canvas.scale(scale, scale)
        movie.draw(canvas, 0f, 0f)
        if (onScreen) postInvalidateOnAnimation()
    }
}
