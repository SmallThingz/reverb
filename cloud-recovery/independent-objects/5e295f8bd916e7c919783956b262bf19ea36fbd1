package app.smallthingz.reverb

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.homeRangeEndpointsValid
import kotlin.math.abs
import kotlin.math.min

/** Endpoint editing on the actual Rust-backed view. Touch previews are local until pointer-up. */
@SuppressLint("ClickableViewAccessibility")
internal class NativeHomeRangeInput(
    private val view: View,
    private val duration: Double,
    private val admitted: () -> Boolean,
    private val begin: () -> Unit,
    private val preview: (Double, Float) -> Unit,
    private val endGesture: () -> Unit,
    private val paintRange: (Double, Double) -> Unit,
    private val commit: (Double, Double) -> Unit,
    private val targetSelected: (Boolean) -> Unit = {},
    private val menuAdmitted: () -> Boolean = { false },
) : AutoCloseable {
    var start = 0.0
        private set
    var end = duration
        private set
    private var heldKey = KeyEvent.KEYCODE_UNKNOWN
    private var heldSince = -1L
    private var relativeRemainder = 0.0
    private var startActive = true
    private val slots = DoubleArray(2)
    private val startMin: Double
    private val startMax: Double
    private val endMin: Double
    private val endMax: Double
    private val activeMin get() = if (startActive) startMin else endMin
    private val activeMax get() = if (startActive) startMax else endMax
    private val density = view.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private var pointer = -1
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var originalStart = start
    private var originalEnd = end
    private var lastTime = 0L
    private var lastPosition = 0.0
    private val active get() = if (startActive) start else end
    private val label get() = if (startActive) R.string.range_start_accessibility else R.string.range_end_accessibility
    private val otherLabel get() = if (startActive) R.string.range_end_accessibility else R.string.range_start_accessibility
    private val marks = object : Drawable() {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w < 2 || h < 2) return
            fun marker(seconds: Double, selected: Boolean) {
                val r = min((if (selected) 5 else 3) * density, min(w, h) / 4)
                val x = (seconds / duration * w).toFloat().coerceIn(r, w - r)
                val y = if (selected) r else h - r
                pen.color = Color.BLACK
                pen.strokeWidth = 3 * density
                canvas.drawLine(x, r, x, h - r, pen)
                canvas.drawCircle(x, y, r, pen)
                pen.color = Color.WHITE
                pen.strokeWidth = density
                canvas.drawLine(x, r, x, h - r, pen)
                canvas.drawCircle(x, y, (r - density).coerceAtLeast(0f), pen)
            }
            marker(if (startActive) end else start, false)
            marker(active, true)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
    private val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        marks.setBounds(0, 0, view.width, view.height)
    }

    init {
        HomeRangeMath.limits(duration, false, slots)
        startMin = slots[0]
        startMax = slots[1]
        HomeRangeMath.limits(duration, true, slots)
        endMin = slots[0]
        endMax = slots[1]
        view.isFocusable = true
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        view.overlay.add(marks)
        view.addOnLayoutChangeListener(resize)
        view.setOnClickListener {
            if (admitted()) {
                begin()
                if (admitted()) {
                    select(!startActive)
                    commit(start, end)
                }
            }
        }
        view.setOnTouchListener { _, event -> touch(event) }
        view.setOnKeyListener { _, code, event -> key(code, event) }
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.SeekBar::class.java.name
                info.contentDescription = view.context.getString(label)
                info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
                    activeMin.toFloat(), activeMax.toFloat(), active.toFloat())
                info.isScrollable = true
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,
                    view.context.getString(otherLabel)))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (!view.isEnabled || !admitted()) return false
                return when (action) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> adjust(1.0, relative = true)
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> adjust(-1.0, relative = true)
                    android.R.id.accessibilityActionSetProgress -> {
                        val name = AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
                        if (args == null || !args.containsKey(name)) false else adjust(args.getFloat(name).toDouble())
                    }
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        }
    }

    fun bind(lower: Double, upper: Double) {
        if (lower == upper && lower in 0.0..duration) {
            HomeRangeMath.moved(duration, !startActive, lower, lower, upper, slots)
            val (first, last) = slots
            if (homeRangeEndpointsValid(duration, first, last)) {
                cancel()
                update(first, last)
            }
            return
        }
        if (!homeRangeEndpointsValid(duration, lower, upper)) return
        if (pointer >= 0 && lower == originalStart && upper == originalEnd) return
        if (lower == start && upper == end) return
        cancel()
        update(lower, upper)
    }

    private fun select(first: Boolean) {
        setEditingEnd(!first)
        targetSelected(!first)
    }

    fun setEditingEnd(editingEnd: Boolean) {
        val first = !editingEnd
        if (first == startActive) return
        cancel()
        startActive = first
        marks.invalidateSelf()
        view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
    }

    private fun update(lower: Double, upper: Double) {
        start = lower
        end = upper
        paintRange(lower, upper)
        marks.invalidateSelf()
    }

    private fun move(value: Double): Boolean {
        if (!value.isFinite()) return false
        HomeRangeMath.moved(duration, !startActive, value, start, end, slots)
        val (lower, upper) = slots
        if (lower == start && upper == end || !homeRangeEndpointsValid(duration, lower, upper)) return false
        update(lower, upper)
        targetSelected(!startActive)
        return true
    }

    val editingEnd: Boolean get() = !startActive

    fun editEndpoint(editingEnd: Boolean, requested: Double?, menu: Boolean): Boolean {
        val ready = if (menu) menuAdmitted else admitted
        if (requested != null && !requested.isFinite() || !ready()) return false
        cancel()
        begin()
        if (!ready()) return false
        setEditingEnd(editingEnd)
        if (requested == null) {
            targetSelected(editingEnd)
            return true
        }
        HomeRangeMath.moved(duration, editingEnd, requested, start, end, slots)
        val (lower, upper) = slots
        if (!homeRangeEndpointsValid(duration, lower, upper)) return false
        targetSelected(editingEnd)
        if (!ready()) return false
        if (lower != start || upper != end) update(lower, upper)
        commit(lower, upper)
        view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        return true
    }

    private fun adjust(value: Double, relative: Boolean = false): Boolean {
        if (!value.isFinite() || !admitted()) return false
        if (pointer >= 0) cancel()
        begin()
        if (!admitted()) return false
        val requested = (if (relative) active + relativeRemainder + value else value).coerceIn(activeMin, activeMax)
        HomeRangeMath.moved(duration, !startActive, requested, start, end, slots)
        val (lower, upper) = slots
        if (!homeRangeEndpointsValid(duration, lower, upper)) return false
        val changed = lower != start || upper != end
        if (changed) update(lower, upper)
        if (changed || !relative) {
            commit(lower, upper)
            targetSelected(!startActive)
            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        }
        relativeRemainder = if (relative && admitted() && start == lower && end == upper) requested - active else 0.0
        return true
    }

    private fun key(code: Int, event: KeyEvent): Boolean {
        if (!view.isEnabled || !admitted() || !event.hasNoModifiers() || event.isCanceled) {
            heldKey = KeyEvent.KEYCODE_UNKNOWN
            return false
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_SPACE -> Unit
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_UP) {
            if (code != heldKey || event.downTime != heldSince) return false
            heldKey = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount == 0) {
            heldKey = code
            heldSince = event.downTime
        } else if (heldKey != code || heldSince != event.downTime) return false
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> adjust(-1.0, relative = true)
            KeyEvent.KEYCODE_DPAD_RIGHT -> adjust(1.0, relative = true)
            KeyEvent.KEYCODE_MOVE_HOME -> adjust(0.0)
            KeyEvent.KEYCODE_MOVE_END -> adjust(duration)
            KeyEvent.KEYCODE_SPACE -> if (event.repeatCount == 0) view.performClick()
        }
        return true
    }

    var waveformPosition: ((Float) -> Double)? = null
    private fun position(x: Float) = waveformPosition?.invoke(x)
        ?: ((x / view.width).coerceIn(0f, 1f).toDouble() * duration)

    fun endpointTouch(endpoint: View, editingEnd: Boolean, event: MotionEvent): Boolean {
        if (!endpoint.isEnabled || !endpoint.isShown || endpoint.parent == null || endpoint.parent !== view.parent) {
            cancel()
            return false
        }
        val local = MotionEvent.obtain(event)
        return try {
            local.offsetLocation((endpoint.left - view.left).toFloat(), (endpoint.top - view.top).toFloat())
            touch(local, editingEnd)
        } finally { local.recycle() }
    }

    private fun touch(event: MotionEvent, endpointEnd: Boolean? = null): Boolean {
        if (!view.isEnabled || !admitted() || view.width <= 0 || event.flags and MotionEvent.FLAG_CANCELED != 0) {
            cancel()
            return true
        }
        val mouse = event.isFromSource(InputDevice.SOURCE_MOUSE)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                if (mouse && event.buttonState != MotionEvent.BUTTON_PRIMARY) return true
                begin()
                if (!admitted()) return true
                val x = event.x
                val startDistance = abs(x - start / duration * view.width)
                val endDistance = abs(x - end / duration * view.width)
                if (endpointEnd != null) select(!endpointEnd)
                else if (min(startDistance, endDistance) <= 24 * density && startDistance != endDistance)
                    select(startDistance < endDistance)
                if (!admitted()) return true
                pointer = event.getPointerId(0)
                downX = x
                downY = event.y
                originalStart = start
                originalEnd = end
                lastPosition = active
                lastTime = event.eventTime
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val i = event.findPointerIndex(pointer)
                if (i < 0) return true
                val x = event.getX(i)
                val dx = abs(x - downX)
                val dy = abs(event.getY(i) - downY)
                fun requestedPosition(): Double {
                    if (endpointEnd == null) return position(x)
                    val origin = if (endpointEnd) originalEnd else originalStart
                    val width = (view as? NativeLibraryRangeView)?.let(::nativeHomeTimelineControls)
                        ?.timelineWidthPixels() ?: view.width.toFloat()
                    return origin + (x - downX) / width * duration
                }
                if (!dragging && dy > slop && dy > dx ||
                    mouse && event.actionMasked == MotionEvent.ACTION_MOVE && event.buttonState != MotionEvent.BUTTON_PRIMARY) {
                    cancel()
                    return true
                }
                if (!dragging && dx > slop) {
                    dragging = true
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val editing = endpointEnd == null || dragging
                    if (editing) move(requestedPosition())
                    finish()
                    if (editing && admitted()) commit(start, end)
                    view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
                } else if (dragging && move(requestedPosition())) {
                    val elapsed = (event.eventTime - lastTime).coerceAtLeast(1L)
                    preview(active, ((active - lastPosition) * 1000 / elapsed).toFloat())
                    lastTime = event.eventTime
                    lastPosition = active
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_POINTER_DOWN -> cancel()
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) cancel()
        }
        return true
    }

    private fun finish() {
        pointer = -1
        if (dragging) view.parent?.requestDisallowInterceptTouchEvent(false)
        dragging = false
        endGesture()
    }

    fun cancel() {
        heldKey = KeyEvent.KEYCODE_UNKNOWN
        relativeRemainder = 0.0
        if (pointer < 0) return
        if (start != originalStart || end != originalEnd) update(originalStart, originalEnd)
        finish()
    }

    override fun close() {
        cancel()
        view.setOnTouchListener(null)
        view.setOnKeyListener(null)
        view.setOnClickListener(null)
        view.accessibilityDelegate = null
        view.removeOnLayoutChangeListener(resize)
        view.overlay.remove(marks)
    }
}
