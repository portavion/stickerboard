package com.portavion.stickerboard

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Segmentation {
    data class Cut(val raster: Raster) : Segmentation
    sealed interface Failure : Segmentation {
        val retryable: Boolean

        data object NoSubject : Failure {
            override val retryable: Boolean = false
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

/** What saving does to the look on disk. */
sealed interface SaveAction {
    /** The keyboard already sends this. */
    data object None : SaveAction

    /** The effect is still locked. It can be previewed but not saved. */
    data object Locked : SaveAction

    /** Deletes the saved look, so the keyboard sends the original file. */
    data object ClearLook : SaveAction

    /** Writes [style] as the saved look. */
    data class Write(val style: Style) : SaveAction
}

/**
 * What saving [chosen] takes, given whether the sticker already has a saved look and saved [savedFx].
 * With [photoEdited] or an active [fx], even [Style.Original] is written because the output differs
 * from the original file. A locked [fx] is never written, which [isFxUnlocked] false says.
 */
fun resolveSaveAction(
    hasSavedLook: Boolean,
    chosen: Style,
    photoEdited: Boolean,
    fx: StickerFx = StickerFx.None,
    savedFx: StickerFx = StickerFx.None,
    isFxUnlocked: Boolean = true,
): SaveAction {
    val sending = if (hasSavedLook) Style.Saved else Style.Original
    return when {
        !isFxUnlocked -> SaveAction.Locked
        photoEdited -> SaveAction.Write(chosen)
        chosen == sending && fx == savedFx -> SaveAction.None
        chosen == Style.Original && fx == StickerFx.None -> SaveAction.ClearLook
        else -> SaveAction.Write(chosen)
    }
}

/** How far the cutout has got. The photo can be saved in every one of these. */
sealed interface CutoutState {
    /** Opened straight on a saved sticker without running a fresh cutout. */
    data object Idle : CutoutState
    data object Running : CutoutState
    data class Done(val cut: Raster) : CutoutState
    data class Failed(val why: Segmentation.Failure) : CutoutState
}

/** The two stages of an open editor. */
sealed interface EditorStep {
    /** Cropping, turning and flipping the original. [photo] is the original in [edit]'s orientation, uncropped. */
    data class Adjust(val edit: PhotoEdit, val photo: Bitmap) : EditorStep

    /**
     * Picking a style for the photo with [appliedEdit] applied. [previews] holds every style on offer,
     * in display order. [Style.Original] is always there, and [Style.Saved] only for an unedited photo.
     * [chosen] is null until the person picks a style.
     */
    data class StyleStage(
        val appliedEdit: PhotoEdit,
        val cutout: CutoutState,
        val previews: Map<Style, Bitmap>,
        val chosen: Style? = null,
        val fx: StickerFx = StickerFx.None,
        val saving: Boolean = false,
    ) : EditorStep {
        /** The style on the stage: the pick, else the saved look, else White border once it is ready. */
        val activeStyle: Style
            get() = chosen?.takeIf { it in previews } ?: when {
                Style.Saved in previews -> Style.Saved
                cutout is CutoutState.Done -> Style.Styled(Look.DieCut)
                else -> Style.Original
            }
    }
}

/** The editor screen's whole state. The UI renders it and nothing else. */
sealed interface Editor {
    val sticker: Sticker

    /** Whether the segmentation model should stay loaded in memory for this state. */
    val needsCutoutModel: Boolean
        get() = when (this) {
            is Loading -> sticker.look == null
            is Unreadable -> false
            is Ready -> when (step) {
                is EditorStep.Adjust -> true
                is EditorStep.StyleStage -> step.cutout !is CutoutState.Idle
            }
        }

    /** The original is still decoding. */
    data class Loading(override val sticker: Sticker) : Editor

    /** The original can't be decoded, so there is nothing to edit. */
    data class Unreadable(override val sticker: Sticker) : Editor

    /** The original is decoded and [step] is on screen. */
    data class Ready(
        override val sticker: Sticker,
        val source: Bitmap,
        val saved: Bitmap?,
        val step: EditorStep,
    ) : Editor {
        /** The style the keyboard sends today. */
        val sending: Style get() = if (sticker.look == null) Style.Original else Style.Saved

        /** What saving does now, given what [entitlements] unlock. */
        fun saveAction(entitlements: FxEntitlements): SaveAction = when (step) {
            is EditorStep.Adjust -> SaveAction.None
            is EditorStep.StyleStage ->
                resolveSaveAction(
                    sticker.look != null,
                    step.activeStyle,
                    photoEdited = !step.appliedEdit.isIdentity,
                    fx = step.fx,
                    savedFx = sticker.fx,
                    isFxUnlocked = entitlements.isUnlocked(step.fx),
                )
        }

        val saving: Boolean get() = step is EditorStep.StyleStage && step.saving

        /** Whether Save has something to do that [entitlements] allow. */
        fun canSave(entitlements: FxEntitlements): Boolean = !saving && when (saveAction(entitlements)) {
            SaveAction.None, SaveAction.Locked -> false
            SaveAction.ClearLook, is SaveAction.Write -> true
        }
    }
}

/** Cuts the subject out of [source] using the bundled on-device segmentation model. */
suspend fun segment(context: Context, source: Bitmap): Segmentation =
    CutoutModel.segment(context, source)

/** One open editor: the sticker being edited, its [Editor] state, and the jobs that feed it. */
class EditorSession private constructor(
    val sticker: Sticker,
    private val context: Context,
    private val scope: CoroutineScope,
    private val initialFx: StickerFx?,
) {
    var state: Editor by mutableStateOf(Editor.Loading(sticker))
        private set

    private var segmentJob: Job? = null
    private var saveJob: Job? = null
    private var leftStyles: EditorStep.StyleStage? = null
    private val oriented = HashMap<Orientation, Bitmap>()

    /** Stops everything still running. */
    fun cancel() {
        segmentJob?.cancel()
        saveJob?.cancel()
    }

    /** Replaces the photo edit with what [change] makes of it. */
    fun edit(change: (PhotoEdit) -> PhotoEdit) {
        val ready = state as? Editor.Ready ?: return
        val adjust = ready.step as? EditorStep.Adjust ?: return
        state = ready.copy(step = adjustStep(ready.source, change(adjust.edit)))
    }

    /** Applies the photo edit and cuts out the result, or shows the last cutout again when the photo is the same. */
    fun proceedToStyles() {
        val ready = state as? Editor.Ready ?: return
        val edit = (ready.step as? EditorStep.Adjust)?.edit ?: return
        val left = leftStyles
        if (left != null &&
            left.cutout !is CutoutState.Idle &&
            left.cutout !is CutoutState.Running &&
            left.appliedEdit.orientation == edit.orientation &&
            left.appliedEdit.crop == edit.crop
        ) {
            state = ready.copy(step = left.copy(appliedEdit = edit))
            return
        }
        val previews = buildMap {
            put(Style.Original, orientedPhoto(ready.source, edit.orientation).applyCrop(edit.crop))
            if (edit.isIdentity && ready.saved != null) put(Style.Saved, ready.saved)
        }
        state = ready.copy(
            step = EditorStep.StyleStage(
                edit,
                CutoutState.Running,
                previews,
                chosen = left?.chosen,
                fx = left?.fx ?: initialFx ?: sticker.fx,
            )
        )
        startCutout()
    }

    /** Goes to the photo edit, stopping a cutout that is still running. */
    fun backToAdjust() {
        val ready = state as? Editor.Ready ?: return
        val styles = ready.step as? EditorStep.StyleStage ?: return
        if (styles.saving) return
        segmentJob?.cancel()
        leftStyles = if (styles.cutout is CutoutState.Idle) {
            leftStyles?.copy(fx = styles.fx, chosen = styles.chosen) ?: styles
        } else {
            styles
        }
        state = ready.copy(step = adjustStep(ready.source, styles.appliedEdit))
    }

    /** Returns from photo editing to the saved sticker without running a fresh cutout. */
    fun backToSaved() {
        val ready = state as? Editor.Ready ?: return
        val saved = ready.saved ?: return
        if (ready.step !is EditorStep.Adjust) return
        state = ready.copy(
            step = savedStyleStep(
                ready.source,
                saved,
                fx = leftStyles?.fx ?: initialFx ?: sticker.fx,
                chosen = leftStyles?.chosen,
            )
        )
    }

    /** Puts [style] on the stage. */
    fun pick(style: Style) = updateStyles { if (it.saving) it else it.copy(chosen = style) }

    /** Applies [fx] to the live preview and save output. */
    fun pickFx(fx: StickerFx) = updateStyles { if (it.saving) it else it.copy(fx = fx) }

    /** Runs segmentation again after a failure, keeping the picked style. */
    fun retry() {
        val styles = (state as? Editor.Ready)?.step as? EditorStep.StyleStage ?: return
        if (styles.saving || styles.cutout !is CutoutState.Failed) return
        updateStyles { it.copy(cutout = CutoutState.Running) }
        startCutout()
    }

    /**
     * Applies [Editor.Ready.saveAction] to [store], then calls [onSaved]. When the look can't be
     * written it calls [onFailed] and stays open, so the person can try again or pick another style.
     * Does nothing while [entitlements] leave the picked effect locked.
     */
    fun save(store: StickerStore, entitlements: FxEntitlements, onSaved: () -> Unit, onFailed: () -> Unit) {
        val ready = state as? Editor.Ready ?: return
        val styles = ready.step as? EditorStep.StyleStage ?: return
        if (!ready.canSave(entitlements)) return
        cancel()
        updateStyles { it.copy(saving = true) }
        saveJob = scope.launch(Dispatchers.Main.immediate) {
            val saved = when (val action = ready.saveAction(entitlements)) {
                SaveAction.None -> true
                SaveAction.Locked -> false
                SaveAction.ClearLook -> {
                    withContext(Dispatchers.IO) { store.clearLook(sticker) }
                    true
                }
                is SaveAction.Write -> {
                    val pixels = styles.previews.getValue(action.style)
                    withContext(Dispatchers.IO) { store.saveLook(sticker, pixels, styles.fx) } != null
                }
            }
            if (saved) {
                onSaved()
                return@launch
            }
            updateStyles { it.copy(saving = false) }
            onFailed()
            if (styles.cutout is CutoutState.Running) startCutout()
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
            val step = if (saved != null) {
                savedStyleStep(source, saved, initialFx ?: sticker.fx)
            } else {
                adjustStep(source, PhotoEdit())
            }
            state = Editor.Ready(sticker, source, saved, step)
            if (initialFx != null && saved == null) proceedToStyles()
        }
    }

    private fun startCutout() {
        val styles = (state as? Editor.Ready)?.step as? EditorStep.StyleStage ?: return
        val prepared = styles.previews.getValue(Style.Original)
        segmentJob = scope.launch(Dispatchers.Main.immediate) {
            when (val segmentation = segment(context, prepared)) {
                is Segmentation.Cut -> {
                    val looks = withContext(Dispatchers.Default) {
                        Look.all.associate { Style.Styled(it) to it.render(segmentation.raster).toBitmap() }
                    }
                    updateStyles {
                        val saved = it.previews.filterKeys { style -> style == Style.Saved }
                        it.copy(
                            cutout = CutoutState.Done(segmentation.raster),
                            previews = mapOf(Style.Original to prepared) + looks + saved,
                        )
                    }
                }
                is Segmentation.Failure -> updateStyles { it.copy(cutout = CutoutState.Failed(segmentation)) }
            }
        }
    }

    private fun updateStyles(change: (EditorStep.StyleStage) -> EditorStep.StyleStage) {
        val ready = state as? Editor.Ready ?: return
        val styles = ready.step as? EditorStep.StyleStage ?: return
        state = ready.copy(step = change(styles))
    }

    private fun adjustStep(source: Bitmap, edit: PhotoEdit) =
        EditorStep.Adjust(edit, orientedPhoto(source, edit.orientation))

    private fun savedStyleStep(
        source: Bitmap,
        saved: Bitmap,
        fx: StickerFx,
        chosen: Style? = null,
    ) = EditorStep.StyleStage(
        appliedEdit = PhotoEdit(),
        cutout = CutoutState.Idle,
        previews = mapOf(Style.Saved to saved, Style.Original to source),
        chosen = chosen?.takeIf { it == Style.Saved || it == Style.Original },
        fx = fx,
    )

    private fun orientedPhoto(source: Bitmap, orientation: Orientation): Bitmap =
        oriented.getOrPut(orientation) { source.applyOrientation(orientation) }

    companion object {
        /**
         * Opens an editor on [sticker] and decodes it in [scope]. With [initialFx] it opens straight
         * on the styles with that effect picked, instead of on the photo edit or the saved effect.
         */
        fun start(
            context: Context,
            scope: CoroutineScope,
            sticker: Sticker,
            initialFx: StickerFx? = null,
        ): EditorSession {
            val session = EditorSession(sticker, context.applicationContext, scope, initialFx)
            session.open()
            return session
        }
    }
}

/**
 * The full-screen editor for [session]. Saves or clears the look through [store], then calls [onDone].
 * Close and back do nothing during a save, so [onDone] never runs before the look is on disk.
 * Back on the styles returns to the photo edit. Effects that [entitlements] leave locked play on the
 * stage but can't be saved until [onUnlockFx] or [onUnlockPack] unlocks them.
 */
@Composable
fun EditorRoute(
    session: EditorSession,
    store: StickerStore,
    entitlements: FxEntitlements,
    onUnlockFx: (StickerFx) -> Unit,
    onUnlockPack: (FxPack) -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    var packSheet by remember { mutableStateOf<FxPack?>(null) }
    val close = {
        if ((session.state as? Editor.Ready)?.saving != true) {
            session.cancel()
            onDone()
        }
    }
    BackHandler {
        val ready = session.state as? Editor.Ready
        when (val step = ready?.step) {
            is EditorStep.StyleStage ->
                if (step.cutout is CutoutState.Idle) close() else session.backToAdjust()
            is EditorStep.Adjust ->
                if (ready.saved != null) session.backToSaved() else close()
            null -> close()
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .safeDrawingPadding()
    ) {
        val state = session.state
        if (state is Editor.Loading && state.sticker.look != null) {
            TopBar(
                title = R.string.editor_edit_sticker,
                navigation = {
                    IconButton(onClick = close) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.look_close))
                    }
                },
            ) {
                Button(onClick = {}, enabled = false) { Text(stringResource(R.string.look_save)) }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .drawBehind { drawCheckerboard(colors.surfaceContainerLowest, colors.surfaceContainer) }
            )
            return@Column
        }
        val step = (state as? Editor.Ready)?.step
        if (state is Editor.Ready && step is EditorStep.StyleStage) {
            val savedView = step.cutout is CutoutState.Idle
            TopBar(
                title = if (savedView) R.string.editor_edit_sticker else R.string.editor_title,
                navigation = {
                    if (savedView) {
                        IconButton(onClick = close, enabled = !step.saving) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.look_close))
                        }
                    } else {
                        IconButton(onClick = session::backToAdjust, enabled = !step.saving) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.editor_back_to_edit))
                        }
                    }
                },
            ) {
                Button(
                    onClick = {
                        session.save(
                            store,
                            entitlements,
                            onSaved = onDone,
                            onFailed = { Toast.makeText(context, R.string.save_failed, Toast.LENGTH_LONG).show() },
                        )
                    },
                    enabled = state.canSave(entitlements),
                ) { Text(stringResource(R.string.look_save)) }
            }
            StyleStage(
                step,
                sending = state.sending,
                savedFx = state.sticker.fx,
                entitlements = entitlements,
                onUnlockFx = onUnlockFx,
                onOpenPack = { packSheet = it },
                onPick = session::pick,
                onPickFx = session::pickFx,
                onRetry = session::retry,
                onEditPhoto = session::backToAdjust,
                onUseOriginal = {
                    store.clearLook(session.sticker)
                    close()
                },
            )
            packSheet?.let { pack ->
                PackDetailSheet(
                    pack = pack,
                    entitlements = entitlements,
                    preview = step.previews.getValue(step.activeStyle),
                    onUnlockPack = {
                        onUnlockPack(it)
                        packSheet = null
                    },
                    onTryInEditor = {
                        session.pickFx(it)
                        packSheet = null
                    },
                    onDismiss = { packSheet = null },
                    initialFx = step.fx.takeIf { it in pack.items } ?: pack.items.first(),
                )
            }
            return@Column
        }

        val canBackToSaved = state is Editor.Ready && state.saved != null
        TopBar(
            title = R.string.editor_edit_photo,
            navigation = {
                if (canBackToSaved) {
                    IconButton(onClick = session::backToSaved) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.editor_back_to_sticker))
                    }
                } else {
                    IconButton(onClick = close) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.look_close))
                    }
                }
            },
        ) {
            if (state !is Editor.Unreadable) {
                Button(onClick = session::proceedToStyles, enabled = step != null) { Text(stringResource(R.string.editor_next)) }
            }
        }
        val stage = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)
        if (step is EditorStep.Adjust) {
            CropStage(
                bitmap = step.photo,
                crop = step.edit.crop,
                aspectRatio = step.edit.aspect.ratio,
                enabled = true,
                onCropChange = { crop -> session.edit { it.withCrop(crop) } },
                modifier = stage,
            )
        } else {
            Box(stage.background(colorResource(R.color.sb_crop_stage), RoundedCornerShape(24.dp)))
        }
        if (state is Editor.Unreadable) {
            FailureCard(R.string.look_unreadable, R.string.look_unreadable_body) {
                TextButton(onClick = close) { Text(stringResource(R.string.look_close)) }
            }
        } else {
            AdjustControls(
                edit = (step as? EditorStep.Adjust)?.edit ?: PhotoEdit(),
                source = (state as? Editor.Ready)?.source,
                onEdit = session::edit,
            )
        }
    }
}

