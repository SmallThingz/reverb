package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.DisplayWaveformClock
import app.smallthingz.nativecomponents.reverb.NativeWaveformClock
import app.smallthingz.nativecomponents.reverb.ClearanceDial
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.text.Layout
import android.view.Choreographer
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import org.smallthingz.ui.NativeSurfaceMaterial
import kotlin.math.cos
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout

/** These Views share the editor plane. Their stable identities retain the current pointer across
 * the owner's progress frames; page/route removal retires the pointer and its view together. */
internal class NativeSettingsCalibrationSlots(
    private val progressClock: NativeWaveformClock,
    private val dispatch: (String, String) -> Unit,
) {
    constructor(dispatch: (String, String) -> Unit) : this(DisplayWaveformClock(), dispatch)

    private var curve: NativeSettingsCurve? = null
    private var button: NativeCalibrationPressButton? = null
    private var dial: ClearanceDial? = null
    private var hostInputAllowed = true

    fun setDialInputAllowed(allowed: Boolean) {
        hostInputAllowed = allowed
        dial?.setHostInputAllowed(allowed)
    }

    fun bind(layer: FrameLayout, item: NativeItem, dark: Boolean, bounds: IntArray, offset: Int,
             preview: Boolean = false) {
        val view: View = when (item.kind) {
            "settings-curve" -> {
                if (item.curve == null) return // An inert restored About backdrop carries only the wire fields.
                val graph = curve ?: NativeSettingsCurve(layer.context) { dispatch("curve.graph", it) }.also { curve = it }
                graph.bind(item, dark)
                graph
            }
            "settings-clearance" -> {
                val fit = dial ?: ClearanceDial(layer.context, clearanceDialResources).also { dial = it }
                fit.setHostInputAllowed(hostInputAllowed)
                fit.bind(item, dark) { value ->
                    if (dial === fit && fit.parent === layer) dispatch(item.id, value.toString())
                }
                fit
            }
            "settings-calibration" -> {
                val press = button ?: NativeCalibrationPressButton(layer.context, progressClock) { dispatch("calibration.press", it) }
                    .also { button = it }
                press.bind(item, dark, preview = preview)
                press
            }
            else -> return
        }
        val left = bounds[offset + 1]
        val top = bounds[offset + 2]
        val width = bounds[offset + 3] - left
        val height = bounds[offset + 4] - top
        val placed = view.layoutParams as? FrameLayout.LayoutParams
        if (placed == null || placed.width != width || placed.height != height ||
            placed.leftMargin != left || placed.topMargin != top) {
            val params = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT)
            params.leftMargin = left
            params.topMargin = top
            if (view.parent == null) layer.addView(view, params) else view.layoutParams = params
        }
    }

    fun disableDial(item: NativeItem, dark: Boolean) {
        dial?.bind(item.copy(enabled = false), dark) {}
    }

    fun clearDial() {
        dial?.let { it.close(); (it.parent as? FrameLayout)?.removeView(it) }
        dial = null
    }

    fun clear() {
        clearDial()
        curve?.let { (it.parent as? FrameLayout)?.removeView(it) }
        button?.let { it.retire(); (it.parent as? FrameLayout)?.removeView(it) }
        curve = null
        button = null
    }
}

