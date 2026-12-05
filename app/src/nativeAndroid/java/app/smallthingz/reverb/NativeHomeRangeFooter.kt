package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ButtonPresentation
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** The only mount for the Range footer actions. The waveform's ScrollView is its sibling. */
internal class NativeHomeRangeFooter(context: Context, val draft: String, dark: Boolean,
                                     private val dispatch: (String, String) -> Unit) : FrameLayout(context) {
    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private val ink = TextView(context).currentTextColor
    private fun plate(radius: Int, color: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private val bar = View(context).apply {
        background = plate(28, if (dark) 0xff272629.toInt() else 0xfff1eff2.toInt()).apply {
            setStroke(dp(1), (ink and 0xffffff) or 0x33000000)
        }
    }
    private fun action(id: String) = Button(context).apply {
        tag = id
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setSingleLine()
        setOnClickListener { if (isAttachedToWindow && isEnabled && hasWindowFocus()) dispatch(id, "") }
        this@NativeHomeRangeFooter.addView(this)
    }

    private val close = action("draft.cancel").apply {
        text = context.getString(R.string.close)
        reverbButtonPresentation.bind(this, ButtonPresentation.CANCEL, 24, false, ink)
    }
    private val export = action("range.submit").apply {
        setPaddingRelative(dp(15), 0, dp(15), 0)
        reverbButtonPresentation.bind(this, ButtonPresentation.SAVE, 20, true, ink)
    }
    private val buffer = TextView(context).apply {
        tag = "range.buffer"
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        setTextSize(12f)
        gravity = Gravity.CENTER
        setPaddingRelative(dp(10), dp(5), dp(10), dp(5))
        compoundDrawablePadding = dp(5)
        background = plate(16, (ink and 0xffffff) or 0x14000000)
        this@NativeHomeRangeFooter.addView(this)
    }
    init {
        tag = "range.footer"
        background = ReverbMaterialBinding.windowEdge(this, dark, false)
        addView(bar, 0)
    }

    fun reservedHeight(available: Int) = (dp(70) + dp(18)).coerceAtMost(available)

    fun bind(items: List<NativeItem>, keys: NativeWindowActionFocus) {
        val cancel = items.firstOrNull { it.id == "draft.cancel" }
        val submit = items.firstOrNull { it.id == "range.submit" }
        val selected = items.firstOrNull { it.id == "range.buffer" }?.label.orEmpty()
        close.isEnabled = cancel?.enabled == true
        export.isEnabled = submit?.enabled == true
        if (export.text != submit?.label) export.text = submit?.label
        if (buffer.text != selected) {
            buffer.text = selected
            val icon = when (selected) {
                context.getString(R.string.buffer_one_shot) -> R.drawable.ic_qs_one_shot
                context.getString(R.string.buffer_loop) -> R.drawable.ic_qs_looping
                else -> 0
            }
            val glyph = if (icon == 0) null else context.getDrawable(icon)?.mutate()?.apply {
                setBounds(0, 0, dp(16), dp(16))
                setTint(buffer.currentTextColor)
            }
            buffer.setCompoundDrawablesRelative(glyph, null, null, null)
        }
        keys.bind(close, "home", "draft.cancel")
        keys.bind(export, "home", "range.submit")
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val barHeight = minOf(height, dp(70))
        fun exactly(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY)
        fun atMost(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.AT_MOST)
        bar.measure(exactly(width), exactly(barHeight))
        val inner = (width - dp(8) * 2).coerceAtLeast(0)
        val h = (barHeight - dp(8) * 2).coerceAtLeast(0)
        val actionHeight = exactly(minOf(dp(50), h))
        close.measure(exactly(minOf(dp(50), inner)), actionHeight)
        val rest = (inner - close.measuredWidth - dp(4)).coerceAtLeast(0)
        export.measure(atMost(rest), actionHeight)
        buffer.measure(atMost((rest - export.measuredWidth - dp(4)).coerceAtLeast(0)), atMost(h))
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        bar.layout(0, 0, width, bar.measuredHeight)
        fun place(child: View, logical: Int) {
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - logical - child.measuredWidth else logical
            val y = (bar.height - child.measuredHeight + 1) / 2
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
        }
        val end = width - dp(8) - export.measuredWidth
        val start = dp(8) + close.measuredWidth
        place(close, dp(8))
        place(buffer, start + (end - start - buffer.measuredWidth + 1).coerceAtLeast(0) / 2)
        place(export, end)
    }

    fun retire() {
        for (button in arrayOf(close, export)) {
            button.cancelPendingInputEvents()
            button.isEnabled = false
            button.setOnClickListener(null)
        }
        (parent as? FrameLayout)?.removeView(this)
    }
}
