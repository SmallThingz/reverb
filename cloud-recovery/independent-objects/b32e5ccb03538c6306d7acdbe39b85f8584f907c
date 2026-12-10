package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import androidx.annotation.Keep
import org.smallthingz.ui.NativeReaderPalette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Four platform accessibility/focus targets share native-ui's duration, profile and choice rules. */
internal open class NativeHomeDurationWheel(context: Context, private val settingsInput: Boolean) : ViewGroup(context) {
    constructor(context: Context) : this(context, false)

    private companion object {
        const val STRIDE = 9
        val profiles = arrayOf("1x", "5x", "15x")
        val units = arrayOf(MeasureUnit.HOUR, MeasureUnit.MINUTE, MeasureUnit.SECOND)
        @Keep @JvmStatic external fun readFaces(maximum: Double, seconds: Double, profile: Int,
            column: Int, slot: Int, output: IntArray)
    }

    private val dp get() = resources.displayMetrics.density
    private val faces = IntArray(2 + 4 * STRIDE)
    private val names = Array(4) { Array(7) { "" } }
    private fun textPaint(weight: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", weight)
    }
    private val valuePaint = textPaint(Typeface.NORMAL)
    private val profilePaint = textPaint(Typeface.BOLD)
    private val colonPaint = textPaint(Typeface.BOLD)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var valueBaseline = 0f
    private var profileBaseline = 0f
    private var colonBaseline = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var model: NativeHomeDurationModel? = null
    private var label = ""
    private var boundDark: Boolean? = null
    private var ink = Color.BLACK
    private var muted = Color.GRAY
    private var border = Color.GRAY
    private var error = Color.RED
    private var profile = 0
    private var edit: NativeHomeDurationEdit? = null
    private var column = -1
    private var rounded = 0
    private var position = 0f
    private var downY = 0f
    private var downSlot = 0
    private var pointer = -1
    private var streamStart = Long.MIN_VALUE
    private var dragged = false
    private var snap: ValueAnimator? = null
    private val cols = Array(4) { Column(it) }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isMotionEventSplittingEnabled = false
        cols.forEach(::addView)
        setWillNotDraw(false)
    }

    fun bind(model: NativeHomeDurationModel, label: String, enabled: Boolean, dark: Boolean) {
        val changed = this.model != model
        if (!changed && this.label == label && isEnabled == enabled && boundDark == dark) return
        if (changed || (!enabled && !settingsInput)) end(false)
        this.model = model
        this.label = label
        if (changed) load()
        if (boundDark != dark) {
            val palette = NativeReaderPalette.resolve(context, dark)
            ink = palette.onSurface
            muted = palette.onSurfaceVariant
            border = palette.outlineVariant
            error = if (dark) 0xfff2b8b5.toInt() else 0xffb3261e.toInt()
            val textScale = dp * resources.configuration.fontScale
            valuePaint.textSize = 25f * textScale
            profilePaint.textSize = 14f * textScale
            colonPaint.textSize = valuePaint.textSize
            valueBaseline = -(valuePaint.ascent() + valuePaint.descent()) * .5f
            profileBaseline = -(profilePaint.ascent() + profilePaint.descent()) * .5f
            colonBaseline = -(colonPaint.ascent() + colonPaint.descent()) * .5f
            linePaint.strokeWidth = dp
            boundDark = dark
        }
        isEnabled = enabled
        for (child in cols) child.isEnabled = enabled
        descriptions()
        invalidate()
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        val current = model ?: return
        val dark = boundDark ?: return
        boundDark = null
        bind(current, label, isEnabled, dark)
    }

    open fun release() {
        end(false)
        model = null
        isEnabled = false
        for (child in cols) child.isEnabled = false
        invalidate()
    }

    private fun base(col: Int) = 2 + col * STRIDE
    private fun current(col: Int) = faces[base(col) + 5]

    private fun load() {
        val m = model ?: return
        ReverbAndroidRuntime.ensureLoaded()
        readFaces(m.maximum, m.seconds, profile, column, rounded, faces)
        for (col in cols.indices) for (face in 0..6) {
            val value = faces[base(col) + 2 + face]
            names[col][face] = if (col == 3) profiles[value] else value.toString().padStart(2, '0')
        }
    }

    private fun descriptions() {
        if (model == null) return
        val format = MeasureFormat.getInstance(resources.configuration.locales[0], MeasureFormat.FormatWidth.WIDE)
        for (i in units.indices) cols[i].contentDescription = format.formatMeasures(Measure(current(i), units[i]))
        cols[3].contentDescription = profiles[current(3)]
        contentDescription = if (settingsInput)
            "$label, ${current(0)}:${names[1][3]}:${names[2][3]} ${profiles[profile]}"
        else "$label ${names[0][3]}:${names[1][3]}:${names[2][3]} ${profiles[profile]}"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize((280 * dp).toInt(), widthMeasureSpec)
        val h = resolveSize((160 * dp).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
        for (i in cols.indices) cols[i].measure(
            MeasureSpec.makeMeasureSpec(endX(i, w) - startX(i, w), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
    private fun timeWidth(w: Int) = (.81f * w - 14 * dp).roundToInt().coerceAtLeast(0)
    private fun startX(i: Int, w: Int) = if (i == 3) (.81f * w).roundToInt() else timeWidth(w) * i / 3
    private fun endX(i: Int, w: Int) = if (i == 3) w else timeWidth(w) * (i + 1) / 3
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in cols.indices) cols[i].layout(startX(i, width), 0, endX(i, width), height)
    }

    // Keep fractional draw positions independent of the four integer child hit rectangles.
    override fun onDraw(canvas: Canvas) {
        if (model == null) return
        val density = dp
        val cy = height * .5f - .75f * density
        val profileWidth = width * .19f
        val profileStart = width - profileWidth
        val gap = 14f * density
        val timeWidth = (profileStart - gap).coerceAtLeast(1f) / 3f
        val radius = 52f * density
        val perspective = 320f * density
        val profileCenter = profileStart + profileWidth * .5f
        linePaint.color = border
        for (i in cols.indices) {
            val cx = if (i == 3) profileCenter else timeWidth * (i + .5f)
            val halfWidth = if (i == 3) profileWidth * .34f else timeWidth * .38f
            drawGrid(canvas, fraction(i), cx, cy, halfWidth, radius, perspective)
        }
        val divider = profileStart - gap * .5f
        linePaint.alpha = 153
        canvas.drawLine(divider, 0f, divider, height.toFloat(), linePaint)
        val overflow = faces[1]
        colonPaint.color = if (overflow and 1 != 0) error else muted
        canvas.drawText(":", timeWidth, cy + colonBaseline, colonPaint)
        colonPaint.color = if (overflow and 3 != 0) error else muted
        canvas.drawText(":", timeWidth * 2f, cy + colonBaseline, colonPaint)
        for (i in cols.indices) {
            val cx = if (i == 3) profileCenter else timeWidth * (i + .5f)
            drawValues(canvas, i, cx, cy, radius, perspective)
        }
    }

    private fun fraction(index: Int) = if (column == index) position - rounded else 0f

    private fun drawGrid(canvas: Canvas, fraction: Float, cx: Float, cy: Float, halfWidth: Float,
                         radius: Float, perspective: Float) {
        var previousY = Float.NaN
        var previousWidth = 0f
        var previousAlpha = 0f
        for (offset in -3..3) {
            val relative = offset + .5f - fraction
            val distance = abs(relative)
            if (distance >= 2.12f) continue
            val angle = relative * 42f * PI.toFloat() / 180f
            val cosine = cos(angle)
            if (cosine <= 0f) continue
            val y = cy + sin(angle) * radius
            val z = cosine * radius - radius
            val projection = perspective / (perspective - z)
            val width = halfWidth * (projection * (1f - minOf(distance, 1.8f) * .035f))
            val fade = ((2.12f - distance) / .75f).coerceIn(0f, 1f)
            val alpha = .36f * cosine * (.35f + fade * .65f)
            linePaint.alpha = (alpha * 255f).toInt()
            canvas.drawLine(cx - width, y, cx + width, y, linePaint)
            if (!previousY.isNaN()) {
                linePaint.alpha = (minOf(previousAlpha, alpha) * 255f).toInt()
                canvas.drawLine(cx - previousWidth, previousY, cx - width, y, linePaint)
                canvas.drawLine(cx + previousWidth, previousY, cx + width, y, linePaint)
            }
            previousY = y
            previousWidth = width
            previousAlpha = alpha
        }
    }

    private fun drawValues(canvas: Canvas, index: Int, cx: Float, cy: Float, radius: Float, perspective: Float) {
        val fraction = fraction(index)
        val paint = if (index == 3) profilePaint else valuePaint
        val baseline = if (index == 3) profileBaseline else valueBaseline
        for (offset in -3..3) {
            val relative = offset - fraction
            val distance = abs(relative)
            if (distance >= 2.34f) continue
            val angle = relative * 42f * PI.toFloat() / 180f
            val cosine = cos(angle)
            if (cosine <= 0f) continue
            val value = faces[base(index) + offset + 5]
            val over = if (offset == 0) faces[1] and (1 shl index) != 0 else index < 3 &&
                (if (index == 0) value else current(0)) * 3600.0 +
                (if (index == 1) value else current(1)) * 60.0 + (if (index == 2) value else current(2)) >
                (model?.maximum ?: 0.0)
            val mix = (1f - distance / .85f).coerceIn(0f, 1f)
            paint.color = if (over) error else faceInk(mix)
            val fade = ((2.34f - distance) / .42f).coerceIn(0f, 1f)
            paint.alpha = (cosine.coerceAtLeast(.18f) * (.55f + fade * .45f) * 255f).toInt()
            val z = cosine * radius - radius
            val scale = perspective / (perspective - z) * (1f - minOf(distance, 1.5f) * .05f)
            canvas.save()
            canvas.translate(cx, cy + sin(angle) * radius)
            canvas.scale(scale, scale * cosine)
            canvas.drawText(names[index][offset + 3], 0f, baseline, paint)
            canvas.restore()
        }
    }

    private fun faceInk(mix: Float): Int {
        if (mix == 0f) return muted
        if (mix == 1f) return ink
        fun channel(from: Int, to: Int) = (from + (to - from) * mix).toInt()
        return Color.rgb(channel(Color.red(muted), Color.red(ink)),
            channel(Color.green(muted), Color.green(ink)), channel(Color.blue(muted), Color.blue(ink)))
    }

    private fun begin(i: Int): Boolean {
        if (!isEnabled || !isAttachedToWindow || !hasWindowFocus() || !isShown) return false
        // The Settings binding acquires its new Save lock before returning the old snap's lock.
        if (!settingsInput) end(false)
        val m = model ?: return false
        val next = m.begin() ?: return false
        if (settingsInput) end(false)
        if (model != m || !isAttachedToWindow || !isEnabled) {
            next.finish(null)
            return false
        }
        edit = next
        column = i
        rounded = if (i < 0) 0 else faces[base(i) + 1]
        downSlot = rounded
        position = rounded.toFloat()
        return true
    }

    private fun move(to: Float) {
        position = to
        val slot = if (settingsInput) kotlin.math.round(to).toInt() else to.roundToInt()
        if (rounded != slot) {
            rounded = slot
            load()
        }
        invalidate()
    }

    private fun end(commit: Boolean) {
        val old = edit ?: return
        val col = column
        val result = faces[0]
        val changed = rounded != downSlot
        if (commit && changed && col == 3) profile = current(3)
        edit = null
        column = -1
        pointer = -1
        streamStart = Long.MIN_VALUE
        val anim = snap
        snap = null
        anim?.cancel()
        parent?.requestDisallowInterceptTouchEvent(false)
        try {
            old.finish(if (commit && changed && col in 0..2 && result >= 0) result.toDouble() else null)
        } finally {
            load()
            descriptions()
            invalidate()
        }
    }

    private fun settle() {
        val target = rounded.toFloat()
        if (position == target || !ValueAnimator.areAnimatorsEnabled()) { end(true); return }
        snap = ValueAnimator.ofFloat(position, target).apply {
            duration = 150
            if (settingsInput) setInterpolator { t ->
                val remaining = 1f - t
                1f - remaining * remaining * remaining
            }
            addUpdateListener { if (snap === it) move(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { if (snap === animation) end(true) }
            })
        }
        snap?.start()
    }

    private fun step(col: Int, delta: Int): Boolean {
        if (!begin(col)) return false
        move((downSlot + delta).toFloat())
        end(true)
        return true
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused) end(false)
    }
    override fun onDetachedFromWindow() { end(false); super.onDetachedFromWindow() }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val m = model ?: return
        info.className = SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            0f, m.maximum.toFloat(), m.seconds.coerceIn(0.0, m.maximum).toFloat())
        if (isEnabled) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        if (action != android.R.id.accessibilityActionSetProgress) return super.performAccessibilityAction(action, args)
        val seconds = args?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN) ?: return false
        if (!seconds.isFinite() || !begin(-1)) return false
        val owner = edit
        edit = null
        owner?.finish(seconds.toDouble())
        return true
    }

    private inner class Column(val index: Int) : View(this@NativeHomeDurationWheel.context) {
        init {
            isFocusable = !settingsInput
            isClickable = true
            importantForAccessibility = if (settingsInput) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_DOWN &&
                (column != index || streamStart != event.downTime || pointer < 0)) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (settingsInput && !settingsHit(event.x)) return false
                    if (!begin(index)) return false
                    if (settingsInput) this@NativeHomeDurationWheel.requestFocus()
                    pointer = event.getPointerId(0)
                    streamStart = event.downTime
                    downY = event.y
                    dragged = false
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val p = event.findPointerIndex(pointer)
                    if (column != index || p < 0) return false
                    dragTo(event.getY(p))
                }
                MotionEvent.ACTION_UP -> {
                    if (column != index || pointer != event.getPointerId(0)) return false
                    if (!settingsInput) dragTo(event.y)
                    pointer = -1
                    if (!dragged) {
                        performClick()
                        val offset = if (settingsInput) when {
                            event.y < height / 3f -> -1
                            event.y > height * 2f / 3f -> 1
                            else -> 0
                        } else ((event.y - height * .5f) / (32 * dp)).roundToInt().coerceIn(-2, 2)
                        move((if (settingsInput) position else downSlot.toFloat()) + offset)
                    }
                    settle()
                }
                MotionEvent.ACTION_CANCEL -> end(false)
                MotionEvent.ACTION_POINTER_DOWN -> if (!settingsInput) end(false)
                MotionEvent.ACTION_POINTER_UP -> if (settingsInput && event.getPointerId(event.actionIndex) == pointer) {
                    if (event.flags and MotionEvent.FLAG_CANCELED != 0) end(false) else {
                        pointer = -1
                        settle()
                    }
                }
            }
            return true
        }
        private fun dragTo(y: Float) {
            val delta = downY - y
            if (abs(delta) > slop) dragged = true
            if (settingsInput || dragged) move(downSlot + delta / ((if (settingsInput) 56 else 32) * dp))
        }
        private fun settingsHit(x: Float) = index == 3 || abs(x - width * .5f) <= width * .40f

        override fun performClick(): Boolean { super.performClick(); return true }
        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PLUS -> step(index, 1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MINUS -> step(index, -1)
            else -> super.onKeyDown(keyCode, event)
        }
        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
                if (settingsInput) {
                    if (!event.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER) || !settingsHit(event.x))
                        return false
                    val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    if (delta == 0f) return false
                    if (pointer >= 0) return true
                    return step(index, if (delta > 0f) -1 else 1)
                }
                val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL).takeIf { it != 0f }
                    ?: event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (delta != 0f) return step(index, if (delta > 0f) 1 else -1)
            }
            return super.onGenericMotionEvent(event)
        }
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = SeekBar::class.java.name
            val b = base(index)
            if (faces[b] > 0) info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
                AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, (faces[b] - 1).toFloat(), faces[b + 1].toFloat())
            if (isEnabled) {
                info.isScrollable = true
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
            }
        }
        override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step(index, 1)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> step(index, -1)
            android.R.id.accessibilityActionSetProgress -> {
                val slot = args?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN)
                if (slot == null || !slot.isFinite() || !begin(index)) false else {
                    move(slot.roundToInt().coerceIn(0, faces[base(index)] - 1).toFloat())
                    end(true)
                    true
                }
            }
            else -> super.performAccessibilityAction(action, args)
        }
    }
}