internal class NativeCalibrationPressButton(
    context: Context,
    progressClock: NativeWaveformClock = DisplayWaveformClock(),
    private val action: (String) -> Unit,
) : Button(context) {
    private var sampledPointer = -1
    private var startedAt = 0L
    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var timed = false
    private var cancelButtonPress = false
    private var holding = false

    private var retired = false
    private var sampleId: Long? = null
    private var progress: Float? = null
    private val fill = CalibrationProgressFill(progressClock) { invalidate() }
    private var live = true
    private val closeGlyph by lazy { requireNotNull(context.getDrawable(R.drawable.reverb_icon_close)).mutate() }
    private var untimedPadding: Rect? = null
    private var beganAt = 0L
    private var progressColor = 0
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init { isAllCaps = false }

    fun bind(item: NativeItem, dark: Boolean? = null, inputAllowed: Boolean = true, preview: Boolean = false) {
        if (retired) return
        val nextId = item.calibrationSampleId
        val wasRunning = holding || timed
        val newSample = sampleId != nextId
        if (newSample) {
            // A down starts its own held sample before the first non-null publication.
            // Any later replacement retires the captured pointer without acting on the new sample.
            if (sampleId != null || cancelButtonPress) forgetPointer()
            beganAt = SystemClock.uptimeMillis()
        }
        sampleId = nextId
        progress = item.calibrationProgress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
        timed = item.value == "timed"
        holding = item.value == "holding"
        live = inputAllowed && !preview
        if (newSample || !wasRunning && (holding || timed)) fill.snap(0f)
        updateProgress()
        if (cancelButtonPress && !timed) cancelSample()
        isEnabled = item.enabled && inputAllowed
        if (!isEnabled || !live) cancelSample()
        if (dark != null) bindMaterial(dark, item.enabled || holding || timed)
        ViewCompat.setStateDescription(this, if (holding || timed) progress?.let { "${(it * 100).roundToInt()}%" }
            ?: context.getString(R.string.silence_sampling) else null)
        invalidate()
        if (text != item.label) text = item.label
        bindCancelGlyph()
        contentDescription = if (item.value == "idle")
            "${item.label}. ${context.getString(R.string.silence_calibration_hint)}" else item.label
    }

    private fun updateProgress() {
        val target = progress
        if (target != null && (timed || holding) && !retired && live &&
            isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            fill.retarget(target)
        } else fill.snap(target ?: 0f)
    }

    private fun bindCancelGlyph() {
        if (timed) {
            closeGlyph.setTint(currentTextColor)
            if (untimedPadding == null) {
                untimedPadding = Rect(paddingStart, paddingTop, paddingEnd, paddingBottom)
                sizeCancelGlyph(width, height)
                requestLayout()
            }
        } else untimedPadding?.let { padding ->
            setCompoundDrawablesRelative(null, null, null, null)
            compoundDrawablePadding = 0
            setPaddingRelative(padding.left, padding.top, padding.right, padding.bottom)
            untimedPadding = null
        }
    }

    // TextView draws a leading compound drawable at its start padding. Center the whole
    // icon/label pair and leave the normal Button in charge of shaping and wrapping the label.
    private fun sizeCancelGlyph(w: Int, h: Int) {
        val density = resources.displayMetrics.density
        val inset = (12 * density).roundToInt()
        val available = (w - 2 * inset).coerceAtLeast(0)
        val size = (20 * density).roundToInt()
        val iconWidth = minOf(size, available)
        val vertical = (8 * density).roundToInt()
        val iconHeight = minOf(size, (h - 2 * vertical).coerceAtLeast(0))
        val gap = minOf((8 * density).roundToInt(), available - iconWidth)
        val labelWidth = minOf(ceil(Layout.getDesiredWidth(text, paint).toDouble()).toInt(), available - iconWidth - gap)
        val spare = (w - iconWidth - gap - labelWidth).coerceAtLeast(0)
        val left = (spare / 2f).roundToInt()
        val right = spare - left
        if (compoundDrawablesRelative[0] !== closeGlyph || closeGlyph.bounds.width() != iconWidth ||
            closeGlyph.bounds.height() != iconHeight) {
            closeGlyph.setBounds(0, 0, iconWidth, iconHeight)
            setCompoundDrawablesRelative(closeGlyph, null, null, null)
        }
        if (compoundDrawablePadding != gap) compoundDrawablePadding = gap
        if (paddingLeft != left || paddingRight != right || paddingTop != vertical || paddingBottom != vertical) {
            setPadding(left, vertical, right, vertical)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (timed) sizeCancelGlyph(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun bindMaterial(dark: Boolean, active: Boolean) {
        // The Rust window publishes this tile before mounting its Kotlin-owned controls.
        val tile = ReverbMaterialBinding.cachedGrain() ?: return
        val density = resources.displayMetrics.density
        val alpha = NativeSurfaceMaterial.foregroundGrainAlpha(dark)
        val key = alpha or (if (active) 256 else 0)
        val primary = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.FILLED_FILL)
        val field = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.NEUTRAL_FILL)
        val ink = NativeSurfaceMaterial.color(context, dark, if (active) NativeSurfaceMaterial.NEUTRAL_INK else NativeSurfaceMaterial.MUTED_INK)
        val opacity = ((if (active) .12f else .06f) * 255).roundToInt()
        fun channel(top: Int, bottom: Int) = (top * opacity + bottom * (255 - opacity) + 127) / 255
        val fill = Color.rgb(channel(Color.red(primary), Color.red(field)), channel(Color.green(primary), Color.green(field)),
            channel(Color.blue(primary), Color.blue(field)))
        progressColor = (primary and 0xffffff) or (56 shl 24)
        val textColor = if (active) ink else (ink and 0xffffff) or (97 shl 24)
        if (currentTextColor != textColor) setTextColor(textColor)
        if (ReverbMaterialBinding.matches(this, fill, ink, key, density)) return
        val base = GradientDrawable().apply { setColor(fill); cornerRadius = 12 * density }
        val grain = ReverbMaterialBinding.grainLayer(tile, alpha, 0, 0)
        backgroundTintList = null
        background = ReverbMaterialBinding(arrayOf(base, grain), fill, ink, key, density)
        clipToOutline = true
        foreground = RippleDrawable(ColorStateList.valueOf((ink and 0xffffff) or (31 shl 24)), null, null)
    }

    override fun onDraw(canvas: Canvas) {
        if (holding || timed) {
            val fraction = if (progress == null) 1f else fill.value.coerceIn(0f, 1f)
            progressPaint.color = progressColor
            if (progress == null) {
                val phase = (SystemClock.uptimeMillis() - beganAt) % 1800L / 900.0
                val pulsing = live && !retired && isAttachedToWindow && isShown &&
                    windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()
                val pulse = if (pulsing) .45 + .55 * (1 - cos(Math.PI * phase)) / 2 else .7
                progressPaint.alpha = (Color.alpha(progressColor) * pulse).roundToInt()
                if (pulsing) postInvalidateOnAnimation()
            }
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            canvas.drawRect(if (rtl) width * (1 - fraction) else 0f, 0f,
                if (rtl) width.toFloat() else width * fraction, height.toFloat(), progressPaint)
        }
        super.onDraw(canvas)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (timed || holding) progress?.let {
            info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, 1f, it)
        }
    }

    fun retire() {
        retired = true
        fill.snap(0f)
        cancelSample()
        isEnabled = false
    }

    override fun performClick(): Boolean {
        if (retired || !isEnabled || !live) return false
        super.performClick()
        if (isEnabled) action("click")
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!live || retired) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!isEnabled || holding) return true
            cancelButtonPress = timed
            sampledPointer = event.getPointerId(0)
            startedAt = event.eventTime
            downX = event.x
            downY = event.y
            drawableHotspotChanged(event.x, event.y)
            isPressed = true
            if (!cancelButtonPress) action("down")
            return true
        }
        if (sampledPointer == -1) return true
        val dx = event.x - downX
        val dy = event.y - downY
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.pointerCount != 1 ||
            event.getPointerId(0) != sampledPointer || event.x !in 0f..width.toFloat() || event.y !in 0f..height.toFloat() ||
            dx * dx + dy * dy > slop * slop) {
            cancelSample()
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            sampledPointer = -1
            isPressed = false
            if (cancelButtonPress) {
                cancelButtonPress = false
                if (timed) performClick()
            } else action(if (event.eventTime - startedAt >= ViewConfiguration.getLongPressTimeout()) "release" else "tap")
        }
        return true
    }

    private fun forgetPointer() {
        sampledPointer = -1
        isPressed = false
        cancelButtonPress = false
    }

    fun cancelSample() {
        if (sampledPointer == -1) return
        val ownedStart = !cancelButtonPress
        forgetPointer()
        if (ownedStart) action("cancel")
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelSample()
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) updateProgress() else fill.snap(progress ?: 0f)
    }

    override fun onDetachedFromWindow() {
        fill.snap(progress ?: 0f)
        cancelSample()
        super.onDetachedFromWindow()
    }
}

