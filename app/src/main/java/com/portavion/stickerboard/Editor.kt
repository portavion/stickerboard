package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface Segmentation {
    data class Cut(val raster: Raster) : Segmentation
    sealed interface Failure : Segmentation {
        val retryable: Boolean

        data object NoSubject : Failure {
            override val retryable: Boolean = false
        }

        data object ModelUnavailable : Failure {
            override val retryable: Boolean = true
        }

        data object Crashed : Failure {
            override val retryable: Boolean = true
        }
    }
}

/** What the keyboard can send for a sticker. */
sealed interface Style {
    /** The original image with no look. Saving it clears the saved look. */
    data object Original : Style

    /** A [Look] rendered from this session's cutout. */
    data class Styled(val look: Look) : Style

    /**
     * The look saved before this session. A saved PNG can't be traced back to the [Look] that
     * made it, so it stands as its own choice instead of being guessed onto Cutout or White border.
     */
    data object Saved : Style
}

/** Why segmentation is still running: looking for the subject, or waiting for Play services to download the model. */
enum class SegmentPhase { Finding, Downloading }

/** What saving does to the look on disk. */
sealed interface SaveAction {
    /** The keyboard already sends this. */
    data object None : SaveAction

    /** Deletes the saved look, so the keyboard sends the original file. */
    data object ClearLook : SaveAction

    /** Writes [style] turned by [turn] as the saved look. */
    data class Write(val style: Style, val turn: QuarterTurn) : SaveAction
}

/** What saving [chosen] turned by [rotation] takes, given whether the sticker already has a saved look. */
fun resolveSaveAction(hasSavedLook: Boolean, chosen: Style, rotation: QuarterTurn): SaveAction {
    val sending = if (hasSavedLook) Style.Saved else Style.Original
    return when {
        rotation != QuarterTurn.Zero -> SaveAction.Write(chosen, rotation)
        chosen == sending -> SaveAction.None
        chosen == Style.Original -> SaveAction.ClearLook
        else -> SaveAction.Write(chosen, rotation)
    }
}

/** How far the cutout has got. The photo can be turned and saved in every one of these. */
sealed interface CutoutState {
    data class Running(val phase: SegmentPhase) : CutoutState
    data class Done(val cut: Raster) : CutoutState
    data class Failed(val why: Segmentation.Failure) : CutoutState
}

/** The editor screen's whole state. The UI renders it and nothing else. */
sealed interface Editor {
    val sticker: Sticker

    /** The original is still decoding. */
    data class Loading(override val sticker: Sticker) : Editor

    /** The original can't be decoded, so there is nothing to edit. */
    data class Unreadable(override val sticker: Sticker) : Editor

    /**
     * The original is on screen. [previews] holds every style on offer turned by [rotation], in
     * display order. [chosen] is null until the person picks a style.
     */
    data class Ready(
        override val sticker: Sticker,
        val source: Bitmap,
        val saved: Bitmap?,
        val cutout: CutoutState,
        val previews: Map<Style, Bitmap>,
        val chosen: Style? = null,
        val rotation: QuarterTurn = QuarterTurn.Zero,
        val saving: Boolean = false,
    ) : Editor {
        /** The style the keyboard sends today. */
        val sending: Style get() = if (sticker.look == null) Style.Original else Style.Saved

        /** The style on the stage: the pick, else what the keyboard sends now when there is a saved look, else White border. */
        val activeStyle: Style
            get() = chosen ?: when {
                saved != null -> Style.Saved
                cutout is CutoutState.Done -> Style.Styled(Look.DieCut)
                else -> Style.Original
            }

        val saveAction: SaveAction get() = resolveSaveAction(sticker.look != null, activeStyle, rotation)

        val canSave: Boolean get() = !saving && saveAction != SaveAction.None
    }
}

