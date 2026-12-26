package com.portavion.stickerboard

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One open shop: the sticker every animation is previewed on, the filter, and the open sheet. */
class ShopSession private constructor(
    /** The stickers on offer to preview on. Empty when the library has none that can be animated. */
    val previewStickers: List<Sticker>,
    initialSticker: Sticker?,
    initialBitmap: Bitmap,
    initialSheet: ShopSheet?,
    private val scope: CoroutineScope,
) {
    /** The sticker the previews use, or null while they use the built-in mascot. */
    var activePreviewSticker: Sticker? by mutableStateOf(initialSticker)
        private set

    /** The pixels of [activePreviewSticker], or the mascot's. */
    var activePreviewBitmap: Bitmap by mutableStateOf(initialBitmap)
        private set

    /** Which products are listed. */
    var filter: FxStoreFilter by mutableStateOf(FxStoreFilter.All)

    /** The open detail sheet, or null. */
    var sheet: ShopSheet? by mutableStateOf(initialSheet)

    /** A still of each animation on [activePreviewBitmap]. An animation is missing until its still is baked. */
    var thumbnails: Map<StickerFx, Bitmap> by mutableStateOf(emptyMap())
        private set

    private var previewJob: Job? = null
    private val baker = FxBaker()

    // An EGL context stays bound to the thread that made it current, so every bake runs on one thread.
    private val bakeExecutor = Executors.newSingleThreadExecutor()
    private val bakeDispatcher = bakeExecutor.asCoroutineDispatcher()
    private val scopeEnd = scope.coroutineContext.job.invokeOnCompletion { releaseBaker() }

    /** Previews every animation on [sticker]. Does nothing when its file can't be read. */
    fun pickPreviewSticker(sticker: Sticker) {
        if (sticker == activePreviewSticker) return
        previewJob?.cancel()
        previewJob = scope.launch(Dispatchers.Main.immediate) {
            val bitmap = withContext(Dispatchers.IO) { StickerStore.decode(sticker.sent, PREVIEW_PX) }
            if (bitmap != null) {
                activePreviewSticker = sticker
                activePreviewBitmap = bitmap
                thumbnails = emptyMap()
            }
            bakeMissingThumbnails()
        }
    }

    /** Stops baking and frees the GPU. */
    fun cancel() {
        previewJob?.cancel()
        scopeEnd.dispose()
        releaseBaker()
    }

    private suspend fun bakeMissingThumbnails() {
        for (fx in FxCatalog.products.map { it.fx } - thumbnails.keys) {
            val still = withContext(bakeDispatcher) {
                baker.bakePreviewFrame(activePreviewBitmap, fx, THUMBNAIL_PX, THUMBNAIL_LOOP_T)
            } ?: continue
            thumbnails = thumbnails + (fx to still)
        }
    }

    private fun releaseBaker() {
        if (bakeExecutor.isShutdown) return
        bakeExecutor.execute { baker.release() }
        bakeExecutor.shutdown()
    }

    companion object {
        private const val PREVIEW_PX = 512
        private const val THUMBNAIL_PX = 192
        private const val THUMBNAIL_LOOP_T = 0.33f
        private const val MAX_PREVIEW_STICKERS = 4

        /**
         * Opens the shop on [initialSheet], previewing on the first of [stickers] that isn't a GIF.
         * Finished stickers go before plain photos, because effects follow the cut-out shape.
         */
        fun start(scope: CoroutineScope, stickers: List<Sticker>, initialSheet: ShopSheet? = null): ShopSession {
            val offered = stickers.filter { it.editable }.sortedBy { it.look == null }.take(MAX_PREVIEW_STICKERS)
            val first = offered.firstNotNullOfOrNull { sticker ->
                StickerStore.decode(sticker.sent, PREVIEW_PX)?.let { sticker to it }
            }
            val session = ShopSession(offered, first?.first, first?.second ?: mascotBitmap(PREVIEW_PX), initialSheet, scope)
            session.previewJob = scope.launch(Dispatchers.Main.immediate) { session.bakeMissingThumbnails() }
            return session
        }
    }
}

