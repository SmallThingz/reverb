package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Bundle
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import androidx.annotation.Keep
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
    private val sp get() = resources.displayMetrics.scaledDensity
    private val faces = IntArray(2 + 4 * STRIDE)
    private val names = Array(4) { Array(7) { "" } }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var model: NativeHomeDurationModel? = null
    private var label = ""
    private var boundDark: Boolean? = null
    private var ink = Color.BLACK
    private var muted = Color.GRAY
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
        boundDark = dark
        isEnabled = enabled
        ink = color(android.R.attr.textColorPrimary, if (dark) Color.WHITE else Color.BLACK)
        muted = color(android.R.attr.textColorSecondary, ink)
        error = color(android.R.attr.colorError, ink)
        for (child in cols) child.isEnabled = enabled
        if (changed) load()
        descriptions()
        invalidateColumns()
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
    }

    private fun color(attr: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId == 0) value.data else context.getColorStateList(value.resourceId).defaultColor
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

    private fun invalidateColumns() { invalidate(); cols.forEach { it.invalidate() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize((280 * dp).roundToInt(), widthMeasureSpec)
        val h = resolveSize((160 * dp).roundToInt(), heightMeasureSpec)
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

    override fun onDraw(canvas: Canvas) {
        if (model == null) return
        paint.color = muted
        paint.textSize = 25 * sp
        val baseline = height * .5f - .75f * dp - (paint.ascent() + paint.descent()) * .5f
        for (i in 1..2) canvas.drawText(":", startX(i, width).toFloat(), baseline, paint)
        val divider = (endX(2, width) + startX(3, width)) * .5f
        paint.alpha = 150
        canvas.drawLine(divider, 0f, divider, height.toFloat(), paint)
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
        cols[column].invalidate()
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
            invalidateColumns()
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
        override fun onDraw(canvas: Canvas) {
            if (model == null) return
            val fraction = if (column == index) position - rounded else 0f
            val cy = height * .5f - .75f * dp
            val radius = minOf(52 * dp, height * .48f)
            val cx = width * .5f
            paint.textSize = (if (index == 3) 14 else 25) * sp
            val baseline = -(paint.ascent() + paint.descent()) * .5f
            val halfWidth = width * (if (index == 3) .34f else .38f)
            var prevY = Float.NaN
            var prevHalfWidth = 0f
            for (i in -3..2) {
                val relative = i + .5f - fraction
                val angle = relative * Math.PI * 42.0 / 180.0
                if (abs(relative) > 2.12) continue
                val facing = cos(angle).toFloat().coerceAtLeast(0f)
                val y = cy + radius * sin(angle).toFloat()
                val hw = halfWidth * (1f - minOf(abs(relative), 1.8f) * .035f)
                paint.color = muted
                paint.alpha = (90 * facing).roundToInt()
                canvas.drawLine(cx - hw, y, cx + hw, y, paint)
                if (!prevY.isNaN()) {
                    canvas.drawLine(cx - prevHalfWidth, prevY, cx - hw, y, paint)
                    canvas.drawLine(cx + prevHalfWidth, prevY, cx + hw, y, paint)
                }
                prevY = y
                prevHalfWidth = hw
            }
            for (i in -3..3) {
                val relative = i - fraction
                val angle = relative * Math.PI * 42.0 / 180.0
                val facing = cos(angle).toFloat()
                if (abs(relative) >= 2.34f || facing <= 0f) continue
                val value = faces[base(index) + i + 5]
                val over = if (i == 0) (faces[1] and (1 shl index)) != 0 else index < 3 &&
                    (if (index == 0) value else current(0)) * 3600.0 +
                    (if (index == 1) value else current(1)) * 60.0 + (if (index == 2) value else current(2)) >
                    (model?.maximum ?: 0.0)
                paint.color = if (over) error else if (abs(relative) < .5f) ink else muted
                paint.alpha = (255 * facing.coerceAtLeast(.18f) * if (isEnabled) 1f else .45f).toInt()
                val scale = 320 * dp / (320 * dp + radius * (1 - facing)) * (1 - .05f * minOf(abs(relative), 1.5f))
                canvas.save()
                canvas.translate(cx, cy + radius * sin(angle).toFloat())
                canvas.scale(scale, scale * facing)
                canvas.drawText(names[index][i + 3], 0f, baseline, paint)
                canvas.restore()
            }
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