/** Cuts the subject out of [source]. Calls [onDownloading] when it has to wait for Play services to fetch the model. */
suspend fun segment(context: Context, source: Bitmap, onDownloading: suspend () -> Unit = {}): Segmentation = withContext(Dispatchers.IO) {
    val options = SubjectSegmenterOptions.Builder()
        .enableForegroundBitmap()
        .build()
    val segmenter = SubjectSegmentation.getClient(options)
    try {
        val installer = ModuleInstall.getClient(context)
        val available = try {
            awaitIo(installer.areModulesAvailable(segmenter)).areModulesAvailable()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "module check", e)
            return@withContext Segmentation.Failure.ModelUnavailable
        }
        if (!available) {
            onDownloading()
            val request = ModuleInstallRequest.newBuilder().addApi(segmenter).build()
            try {
                awaitIo(installer.installModules(request))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "module install", e)
                return@withContext Segmentation.Failure.ModelUnavailable
            }
        }
        val image = InputImage.fromBitmap(source, 0)
        var lastWait: Exception? = null
        repeat(40) {
            try {
                val result = awaitIo(segmenter.process(image))
                val fg = result.foregroundBitmap ?: return@withContext Segmentation.Failure.NoSubject
                val raster = fg.toRaster()
                if (raster.argb.none { it ushr 24 != 0 }) {
                    return@withContext Segmentation.Failure.NoSubject
                }
                return@withContext Segmentation.Cut(raster)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!moduleStillDownloading(e)) {
                    Log.w(TAG, "segment", e)
                    return@withContext Segmentation.Failure.Crashed
                }
                if (lastWait == null) onDownloading()
                lastWait = e
                delay(1500)
            }
        }
        Log.w(TAG, "segment timeout", lastWait)
        Segmentation.Failure.ModelUnavailable
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "segment", e)
        Segmentation.Failure.Crashed
    } finally {
        segmenter.close()
    }
}

