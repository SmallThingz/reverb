package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RoundRectShape
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.Keep
import org.smallthingz.ui.NativeSurfaceMaterial
import kotlin.math.roundToInt

/** ReverbDesign uses the default selector recipe in both palettes. */
internal data class NativeSettingsSelectorRecipe(
    val surfaceRadiusDp: Int = 30,
    val insetDp: Int = 4,
    val chipHeightDp: Int = 34,
    val titleSp: Int = 19,
    val titleLineSp: Int = 26,
    val retentionGutterDp: Int = 16,
    val retentionWidthDp: Int = 126,
    val bodyGapDp: Int = 14,
    val trailingInsetDp: Int = 12,
    val fieldColor: Int? = null,
)

private fun View.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
private fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
private fun TextView.type(size: Int, line: Int, weight: Int) {
    includeFontPadding = false
    typeface = Typeface.create(Typeface.DEFAULT, weight, false)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
    setLineHeight(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, line.toFloat(), resources.displayMetrics).roundToInt())
}

private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}

private val tileBufferIds = listOf("tile.buffer.ONE_SHOT", "tile.buffer.LOOPING")

/** Rust places subsequent rows using these same retained Android controls. */
private class SelectorSection(
    context: Context, sectionId: String, optionIds: List<String>, private val recipe: NativeSettingsSelectorRecipe,
    val tileBuffer: NativeTileBufferBinding? = null,
    private val dispatch: ((String, String) -> Unit)?,
) : ViewGroup(context) {
    private val theme = sectionId == "theme"
    private val tile = sectionId == "tile.buffer"
    private val title = if (tile) null else TextView(context).apply {
        tag = sectionId
        isAccessibilityHeading = true
        textAlignment = TEXT_ALIGNMENT_VIEW_START
    }
    private var columns = 1
    private var navigationKey: Int? = null
    private val capsule = object : FrameLayout(context) {
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (tile) {
                info.className = android.widget.RadioGroup::class.java.name
                info.collectionInfo = AccessibilityNodeInfo.CollectionInfo.obtain(
                    (childCount + columns - 1) / columns, columns, false,
                    AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE)
            }
        }
    }.apply {
        tag = "$sectionId.capsule"
        clipToOutline = true
        importantForAccessibility = if (tile) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var acceptsInput = false
    private var config: Configuration? = null
    private var lastDark: Boolean? = null
    private val titleBox = Rect()
    private val capsuleBox = Rect()
    private val boxes = optionIds.map { Rect() }
    val anchorX get() = if (tile) boxes.first().left else titleBox.left
    val anchorY get() = if (tile) boxes.first().top else titleBox.top
    private val choices: List<CheckedTextView> = optionIds.mapIndexed { index, key ->
        object : CheckedTextView(context) {
            private val admitted get() = acceptsInput && isEnabled && isAttachedToWindow && isShown && hasWindowFocus() &&
                tileBuffer?.isCurrent() != false
            override fun getAccessibilityClassName(): CharSequence = android.widget.RadioButton::class.java.name

            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(info)
                if (tile) {
                    info.isCheckable = true
                    info.isChecked = isChecked
                    info.collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo.obtain(
                        index / columns, 1, index % columns, 1, false, isChecked)
                }
            }

            override fun onDraw(canvas: Canvas) {
                val icon = compoundDrawablesRelative[0]
                val lines = layout
                if (icon != null && lines != null) {
                    val labelWidth = (0 until lines.lineCount).maxOfOrNull(lines::getLineWidth) ?: 0f
                    val iconWidth = icon.bounds.width()
                    val extra = width - paddingLeft - paddingRight - iconWidth - compoundDrawablePadding - labelWidth
                    val inset = (extra / 2f).roundToInt().coerceAtLeast(0)
                    val start = if (layoutDirection == LAYOUT_DIRECTION_RTL) -inset else inset
                    icon.setBounds(start, 0, start + iconWidth, icon.bounds.height())
                }
                super.onDraw(canvas)
            }

            override fun performClick() = admitted && super.performClick()
            override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
                if (action == AccessibilityNodeInfo.ACTION_CLICK && !admitted) return false
                return super.performAccessibilityAction(action, arguments)
            }
        }.apply {
            tag = key
            checkMarkDrawable = null
            gravity = Gravity.CENTER
            isFocusable = true
            setOnClickListener { dispatch?.invoke(key, "") }
            if (tile) setOnKeyListener { _, code, event -> navigate(index, code, event) }
            capsule.addView(this)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        title?.let { addView(it) }
        addView(capsule)
    }

    // Released capsule navigation moves focus. Activation belongs to the focused radio.
    private fun navigate(index: Int, code: Int, event: KeyEvent): Boolean {
        val chip = choices[index]
        if (!acceptsInput || !chip.isEnabled || !chip.hasFocus() || !chip.hasWindowFocus() ||
            tileBuffer?.isCurrent() == false || !event.hasNoModifiers()) return false
        if (event.action == KeyEvent.ACTION_UP && navigationKey == code) {
            navigationKey = null
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val eligible = choices.indices.filter { choices[it].isEnabled }
        val current = eligible.indexOf(index)
        if (current == -1) return false
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val destination = when (code) {
            KeyEvent.KEYCODE_MOVE_HOME -> eligible.first()
            KeyEvent.KEYCODE_MOVE_END -> eligible.last()
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val forward = (code == KeyEvent.KEYCODE_DPAD_RIGHT) != rtl
                eligible[(current + eligible.size + if (forward) 1 else -1) % eligible.size]
            }
            KeyEvent.KEYCODE_DPAD_UP -> (index - columns).takeIf { it in eligible }
            KeyEvent.KEYCODE_DPAD_DOWN -> (index + columns).takeIf { it in eligible }
            else -> null
        } ?: return false
        if (!choices[destination].requestFocus()) return false
        navigationKey = code
        return true
    }

    fun bind(heading: NativeItem?, options: List<NativeItem>, dark: Boolean, interactive: Boolean) {
        acceptsInput = interactive && dispatch != null
        val resized = config != resources.configuration
        val repaint = resized || lastDark != dark
        if (resized) {
            config = Configuration(resources.configuration)
            title?.type(recipe.titleSp, recipe.titleLineSp, 500)
        }
        if (title != null && heading != null && title.text.toString() != heading.label) title.text = heading.label
        fun color(role: Int) = NativeSurfaceMaterial.color(context, dark, role)
        val ink = color(NativeSurfaceMaterial.NEUTRAL_INK)
        if (repaint) {
            lastDark = dark
            title?.setTextColor(ink)
            val radius = dp(recipe.surfaceRadiusDp).toFloat()
            val fill = rounded(recipe.fieldColor ?: color(NativeSurfaceMaterial.NEUTRAL_FILL), radius)
            val grain = ShapeDrawable(RoundRectShape(FloatArray(8) { radius }, null, null)).apply {
                paint.shader = ReverbMaterialBinding.foregroundGrain(capsule)
                paint.isDither = true
                paint.isFilterBitmap = true
                paint.alpha = NativeSurfaceMaterial.foregroundGrainAlpha(dark)
            }
            val stroke = rounded(Color.TRANSPARENT, radius).apply {
                setStroke(dp(1).coerceAtLeast(1), color(NativeSurfaceMaterial.DIVIDER))
            }
            capsule.background = LayerDrawable(arrayOf(fill, grain, stroke)).apply {
                // Each layer covers the same capsule bounds.
                setPaddingMode(LayerDrawable.PADDING_MODE_STACK)
            }
        }
        for ((i, chip) in choices.withIndex()) {
            val option = options[i]
            val changed = repaint || chip.isChecked != option.checked
            if (chip.text.toString() != option.label) chip.text = option.label
            chip.isChecked = option.checked
            chip.isSelected = option.checked
            chip.isEnabled = option.enabled
            if (chip.isClickable && (!acceptsInput || !option.enabled)) {
                navigationKey = null
                chip.cancelPendingInputEvents()
                chip.isPressed = false
            }
            chip.isClickable = acceptsInput && option.enabled
            chip.isFocusable = chip.isClickable
            if (resized) {
                chip.type(14, 20, 400)
                chip.minWidth = dp(48)
                chip.minimumWidth = dp(48)
                chip.minimumHeight = 0
                chip.minHeight = 0
                chip.setPaddingRelative(dp(12), 0, dp(12), 0)
                chip.compoundDrawablePadding = dp(6)
                val icon = when (option.id) {
                    "option.theme.SYSTEM" -> R.drawable.reverb_theme_system
                    "option.theme.LIGHT" -> R.drawable.reverb_theme_light
                    "option.theme.DARK" -> R.drawable.reverb_theme_dark
                    else -> null
                }
                val glyph = icon?.let { context.getDrawable(it)?.mutate() }?.apply { setBounds(0, 0, dp(16), dp(16)) }
                chip.setCompoundDrawablesRelative(glyph, null, null, null)
            }
            if (changed) {
                val tint = if (option.checked) color(NativeSurfaceMaterial.FILLED_INK) else ink
                chip.setTextColor(tint)
                chip.compoundDrawableTintList = ColorStateList.valueOf(tint)
                val fill = if (option.checked) color(NativeSurfaceMaterial.FILLED_FILL) else Color.TRANSPARENT
                chip.background = RippleDrawable(ColorStateList.valueOf((ink and 0xffffff) or 0x1f000000),
                    rounded(fill, dp(22).toFloat()), rounded(Color.WHITE, dp(22).toFloat()))
            }
        }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val gutter = if (tile) 0 else dp(if (theme) 16 else recipe.retentionGutterDp).coerceAtMost(width / 2)
        val available = width - 2 * gutter
        title?.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
        val titleWidth = title?.measuredWidth ?: 0
        val titleHeight = title?.measuredHeight ?: 0
        for (chip in choices) chip.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val natural = choices.maxOf { it.measuredWidth }.coerceAtLeast(1)
        val inset = dp(recipe.insetDp)
        val preferred = natural * choices.size + 2 * inset
        val remaining = (available - titleWidth - dp(if (theme) 16 else 0)).coerceAtLeast(0)
        val stacked = preferred > remaining && titleWidth > 0
        val widthPx = if (stacked || tile) available else if (theme) remaining
            else maxOf(preferred, dp(recipe.retentionWidthDp)).coerceAtMost(remaining)
        val pad = minOf(inset, (widthPx - 1).coerceAtLeast(0) / 2)
        val inner = widthPx - 2 * pad
        columns = (inner / natural).coerceIn(1, choices.size)
        fun cellX(col: Int) = inner / columns * col + minOf(col, inner % columns)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var y = inset
        for (row in choices.indices step columns) {
            val count = minOf(columns, choices.size - row)
            var height = dp(if (columns < choices.size) maxOf(48, recipe.chipHeightDp) else recipe.chipHeightDp)
            for (col in 0 until count) {
                val chip = choices[row + col]
                chip.measure(exact(cellX(col + 1) - cellX(col)), MeasureSpec.UNSPECIFIED)
                height = maxOf(height, chip.measuredHeight)
            }
            for (col in 0 until count) {
                val i = row + col
                val w = cellX(col + 1) - cellX(col)
                val x = if (rtl) widthPx - pad - cellX(col + 1) else pad + cellX(col)
                boxes[i].set(x, y, x + w, y + height)
                val p = choices[i].layoutParams as FrameLayout.LayoutParams
                if (p.width != w || p.height != height || p.leftMargin != x || p.topMargin != y) {
                    p.width = w
                    p.height = height
                    p.leftMargin = x
                    p.topMargin = y
                    p.gravity = Gravity.LEFT or Gravity.TOP
                    choices[i].layoutParams = p
                }
                // The intrinsic probe changed the child even when the capsule spec stayed identical.
                choices[i].measure(exact(w), exact(height))
            }
            y += height
        }
        // At fractional densities the released host rounds the full single-row band once.
        val band = dp(2 * recipe.insetDp + recipe.chipHeightDp) + y - inset - dp(recipe.chipHeightDp)
        capsule.measure(exact(widthPx), exact(band))
        val header = if (stacked) titleHeight + dp(8) + band else maxOf(titleHeight, band)
        val top = if (theme) dp(12) else 0
        val titleY = top + if (stacked) 0 else ((header - titleHeight) / 2f).roundToInt()
        val capY = top + if (stacked) header - band else ((header - band) / 2f).roundToInt()
        val titleX = if (rtl) width - gutter - titleWidth else gutter
        val capX = if (rtl) gutter else width - gutter - widthPx
        titleBox.set(titleX, titleY, titleX + titleWidth, titleY + titleHeight)
        capsuleBox.set(capX, capY, capX + widthPx, capY + band)
        setMeasuredDimension(width, top + header + if (theme) dp(24) else 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        title?.layout(titleBox.left, titleBox.top, titleBox.right, titleBox.bottom)
        capsule.layout(capsuleBox.left, capsuleBox.top, capsuleBox.right, capsuleBox.bottom)
    }

    fun geometry(width: Int, rtl: Boolean): IntArray {
        layoutDirection = if (rtl) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
        measure(exact(width), MeasureSpec.UNSPECIFIED)
        val firstChoice = if (tile) 1 else 8
        val data = IntArray(firstChoice + choices.size * 4)
        data[0] = measuredHeight
        fun write(at: Int, rect: Rect, x: Int, y: Int) {
            data[at] = x + rect.left
            data[at + 1] = y + rect.top
            data[at + 2] = x + rect.right
            data[at + 3] = y + rect.bottom
        }
        if (!tile) {
            data[1] = dp(recipe.retentionGutterDp)
            data[2] = dp(recipe.bodyGapDp)
            data[3] = dp(recipe.trailingInsetDp)
            write(4, titleBox, 0, 0)
        }
        for (i in boxes.indices) write(firstChoice + i * 4, boxes[i], capsuleBox.left, capsuleBox.top)
        return data
    }

    fun retire() {
        acceptsInput = false
        for (chip in choices) {
            chip.cancelPendingInputEvents()
            chip.setOnClickListener(null)
            chip.setOnKeyListener(null)
            chip.isEnabled = false
        }
        (parent as? ViewGroup)?.removeView(this)
    }
}

