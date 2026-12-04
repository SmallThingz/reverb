package app.smallthingz.reverb

import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout

/** These Views share the editor plane. Their stable identities retain the current pointer across
 * the owner's progress frames; page/route removal retires the pointer and its view together. */
internal class NativeSettingsCalibrationSlots(private val dispatch: (String, String) -> Unit) {
    private var curve: NativeSettingsCurve? = null
    private var button: NativeCalibrationPressButton? = null

    fun bind(layer: FrameLayout, item: NativeItem, dark: Boolean, bounds: IntArray, offset: Int) {
        val view: View = when (item.kind) {
            "settings-curve" -> {
                if (item.curve == null) return // An inert restored About backdrop carries only the wire fields.
                val graph = curve ?: NativeSettingsCurve(layer.context) { dispatch("curve.graph", it) }.also { curve = it }
                graph.bind(item, dark)
                graph
            }
            "settings-calibration" -> {
                val press = button ?: NativeCalibrationPressButton(layer.context) { dispatch("calibration.press", it) }
                    .also { button = it }
                press.bind(item)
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

    fun clear() {
        curve?.let { (it.parent as? FrameLayout)?.removeView(it) }
        button?.let { (it.parent as? FrameLayout)?.removeView(it) }
        curve = null
        button = null
    }
}

internal class NativeCalibrationPressButton(context: Context, private val action: (String) -> Unit) : Button(context) {
    private var sampledPointer = -1
    private var startedAt = 0L
    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var timed = false
    private var cancelButtonPress = false
    private var holding = false

    init { isAllCaps = false }

    fun bind(item: NativeItem) {
        timed = item.value == "timed"
        holding = item.value == "holding"
        if (cancelButtonPress && !timed) cancelSample()
        isEnabled = item.enabled
        if (!isEnabled) cancelSample()
        if (text != item.label) text = item.label
        contentDescription = if (item.value == "idle")
            "${item.label}. ${context.getString(R.string.silence_calibration_hint)}" else item.label
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (isEnabled) action("click")
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!isEnabled || holding) return true
            cancelButtonPress = timed
            sampledPointer = event.getPointerId(0)
            startedAt = event.eventTime
            downX = event.x
            downY = event.y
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

    private fun cancelSample() {
        if (sampledPointer == -1) return
        sampledPointer = -1
        isPressed = false
        val ownedStart = !cancelButtonPress
        cancelButtonPress = false
        if (ownedStart) action("cancel")
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelSample()
    }
    override fun onDetachedFromWindow() { cancelSample(); super.onDetachedFromWindow() }
}
