package app.smallthingz.reverb

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.os.Bundle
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
        val db = fields[3].toIntOrNull()?.takeIf { it in SILENCE_MIN_DB..0 } ?: return null
        val allowed = if (index == 0 || index == points.lastIndex) points[index].hz..points[index].hz
            else points[index - 1].hz + 1 until points[index + 1].hz
        if (hz !in allowed) return null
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
    private var pointer = -1
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    init { isFocusable = true; isClickable = true }

    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    private fun alpha(color: Int, opacity: Int) = (color and 0xffffff) or (opacity shl 24)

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
        describePoint()
        invalidate()
    }

    private fun describePoint() {
        val i = gesture.selected
        val p = gesture.points[i]
        // API 28/29 expose the value alongside the description.
        val value = context.getString(R.string.silence_curve_accessibility_value, i + 1, gesture.points.size, p.hz, p.db)
        if (android.os.Build.VERSION.SDK_INT >= 30) stateDescription = value
        else contentDescription = "${context.getString(R.string.silence_graph_description)} $value"
    }

    override fun getAccessibilityClassName(): CharSequence = SeekBar::class.java.name

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cancelDrag()
        paint.textSize = tickSize
        val tickHeight = paint.fontMetrics.let { it.bottom - it.top }
        val left = paint.measureText("-96") + 8 * density
        paint.textSize = valueSize
        val lineHeight = paint.fontMetrics.let { it.bottom - it.top }
        val stacked = paint.measureText("20000 Hz") + paint.measureText("-96 dBFS") + 12 * density > w
        val header = if (stacked) 2 * lineHeight + 4 * density else lineHeight
        plot = SilenceCurvePlot(left, header + 8 * density + tickHeight / 2, w - 16 * density, h - tickHeight - 8 * density)
    }

    override fun onDraw(canvas: Canvas) {
        val state = model ?: return
        if (plot.width <= 0 || plot.height <= 0) return
        val selected = gesture.points[gesture.selected]
        paint.style = Paint.Style.FILL
        paint.color = ink
        paint.textSize = valueSize
        val freq = "${selected.hz} Hz"
        val cutoff = "${selected.db} dBFS"
        canvas.drawText(freq, 0f, -paint.fontMetrics.top, paint)
        val labelWidth = paint.measureText(cutoff)
        val baseline = if (paint.measureText(freq) + labelWidth + 12 * density <= width) -paint.fontMetrics.top
            else plot.top - 8 * density
        canvas.drawText(cutoff, width - labelWidth, baseline, paint)
        paint.textSize = tickSize
        paint.strokeWidth = density
        for (db in 0 downTo -96 step 24) {
            val y = plot.y(db)
            paint.color = alpha(ink, 38)
            canvas.drawLine(plot.left, y, plot.right, y, paint)
            paint.color = alpha(ink, 170)
            canvas.drawText(db.toString(), 0f, y - (paint.ascent() + paint.descent()) / 2, paint)
        }
        var previousRight = Float.NEGATIVE_INFINITY
        val lastLabel = plot.right - paint.measureText("20k")
        for (hz in intArrayOf(20, 100, 1000, 10000, 20000)) {
            val x = plot.x(hz)
            paint.color = alpha(ink, 32)
            canvas.drawLine(x, plot.top, x, plot.bottom, paint)
            val label = if (hz < 1000) hz.toString() else "${hz / 1000}k"
            val size = paint.measureText(label)
            val start = (x - size / 2).coerceIn(plot.left, (plot.right - size).coerceAtLeast(plot.left))
            if (hz == 20000 || start >= previousRight + 6 * density && start + size <= lastLabel - 6 * density) {
                paint.color = alpha(ink, 170)
                canvas.drawText(label, start, height - paint.fontMetrics.bottom, paint)
                previousRight = start + size
            }
        }
        state.peaks?.takeIf { it.size >= 2 }?.let { peaks ->
            path.reset(); path.moveTo(plot.left, plot.bottom)
            peaks.forEachIndexed { i, db -> path.lineTo(plot.x(i.toFloat() / peaks.lastIndex), plot.y((-db / 96f).coerceIn(0f, 1f))) }
            path.lineTo(plot.right, plot.bottom); path.close()
            paint.color = alpha(ink, 66); canvas.drawPath(path, paint)
        }
        path.reset()
        for ((i, p) in gesture.points.withIndex()) {
            if (i == 0) path.moveTo(plot.x(p.hz), plot.y(p.db)) else path.lineTo(plot.x(p.hz), plot.y(p.db))
        }
        area.set(path)
        area.lineTo(plot.right, plot.bottom)
        area.lineTo(plot.left, plot.bottom)
        area.close()
        paint.color = alpha(accent, 24)
        canvas.drawPath(area, paint)
        if (state.maximumHz < SILENCE_MAX_HZ) {
            val x = plot.x(state.maximumHz)
            val save = canvas.save()
            canvas.clipRect(plot.left, plot.top, plot.right, plot.bottom)
            paint.color = alpha(cutoffInk, 35)
            canvas.drawRect(x, plot.top, plot.right, plot.bottom, paint)
            paint.color = alpha(cutoffInk, 100)
            paint.strokeWidth = density
            canvas.drawLine(x, plot.top, x, plot.bottom, paint)
            canvas.restoreToCount(save)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * density
        paint.color = accent
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        for ((i, p) in gesture.points.withIndex()) {
            val chosen = i == gesture.selected
            if (chosen) {
                paint.color = alpha(accent, 55)
                canvas.drawCircle(plot.x(p.hz), plot.y(p.db), 14 * density, paint)
            }
            paint.color = if (paintedEnabled) accent else alpha(ink, 140)
            canvas.drawCircle(plot.x(p.hz), plot.y(p.db), (if (chosen) 7 else 5) * density, paint)
        }
    }

    private fun emitSelection() {
        val p = gesture.points[gesture.selected]
        publish("${model?.revision}:${gesture.selected}:${p.hz}:${p.db}")
        describePoint()
        invalidate()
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
                pointer = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                if (edit != null) { emitSelection(); performClick() }
            }
            invalidate()
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val index = gesture.selected
        val db = gesture.points[index].db
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, SILENCE_MIN_DB.toFloat(), 0f, db.toFloat())
        if (!isEnabled) return
        fun add(id: Int, label: Int) = info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, context.getString(label)))
        if (index > 0) add(R.id.silence_curve_previous_point_action, R.string.silence_curve_previous_point)
        if (index < gesture.points.lastIndex) add(R.id.silence_curve_next_point_action, R.string.silence_curve_next_point)
        if (gesture.canAdjustFrequency(-1)) add(R.id.silence_curve_lower_frequency_action, R.string.silence_curve_lower_frequency)
        if (gesture.canAdjustFrequency(1)) add(R.id.silence_curve_higher_frequency_action, R.string.silence_curve_higher_frequency)
        if (db > SILENCE_MIN_DB) add(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, R.string.silence_curve_lower_cutoff)
        if (db < 0) add(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, R.string.silence_curve_raise_cutoff)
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
                val db = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN)
                db != null && db.isFinite() && gesture.setCutoff(db.roundToInt()) != null
            }
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (changed) emitSelection()
        return changed
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val step = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (event.isShiftPressed) gesture.adjustFrequency(step) else gesture.selectPoint(gesture.selected + step)
            }
            KeyEvent.KEYCODE_DPAD_UP -> gesture.adjustCutoff(1)
            KeyEvent.KEYCODE_DPAD_DOWN -> gesture.adjustCutoff(-1)
            else -> return super.onKeyDown(keyCode, event)
        }
        emitSelection()
        return true
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        super.performClick()
        return true
    }

    fun cancelDrag() {
        gesture.cancel()
        if (pointer != -1) parent?.requestDisallowInterceptTouchEvent(false)
        pointer = -1
        invalidate()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelDrag()
    }
    override fun onDetachedFromWindow() { cancelDrag(); super.onDetachedFromWindow() }
}