@Composable
internal fun TopBar(title: Int, navigation: @Composable () -> Unit, action: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        navigation()
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        action()
    }
}

/** Crop shapes over the turn, flip and reset buttons. Disabled while [source] is null. */
@Composable
private fun AdjustControls(edit: PhotoEdit, source: Bitmap?, onEdit: ((PhotoEdit) -> PhotoEdit) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val enabled = source != null
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AspectPreset.entries.forEach { preset ->
                FilterChip(
                    selected = preset == edit.aspect,
                    onClick = { if (source != null) onEdit { it.withAspect(preset, source.width, source.height) } },
                    label = {
                        Text(
                            stringResource(
                                when (preset) {
                                    AspectPreset.Free -> R.string.aspect_free
                                    AspectPreset.Square -> R.string.aspect_square
                                    AspectPreset.Wide4x3 -> R.string.aspect_wide
                                    AspectPreset.Tall3x4 -> R.string.aspect_tall
                                }
                            )
                        )
                    },
                    enabled = enabled,
                    shape = CircleShape,
                )
            }
        }
        Surface(
            shape = CircleShape,
            color = colors.surfaceContainerLowest,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { onEdit(PhotoEdit::rotateCounterClockwise) }, enabled = enabled) {
                    Icon(painterResource(R.drawable.ic_ed_rotate_left), contentDescription = stringResource(R.string.editor_rotate_left))
                }
                IconButton(onClick = { onEdit(PhotoEdit::rotateClockwise) }, enabled = enabled) {
                    Icon(painterResource(R.drawable.ic_ed_rotate_right), contentDescription = stringResource(R.string.editor_rotate_right))
                }
                IconButton(onClick = { onEdit(PhotoEdit::flipHorizontal) }, enabled = enabled) {
                    Icon(painterResource(R.drawable.ic_ed_flip_horizontal), contentDescription = stringResource(R.string.editor_flip))
                }
                TextButton(onClick = { onEdit(PhotoEdit::reset) }, enabled = !edit.isIdentity) {
                    Text(stringResource(R.string.editor_reset))
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.StyleStage(
    step: EditorStep.StyleStage,
    sending: Style,
    savedFx: StickerFx,
    entitlements: FxEntitlements,
    onUnlockFx: (StickerFx) -> Unit,
    onOpenPack: (FxPack) -> Unit,
    onPick: (Style) -> Unit,
    onPickFx: (StickerFx) -> Unit,
    onRetry: () -> Unit,
    onEditPhoto: () -> Unit,
    onUseOriginal: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val activeBitmap = step.previews.getValue(step.activeStyle)
    val fxLocked = !entitlements.isUnlocked(step.fx)
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(24.dp))
            .drawBehind { drawCheckerboard(colors.surfaceContainerLowest, colors.surfaceContainer) },
        contentAlignment = Alignment.Center,
    ) {
        if (step.fx == StickerFx.None) {
            Image(
                bitmap = activeBitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().padding(28.dp),
                contentScale = ContentScale.Fit,
            )
        } else {
            LiveFx(
                activeBitmap,
                step.fx,
                Modifier
                    .fillMaxSize()
                    .padding(18.dp)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(18.dp)),
            )
        }
        if (fxLocked) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                Text(
                    stringResource(R.string.editor_fx_previewing, stringResource(step.fx.labelRes)),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                )
            }
        }
        if (step.saving) {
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
                        stringResource(R.string.editor_saving),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
        if (step.cutout is CutoutState.Running) {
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
                        stringResource(R.string.editor_finding),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }

    if (fxLocked) {
        UnlockBar(step.fx, onUnlock = { onUnlockFx(step.fx) }, onOpenPack = onOpenPack)
    }
    when (val cutout = step.cutout) {
        is CutoutState.Running -> PlaceholderTiles()
        is CutoutState.Idle, is CutoutState.Done -> Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FxPickerRow(
                selected = step.fx,
                entitlements = entitlements,
                enabled = !step.saving,
                onPick = onPickFx,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .then(if (cutout is CutoutState.Done) Modifier.selectableGroup() else Modifier),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                step.previews.forEach { (style, bitmap) ->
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
                        selected = style == step.activeStyle,
                        sending = style == sending && step.appliedEdit.isIdentity && step.fx == savedFx,
                        onClick = { onPick(style) },
                    )
                }
                if (cutout is CutoutState.Idle) {
                    ActionTile(
                        label = R.string.editor_edit_photo,
                        enabled = !step.saving,
                        onClick = onEditPhoto,
                    )
                }
            }
        }
        is CutoutState.Failed -> {
            val (title, body) = when (cutout.why) {
                Segmentation.Failure.NoSubject -> R.string.look_no_subject to R.string.look_no_subject_body
                Segmentation.Failure.Crashed -> R.string.look_crashed to R.string.look_crashed_body
            }
            FailureCard(title, body) {
                if (sending == Style.Saved) {
                    TextButton(onClick = onUseOriginal, enabled = !step.saving) { Text(stringResource(R.string.look_use_original)) }
                }
                if (cutout.why.retryable) {
                    TextButton(onClick = onEditPhoto, enabled = !step.saving) { Text(stringResource(R.string.editor_edit_photo)) }
                    Button(
                        onClick = onRetry,
                        enabled = !step.saving,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.editor_try_again))
                    }
                } else {
                    Button(onClick = onEditPhoto, enabled = !step.saving) { Text(stringResource(R.string.editor_edit_photo)) }
                }
            }
        }
    }
}

