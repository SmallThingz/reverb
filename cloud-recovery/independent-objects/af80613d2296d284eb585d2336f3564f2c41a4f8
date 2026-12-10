package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SettingsCurve
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.SeekBar
import org.smallthingz.ui.NativeSurfaceMaterial

internal data class NativeSettingsCurveModel(
    val points: List<SilencePoint>, val selected: Int, val peaks: List<Float>?, val maximumHz: Int, val revision: Long,
) {
    fun decodeEdit(payload: String): SilenceCurveEdit? {
        val fields = payload.split(':', limit = 4)
        if (fields.size != 4 || fields[0].toLongOrNull() != revision) return null
        val index = fields[1].toIntOrNull()?.takeIf { it in points.indices } ?: return null
        val hz = fields[2].toIntOrNull() ?: return null
        val db = fields[3].toIntOrNull() ?: return null
        val fixed = index == 0 || index == points.lastIndex
        if (!SettingsCurve.validEdit(hz, db, if (fixed) points[index].hz else points[index-1].hz + 1,
                if (fixed) points[index].hz else points[index+1].hz - 1)) return null
        val point = SilencePoint(hz, db)
        return SilenceCurveEdit(points.toMutableList().apply { set(index, point) }, index, points[index] != point)
    }
}

/** Reference frequency/dB axes and hit geometry, backed by the app's shared drag/commit owner. */
internal class NativeSettingsCurve(context: Context, private val publish: (String) -> Unit) : View(context) {
    private val gesture = SilenceCurveGesture()
    private var model: NativeSettingsCurveModel? = null
    private val density = resources.displayMetrics.density
    private val tickSize = sp(11f)
    private val valueSize = sp(12f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val area = Path()
    private var paintedEnabled = true
    private var ink = 0
    private var cutoffInk = 0
    private var accent = 0
    private var plot = SilenceCurvePlot(0f, 0f, 0f, 0f)
    private val metrics = FloatArray(7)
    private var bins = FloatArray(0)
    private var pointer = -1
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    init { isFocusable = true; isClickable = true }

    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    fun bind(item: NativeItem, dark: Boolean, inputAllowed: Boolean = true) {
        val next = requireNotNull(item.curve)
        if (model?.revision != next.revision) cancelDrag()
        paintedEnabled = item.enabled
        gesture.bind(next.points, next.selected, item.enabled && inputAllowed)
        if (!gesture.active && pointer != -1) cancelDrag()
        model = next
        isEnabled = item.enabled && inputAllowed
        ink = context.getColor(if (dark) android.R.color.white else android.R.color.black)
        cutoffInk = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.MUTED_INK)
        val color = TypedValue()
        accent = if (context.theme.resolveAttribute(android.R.attr.colorAccent, color, true)) {
            if (color.resourceId == 0) color.data else context.getColor(color.resourceId)
        } else ink
        contentDescription = item.label
        invalidate()
    }