/** One open editor: the sticker being edited, its [Editor] state, and the jobs that feed it. */
class EditorSession private constructor(
    val sticker: Sticker,
    private val context: Context,
    private val scope: CoroutineScope,
) {
    var state: Editor by mutableStateOf(Editor.Loading(sticker))
        private set

    private var segmentJob: Job? = null
    private var dieCutJob: Job? = null
    private var saveJob: Job? = null
    private val dieCutLock = Mutex()
    private val rendered = HashMap<Pair<Style, QuarterTurn>, Bitmap>()

    /** Stops everything still running. */
    fun cancel() {
        segmentJob?.cancel()
        dieCutJob?.cancel()
        saveJob?.cancel()
    }

    /** Puts [style] on the stage. */
    fun pick(style: Style) {
        val ready = state as? Editor.Ready ?: return
        if (ready.saving) return
        state = ready.copy(chosen = style)
    }

    /** Turns every style a quarter turn, to the right when [clockwise], else to the left. */
    fun rotate(clockwise: Boolean) {
        val ready = state as? Editor.Ready ?: return
        if (ready.saving) return
        show(ready.copy(rotation = if (clockwise) ready.rotation.clockwise() else ready.rotation.counterClockwise()))
    }

    /** Runs segmentation again after a failure, keeping the rotation and the picked style. */
    fun retry() {
        val ready = state as? Editor.Ready ?: return
        if (ready.saving || ready.cutout !is CutoutState.Failed) return
        segmentJob?.cancel()
        segmentJob = scope.launch(Dispatchers.Main.immediate) { cutOut(ready.source) }
    }

    /**
     * Applies [Editor.Ready.saveAction] to [store], then calls [onSaved]. When the look can't be
     * written it calls [onFailed] and stays open, so the person can try again or pick another style.
     */
    fun save(store: StickerStore, onSaved: () -> Unit, onFailed: () -> Unit) {
        val ready = state as? Editor.Ready ?: return
        if (!ready.canSave) return
        cancel()
        state = ready.copy(saving = true)
        saveJob = scope.launch(Dispatchers.Main.immediate) {
            val saved = when (val action = ready.saveAction) {
                SaveAction.None -> true
                SaveAction.ClearLook -> {
                    withContext(Dispatchers.IO) { store.clearLook(sticker) }
                    true
                }
                is SaveAction.Write -> {
                    val pixels = if (action.style == DIE_CUT && ready.cutout is CutoutState.Done) {
                        renderOrCachedDieCut(ready.cutout.cut, action.turn)
                    } else {
                        ready.previews.getValue(action.style)
                    }
                    withContext(Dispatchers.IO) { store.saveLook(sticker, pixels) } != null
                }
            }
            if (saved) {
                onSaved()
                return@launch
            }
            show(ready)
            onFailed()
            if (ready.cutout is CutoutState.Running) {
                segmentJob = scope.launch(Dispatchers.Main.immediate) { cutOut(ready.source) }
            }
        }
    }

    private fun open() {
        segmentJob = scope.launch(Dispatchers.Main.immediate) {
            val source = withContext(Dispatchers.IO) { StickerStore.decode(sticker.original, maxPx = 1024) }
            if (source == null) {
                state = Editor.Unreadable(sticker)
                return@launch
            }
            val saved = withContext(Dispatchers.IO) { sticker.look?.let { StickerStore.decode(it, maxPx = 1024) } }
            rendered[Style.Original to QuarterTurn.Zero] = source
            if (saved != null) rendered[Style.Saved to QuarterTurn.Zero] = saved
            show(Editor.Ready(sticker, source, saved, CutoutState.Running(SegmentPhase.Finding), previews = emptyMap()))
            cutOut(source)
        }
    }

    private suspend fun cutOut(source: Bitmap) {
        showCutout(CutoutState.Running(SegmentPhase.Finding))
        val segmentation = withContext(Dispatchers.IO) {
            segment(context, source.atLeast(MIN_SEGMENT_SIDE)) {
                withContext(Dispatchers.Main.immediate) { showCutout(CutoutState.Running(SegmentPhase.Downloading)) }
            }
        }
        when (segmentation) {
            is Segmentation.Cut -> {
                val looks = withContext(Dispatchers.Default) {
                    Look.all.associateWith { it.render(segmentation.raster).toBitmap() }
                }
                looks.forEach { (look, bitmap) -> rendered[Style.Styled(look) to QuarterTurn.Zero] = bitmap }
                showCutout(CutoutState.Done(segmentation.raster))
            }
            is Segmentation.Failure -> showCutout(CutoutState.Failed(segmentation))
        }
    }

    private fun showCutout(cutout: CutoutState) {
        val ready = state as? Editor.Ready ?: return
        show(ready.copy(cutout = cutout))
    }

    private fun show(ready: Editor.Ready) {
        dieCutJob?.cancel()
        state = ready.copy(previews = provisionalPreviews(ready.rotation))
        val cut = (ready.cutout as? CutoutState.Done)?.cut ?: return
        if (DIE_CUT to ready.rotation in rendered) return
        dieCutJob = scope.launch(Dispatchers.Main.immediate) {
            val exact = renderOrCachedDieCut(cut, ready.rotation)
            val current = state as? Editor.Ready ?: return@launch
            if (current.rotation != ready.rotation) return@launch
            state = current.copy(previews = current.previews + (DIE_CUT to exact))
        }
    }

    private fun provisionalPreviews(turn: QuarterTurn): Map<Style, Bitmap> = buildMap {
        for (style in listOf(Style.Original) + Look.all.map { Style.Styled(it) } + Style.Saved) {
            val upright = rendered[style to QuarterTurn.Zero] ?: continue
            val turned = rendered[style to turn]
                ?: upright.rotated(turn).also { if (style != DIE_CUT) rendered[style to turn] = it }
            put(style, turned)
        }
    }

    private suspend fun renderOrCachedDieCut(cut: Raster, turn: QuarterTurn): Bitmap = dieCutLock.withLock {
        rendered[DIE_CUT to turn]
            ?: withContext(Dispatchers.Default) { Look.DieCut.render(cut, turn).toBitmap() }
                .also { rendered[DIE_CUT to turn] = it }
    }

    companion object {
        private val DIE_CUT = Style.Styled(Look.DieCut)

        /** Opens an editor on [sticker] and starts segmenting it in [scope]. */
        fun start(context: Context, scope: CoroutineScope, sticker: Sticker): EditorSession {
            val session = EditorSession(sticker, context.applicationContext, scope)
            session.open()
            return session
        }
    }
}

/**
 * The full-screen editor for [session]. Saves or clears the look through [store], then calls [onDone].
 * Close and back do nothing during a save, so [onDone] never runs before the look is on disk.
 */
@Composable
fun EditorRoute(session: EditorSession, store: StickerStore, onDone: () -> Unit) {
    val context = LocalContext.current
    val close = {
        if ((session.state as? Editor.Ready)?.saving != true) {
            session.cancel()
            onDone()
        }
    }
    BackHandler(onBack = close)
    EditorScreen(
        state = session.state,
        onPick = session::pick,
        onRotateLeft = { session.rotate(clockwise = false) },
        onRotateRight = { session.rotate(clockwise = true) },
        onSave = {
            session.save(
                store,
                onSaved = onDone,
                onFailed = { Toast.makeText(context, R.string.save_failed, Toast.LENGTH_LONG).show() },
            )
        },
        onRetry = session::retry,
        onUseOriginal = {
            store.clearLook(session.sticker)
            close()
        },
        onClose = close,
    )
}

