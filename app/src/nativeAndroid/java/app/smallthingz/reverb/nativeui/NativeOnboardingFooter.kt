package app.smallthingz.reverb.nativeui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.Layout
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativeWindowActionFocus
import app.smallthingz.reverb.ReverbAndroidRuntime
import org.smallthingz.ui.NativeReaderPalette
import org.smallthingz.ui.NativeSurfaceMaterial
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Stationary page indicator and actions. The pager owns the navigation and its admission. */
internal class NativeOnboardingFooter(context: Context, private val dark: Boolean, activate: (String) -> Unit) :
    FrameLayout(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun exact(value: Int) = MeasureSpec.makeMeasureSpec(value, MeasureSpec.EXACTLY)
    private val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
    private val palette by lazy { NativeReaderPalette.resolve(context, dark) }
    private val keys = NativeWindowActionFocus()
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var feedback: TextView? = null
    private val back = Action()
    private val forward = Action()
    private var items: List<NativeItem>? = null
    private var configuration: Configuration? = null
    private var selectedPage = 0
    private var pageCount = 0
    private var stacked = false
    private var actionsTop = 0

    init {
        tag = "onboarding.footer"
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        for (button in listOf(back, forward)) {
            button.setOnClickListener {
                val id = button.tag as? String ?: return@setOnClickListener
                if (button.isEnabled) activate(id)
            }
            addView(button)
        }
    }

    private inner class Action : Button(this@NativeOnboardingFooter.context) {
        private var bound: NativeItem? = null

        init {
            isAllCaps = false
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
        }

        fun show(item: NativeItem?, refresh: Boolean) {
            if (!refresh && item != null && item == bound) {
                keys.bind(this, "onboarding", item.id)
                return
            }
            bound = item
            if (tag != item?.id || item?.enabled != true) {
                cancelPendingInputEvents()
                cancelLongPress()
                isPressed = false
            }
            tag = item?.id
            isEnabled = item?.enabled == true
            isFocusable = isEnabled
            visibility = if (item == null) GONE else VISIBLE
            if (item == null) return
            if (text.toString() != item.label) text = item.label
            ReverbAndroidRuntime.ensureLoaded()
            ReverbAndroidTypography.bind(this, "onboarding-footer")
            val emphasized = item.checked || item.id == "finish"
            val ink = when {
                !item.enabled -> (palette.onSurfaceVariant and 0xffffff) or (97 shl 24)
                this === back -> palette.primary
                emphasized -> NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.FILLED_INK)
                else -> palette.onSurface
            }
            val fill = when {
                this === back -> Color.TRANSPARENT
                !item.enabled -> (palette.onSurface and 0xffffff) or (26 shl 24)
                emphasized -> palette.primary
                else -> NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.NEUTRAL_FILL)
            }
            setTextColor(ink)
            backgroundTintList = null
            val face = GradientDrawable().apply {
                cornerRadius = dp(256).toFloat()
                setColor(fill)
            }
            val mask = GradientDrawable().apply {
                cornerRadius = face.cornerRadius
                setColor(Color.WHITE)
            }
            background = RippleDrawable(ColorStateList.valueOf((ink and 0xffffff) or (31 shl 24)), face, mask)
            if (this === back) stateListAnimator = null
            keys.bind(this, "onboarding", item.id)
        }

        fun labelWidth() = ceil(Layout.getDesiredWidth(text, paint).toDouble()).toInt()

        fun measureLabel(width: Int, horizontal: Int): Int {
            setPadding(horizontal, dp(8), horizontal, dp(8))
            measure(exact(width), natural)
            return measuredHeight.coerceAtLeast(dp(48))
        }

        override fun performClick() = isEnabled && super.performClick()

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (!isEnabled && action == AccessibilityNodeInfo.ACTION_CLICK) return false
            return super.performAccessibilityAction(action, arguments)
        }
    }

    fun bind(next: List<NativeItem>, page: Int, count: Int) {
        if (selectedPage != page || pageCount != count) {
            selectedPage = page
            pageCount = count
            invalidate()
        }
        val refresh = configuration != resources.configuration
        if (!refresh && items == next) return
        if (refresh) configuration = Configuration(resources.configuration)
        items = next
        keys.begin(findFocus())
        val message = next.firstOrNull { it.kind == "text" }
        if (message == null) {
            feedback?.let(::removeView)
            feedback = null
        } else {
            val label = feedback ?: TextView(context).also {
                feedback = it
                addView(it, 0)
            }
            label.tag = message.id
            label.text = message.label
        }
        back.show(next.firstOrNull { it.id == "back" }, refresh)
        forward.show(next.firstOrNull { it.kind != "text" && it.id != "back" }, refresh)
        visibility = if (next.isEmpty()) GONE else VISIBLE
        keys.end()
        requestLayout()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        items?.let { bind(it, selectedPage, pageCount) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val bounded = MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED
        // The bottom 20dp is a host margin. Main also excludes 20dp at the top of the
        // safe window when deciding whether a stack leaves room for the page.
        val limit = if (bounded) (MeasureSpec.getSize(heightMeasureSpec) - dp(20)).coerceAtLeast(0) else Int.MAX_VALUE
        feedback?.measure(exact(width), natural)
        val messageHeight = feedback?.measuredHeight ?: 0
        actionsTop = messageHeight + dp(16) + dp(8) + dp(14)
        val gap = dp(10)
        val remaining = (width - gap).coerceAtLeast(0)
        val pair = back.visibility == VISIBLE && forward.visibility == VISIBLE
        var backWidth = if (pair) remaining / 2 else width
        var forwardWidth = if (pair) remaining - backWidth else width
        val normalPadding = dp(24)
        val compactPadding = dp(12)
        val backLabel = back.labelWidth()
        val forwardLabel = forward.labelWidth()
        val compact = pair && (backLabel + 2 * compactPadding > backWidth || forwardLabel + 2 * normalPadding > forwardWidth)
        val forwardPadding = if (compact) compactPadding else normalPadding
        stacked = false
        if (compact) {
            val minBack = maxOf(dp(48), backLabel + 2 * compactPadding)
            val minForward = maxOf(dp(48), forwardLabel + 2 * compactPadding)
            if (minBack + minForward <= remaining) {
                forwardWidth = forwardWidth.coerceIn(minForward, remaining - minBack)
                backWidth = remaining - forwardWidth
            } else {
                stacked = true
                backWidth = width
                forwardWidth = width
            }
        }
        fun height(backW: Int, forwardW: Int) = maxOf(
            if (back.visibility == VISIBLE) back.measureLabel(backW, compactPadding) else 0,
            if (forward.visibility == VISIBLE) forward.measureLabel(forwardW, forwardPadding) else 0,
        )
        // IntrinsicSize.Min of an uncompressed row uses the common rounded weight unit.
        val unit = remaining - remaining / 2
        var h = if (pair && !compact) height(unit, unit) else height(backWidth, forwardWidth)
        if (stacked && actionsTop + 2 * h + gap + dp(48) > limit) {
            stacked = false
            backWidth = remaining / 2
            forwardWidth = remaining - backWidth
            h = height(backWidth, forwardWidth)
        }
        if (back.visibility == VISIBLE) back.measure(exact(backWidth), exact(h))
        if (forward.visibility == VISIBLE) forward.measure(exact(forwardWidth), exact(h))
        setMeasuredDimension(width, minOf(limit, actionsTop + if (stacked) 2 * h + gap else h))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        feedback?.let { it.layout(0, 0, width, it.measuredHeight) }
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        fun place(button: Button, x: Int, y: Int) {
            if (button.visibility == VISIBLE) button.layout(x, y, x + button.measuredWidth, y + button.measuredHeight)
        }
        place(back, if (rtl && !stacked) width - back.measuredWidth else 0, actionsTop)
        place(forward, if (rtl || stacked) 0 else width - forward.measuredWidth,
            if (stacked) actionsTop + back.measuredHeight + dp(10) else actionsTop)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pageCount == 0) return
        val gap = dp(8)
        val small = dp(6)
        val large = dp(18)
        val h = dp(6)
        val top = actionsTop - dp(14) - dp(8) + ((dp(8) - h) / 2f).roundToInt()
        var x = (width - large - (small + gap) * (pageCount - 1)) / 2f
        for (visual in 0 until pageCount) {
            val page = if (layoutDirection == LAYOUT_DIRECTION_RTL) pageCount - 1 - visual else visual
            val w = if (page == selectedPage) large else small
            indicatorPaint.color = if (page == selectedPage) palette.primary else palette.outlineVariant
            val left = x.roundToInt().toFloat()
            canvas.drawRoundRect(left, top.toFloat(), left + w, (top + h).toFloat(), h / 2f, h / 2f, indicatorPaint)
            x += w + gap
        }
    }

    fun retire() {
        items = null
        keys.clear()
        for (button in listOf(back, forward)) {
            button.isEnabled = false
            button.setOnClickListener(null)
        }
    }
}
