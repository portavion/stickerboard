package com.portavion.stickerboard

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * The sticker keyboard: Favourites, Recents and Library tabs over a scrolling grid of the
 * selected shelf, plus hybrid send-time FX (quick FX chip strip + long-press live preview sheet).
 * Tapping a sticker sends it, then hands control back to the previous keyboard.
 */
class StickerImeService : InputMethodService() {
    private val store by lazy { StickerStore(this) }
    private val ranks by lazy { RankStore.of(this) }
    private val fxStore by lazy { FxEntitlementStore.of(this) }
    private var entitlements = FxEntitlements()
    private val main = Handler(Looper.getMainLooper())
    private val deliveryExecutor = Executors.newSingleThreadExecutor()
    private val fxBaker = FxBaker()
    private var grid = GridAdapter()
    // True from a tap until the next input view starts, so a double tap sends one sticker.
    private var sending = false
    private var inputGeneration = 0
    private var list: RecyclerView? = null
    private val tabs = mutableMapOf<Shelf, ImageView>()
    private var shelves: Shelves<Sticker> = Shelves.empty()
    // Null until the first start picks a default, then the shelf the user last picked.
    private var shelf: Shelf? = null
    private var empty: View? = null
    private var emptyTitle: TextView? = null
    private var emptyBody: TextView? = null
    private var openApp: View? = null

    private var fxToggle: TextView? = null
    private var fxStrip: HorizontalScrollView? = null
    private var fxStripChips: LinearLayout? = null
    private var armedBanner: LinearLayout? = null
    private var armedText: TextView? = null
    private var fxStripOpen = false
    private var armedFx: StickerFx = StickerFx.None
    private var lastFx: StickerFx = StickerFx.Hellfire