@Composable
private fun EditorScreen(
    state: Editor,
    onPick: (Style) -> Unit,
    onRotateLeft: () -> Unit,
    onRotateRight: () -> Unit,
    onSave: () -> Unit,
    onRetry: () -> Unit,
    onUseOriginal: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .safeDrawingPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.look_close))
            }
            Text(
                stringResource(R.string.editor_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            if (state !is Editor.Unreadable) {
                Button(
                    onClick = onSave,
                    enabled = state is Editor.Ready && state.canSave,
                ) { Text(stringResource(R.string.look_save)) }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(24.dp))
                .drawBehind {
                    drawRect(colors.surfaceContainerLowest)
                    val tile = 11.dp.toPx()
                    var row = 0
                    while (row * tile < size.height) {
                        var col = row and 1
                        while (col * tile < size.width) {
                            drawRect(colors.surfaceContainer, Offset(col * tile, row * tile), Size(tile, tile))
                            col += 2
                        }
                        row++
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (state is Editor.Ready) {
                Image(
                    bitmap = state.previews.getValue(state.activeStyle).asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().padding(28.dp),
                    contentScale = ContentScale.Fit,
                )
            }
            val cutout = (state as? Editor.Ready)?.cutout
            if (cutout is CutoutState.Running) {
                // Dim the photo and sweep a soft band of light over it while the cutout runs.
                val sweep by rememberInfiniteTransition(label = "scan").animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(tween(2400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                    label = "scan",
                )
                Box(
                    Modifier.fillMaxSize().background(colors.scrim.copy(alpha = 0.38f)).drawBehind {
                        val band = 90.dp.toPx()
                        val top = (size.height - band) * sweep
                        drawRect(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.White.copy(alpha = 0.35f), Color.Transparent),
                                startY = top,
                                endY = top + band,
                            ),
                            topLeft = Offset(0f, top),
                            size = Size(size.width, band),
                        )
                    }
                )
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
                    shape = CircleShape,
                    color = colors.surfaceContainerLowest,
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.5.dp,
                            trackColor = colors.primaryContainer,
                        )
                        Text(
                            stringResource(
                                if (cutout.phase == SegmentPhase.Downloading) R.string.editor_downloading
                                else R.string.editor_finding
                            ),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }

        if (state is Editor.Ready) {
            Surface(
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp),
                shape = CircleShape,
                color = colors.surfaceContainerLowest,
                border = BorderStroke(1.dp, colors.outlineVariant),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onRotateLeft, enabled = !state.saving) {
                        Icon(painterResource(R.drawable.ic_ed_rotate_left), contentDescription = stringResource(R.string.editor_rotate_left))
                    }
                    if (state.rotation != QuarterTurn.Zero) {
                        Text(
                            "${state.rotation.degrees}°",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    IconButton(onClick = onRotateRight, enabled = !state.saving) {
                        Icon(painterResource(R.drawable.ic_ed_rotate_right), contentDescription = stringResource(R.string.editor_rotate_right))
                    }
                }
            }
        }

        when (state) {
            is Editor.Loading -> PlaceholderTiles()
            is Editor.Unreadable -> FailureCard(R.string.look_unreadable, R.string.look_unreadable_body) {
                TextButton(onClick = onClose) { Text(stringResource(R.string.look_close)) }
            }
            is Editor.Ready -> when (val cutout = state.cutout) {
                is CutoutState.Running -> {
                    if (cutout.phase == SegmentPhase.Downloading) {
                        Text(
                            stringResource(R.string.editor_downloading_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp),
                        )
                    }
                    PlaceholderTiles()
                }
                is CutoutState.Done -> Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    state.previews.forEach { (style, bitmap) ->
                        StyleTile(
                            label = when (style) {
                                Style.Original -> R.string.style_original
                                Style.Saved -> R.string.style_saved
                                is Style.Styled -> when (style.look) {
                                    Look.Cutout -> R.string.look_cutout
                                    Look.DieCut -> R.string.look_white_border
                                }
                            },
                            image = bitmap,
                            crop = style == Style.Original,
                            selected = style == state.activeStyle,
                            sending = style == state.sending && state.rotation == QuarterTurn.Zero,
                            onClick = { onPick(style) },
                        )
                    }
                }
                is CutoutState.Failed -> {
                    val (title, body) = when (cutout.why) {
                        Segmentation.Failure.NoSubject -> R.string.look_no_subject to R.string.look_no_subject_body
                        Segmentation.Failure.ModelUnavailable -> R.string.look_model_unavailable to R.string.look_model_unavailable_body
                        Segmentation.Failure.Crashed -> R.string.look_crashed to R.string.look_crashed_body
                    }
                    FailureCard(title, body) {
                        if (state.sticker.look != null) {
                            TextButton(onClick = onUseOriginal, enabled = !state.saving) { Text(stringResource(R.string.look_use_original)) }
                        } else {
                            TextButton(onClick = onClose, enabled = !state.saving) { Text(stringResource(R.string.look_close)) }
                        }
                        if (cutout.why.retryable) {
                            Button(
                                onClick = onRetry,
                                enabled = !state.saving,
                                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                Text(stringResource(R.string.editor_try_again))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaceholderTiles() {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp).alpha(0.6f),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        listOf(R.string.style_original, R.string.look_cutout, R.string.look_white_border).forEach { label ->
            StyleTile(label, image = null, crop = false, selected = false, sending = false, onClick = null)
        }
    }
}

@Composable
private fun FailureCard(title: Int, body: Int, actions: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.ic_ed_content_cut), contentDescription = null, modifier = Modifier.size(20.dp))
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium.copy(fontFamily = Bricolage, fontWeight = FontWeight.Bold))
            }
            Text(stringResource(body), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                content = actions,
            )
        }
    }
}