/** Offers the previewed, still locked [fx] on its own or, when it has one, with its pack. */
@Composable
private fun UnlockBar(fx: StickerFx, onUnlock: () -> Unit, onOpenPack: (FxPack) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pack = FxCatalog.packFor(fx)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.primaryContainer)
            .padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.editor_fx_unlock, fxName(fx)),
                style = MaterialTheme.typography.titleSmall,
                color = colors.onPrimaryContainer,
            )
            Text(
                if (pack == null) stringResource(R.string.editor_fx_free)
                else stringResource(R.string.editor_fx_free_or_pack, stringResource(pack.titleRes)),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onPrimaryContainer.copy(alpha = 0.8f),
            )
        }
        val padding = PaddingValues(horizontal = 14.dp)
        if (pack != null) {
            Button(
                onClick = { onOpenPack(pack) },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = colors.onTertiary),
                contentPadding = padding,
            ) { Text(stringResource(R.string.editor_fx_pack)) }
        }
        Button(onClick = onUnlock, contentPadding = padding) { Text(stringResource(R.string.editor_fx_get_free)) }
    }
}

@Composable
private fun FxPickerRow(
    selected: StickerFx,
    entitlements: FxEntitlements,
    enabled: Boolean,
    onPick: (StickerFx) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        (listOf(StickerFx.None) + FxCatalog.products.map { it.fx }).forEach { fx ->
            val locked = !entitlements.isUnlocked(fx)
            FilterChip(
                selected = fx == selected,
                onClick = { onPick(fx) },
                enabled = enabled,
                shape = CircleShape,
                leadingIcon = if (locked) {
                    { Icon(Icons.Rounded.Lock, stringResource(R.string.editor_fx_locked), Modifier.size(14.dp)) }
                } else {
                    null
                },
                colors = if (locked) {
                    FilterChipDefaults.filterChipColors(
                        containerColor = colors.surfaceContainer,
                        labelColor = colors.onSurfaceVariant,
                        iconColor = colors.onSurfaceVariant,
                    )
                } else {
                    FilterChipDefaults.filterChipColors()
                },
                label = { Text(fxName(fx)) },
            )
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
internal fun FailureCard(title: Int, body: Int, actions: @Composable () -> Unit) {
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
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { actions() }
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

@Composable
private fun RowScope.ActionTile(
    label: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tileShape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .weight(1f)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier.alpha(0.5f)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(tileShape)
                .background(colors.surfaceContainerLowest)
                .border(1.dp, colors.outlineVariant, tileShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(colors.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_ed_content_cut),
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(22.dp),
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

private fun Raster.toBitmap(): Bitmap =
    Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