/**
 * The full-screen animation shop for [session]. [onTryInEditor] gets the animation to open the editor
 * with. Back closes the open sheet first, then calls [onClose].
 */
@Composable
fun ShopRoute(
    session: ShopSession,
    entitlements: FxEntitlements,
    snackbar: SnackbarHostState,
    onUnlockFx: (StickerFx) -> Unit,
    onUnlockPack: (FxPack) -> Unit,
    onTryInEditor: (StickerFx) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler { if (session.sheet != null) session.sheet = null else onClose() }
    val colors = MaterialTheme.colorScheme
    val packs = when (session.filter) {
        FxStoreFilter.All, FxStoreFilter.Packs -> FxCatalog.packs
        FxStoreFilter.Singles -> emptyList()
        FxStoreFilter.Owned -> FxCatalog.packs.filter(entitlements::isPackUnlocked)
    }
    val singles = when (session.filter) {
        FxStoreFilter.All, FxStoreFilter.Singles -> FxCatalog.storeProducts
        FxStoreFilter.Packs -> emptyList()
        FxStoreFilter.Owned -> FxCatalog.products.filter { entitlements.isUnlocked(it.fx) }
    }
    Box(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
        Column(Modifier.fillMaxSize()) {
            TopBar(
                title = R.string.shop_title,
                navigation = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.shop_back))
                    }
                },
            ) {
                ShopTag(stringResource(R.string.shop_beta_badge), colors.tertiary, colors.onTertiary)
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (session.previewStickers.isNotEmpty()) {
                    item(key = "preview", span = { GridItemSpan(maxLineSpan) }) {
                        PreviewStrip(session.previewStickers, session.activePreviewSticker, session::pickPreviewSticker)
                    }
                }
                item(key = "filters", span = { GridItemSpan(maxLineSpan) }) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FxStoreFilter.entries.forEach { filter ->
                            FilterChip(
                                selected = filter == session.filter,
                                onClick = { session.filter = filter },
                                shape = CircleShape,
                                label = {
                                    Text(
                                        stringResource(
                                            when (filter) {
                                                FxStoreFilter.All -> R.string.shop_filter_all
                                                FxStoreFilter.Packs -> R.string.shop_filter_packs
                                                FxStoreFilter.Singles -> R.string.shop_filter_singles
                                                FxStoreFilter.Owned -> R.string.shop_filter_owned
                                            }
                                        )
                                    )
                                },
                            )
                        }
                    }
                }
                if (packs.isNotEmpty()) {
                    item(key = "packs", span = { GridItemSpan(maxLineSpan) }) { SectionTitle(R.string.shop_packs) }
                    items(packs, key = { "pack/${it.id}" }, span = { GridItemSpan(maxLineSpan) }) { pack ->
                        PackCard(
                            pack = pack,
                            entitlements = entitlements,
                            still = { session.thumbnails[it] ?: session.activePreviewBitmap },
                            onOpen = { session.sheet = ShopSheet.Pack(pack) },
                            onUnlock = { onUnlockPack(pack) },
                            onTryInEditor = { onTryInEditor(pack.items.first()) },
                        )
                    }
                }
                if (singles.isNotEmpty()) {
                    item(key = "singles", span = { GridItemSpan(maxLineSpan) }) { SectionTitle(R.string.shop_singles) }
                    items(singles, key = { "single/${it.fx.id}" }) { product ->
                        SingleCard(
                            product = product,
                            unlocked = entitlements.isUnlocked(product.fx),
                            still = session.thumbnails[product.fx] ?: session.activePreviewBitmap,
                            onOpen = { session.sheet = ShopSheet.Single(product.fx) },
                            onTryInEditor = { onTryInEditor(product.fx) },
                        )
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    when (val sheet = session.sheet) {
        is ShopSheet.Single -> SingleDetailSheet(
            fx = sheet.fx,
            entitlements = entitlements,
            preview = session.activePreviewBitmap,
            onUnlockFx = onUnlockFx,
            onUnlockPack = onUnlockPack,
            onTryInEditor = onTryInEditor,
            onDismiss = { session.sheet = null },
        )
        is ShopSheet.Pack -> PackDetailSheet(
            pack = sheet.pack,
            entitlements = entitlements,
            preview = session.activePreviewBitmap,
            onUnlockPack = onUnlockPack,
            onTryInEditor = onTryInEditor,
            onDismiss = { session.sheet = null },
        )
        null -> Unit
    }
}

/**
 * The bottom sheet for [pack], playing its animations live on [preview] and starting on [initialFx].
 * [onTryInEditor] gets the animation on the stage once the pack is owned.
 */
@Composable
fun PackDetailSheet(
    pack: FxPack,
    entitlements: FxEntitlements,
    preview: Bitmap,
    onUnlockPack: (FxPack) -> Unit,
    onTryInEditor: (StickerFx) -> Unit,
    onDismiss: () -> Unit,
    initialFx: StickerFx = pack.items.first(),
) {
    val colors = MaterialTheme.colorScheme
    var fx by remember(pack) { mutableStateOf(initialFx) }
    val title = stringResource(pack.titleRes)
    val unlocked = entitlements.isPackUnlocked(pack)
    DetailSheet(onDismiss) {
        SheetStage(preview, fx)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            pack.items.forEach { item ->
                FilterChip(
                    selected = item == fx,
                    onClick = { fx = item },
                    shape = CircleShape,
                    label = { Text(fxName(item)) },
                )
            }
        }
        SheetTitle(title) {
            if (unlocked) OwnedTag()
            else ShopTag(stringResource(R.string.shop_badge_save, pack.savingsPercent), colors.tertiary, colors.onTertiary)
        }
        FxCatalog.product(fx)?.let {
            Text(stringResource(it.descriptionRes), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (unlocked) {
            Button(onClick = { onTryInEditor(fx) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.shop_try_in_editor))
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BetaPrice(pack.priceLabel, colors.onSurface)
                Text(
                    stringResource(R.string.shop_pack_retail, pack.retailPriceLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Button(onClick = { onUnlockPack(pack) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.shop_unlock_pack, title))
            }
            BetaNote()
        }
    }
}

/** The name of [fx] behind its badge, as every chip and card shows it. */
@Composable
internal fun fxName(fx: StickerFx): String {
    val label = stringResource(fx.labelRes)
    return if (fx.badge.isEmpty()) label else "${fx.badge} $label"
}

/** Plays [fx] live on [bitmap] over the dark stage. */
@Composable
internal fun LiveFx(bitmap: Bitmap, fx: StickerFx, modifier: Modifier = Modifier) {
    val backdrop = colorResource(R.color.sb_crop_stage).toArgb()
    AndroidView(
        factory = { FxPreviewView(it, backdrop) },
        update = { view ->
            view.setSticker(bitmap)
            view.setFx(fx)
        },
        onRelease = { it.stopPreview() },
        modifier = modifier,
    )
}

/** The built-in die-cut cat, `[size] x [size]`, that stands in until the library has a sticker. */
internal fun mascotBitmap(size: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(size / 100f, size / 100f)
    val head = Path().apply { addOval(16f, 27f, 84f, 86f, Path.Direction.CW) }
    val ears = Path().apply {
        moveTo(20f, 50f)
        lineTo(22f, 16f)
        lineTo(48f, 32f)
        close()
        moveTo(80f, 50f)
        lineTo(78f, 16f)
        lineTo(52f, 32f)
        close()
    }
    head.op(ears, Path.Op.UNION)

    val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    line.strokeWidth = 14f
    line.color = 0x40000000
    line.maskFilter = BlurMaskFilter(size * 0.015f, BlurMaskFilter.Blur.NORMAL)
    canvas.save()
    canvas.translate(0f, 1.5f)
    canvas.drawPath(head, line)
    canvas.restore()
    line.maskFilter = null
    line.color = 0xFFFFFFFF.toInt()
    canvas.drawPath(head, line)
    fill.color = 0xFFFFD84D.toInt()
    canvas.drawPath(head, fill)

    fill.color = 0xFFFF9EB5.toInt()
    canvas.drawOval(23f, 60f, 35f, 68f, fill)
    canvas.drawOval(65f, 60f, 77f, 68f, fill)
    fill.color = 0xFF16172A.toInt()
    canvas.drawOval(32f, 46f, 41f, 60f, fill)
    canvas.drawOval(59f, 46f, 68f, 60f, fill)
    fill.color = 0xFFFFFFFF.toInt()
    canvas.drawCircle(38f, 50f, 2f, fill)
    canvas.drawCircle(65f, 50f, 2f, fill)
    line.color = 0xFF16172A.toInt()
    line.strokeWidth = 2.6f
    canvas.drawArc(41f, 58f, 50f, 68f, 10f, 160f, false, line)
    canvas.drawArc(50f, 58f, 59f, 68f, 10f, 160f, false, line)
    return bitmap
}

@Composable
private fun PreviewStrip(stickers: List<Sticker>, active: Sticker?, onPick: (Sticker) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.shop_preview_on),
            style = MaterialTheme.typography.labelLarge,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            stickers.forEach { sticker ->
                val selected = sticker == active
                val tile = RoundedCornerShape(12.dp)
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(tile)
                        .background(colors.surfaceContainer)
                        .then(if (selected) Modifier.border(2.5.dp, colors.primary, tile) else Modifier)
                        .selectable(selected = selected, role = Role.RadioButton) { onPick(sticker) },
                    contentAlignment = Alignment.Center,
                ) {
                    StickerThumb(sticker, Modifier.fillMaxSize(0.76f))
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun PackCard(
    pack: FxPack,
    entitlements: FxEntitlements,
    still: (StickerFx) -> Bitmap,
    onOpen: () -> Unit,
    onUnlock: () -> Unit,
    onTryInEditor: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val unlocked = entitlements.isPackUnlocked(pack)
    val ownedCount = entitlements.ownedCountInPack(pack)
    val tagline = stringResource(pack.taglineRes)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.linearGradient(listOf(pack.gradientStart, pack.gradientMid, pack.gradientEnd).map(::Color)))
            .clickable(onClick = onOpen)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (pack.isNew) ShopTag(stringResource(R.string.shop_badge_new_pack), colors.tertiary, colors.onTertiary)
                else ShopTag(stringResource(R.string.shop_badge_bundle), Color.White.copy(alpha = 0.2f), Color.White)
                if (unlocked) OwnedTag()
            }
            Text(stringResource(pack.titleRes), style = MaterialTheme.typography.titleLarge, color = Color.White)
            Text(
                if (unlocked || ownedCount == 0) tagline
                else stringResource(R.string.shop_pack_progress, tagline, ownedCount, pack.items.size),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.8f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pack.items.forEach { fx ->
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black.copy(alpha = 0.28f))
                        .padding(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Image(still(fx).asImageBitmap(), contentDescription = null, modifier = Modifier.height(76.dp))
                    Text(
                        stringResource(fx.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!unlocked) BetaPrice(pack.priceLabel, Color.White)
            Spacer(Modifier.weight(1f))
            Button(
                onClick = if (unlocked) onTryInEditor else onUnlock,
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = colors.onTertiary),
            ) {
                Text(stringResource(if (unlocked) R.string.shop_use_in_editor else R.string.shop_get_pack))
            }
        }
    }
}

@Composable
private fun SingleCard(
    product: FxProduct,
    unlocked: Boolean,
    still: Bitmap,
    onOpen: () -> Unit,
    onTryInEditor: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pack = product.packId?.let(FxCatalog::pack)
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column {
            Box(
                Modifier.fillMaxWidth().height(106.dp).background(colorResource(R.color.sb_crop_stage)),
                contentAlignment = Alignment.Center,
            ) {
                Image(still.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize().padding(4.dp))
                if (product.isNew) {
                    Box(Modifier.align(Alignment.TopStart).padding(8.dp)) {
                        ShopTag(stringResource(R.string.shop_badge_new), colors.tertiary, colors.onTertiary)
                    }
                }
                if (unlocked) {
                    Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) { OwnedTag() }
                }
            }
            Column(Modifier.padding(12.dp)) {
                Text(
                    fxName(product.fx),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        product.isStarter -> stringResource(R.string.shop_included)
                        pack != null -> stringResource(R.string.shop_in_pack, stringResource(pack.titleRes))
                        else -> stringResource(R.string.shop_single)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FilledTonalButton(
                    onClick = if (unlocked) onTryInEditor else onOpen,
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    if (unlocked) Text(stringResource(R.string.shop_try_on_sticker), maxLines = 1)
                    else BetaPrice(product.priceLabel, colors.onSecondaryContainer)
                }
            }
        }
    }
}

@Composable
private fun SingleDetailSheet(
    fx: StickerFx,
    entitlements: FxEntitlements,
    preview: Bitmap,
    onUnlockFx: (StickerFx) -> Unit,
    onUnlockPack: (FxPack) -> Unit,
    onTryInEditor: (StickerFx) -> Unit,
    onDismiss: () -> Unit,
) {
    val product = FxCatalog.product(fx) ?: return
    val pack = product.packId?.let(FxCatalog::pack)
    val unlocked = entitlements.isUnlocked(fx)
    DetailSheet(onDismiss) {
        SheetStage(preview, fx)
        SheetTitle(fxName(fx)) { if (unlocked) OwnedTag() }
        Text(
            stringResource(product.descriptionRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (unlocked) {
            Button(onClick = { onTryInEditor(fx) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.shop_use_on_sticker))
            }
            return@DetailSheet
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OfferCard(
                title = stringResource(R.string.shop_single),
                count = 1,
                priceLabel = product.priceLabel,
                savingsPercent = null,
                onClick = { onUnlockFx(fx) },
                modifier = Modifier.weight(1f),
            )
            if (pack != null) {
                OfferCard(
                    title = stringResource(pack.titleRes),
                    count = pack.items.size,
                    priceLabel = pack.priceLabel,
                    savingsPercent = pack.savingsPercent,
                    onClick = { onUnlockPack(pack) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        BetaNote()
    }
}

/** One way to unlock an animation. The offer with [savingsPercent] stands out. */
@Composable
private fun OfferCard(
    title: String,
    count: Int,
    priceLabel: String,
    savingsPercent: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val best = savingsPercent != null
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(16.dp),
        color = if (best) colors.primaryContainer else colors.surfaceContainerLowest,
        contentColor = if (best) colors.onPrimaryContainer else colors.onSurface,
        border = if (best) BorderStroke(2.dp, colors.primary) else BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (savingsPercent != null) {
                ShopTag(stringResource(R.string.shop_badge_save, savingsPercent), colors.tertiary, colors.onTertiary)
            }
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(pluralStringResource(R.plurals.shop_animation_count, count, count), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            BetaPrice(priceLabel, if (best) colors.onPrimaryContainer else colors.onSurface)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun SheetStage(preview: Bitmap, fx: StickerFx) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(240.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(colorResource(R.color.sb_crop_stage)),
        contentAlignment = Alignment.Center,
    ) {
        LiveFx(preview, fx, Modifier.fillMaxHeight().aspectRatio(1f))
    }
}

@Composable
private fun SheetTitle(title: String, tag: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f, fill = false))
        tag()
    }
}

/** [launchPrice] struck through, then Free. */
@Composable
private fun BetaPrice(launchPrice: String, color: Color) {
    val description = stringResource(R.string.shop_price_description, launchPrice)
    Row(
        Modifier.clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            launchPrice,
            style = MaterialTheme.typography.labelLarge,
            color = color.copy(alpha = 0.7f),
            textDecoration = TextDecoration.LineThrough,
        )
        Text(stringResource(R.string.shop_free), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = color)
    }
}

@Composable
private fun BetaNote() {
    Text(
        stringResource(R.string.shop_beta_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun OwnedTag() =
    ShopTag(stringResource(R.string.shop_badge_owned), colorResource(R.color.sb_owned), MaterialTheme.colorScheme.onTertiary)

/** A small label chip, such as NEW DROP or OWNED. */
@Composable
internal fun ShopTag(text: String, fill: Color, ink: Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = ink,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(fill)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}