/**
 * One style in the picker row: a square thumbnail over its [label]. With [image] null it is an
 * empty placeholder. [crop] fills the square (for the photo); looks are fitted with room around them.
 */
@Composable
private fun RowScope.StyleTile(
    label: Int,
    image: Bitmap?,
    crop: Boolean,
    selected: Boolean,
    sending: Boolean,
    onClick: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val tileShape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .weight(1f)
            .then(
                if (onClick != null) Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                else Modifier
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(tileShape)
                .background(colors.surfaceContainer)
                .then(if (selected) Modifier.border(3.dp, colors.primary, tileShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (image != null) {
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = null,
                    modifier = if (crop) Modifier.fillMaxSize() else Modifier.fillMaxSize(0.74f),
                    contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
                )
            }
            if (selected) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).background(colors.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.onPrimary, modifier = Modifier.size(16.dp))
                }
            }
            if (sending) {
                Text(
                    stringResource(R.string.look_sending).uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.03.em,
                    ),
                    color = colors.onSurface,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .background(colors.surfaceContainerLowest, RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 3.dp),
                )
            }
        }
        Text(
            stringResource(label),
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

private const val TAG = "stickerboard"
private const val MIN_SEGMENT_SIDE = 512

private fun moduleStillDownloading(error: Throwable): Boolean {
    var cur: Throwable? = error
    while (cur != null) {
        val msg = cur.message.orEmpty()
        if (msg.contains("Please wait", ignoreCase = true) ||
            msg.contains("optional module", ignoreCase = true)
        ) {
            return true
        }
        cur = cur.cause
    }
    return false
}

private fun <T> awaitIo(task: Task<T>): T {
    try {
        return Tasks.await(task)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException()
    }
}

private fun Bitmap.toRaster(): Raster {
    val src = if (config == Bitmap.Config.ARGB_8888) this else copy(Bitmap.Config.ARGB_8888, false) ?: this
    val pixels = IntArray(src.width * src.height)
    src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
    return Raster(src.width, src.height, pixels)
}

private fun Raster.toBitmap(): Bitmap =
    Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)

private fun Bitmap.rotated(turn: QuarterTurn): Bitmap {
    if (turn == QuarterTurn.Zero) return this
    val matrix = Matrix().apply { postRotate(turn.degrees.toFloat()) }
    return Bitmap.createBitmap(this, 0, 0, width, height, matrix, false)
}

private fun Bitmap.atLeast(minSide: Int): Bitmap {
    val min = minOf(width, height)
    if (min >= minSide) return this
    val scale = minSide.toFloat() / min
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(this, w, h, true)
}
