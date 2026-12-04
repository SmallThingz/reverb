package app.smallthingz.reverb

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.annotation.Keep
import kotlin.math.roundToInt

internal interface NativeFineSeekClock {
    fun post(frame: Choreographer.FrameCallback)
    fun remove(frame: Choreographer.FrameCallback)
}

private class DisplayFineSeekClock : NativeFineSeekClock {
    private val clock = Choreographer.getInstance()
    override fun post(frame: Choreographer.FrameCallback) = clock.postFrameCallback(frame)
    override fun remove(frame: Choreographer.FrameCallback) = clock.removeFrameCallback(frame)
}

@Keep
internal object NativeFineSeekRust {
    external fun create(): Long
    external fun close(handle: Long)
    external fun step(handle: Long, op: Int, width: Int, height: Int, logicalHeight: Int,
        density: Float, slop: Float, duration: Float, compact: Boolean, enabled: Boolean, key: Long,
        x: Float, y: Float, nanos: Long, output: FloatArray)
}

/** A single local-coordinate field. ViewGroup dispatch converts through window insets,
 * scrolling and ancestor matrices before this View sees a MotionEvent. */
internal class NativeFineSeekPuck(
    context: Context,
    private val clock: NativeFineSeekClock = DisplayFineSeekClock(),
) : View(context), AutoCloseable {
    private var handle = 0L
    private var closed = false
    private var model: NativeFineSeekModel? = null
    private var generation = 0L
    private var gesture: NativeFineSeekGesture? = null
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var compactTap = false
    private var scheduled = false
    private var dispatching = false
    private var dark = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val state = FloatArray(64)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val field = Path()
    private val glyph = Path()
    private var gradient: LinearGradient? = null
    private var gradientWidth = 0
    private var gradientColor = 0
    private var gradientEdge = 0
    var verticalGestureHeightPx: Int? = null
        set(value) {
            if (field == value) return
            field = value
            update(6)
        }

    private val frame = Choreographer.FrameCallback {
        scheduled = false
        if (admitted()) update(4, time = it)
    }

    fun bind(model: NativeFineSeekModel, dark: Boolean) {
        if (closed) return
        if (handle == 0L) {
            ReverbAndroidRuntime.ensureLoaded()
            handle = NativeFineSeekRust.create()
        }
        val old = this.model
        if (old == null || old.interactionKey != model.interactionKey || old.compact != model.compact ||
            old.enabled != model.enabled || old.durationSeconds != model.durationSeconds) {
            cancelInput()
            if (closed) return
            generation++
        }
        this.model = model
        this.dark = dark
        isEnabled = model.enabled
        isClickable = model.enabled
        isFocusable = model.enabled
        contentDescription = context.getString(if (model.playing) R.string.player_pause else R.string.player_play)
        update(0)
    }

    private fun admitted() = !closed && model?.enabled == true && isAttachedToWindow &&
        isShown && windowVisibility == VISIBLE && hasWindowFocus()

    private fun update(op: Int, x: Float = 0f, y: Float = 0f, time: Long = 0L) {
        val bound = model ?: return
        if (closed || handle == 0L) return
        // A commit can synchronously publish, replace, or retire this same View.
        val nested = dispatching
        val output = if (nested) FloatArray(64) else state
        NativeFineSeekRust.step(handle, op, width, height, verticalGestureHeightPx ?: -1,
            resources.displayMetrics.density, slop, bound.durationSeconds, bound.compact, bound.enabled,
            generation, x, y, time, output)
        if (nested) output.copyInto(state, endIndex = 44)
        val key = generation
        dispatching = true
        try {
            for (i in 0 until output[43].toInt()) {
                if (closed || generation != key) break
                val offset = 44 + 3 * i
                val a = output[offset + 1]
                val b = output[offset + 2]
                when (output[offset].toInt()) {
                    1 -> {
                        compactTap = false
                        val next = if (admitted()) bound.begin(a) else null
                        if (closed || generation != key) {
                            next?.cancel()
                            break
                        }
                        gesture = next
                        if (next == null) { cancelInput(); break }
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    2 -> if (gesture?.commit(a, b) != true) { cancelInput(); break }
                    3 -> if (gesture?.shuttle(a, b) != true) { cancelInput(); break }
                    4 -> {
                        val completed = gesture
                        gesture = null
                        if (completed?.finish() == false) completed.cancel()
                    }
                    5 -> retireGesture()
                    6 -> performClick()
                }
            }
        } finally {
            dispatching = nested
            invalidate()
            if (state[10] != 0f && !scheduled && admitted()) {
                scheduled = true
                clock.post(frame)
            }
        }
    }

    private fun retireGesture() {
        val previous = gesture
        gesture = null
        previous?.cancel()
    }

    private fun cancelInput() {
        pointer = MotionEvent.INVALID_POINTER_ID
        compactTap = false
        parent?.requestDisallowInterceptTouchEvent(false)
        update(5)
        retireGesture()
    }

    private fun overPuck(x: Float, y: Float) = x >= state[0] && y >= state[1] && x < state[2] && y < state[3]

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!admitted()) return false
        if (event.flags and MotionEvent.FLAG_CANCELED != 0) { cancelInput(); return true }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.isFromSource(InputDevice.SOURCE_MOUSE) && event.buttonState != MotionEvent.BUTTON_PRIMARY) return false
                cancelInput()
                pointer = event.getPointerId(0)
                compactTap = model?.compact == true && overPuck(event.x, event.y)
                update(1, event.x, event.y)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) return true
                val x = event.getX(index)
                val y = event.getY(index)
                if (!overPuck(x, y)) compactTap = false
                if (event.actionMasked == MotionEvent.ACTION_MOVE) update(2, x, y) else {
                    val tap = compactTap
                    compactTap = false
                    pointer = MotionEvent.INVALID_POINTER_ID
                    update(3, x, y)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (tap) performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_POINTER_DOWN -> cancelInput()
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) cancelInput()
        }
        return true
    }

    override fun performClick(): Boolean {
        val active = model ?: return false
        if (!admitted()) return false
        super.performClick()
        active.toggle()
        return true
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { update(6) }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) suspendInput() else update(6)
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) suspendInput() else update(6)
    }
    override fun onDetachedFromWindow() {
        suspendInput()
        super.onDetachedFromWindow()
    }
    private fun suspendInput() {
        cancelInput()
        if (scheduled) clock.remove(frame)
        scheduled = false
    }
    override fun close() {
        if (closed) return
        closed = true
        parent?.requestDisallowInterceptTouchEvent(false)
        generation++
        try { retireGesture() } finally {
            if (scheduled) clock.remove(frame)
            scheduled = false
            if (handle != 0L) NativeFineSeekRust.close(handle)
            handle = 0L
            model = null
            isEnabled = false
            isClickable = false
            isFocusable = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (closed || model == null || width <= 0 || height <= 0) return
        val ink = if (dark) 0xffd0bcff.toInt() else 0xff6750a4.toInt()
        fun tint(alpha: Float) = (ink and 0xffffff) or ((255 * alpha).roundToInt().coerceIn(0,255) shl 24)
        val edge = tint(state[36])
        val center = tint(state[9])
        if (gradientWidth != width || gradientColor != center || gradientEdge != edge) {
            gradientWidth = width
            gradientColor = center
            gradientEdge = edge
            gradient = LinearGradient(0f, 0f, width.toFloat(), 0f, intArrayOf(edge,center,edge), null, Shader.TileMode.CLAMP)
        }
        field.rewind()
        field.moveTo(state[7],state[8])
        for (i in 12 until 36 step 6) field.cubicTo(state[i],state[i+1],state[i+2],state[i+3],state[i+4],state[i+5])
        field.close()
        paint.color = android.graphics.Color.WHITE
        paint.shader = gradient
        canvas.drawPath(field,paint)
        paint.shader = null
        paint.color = tint(state[37])
        canvas.drawPath(field,paint)
        paint.color = tint(state[39])
        canvas.drawCircle(width*.5f,height*.5f,state[38],paint)
        val cx = state[4]
        val cy = state[5]
        paint.color = tint(state[41])
        canvas.drawCircle(cx,cy,state[40],paint)
        paint.color = ink
        canvas.drawCircle(cx,cy,state[6],paint)
        paint.color = if (dark) 0xff381e72.toInt() else -1
        val r = state[42] * resources.displayMetrics.density * .5f
        if (model?.playing == true) {
            canvas.drawRect(cx-r*.65f,cy-r,cx-r*.15f,cy+r,paint)
            canvas.drawRect(cx+r*.15f,cy-r,cx+r*.65f,cy+r,paint)
        } else {
            glyph.rewind()
            glyph.moveTo(cx-r*.55f,cy-r)
            glyph.lineTo(cx+r*.85f,cy)
            glyph.lineTo(cx-r*.55f,cy+r)
            glyph.close()
            canvas.drawPath(glyph,paint)
        }
    }
}