/** Unit-mass, critically damped progress spring. A retarget inherits the last displayed
 * value and velocity; accessibility continues to publish the owner's actual sample. */
private class CalibrationProgressFill(private val clock: NativeWaveformClock, private val redraw: () -> Unit) {
    var value = 0f
        private set
    private var target = 0f
    private var velocity = 0.0
    private var displacement = 0.0
    private var slope = 0.0
    private var playNanos = 0.0
    private var lastFrame: Long? = null
    private var pending: Choreographer.FrameCallback? = null

    fun snap(next: Float) {
        pending?.let(clock::remove)
        pending = null
        lastFrame = null
        target = next
        value = next
        velocity = 0.0
    }

    fun retarget(next: Float) {
        if (!ValueAnimator.areAnimatorsEnabled()) { snap(next); return }
        if (next == target) return
        target = next
        displacement = (value - next).toDouble()
        slope = velocity + 20 * displacement // sqrt(stiffness 400)
        playNanos = 0.0
        if (pending != null) return
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                if (pending !== this) return
                val scale = ValueAnimator.getDurationScale()
                if (scale > 0f) {
                    playNanos += (time - (lastFrame ?: time)).coerceAtLeast(0) / scale.toDouble()
                    lastFrame = time
                    val seconds = (playNanos / 1_000_000).toLong() / 1000.0
                    val decay = exp(-20 * seconds)
                    val delta = displacement + slope * seconds
                    value = (target + delta * decay).toFloat()
                    velocity = (slope - 20 * delta) * decay
                    // Duration ends at the final .0005 displacement crossing, truncated to ms.
                    val nextMs = seconds + .001
                    val extremum = if (slope == 0.0) 0.0 else .05 - displacement / slope
                    val lastPeak = maxOf(nextMs, extremum)
                    if (abs(distance(nextMs)) > .0005 || abs(distance(lastPeak)) > .0005) {
                        redraw()
                        clock.post(this)
                        return
                    }
                }
                snap(target)
                redraw()
            }
        }
        pending = callback
        clock.post(callback)
    }

    private fun distance(seconds: Double) = (displacement + slope * seconds) * exp(-20 * seconds)
}
