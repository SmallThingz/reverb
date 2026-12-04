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
internal open class NativeFineSeekPuck(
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
    private var pointerBinding: NativeFineSeekModel? = null
    private var admission: (() -> Boolean)? = null
    private var suppressCancellation = false
    private var scheduled = false
    private var dispatching = false
    private var dark = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val state = FloatArray(64)
    // First 64 words are the JNI result. The tail carries the full Android contact frame.
    private val contacts = FloatArray(65 + 32 * 5)
    private var streamActive = false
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
        this.model = model
        if (old == null || old.interactionKey != model.interactionKey || old.compact != model.compact ||
            old.enabled != model.enabled || old.durationSeconds != model.durationSeconds) {
            cancelInput()
            if (closed) return
            generation++
            pointerBinding = null
        }
        this.dark = dark
        isEnabled = model.enabled
        isClickable = model.enabled
        isFocusable = model.enabled
        contentDescription = context.getString(if (model.playing) R.string.player_pause else R.string.player_play)
        update(0)
    }

    private fun admitted() = !closed && model?.enabled == true && isAttachedToWindow &&
        isShown && windowVisibility == VISIBLE && hasWindowFocus()

    private fun update(op: Int, x: Float = 0f, y: Float = 0f, time: Long = 0L, input: MotionEvent? = null) {
        val bound = model ?: return
        if (closed || handle == 0L) return
        if (op in 2..4 && admission?.invoke() == false) {
            // A newer wheel/marker generation owns the transport. Only retire local input.
            suppressCancellation = true
            try { cancelInput() } finally { suppressCancellation = false }
            return
        }
        // A commit can synchronously publish, replace, or retire this same View.
        val nested = dispatching
        val output = when {
            nested -> FloatArray(if (input == null) state.size else contacts.size)
            input != null -> contacts
            else -> state
        }
        if (input != null) {
            output[64] = input.pointerCount.toFloat()
            val action = input.actionMasked
            for (i in 0 until input.pointerCount) {
                val offset = 65 + i * 5
                val changed = i == input.actionIndex
                val down = changed && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
                val up = changed && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                output[offset] = input.getPointerId(i).toFloat()
                output[offset + 1] = input.getX(i)
                output[offset + 2] = input.getY(i)
                output[offset + 3] = if (down) 1f else if (up) 2f else 3f
                output[offset + 4] = input.getToolType(i).toFloat()
            }
        }
        NativeFineSeekRust.step(handle, op, width, height, verticalGestureHeightPx ?: -1,
            resources.displayMetrics.density, slop, bound.durationSeconds, bound.compact, bound.enabled,
            generation, x, y, time, output)
        if (output !== state) output.copyInto(state, endIndex = 44)
        if (input != null && output[63] != 0f) compactTap = false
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
                        val callbacks = pointerBinding ?: bound
                        callbacks.interactionStart()
                        if (closed || generation != key) break
                        val next = if (admitted() && admission?.invoke() != false) callbacks.begin(a) else null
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
                    5 -> {
                        try { retireGesture() } finally {
                            if (!suppressCancellation) model?.cancelInput?.invoke()
                        }
                    }
                    6 -> if (admitted() && admission?.invoke() != false) {
                        super.performClick()
                        (pointerBinding ?: bound).toggle()
                    }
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
        streamActive = false
        pointer = MotionEvent.INVALID_POINTER_ID
        compactTap = false
        parent?.requestDisallowInterceptTouchEvent(false)
        try { update(5) } finally {
            admission = null
            retireGesture()
        }
    }

    private fun overPuck(x: Float, y: Float) = x >= state[0] && y >= state[1] && x < state[2] && y < state[3]

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!admitted()) return false
        if (event.flags and MotionEvent.FLAG_CANCELED != 0) { cancelInput(); return true }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.isFromSource(InputDevice.SOURCE_MOUSE) && event.buttonState != MotionEvent.BUTTON_PRIMARY) return false
                cancelInput()
                val bound = model ?: return false
                if (pointerBinding == null) pointerBinding = bound
                if (!bound.compact) {
                    admission = bound.captureAdmission()
                    if (admission?.invoke() != true) {
                        admission = null
                        bound.cancelInput()
                        return true
                    }
                }
                streamActive = true
                pointer = event.getPointerId(0)
                compactTap = bound.compact && overPuck(event.x, event.y)
                update(1, event.x, event.y, input = event)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (!streamActive) return true
                val index = event.findPointerIndex(pointer)
                if (index >= 0 && !overPuck(event.getX(index), event.getY(index))) compactTap = false
                val up = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_POINTER_UP
                val ownerUp = up && event.getPointerId(event.actionIndex) == pointer
                val bound = model
                update(if (up) 3 else 2, event.x, event.y, input = event)
                if (ownerUp) {
                    val tap = compactTap
                    compactTap = false
                    admission = null
                    pointer = MotionEvent.INVALID_POINTER_ID
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (tap && bound === model) performClick()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) streamActive = false
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> cancelInput()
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