@Keep
internal class NativeSettingsSelectorSlots(
    private val recipe: NativeSettingsSelectorRecipe = NativeSettingsSelectorRecipe(),
    private val dispatch: ((String, String) -> Unit)? = null,
) {
    private val sections = mutableMapOf<String, SelectorSection>()
    private var layer: FrameLayout? = null
    val hasMountedSelectors get() = sections.isNotEmpty()

    fun prepare(layer: FrameLayout, items: List<NativeItem>, dark: Boolean, interactive: Boolean) {
        if (this.layer !== layer) {
            clear()
            this.layer = layer
            layer.setTag(R.id.native_settings_selectors, this)
        }
        for ((id, keys) in sectionOptions) {
            val first = items.indexOfFirst { it.id == id && it.kind == "heading" }
            val options = if (first >= 0 && first + keys.size < items.size)
                items.subList(first + 1, first + 1 + keys.size) else emptyList()
            if (options.size != keys.size || options.indices.any { options[it].id != keys[it] || options[it].kind != "choice" }) {
                sections.remove(id)?.retire()
                continue
            }
            val section = sections.getOrPut(id) { SelectorSection(layer.context, id, keys, recipe, dispatch = dispatch).also { layer.addView(it) } }
            section.bind(items[first], options, dark, interactive)
        }
        val first = items.indexOfFirst { it.id == tileBufferIds.first() }
        val options = if (first >= 0 && first + 1 < items.size) items.subList(first, first + 2) else emptyList()
        val key = tileBufferIds.first()
        val pair = options.size == 2 && options.indices.all {
            options[it].id == tileBufferIds[it] && (options[it].kind == "choice" || options[it].kind == "toggle") &&
                options[it].tileBuffer == options.first().tileBuffer
        }
        if (!pair || sections[key]?.tileBuffer != options.firstOrNull()?.tileBuffer) {
            sections.remove(key)?.retire()
        }
        if (pair) {
            val section = sections.getOrPut(key) {
                SelectorSection(layer.context, "tile.buffer", tileBufferIds, recipe, options.first().tileBuffer,
                    dispatch).also { layer.addView(it) }
            }
            section.bind(null, options, dark, interactive)
        }
    }

    fun place(items: List<NativeItem>, geometry: IntArray) {
        if (sections.isEmpty()) return
        var at = 1
        while (at < geometry.size && geometry[at] >= 0) {
            sections[items[geometry[at]].id]?.let { section ->
                val left = geometry[at + 1] - section.anchorX
                val top = geometry[at + 2] - section.anchorY
                val p = section.layoutParams as FrameLayout.LayoutParams
                if (p.leftMargin != left || p.topMargin != top || p.width != section.measuredWidth || p.height != section.measuredHeight) {
                    p.width = section.measuredWidth
                    p.height = section.measuredHeight
                    p.topMargin = top
                    p.leftMargin = left
                    p.gravity = Gravity.LEFT or Gravity.TOP
                    section.layoutParams = p
                }
            }
            at += 5
        }
    }

    fun clear() {
        sections.values.forEach { it.retire() }
        sections.clear()
        layer?.setTag(R.id.native_settings_selectors, null)
        layer = null
    }

    companion object {
        private val sectionOptions = mapOf("theme" to AppThemeMode.entries.map { "option.theme.$it" },
            "choice.mode" to listOf("option.mode.TIME", "option.mode.SIZE"))

        @JvmStatic fun measure(layer: FrameLayout, id: String, width: Int, rtl: Boolean): IntArray =
            (layer.getTag(R.id.native_settings_selectors) as? NativeSettingsSelectorSlots)
                ?.sections?.get(id)?.geometry(width, rtl) ?: IntArray(0)
    }
}