    private var fxSheet: LinearLayout? = null
    private var sheetPreviewHost: FrameLayout? = null
    private var sheetPreview: FxPreviewView? = null
    private var sheetFxTitle: TextView? = null
    private var sheetFxMeta: TextView? = null
    private var sheetSendBtn: TextView? = null
    private var sheetChipRow: LinearLayout? = null
    private var sheetSticker: Sticker? = null
    private var sheetBitmap: Bitmap? = null
    private var sheetFx: StickerFx = StickerFx.Hellfire

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        // A fresh adapter per view: a shared one keeps every discarded RecyclerView alive.
        grid = GridAdapter()
        val ink = getColor(R.color.sb_ink)
        val container = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.sb_keyboard))
            layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, dp(300))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
        }
        bar.addView(
            TextView(this).apply {
                setText(R.string.kb_abc)
                contentDescription = getString(R.string.kb_abc_description)
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL
                setCompoundDrawablesRelative(icon(R.drawable.ic_kb_keyboard, ink), null, null, null)
                compoundDrawablePadding = dp(6)
                setPadding(dp(12), 0, dp(12), 0)
                background = pill(getColor(R.color.sb_surface), ink)
                setOnClickListener { goBackToPreviousIme() }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, dp(32))
        )
        tabs.clear()
        for (target in Shelf.entries) {
            val tab = ImageView(this).apply {
                setImageResource(
                    when (target) {
                        Shelf.Favourites -> R.drawable.ic_shelf_favourites
                        Shelf.Recents -> R.drawable.ic_shelf_recents
                        Shelf.Library -> R.drawable.ic_shelf_library
                    }
                )
                contentDescription = getString(
                    when (target) {
                        Shelf.Favourites -> R.string.shelf_favourites
                        Shelf.Recents -> R.string.shelf_recents
                        Shelf.Library -> R.string.shelf_library
                    }
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(13), dp(6), dp(13), dp(6))
                setOnClickListener { show(target) }
            }
            tabs[target] = tab
            bar.addView(
                tab,
                LinearLayout.LayoutParams(dp(44), dp(30)).apply { marginStart = dp(8) }
            )
        }
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        fxToggle = TextView(this).apply {
            text = "\u2728 ${getString(R.string.kb_fx)}"
            contentDescription = getString(R.string.kb_fx_description)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                fxStripOpen = !fxStripOpen
                if (!fxStripOpen) armedFx = StickerFx.None
                syncFxUi()
            }
        }
        bar.addView(fxToggle, LinearLayout.LayoutParams(WRAP_CONTENT, dp(30)))
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)))

        fxStripChips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(6))
        }
        fxStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(fxStripChips, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        root.addView(fxStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        armedBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(8), dp(4))
            setBackgroundColor(getColor(R.color.sb_accent_soft))
            visibility = View.GONE
            armedText = TextView(context).apply {
                setTextColor(getColor(R.color.sb_on_accent_soft))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            addView(armedText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(
                TextView(context).apply {
                    text = "\u2715"
                    contentDescription = getString(R.string.kb_fx_clear)
                    setTextColor(getColor(R.color.sb_on_accent_soft))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    setOnClickListener {
                        armedFx = StickerFx.None
                        syncFxUi()
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            )
        }
        root.addView(armedBanner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val body = FrameLayout(this)
        body.addView(
            RecyclerView(this).apply {
                list = this
                adapter = grid
                layoutManager = GridLayoutManager(context, MIN_COLUMNS)
                setPadding(dp(7), dp(4), dp(7), dp(8))
                clipToPadding = false
            },
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )
        empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(40), 0, dp(40), dp(12))
            visibility = View.GONE
            addView(
                TextView(context).apply {
                    emptyTitle = this
                    setTextColor(ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    typeface = Typeface.create(
                        ResourcesCompat.getFont(context, R.font.bricolage_grotesque),
                        Typeface.BOLD
                    )
                    gravity = Gravity.CENTER
                }
            )
            addView(
                TextView(context).apply {
                    emptyBody = this
                    setTextColor(getColor(R.color.sb_muted))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(
                    WRAP_CONTENT,
                    WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            )
            val onAccent = getColor(R.color.sb_on_accent)
            addView(
                TextView(context).apply {
                    openApp = this
                    setText(R.string.kb_open_app)
                    setTextColor(onAccent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER_VERTICAL
                    setCompoundDrawablesRelative(
                        icon(R.drawable.ic_kb_open_in_new, onAccent), null, null, null
                    )
                    compoundDrawablePadding = dp(6)
                    setPadding(dp(16), 0, dp(16), 0)
                    background = pill(getColor(R.color.sb_accent), onAccent)
                    setOnClickListener {
                        startActivity(
                            Intent(context, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(38))
                    .apply { topMargin = dp(14) }
            )
        }
        body.addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        container.addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        fxSheet = buildFxSheet()
        container.addView(fxSheet, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val bottom = max(
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
                dp(48)
            )
            v.setPadding(0, 0, 0, bottom)
            v.layoutParams = v.layoutParams.apply { height = dp(300) + bottom }
            insets
        }
        container.doOnAttach { ViewCompat.requestApplyInsets(it) }
        syncFxUi()
        return container
    }

    private fun buildFxSheet(): LinearLayout {
        val ink = getColor(R.color.sb_ink)
        val muted = getColor(R.color.sb_muted)
        val surface = getColor(R.color.sb_surface)
        val accent = getColor(R.color.sb_accent)
        val onAccent = getColor(R.color.sb_on_accent)
        val bricolage = ResourcesCompat.getFont(this, R.font.bricolage_grotesque)

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.sb_keyboard))
            visibility = View.GONE
            isClickable = true

            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(6), dp(10), dp(4))
                    addView(
                        TextView(context).apply {
                            text = "\u2190 ${getString(R.string.kb_fx_back)}"
                            setTextColor(ink)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            typeface = Typeface.DEFAULT_BOLD
                            gravity = Gravity.CENTER
                            setPadding(dp(12), 0, dp(12), 0)
                            background = pill(surface, ink)
                            setOnClickListener { closeFxSheet() }
                        },
                        LinearLayout.LayoutParams(WRAP_CONTENT, dp(30))
                    )
                    addView(
                        TextView(context).apply {
                            setText(R.string.kb_fx_sheet_title)
                            setTextColor(ink)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            typeface = Typeface.create(bricolage, Typeface.BOLD)
                            gravity = Gravity.CENTER
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                    addView(
                        TextView(context).apply {
                            setText(R.string.kb_fx_copy)
                            setTextColor(muted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            typeface = Typeface.DEFAULT_BOLD
                            gravity = Gravity.CENTER
                            setPadding(dp(12), 0, dp(12), 0)
                            background = pill(surface, ink)
                            setOnClickListener {
                                val target = sheetSticker ?: return@setOnClickListener
                                val fx = sheetFx
                                closeFxSheet()
                                if (fx == StickerFx.None) {
                                    copyToClipboard(target)
                                    Toast.makeText(this@StickerImeService, R.string.copied, Toast.LENGTH_SHORT).show()
                                } else {
                                    copyWithFx(target, fx)
                                }
                            }
                        },
                        LinearLayout.LayoutParams(WRAP_CONTENT, dp(30))
                    )
                },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(40))
            )

            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(4), dp(14), dp(4))

                    val stageColor = getColor(R.color.sb_crop_stage)
                    sheetPreviewHost = FrameLayout(context).apply {
                        background = GradientDrawable().apply {
                            cornerRadius = dp(18).toFloat()
                            setColor(stageColor)
                        }
                        clipToOutline = true
                        setOnClickListener { triggerSheetSend() }
                    }
                    addView(sheetPreviewHost, LinearLayout.LayoutParams(dp(144), dp(144)))

                    addView(
                        LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), 0, 0, 0)

                            sheetFxTitle = TextView(context).apply {
                                setTextColor(ink)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                                typeface = Typeface.create(bricolage, Typeface.BOLD)
                            }
                            addView(sheetFxTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                            sheetFxMeta = TextView(context).apply {
                                setTextColor(muted)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            }
                            addView(
                                sheetFxMeta,
                                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) }
                            )

                            sheetSendBtn = TextView(context).apply {
                                setTextColor(onAccent)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                typeface = Typeface.create(bricolage, Typeface.BOLD)
                                gravity = Gravity.CENTER
                                setPadding(dp(16), 0, dp(16), 0)
                                background = pill(accent, onAccent)
                                setOnClickListener { triggerSheetSend() }
                            }
                            addView(
                                sheetSendBtn,
                                LinearLayout.LayoutParams(MATCH_PARENT, dp(40)).apply { topMargin = dp(12) }
                            )
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            )

            sheetChipRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(10), dp(10))
            }
            addView(
                HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(sheetChipRow, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        inputGeneration++
        sending = false
        closeFxSheet()
        armedFx = StickerFx.None
        fxStripOpen = false
        val metrics = resources.displayMetrics
        val columns = max(MIN_COLUMNS, (metrics.widthPixels / metrics.density / CELL_DP).toInt())
        (list?.layoutManager as? GridLayoutManager)?.spanCount = columns
        shelves = ranks.shelves(store)
        entitlements = fxStore.read()
        if (!entitlements.isUnlocked(lastFx)) lastFx = StickerFx.Hellfire
        val tabVisibility = if (shelves.libraryEmpty) View.GONE else View.VISIBLE
        tabs.values.forEach { it.visibility = tabVisibility }
        fxToggle?.visibility = tabVisibility
        syncFxUi()
        show(
            shelf ?: if (shelves.recents.isEmpty()) Shelf.Library else Shelf.Recents
        )
    }

    // Fills the grid with [next], marks its tab, and shows the empty state when it has nothing.
    private fun show(next: Shelf) {
        shelf = next
        val ink = getColor(R.color.sb_ink)
        for ((target, tab) in tabs) {
            val on = target == next
            tab.isSelected = on
            tab.background = pill(if (on) ink else Color.TRANSPARENT, ink)
            tab.imageTintList =
                ColorStateList.valueOf(getColor(if (on) R.color.sb_bg else R.color.sb_muted))
        }
        val stickers = shelves[next].map { it.item }
        grid.replace(stickers)
        list?.scrollToPosition(0)
        list?.visibility = if (stickers.isEmpty()) View.GONE else View.VISIBLE
        empty?.visibility = if (stickers.isEmpty()) View.VISIBLE else View.GONE
        val (title, body) = when {
            shelves.libraryEmpty -> R.string.kb_empty_title to R.string.kb_empty_body
            next == Shelf.Favourites -> R.string.ime_no_favourites to R.string.kb_no_favourites_body
            else -> R.string.ime_no_recents to R.string.kb_no_recents_body
        }
        emptyTitle?.setText(title)
        emptyBody?.setText(body)
        openApp?.visibility = if (shelves.libraryEmpty) View.VISIBLE else View.GONE
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        inputGeneration++
        sending = false
        closeFxSheet()
        armedFx = StickerFx.None
        fxStripOpen = false
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        inputGeneration++
        closeFxSheet()
        deliveryExecutor.execute { fxBaker.release() }
        deliveryExecutor.shutdown()
        super.onDestroy()
    }

    private fun syncFxUi() {
        val accent = getColor(R.color.sb_accent)
        val onAccent = getColor(R.color.sb_on_accent)
        val surface = getColor(R.color.sb_surface)
        val ink = getColor(R.color.sb_ink)
        val activeToggle = fxStripOpen || armedFx != StickerFx.None

        fxToggle?.apply {
            background = pill(if (activeToggle) accent else surface, if (activeToggle) onAccent else ink)
            setTextColor(if (activeToggle) onAccent else ink)
        }
        fxStrip?.visibility = if (fxStripOpen && !shelves.libraryEmpty) View.VISIBLE else View.GONE
        fxStripChips?.let { row ->
            populateFxChips(row, selected = armedFx) { picked ->
                armedFx = picked
                if (picked != StickerFx.None) lastFx = picked
                syncFxUi()
            }
        }
        val isArmed = armedFx != StickerFx.None
        armedBanner?.visibility = if (isArmed) View.VISIBLE else View.GONE
        if (isArmed) {
            armedText?.text = getString(R.string.kb_fx_armed, armedFx.badge, getString(armedFx.labelRes))
        }
        grid.setArmedFx(armedFx)
    }

    private fun populateFxChips(row: LinearLayout, selected: StickerFx, onPick: (StickerFx) -> Unit) {
        row.removeAllViews()
        val accent = getColor(R.color.sb_accent)
        val onAccent = getColor(R.color.sb_on_accent)
        val surface = getColor(R.color.sb_surface)
        val ink = getColor(R.color.sb_ink)
        val offered = StickerFx.entries.filter { entitlements.isUnlocked(it) || it == sheetSticker?.fx }
        for ((index, fx) in offered.withIndex()) {
            val isSelected = fx == selected
            val label = getString(fx.labelRes)
            val chip = TextView(this).apply {
                text = if (fx.badge.isEmpty()) label else "${fx.badge} $label"
                setTextColor(if (isSelected) onAccent else ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                setPadding(dp(11), 0, dp(11), 0)
                background = pill(if (isSelected) accent else surface, if (isSelected) onAccent else ink)
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onPick(fx)
                }
            }
            row.addView(
                chip,
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(30)).apply {
                    if (index > 0) marginStart = dp(6)
                }
            )
        }
    }

    private fun openFxSheet(sticker: Sticker) {
        if (sending) return
        sheetSticker = sticker
        sheetFx = when {
            armedFx != StickerFx.None -> armedFx
            sticker.fx != StickerFx.None -> sticker.fx
            else -> lastFx
        }
        val host = sheetPreviewHost ?: return
        host.removeAllViews()
        sheetPreview?.stopPreview()
        val preview = FxPreviewView(this, getColor(R.color.sb_crop_stage)).apply {
            setFx(sheetFx)
        }
        sheetPreview = preview
        host.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        fxSheet?.visibility = View.VISIBLE
        syncSheetUi()

        val gen = inputGeneration
        deliveryExecutor.execute {
            val decoded = StickerStore.decode(sticker.sent, maxPx = 512) ?: return@execute
            main.post {
                if (gen != inputGeneration || sheetSticker?.stem != sticker.stem || sheetPreview !== preview) {
                    decoded.recycle()
                    return@post
                }
                sheetBitmap = decoded
                preview.setSticker(decoded)
            }
        }
    }

    private fun closeFxSheet() {
        sheetPreview?.stopPreview()
        sheetPreview = null
        sheetPreviewHost?.removeAllViews()
        sheetBitmap = null
        sheetSticker = null
        fxSheet?.visibility = View.GONE
    }

    private fun syncSheetUi() {
        val fx = sheetFx
        val label = getString(fx.labelRes)
        sheetFxTitle?.text = if (fx.badge.isEmpty()) label else "${fx.badge} $label"
        sheetFxMeta?.setText(if (fx == StickerFx.None) R.string.kb_fx_static_meta else R.string.kb_fx_anim_meta)
        sheetSendBtn?.text = when {
            sending -> getString(R.string.kb_fx_baking)
            fx == StickerFx.None -> getString(R.string.kb_fx_send)
            else -> getString(R.string.kb_fx_send_with, label)
        }
        sheetChipRow?.let { row ->
            populateFxChips(row, selected = fx) { picked ->
                sheetFx = picked
                if (picked != StickerFx.None && entitlements.isUnlocked(picked)) lastFx = picked
                sheetPreview?.setFx(picked)
                syncSheetUi()
            }
        }
    }

    private fun triggerSheetSend() {
        val target = sheetSticker ?: return
        val fx = sheetFx
        if (sending) return
        if (fx == StickerFx.None) {
            closeFxSheet()
            insertOrCopy(target)
        } else {
            sheetSendBtn?.setText(R.string.kb_fx_baking)
            insertOrCopyWithFx(target, fx, cellView = null)
        }
    }

    private fun insertOrCopy(sticker: Sticker) {
        if (sending) return
        sending = true
        val editorInfo = currentInputEditorInfo
        val ic = currentInputConnection
        val accepted = editorInfo?.let { EditorInfoCompat.getContentMimeTypes(it) }.orEmpty()
        val animatedWebp = sticker.sent.format == ImageFormat.WEBP && isAnimatedWebp(sticker.sent.file)
        val plans = negotiateDelivery(
            sourceFormat = sticker.sent.format,
            isAnimatedWebp = animatedWebp,
            acceptedMimeTypes = accepted,
            targetPackage = editorInfo?.packageName,
        )
        Log.d(
            TAG,
            "send pkg=${editorInfo?.packageName} accepted=${accepted.joinToString()} plans=${plans.joinToString { "${it.variant}:${it.mime}" }}"
        )
        if (plans.isEmpty() || ic == null || editorInfo == null) {
            finishWithClipboard(sticker)
            return
        }
        tryPlan(sticker, plans, index = 0, gen = inputGeneration, targetPackage = editorInfo.packageName)
    }

    private fun insertOrCopyWithFx(sticker: Sticker, fx: StickerFx, cellView: View?) {
        if (sending) return
        sending = true
        val editorInfo = currentInputEditorInfo
        val ic = currentInputConnection
        val accepted = editorInfo?.let { EditorInfoCompat.getContentMimeTypes(it) }.orEmpty()
        val plans = negotiateFxDelivery(accepted, targetPackage = editorInfo?.packageName)
        Log.d(
            TAG,
            "sendFx fx=${fx.id} pkg=${editorInfo?.packageName} accepted=${accepted.joinToString()} plans=${plans.joinToString { "${it.kind}:${it.mime}" }}"
        )
        if (plans.isEmpty() || ic == null || editorInfo == null) {
            copyWithFxAndFinish(sticker, fx, cellView, inputGeneration)
            return
        }
        tryFxPlan(sticker, fx, plans, index = 0, gen = inputGeneration, targetPackage = editorInfo.packageName, cellView = cellView)
    }

    private fun tryFxPlan(
        sticker: Sticker,
        fx: StickerFx,
        plans: List<FxDeliveryPlan>,
        index: Int,
        gen: Int,
        targetPackage: String?,
        cellView: View?,
    ) {
        if (index >= plans.size) {
            cellView?.alpha = 1f
            copyWithFxAndFinish(sticker, fx, cellView, gen)
            return
        }
        val plan = plans[index]
        val cached = store.cachedFxDelivery(sticker, fx, plan.kind)
        if (cached != null) {
            attemptFxCommit(sticker, fx, plans, index, cached, gen, targetPackage, cellView)
            return
        }
        cellView?.alpha = 0.55f
        deliveryExecutor.execute {
            val file = store.prepareFxDelivery(sticker, fx, plan.kind, fxBaker)
            main.post {
                cellView?.alpha = 1f
                if (gen != inputGeneration) {
                    sending = false
                    return@post
                }
                if (file == null) {
                    tryFxPlan(sticker, fx, plans, index + 1, gen, targetPackage, cellView)
                } else {
                    attemptFxCommit(sticker, fx, plans, index, file, gen, targetPackage, cellView)
                }
            }
        }
    }

    private fun attemptFxCommit(
        sticker: Sticker,
        fx: StickerFx,
        plans: List<FxDeliveryPlan>,
        index: Int,
        file: File,
        gen: Int,
        targetPackage: String?,
        cellView: View?,
    ) {
        val editorInfo = currentInputEditorInfo
        val ic = currentInputConnection
        if (editorInfo == null || ic == null || editorInfo.packageName != targetPackage) {
            sending = false
            return
        }
        val plan = plans[index]
        val uri = store.contentUri(this, file)
        editorInfo.packageName?.let {
            grantUriPermission(it, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val committed = InputConnectionCompat.commitContent(
            ic,
            editorInfo,
            InputContentInfoCompat(
                uri,
                ClipDescription(file.name, arrayOf(plan.mime)),
                null
            ),
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            null
        )
        Log.d(TAG, "commitFx ${fx.id}/${plan.kind}:${plan.mime} bytes=${file.length()} ok=$committed")
        if (committed) {
            disarmAndFinishSend(sticker)
        } else {
            tryFxPlan(sticker, fx, plans, index + 1, gen, targetPackage, cellView)
        }
    }

    private fun copyWithFx(sticker: Sticker, fx: StickerFx) {
        val gen = inputGeneration
        deliveryExecutor.execute {
            val file = store.prepareFxDelivery(sticker, fx, FxDeliveryKind.AnimatedGif, fxBaker)
            main.post {
                if (gen != inputGeneration) return@post
                if (file != null) {
                    copyFileToClipboard(file)
                } else {
                    copyToClipboard(sticker)
                }
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun copyWithFxAndFinish(sticker: Sticker, fx: StickerFx, cellView: View?, gen: Int) {
        cellView?.alpha = 0.55f
        deliveryExecutor.execute {
            val file = store.prepareFxDelivery(sticker, fx, FxDeliveryKind.AnimatedGif, fxBaker)
            main.post {
                cellView?.alpha = 1f
                if (gen != inputGeneration) {
                    sending = false
                    return@post
                }
                if (file != null) {
                    copyFileToClipboard(file)
                } else {
                    copyToClipboard(sticker)
                }
                Toast.makeText(this, R.string.paste_from_clipboard, Toast.LENGTH_LONG).show()
                disarmAndFinishSend(sticker)
            }
        }
    }

    private fun disarmAndFinishSend(sticker: Sticker) {
        closeFxSheet()
        armedFx = StickerFx.None
        fxStripOpen = false
        syncFxUi()
        finishSend(sticker)
    }

    private fun tryPlan(
        sticker: Sticker,
        plans: List<DeliveryPlan>,
        index: Int,
        gen: Int,
        targetPackage: String?,
    ) {
        if (index >= plans.size) {
            finishWithClipboard(sticker)
            return
        }
        val plan = plans[index]
        val cachedPrimary = store.cachedDelivery(sticker, plan.variant)
        val secondaryVariant = plan.secondaryVariant
        val cachedSecondary = secondaryVariant?.let { store.cachedDelivery(sticker, it) }
        if (cachedPrimary != null && (secondaryVariant == null || cachedSecondary != null)) {
            attemptCommit(sticker, plans, index, cachedPrimary, cachedSecondary, gen, targetPackage)
            return
        }
        deliveryExecutor.execute {
            val primary = cachedPrimary ?: store.prepareDelivery(sticker, plan.variant)
            val secondary = if (primary != null && secondaryVariant != null) {
                cachedSecondary ?: store.prepareDelivery(sticker, secondaryVariant)
            } else {
                null
            }
            main.post {
                if (gen != inputGeneration) {
                    sending = false
                    return@post
                }
                if (primary == null) {
                    tryPlan(sticker, plans, index + 1, gen, targetPackage)
                } else {
                    attemptCommit(sticker, plans, index, primary, secondary, gen, targetPackage)
                }
            }
        }
    }

    private fun attemptCommit(
        sticker: Sticker,
        plans: List<DeliveryPlan>,
        index: Int,
        file: File,
        secondaryFile: File?,
        gen: Int,
        targetPackage: String?,
    ) {
        val editorInfo = currentInputEditorInfo
        val ic = currentInputConnection
        if (editorInfo == null || ic == null || editorInfo.packageName != targetPackage) {
            sending = false
            return
        }
        val plan = plans[index]
        val baseUri = store.contentUri(this, file)
        val uri = if (secondaryFile != null) {
            StickerFileProvider.registerAlternate(baseUri, file, secondaryFile)
        } else {
            baseUri
        }
        editorInfo.packageName?.let {
            grantUriPermission(it, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val committed = InputConnectionCompat.commitContent(
            ic,
            editorInfo,
            InputContentInfoCompat(
                uri,
                ClipDescription(file.name, arrayOf(plan.mime)),
                null
            ),
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            null
        )
        Log.d(
            TAG,
            "commit ${plan.variant}:${plan.mime}${secondaryFile?.let { "+${plan.secondaryVariant}" }.orEmpty()} bytes=${file.length()} ok=$committed"
        )
        if (committed) {
            finishSend(sticker)
        } else {
            tryPlan(sticker, plans, index + 1, gen, targetPackage)
        }
    }

    private fun finishWithClipboard(sticker: Sticker) {
        copyToClipboard(sticker)
        Toast.makeText(this, R.string.paste_from_clipboard, Toast.LENGTH_LONG).show()
        finishSend(sticker)
    }

    private fun finishSend(sticker: Sticker) {
        ranks.recordSend(sticker)
        // Leave the pressed tile on screen for a beat so a hit reads as a hit.
        main.postDelayed(::goBackToPreviousIme, SWITCH_BACK_MS)
    }

    private fun copyToClipboard(sticker: Sticker) {
        copyFileToClipboard(sticker.sent.file)
    }

    private fun copyFileToClipboard(file: File) {
        val uri = store.contentUri(this, file)
        currentInputEditorInfo?.packageName?.let {
            grantUriPermission(it, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val clip = ClipData.newUri(contentResolver, file.name, uri)
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private fun goBackToPreviousIme() {
        if (Build.VERSION.SDK_INT >= 28) {
            switchToPreviousInputMethod()
        } else {
            val token = window?.window?.attributes?.token
            getSystemService(InputMethodManager::class.java).switchToLastInputMethod(token)
        }
    }

    // A fully rounded fill that ripples in [ripple]. The mask keeps transparent fills rippling.
    private fun pill(fill: Int, ripple: Int): Drawable {
        val radius = dp(100).toFloat()
        return RippleDrawable(
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(ripple, 0x29)),
            GradientDrawable().apply { cornerRadius = radius; setColor(fill) },
            GradientDrawable().apply { cornerRadius = radius; setColor(Color.WHITE) }
        )
    }

    private fun icon(res: Int, tint: Int): Drawable =
        getDrawable(res)!!.mutate().apply {
            setBounds(0, 0, dp(18), dp(18))
            setTint(tint)
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private class Holder(view: View, val image: ImageView, val fxBadge: TextView) : RecyclerView.ViewHolder(view)

    private inner class GridAdapter : RecyclerView.Adapter<Holder>() {
        private var stickers: List<Sticker> = emptyList()
        private var currentArmedFx: StickerFx = StickerFx.None

        fun replace(next: List<Sticker>) {
            stickers = next
            notifyDataSetChanged()
        }

        fun setArmedFx(fx: StickerFx) {
            if (currentArmedFx == fx) return
            currentArmedFx = fx
            notifyDataSetChanged()
        }

        override fun getItemCount() = stickers.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val cell = object : FrameLayout(parent.context) {
                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                    val height = (MeasureSpec.getSize(widthSpec) / 1.1f).toInt()
                    val exact = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
                    super.onMeasure(widthSpec, exact)
                }
            }
            cell.layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { setMargins(dp(3), dp(2), dp(3), dp(2)) }
            cell.background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(ColorUtils.setAlphaComponent(getColor(R.color.sb_ink), 0x1F))
                    }
                )
                setExitFadeDuration(150)
            }
            val image = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(10), dp(10), dp(10), dp(10))
                isDuplicateParentStateEnabled = true
                stateListAnimator = StateListAnimator().apply {
                    val pressed = intArrayOf(android.R.attr.state_pressed)
                    for ((state, scale) in listOf(pressed to 0.88f, intArrayOf() to 1f)) {
                        addState(
                            state,
                            ObjectAnimator.ofPropertyValuesHolder(
                                PropertyValuesHolder.ofFloat(View.SCALE_X, scale),
                                PropertyValuesHolder.ofFloat(View.SCALE_Y, scale)
                            ).setDuration(90)
                        )
                    }
                }
            }
            val badge = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            cell.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            cell.addView(
                badge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(4)
                    marginEnd = dp(4)
                }
            )
            return Holder(cell, image, badge)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val sticker = stickers[position]
            holder.image.setImageBitmap(StickerStore.decode(sticker.sent))
            val effectiveFx = if (currentArmedFx != StickerFx.None) currentArmedFx else sticker.fx
            if (effectiveFx != StickerFx.None) {
                holder.fxBadge.text = effectiveFx.badge
                holder.fxBadge.visibility = View.VISIBLE
            } else {
                holder.fxBadge.visibility = View.GONE
            }
            holder.itemView.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val fx = if (armedFx != StickerFx.None) armedFx else sticker.fx
                if (fx == StickerFx.None) {
                    insertOrCopy(sticker)
                } else {
                    insertOrCopyWithFx(sticker, fx, v)
                }
            }
            // A handled long click already plays the LONG_PRESS haptic.
            holder.itemView.setOnLongClickListener {
                openFxSheet(sticker)
                true
            }
        }
    }

    companion object {
        private const val TAG = "stickerboard"
        private const val MIN_COLUMNS = 4
        private const val CELL_DP = 88
        private const val SWITCH_BACK_MS = 120L
    }
}
