package app.smallthingz.reverb

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.content.res.Configuration
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import org.smallthingz.ui.NativeSurfaceMaterial
import kotlin.math.roundToInt

@Keep
internal object NativeClearanceDialRust {
    init { ReverbAndroidRuntime.ensureLoaded() }
    external fun create(min: Float, max: Float, reset: Float): Long
    external fun bind(handle: Long, value: Float, enabled: Boolean)
    external fun event(handle: Long, operation: Int, id: Int, x: Float, y: Float, density: Float): Long
    external fun face(handle: Long, width: Int, height: Int, maxLabelHeight: Int, labelWidth: Int,
                      labelHeight: Int, density: Float, out: FloatArray)
    external fun close(handle: Long)
}

/** One native-ui ArcDial per mounted face. A preview binds colors and text with no input owner. */
internal class NativeSettingsClearanceDial(context: Context) : FrameLayout(context), AutoCloseable {
    private val density get() = resources.displayMetrics.density
    private var handle = NativeClearanceDialRust.create(SILENCE_MIN_CLEARANCE_DB, SILENCE_MAX_CLEARANCE_DB,
        SILENCE_DEFAULT_CLEARANCE_DB)
    private var publish: ((Float) -> Unit)? = null
    private var current = SILENCE_DEFAULT_CLEARANCE_DB
    private var description = ""
    private var boundSession: Any? = null
    private var hostInputAllowed = true
    private var lifecycle: Lifecycle? = null
    private val observeLifecycle = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) cancelGesture()
    }
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var rail = 0
    private var indicator = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val face = FloatArray(9)
    private val label = valueLabel(context)
    private val maximumLabel = valueLabel(context)

    init {
        check(handle != 0L)
        setWillNotDraw(false)
        addView(label)
    }

    fun bind(item: NativeItem, dark: Boolean, onValue: ((Float) -> Unit)?) {
        if (handle == 0L) return
        require(item.kind == "settings-clearance")
        val value = item.value.toFloatOrNull()
        val valid = value != null && value in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB
        val enabled = item.enabled && valid
        if (!enabled || onValue == null || tag != item.id || current != value || boundSession !== item.clearanceSession) cancelGesture()
        boundSession = item.clearanceSession
        tag = item.id
        description = item.label
        publish = if (valid) onValue else null
        visibility = if (valid) View.VISIBLE else View.INVISIBLE
        isEnabled = enabled
        isFocusable = enabled && publish != null
        isClickable = isFocusable
        importantForAccessibility = if (publish != null) View.IMPORTANT_FOR_ACCESSIBILITY_YES
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        rail = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.MUTED_INK)
        indicator = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.FILLED_FILL)
        label.setTextColor(NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.NEUTRAL_INK))
        label.alpha = if (enabled) 1f else .5f
        maximumLabel.text = context.getString(R.string.silence_fit_short, SILENCE_MAX_CLEARANCE_DB.roundToInt())
        if (valid) current = requireNotNull(value)
        NativeClearanceDialRust.bind(handle, current, enabled)
        updateValue()
    }

    private fun updateValue() {
        val rounded = current.roundToInt()
        val text = context.getString(R.string.silence_fit_short, rounded)
        if (label.text.toString() != text) label.text = text
        val state = context.getString(R.string.silence_fit_value, rounded)
        contentDescription = description
        ViewCompat.setStateDescription(this, state)
        updateFace()
        invalidate()
    }

    private fun updateFace() {
        if (handle != 0L && measuredWidth > 0) {
            NativeClearanceDialRust.face(handle, measuredWidth, measuredHeight, maximumLabel.measuredHeight,
                label.measuredWidth, label.measuredHeight, density, face)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize((104 * density).roundToInt(), widthMeasureSpec)
        val atMost = MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST)
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        maximumLabel.layoutDirection = layoutDirection
        maximumLabel.measure(atMost, unspecified)
        label.measure(atMost, unspecified)
        NativeClearanceDialRust.face(handle, width, 0, maximumLabel.measuredHeight, label.measuredWidth,
            label.measuredHeight, density, face)
        setMeasuredDimension(width, resolveSize(face[8].toInt(), heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        updateFace()
        val x = face[6].toInt()
        val y = face[7].toInt()
        label.layout(x, y, x + label.measuredWidth, y + label.measuredHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (handle == 0L) return
        val x = face[0]
        val y = face[1]
        val r = face[2]
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3 * density
        paint.color = rail
        paint.alpha = if (isEnabled) 255 else 45
        canvas.drawArc(x - r, y - r, x + r, y + r, 135f, 270f, false, paint)
        paint.color = indicator
        paint.alpha = if (isEnabled) 255 else 90
        canvas.drawArc(x - r, y - r, x + r, y + r, 135f, face[3], false, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(face[4], face[5], 5 * density, paint)
        if (isFocused) {
            paint.alpha = 255
            paint.strokeWidth = 2 * density
            paint.style = Paint.Style.STROKE
            canvas.drawRoundRect(density, density, width - density, height - density, 12 * density, 12 * density, paint)
        }
    }

    fun setHostInputAllowed(allowed: Boolean) {
        if (!allowed) cancelGesture()
        hostInputAllowed = allowed
    }

    private fun admitsInput() = handle != 0L && hostInputAllowed && publish != null && isEnabled && isAttachedToWindow &&
        isShown && hasWindowFocus() && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun route(operation: Int, id: Int = 0, x: Float = 0f, y: Float = 0f): Boolean {
        val result = NativeClearanceDialRust.event(handle, operation, id, x, y, density)
        if ((result and 4L) != 0L) parent?.requestDisallowInterceptTouchEvent(true)
        if ((result and 8L) != 0L) {
            pointer = MotionEvent.INVALID_POINTER_ID
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        if ((result and 2L) != 0L) {
            current = Float.fromBits((result ushr 32).toInt())
            updateValue()
            publish?.invoke(current)
        }
        if ((result and 16L) != 0L) performClick()
        return (result and 1L) != 0L
    }

    fun cancelGesture() {
        if (handle != 0L && pointer != MotionEvent.INVALID_POINTER_ID) route(CANCEL)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!admitsInput()) { cancelGesture(); return false }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelGesture()
            pointer = event.getPointerId(0)
            return route(DOWN, pointer, event.x, event.y)
        }
        if (pointer == MotionEvent.INVALID_POINTER_ID) return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) { cancelGesture(); false }
                else route(MOVE, pointer, event.getX(index), event.getY(index))
            }
            MotionEvent.ACTION_UP -> if (event.getPointerId(event.actionIndex) == pointer) route(UP)
                else { cancelGesture(); false }
            MotionEvent.ACTION_POINTER_UP -> route(POINTER_UP, event.getPointerId(event.actionIndex))
            MotionEvent.ACTION_CANCEL -> route(CANCEL)
            else -> true
        }
    }

    override fun performClick(): Boolean = admitsInput() && super.performClick()

    private fun key(code: Int, down: Boolean): Boolean {
        if (!admitsInput()) return false
        val id = when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT -> 2
            KeyEvent.KEYCODE_MOVE_HOME -> 3
            KeyEvent.KEYCODE_MOVE_END -> 4
            KeyEvent.KEYCODE_R -> 5
            else -> return false
        }
        return route(if (down) KEY_DOWN else KEY_UP, id)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent) = key(keyCode, true) || super.onKeyDown(keyCode, event)
    override fun onKeyUp(keyCode: Int, event: KeyEvent) = key(keyCode, false) || super.onKeyUp(keyCode, event)

    override fun getAccessibilityClassName(): CharSequence = SeekBar::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            SILENCE_MIN_CLEARANCE_DB, SILENCE_MAX_CLEARANCE_DB, current)
        if (!admitsInput()) return
        info.isScrollable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.silence_fit_reset,
            context.getString(R.string.silence_fit_reset)))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!admitsInput()) return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> route(ACCESSIBILITY, 1)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> route(ACCESSIBILITY, 2)
            android.R.id.accessibilityActionSetProgress -> {
                val key = AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
                arguments != null && arguments.containsKey(key) && route(ACCESSIBILITY, 3, arguments.getFloat(key, Float.NaN))
            }
            R.id.silence_fit_reset -> route(ACCESSIBILITY, 4)
            else -> super.performAccessibilityAction(action, arguments)
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture()
    }

    override fun onCancelPendingInputEvents() {
        cancelGesture()
        super.onCancelPendingInputEvents()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (handle != 0L) {
            lifecycle = findViewTreeLifecycleOwner()?.lifecycle
            lifecycle?.addObserver(observeLifecycle)
        }
    }

    override fun onDetachedFromWindow() {
        lifecycle?.removeObserver(observeLifecycle)
        lifecycle = null
        cancelGesture()
        super.onDetachedFromWindow()
    }

    override fun close() {
        lifecycle?.removeObserver(observeLifecycle)
        lifecycle = null
        cancelGesture()
        publish = null
        boundSession = null
        if (handle != 0L) NativeClearanceDialRust.close(handle)
        handle = 0L
        isEnabled = false
        isClickable = false
        isFocusable = false
    }

    private data class LabelMeasurement(val configuration: Configuration, val width: Int, val rtl: Boolean, val height: Int)

    companion object {
        private fun valueLabel(context: Context) = TextView(context).apply {
            // TextView consults these on setText after measurement, even for an off-tree label.
            layoutParams = FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            isClickable = false
        }

        /** Rust supplies the actual fit rectangle after applying section gutters, recipe and RTL. */
        @Keep @JvmStatic
        fun maximumLabelHeight(host: FrameLayout, width: Int, rtl: Boolean): Int {
            val config = host.resources.configuration
            val cached = host.getTag(R.id.native_clearance_label_measure) as? LabelMeasurement
            if (cached != null && cached.configuration == config && cached.width == width && cached.rtl == rtl) {
                return cached.height
            }
            val maximum = valueLabel(host.context).apply {
                layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                text = context.getString(R.string.silence_fit_short, SILENCE_MAX_CLEARANCE_DB.roundToInt())
                measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            }
            val height = maximum.measuredHeight
            host.setTag(R.id.native_clearance_label_measure, LabelMeasurement(Configuration(config), width, rtl, height))
            return height
        }

        private const val DOWN = 1
        private const val MOVE = 2
        private const val UP = 3
        private const val CANCEL = 4
        private const val POINTER_UP = 5
        private const val KEY_DOWN = 6
        private const val KEY_UP = 7
        private const val ACCESSIBILITY = 8
    }
}