    override fun getAccessibilityClassName(): CharSequence = SeekBar::class.java.name

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cancelDrag()
        paint.textSize = tickSize
        val tickHeight = paint.fontMetrics.let { it.bottom - it.top }
        val dbWidth = paint.measureText("-96")
        metrics[4] = paint.fontMetrics.bottom
        metrics[5] = (paint.ascent() + paint.descent()) / 2
        paint.textSize = valueSize
        val font = paint.fontMetrics
        metrics[6] = -font.top
        SettingsCurve.layout(metrics, w, h, density, tickHeight, font.bottom - font.top, dbWidth,
            paint.measureText("20000 Hz"), paint.measureText("-96 dBFS"))
        plot = SilenceCurvePlot(metrics[0], metrics[1], metrics[2], metrics[3])
    }

    override fun onDraw(canvas: Canvas) {
        val state = model ?: return
        if (plot.width <= 0 || plot.height <= 0) return
        val peaks = state.peaks
        val count = peaks?.size ?: 0
        if (bins.size != count) bins = FloatArray(count)
        if (peaks != null) for (i in peaks.indices) bins[i] = peaks[i]
        SettingsCurve.draw(canvas, paint, path, area, metrics, gesture.packedPoints(), bins,
            gesture.selected, state.maximumHz, width, height, density, tickSize, valueSize,
            ink, cutoffInk, accent, paintedEnabled)
    }

    private fun emitSelection() {
        val p = gesture.points[gesture.selected]
        publish("${model?.revision}:${gesture.selected}:${p.hz}:${p.db}")
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelDrag()
            if (!isEnabled || !gesture.begin(event.x, event.y, plot, 32 * density, slop)) return false
            pointer = event.getPointerId(0)
            parent?.requestDisallowInterceptTouchEvent(true)
            invalidate()
            return true
        }
        if (pointer == -1) return false
        val index = event.findPointerIndex(pointer)
        if (index < 0 || event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelDrag()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_UP) {
            gesture.move(event.getX(index), event.getY(index))
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val edit = gesture.finish()
                releasePointer()
                if (edit != null) { emitSelection(); performClick() }
            }
            invalidate()
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val index = gesture.selected
        val point = gesture.points[index]
        val db = point.db
        info.text = context.getString(R.string.silence_curve_accessibility_value,
            index + 1, gesture.points.size, point.hz, db)
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, SILENCE_MIN_DB.toFloat(), 0f, db.toFloat())
        if (!isEnabled) return
        fun add(id: Int, label: Int) = info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, context.getString(label)))
        val actions = gesture.availableActions()
        if (actions and SettingsCurve.PREV != 0) add(R.id.silence_curve_previous_point_action, R.string.silence_curve_previous_point)
        if (actions and SettingsCurve.NEXT != 0) add(R.id.silence_curve_next_point_action, R.string.silence_curve_next_point)
        if (actions and SettingsCurve.FREQ_DOWN != 0) add(R.id.silence_curve_lower_frequency_action, R.string.silence_curve_lower_frequency)
        if (actions and SettingsCurve.FREQ_UP != 0) add(R.id.silence_curve_higher_frequency_action, R.string.silence_curve_higher_frequency)
        if (actions and SettingsCurve.DB_DOWN != 0) add(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, R.string.silence_curve_lower_cutoff)
        if (actions and SettingsCurve.DB_UP != 0) add(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, R.string.silence_curve_raise_cutoff)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!isEnabled) return super.performAccessibilityAction(action, arguments)
        val changed = when (action) {
            R.id.silence_curve_previous_point_action -> gesture.selectPoint(gesture.selected - 1)
            R.id.silence_curve_next_point_action -> gesture.selectPoint(gesture.selected + 1)
            R.id.silence_curve_lower_frequency_action -> gesture.adjustFrequency(-1) != null
            R.id.silence_curve_higher_frequency_action -> gesture.adjustFrequency(1) != null
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> gesture.adjustCutoff(-1) != null
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> gesture.adjustCutoff(1) != null
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                val db = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN) ?: return false
                if (!db.isFinite()) return false
                gesture.setCutoff(db.roundToInt()) != null
            }
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return finishControlEdit(changed)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return super.onKeyDown(keyCode, event)
        val changed = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val step = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (event.isShiftPressed) gesture.adjustFrequency(step) != null else gesture.selectPoint(gesture.selected + step)
            }
            KeyEvent.KEYCODE_DPAD_UP -> gesture.adjustCutoff(1) != null
            KeyEvent.KEYCODE_DPAD_DOWN -> gesture.adjustCutoff(-1) != null
            else -> return super.onKeyDown(keyCode, event)
        }
        finishControlEdit(changed)
        return true
    }

    private fun finishControlEdit(changed: Boolean): Boolean {
        releasePointer()
        invalidate()
        if (changed) emitSelection()
        return changed
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        super.performClick()
        return true
    }

    private fun releasePointer() {
        if (pointer != -1) parent?.requestDisallowInterceptTouchEvent(false)
        pointer = -1
    }

    fun cancelDrag() {
        gesture.cancel()
        releasePointer()
        invalidate()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelDrag()
    }
    override fun onDetachedFromWindow() { cancelDrag(); super.onDetachedFromWindow() }
}
