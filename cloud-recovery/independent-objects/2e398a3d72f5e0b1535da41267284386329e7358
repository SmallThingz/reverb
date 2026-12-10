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
    private var inputEpoch = 0L
    // Cancellation stops an in-flight effect packet. Only a new owner protects
    // the replacement run from cleanup if the old callback subsequently throws.
    private var ownerEpoch = 0L
    private var gesture: NativeFineSeekGesture? = null
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var compactTap = false
    private var pointerBinding: NativeFineSeekModel? = null
    private var admission: (() -> Boolean)? = null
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

    private var frame: Choreographer.FrameCallback? = null

    private fun syncFrames() {
        if (state[10] == 0f || !admitted()) {
            stopFrames()
            return
        }
        if (scheduled) return
        val current = frame ?: object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (this !== frame || !scheduled) return
                scheduled = false
                if (admitted()) update(4, time = frameTimeNanos)
            }
        }.also { frame = it }
        scheduled = true
        clock.post(current)
    }

    private fun stopFrames() {
        val previous = frame
        frame = null
        val remove = scheduled
        scheduled = false
        if (remove && previous != null) clock.remove(previous)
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
            generation++
            ownerEpoch++
            pointerBinding = null
            cancelInput()
            if (closed || this.model !== model) return
            stopFrames()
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

    private fun step(bound: NativeFineSeekModel, op: Int, output: FloatArray, x: Float = 0f,
                     y: Float = 0f, time: Long = 0L) {
        NativeFineSeekRust.step(handle, op, width, height, verticalGestureHeightPx ?: -1,
            resources.displayMetrics.density, slop, bound.durationSeconds, bound.compact, bound.enabled,
            generation, x, y, time, output)
    }

    private fun update(op: Int, x: Float = 0f, y: Float = 0f, time: Long = 0L, input: MotionEvent? = null,
                       notifyCancellation: Boolean = true) {
        val bound = model ?: return
        if (closed || handle == 0L) return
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
        val epoch = inputEpoch
        val owner = ownerEpoch
        dispatching = true
        try {
            val revoked = op in 2..4 && admission?.invoke() == false
            if (closed || epoch != inputEpoch) return
            if (revoked) {
                // A newer wheel/marker generation owns the transport. Only retire local input.
                cancelInput(notifyCancellation = false)
                return
            }
            step(bound, op, output, x, y, time)
            if (output !== state) output.copyInto(state, endIndex = 44)
            if (input != null && output[63] != 0f) compactTap = false
            for (i in 0 until output[43].toInt()) {
                if (closed || inputEpoch != epoch) break
                val offset = 44 + 3 * i
                val a = output[offset + 1]
                val b = output[offset + 2]
                when (output[offset].toInt()) {
                    1 -> {
                        compactTap = false
                        val callbacks = pointerBinding ?: bound
                        callbacks.interactionStart()
                        if (closed || inputEpoch != epoch) break
                        val accepted = admitted() && admission?.invoke() != false
                        if (closed || inputEpoch != epoch) break
                        val next = if (accepted) callbacks.begin(a) else null
                        if (closed || inputEpoch != epoch) {
                            next?.cancel()
                            break
                        }
                        gesture = next
                        if (next == null) { cancelInput(); break }
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    2 -> if (gesture?.commit(a, b) != true && inputEpoch == epoch) { cancelInput(); break }
                    3 -> if (gesture?.shuttle(a, b) != true && inputEpoch == epoch) { cancelInput(); break }
                    4 -> deliverTerminal(end = true, redraw = a != 0f, cancelBinding = null)
                    5 -> deliverTerminal(end = false, redraw = a != 0f,
                        cancelBinding = if (notifyCancellation) model?.cancelInput else null)
                    6 -> if (admitted() && admission?.invoke() != false && inputEpoch == epoch) {
                        dispatchToggle(pointerBinding ?: bound)
                    }
                    7 -> invalidate()
                }
            }
            if (!closed && inputEpoch == epoch) {
                // A rejected final commit can arrive after Rust has already ended the run.
                if (op == 5 && gesture != null) deliverTerminal(end = false, redraw = false,
                    cancelBinding = if (notifyCancellation) model?.cancelInput else null)
                if (op == 6) invalidate() // Geometry, focus or visibility changed outside the controller.
                syncFrames()
            }
        } catch (failure: Throwable) {
            if (!closed && ownerEpoch == owner) retireController(failure, notifyCancellation)
            throw failure
        } finally {
            dispatching = nested
        }
    }

    private fun deliverTerminal(end: Boolean, redraw: Boolean, cancelBinding: (() -> Unit)?) {
        val resource = gesture
        gesture = null
        val epoch = inputEpoch
        var failure = closePreservingPrimaryFailure(null) {
            if (redraw) {
                invalidate()
                if (inputEpoch == epoch) syncFrames()
            }
        }
        failure = closePreservingPrimaryFailure(failure) {
            if (end) {
                if (resource?.finish() == false) resource.cancel()
            } else {
                resource?.cancel()
            }
        }
        closePreservingPrimaryFailure(failure) { cancelBinding?.invoke() }?.let { throw it }
    }

    private fun clearPointer() {
        streamActive = false
        pointer = MotionEvent.INVALID_POINTER_ID
        compactTap = false
        admission = null
    }

    private fun cancelInput(notifyCancellation: Boolean = true) {
        inputEpoch++
        clearPointer()
        parent?.requestDisallowInterceptTouchEvent(false)
        update(5, notifyCancellation = notifyCancellation)
    }

    private fun overPuck(x: Float, y: Float) = x >= state[0] && y >= state[1] && x < state[2] && y < state[3]

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!admitted()) return false
        if (event.flags and MotionEvent.FLAG_CANCELED != 0) { cancelInput(); return true }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.isFromSource(InputDevice.SOURCE_MOUSE) && event.buttonState != MotionEvent.BUTTON_PRIMARY) return false
                val previousOwner = ownerEpoch
                cancelInput()
                if (previousOwner != ownerEpoch) return true
                if (!admitted()) return false
                val bound = model ?: return false
                val owner = ++ownerEpoch
                if (pointerBinding == null) pointerBinding = bound
                if (!bound.compact) {
                    val epoch = inputEpoch
                    try {
                        val accepts = bound.captureAdmission()
                        if (closed || inputEpoch != epoch) return true
                        val accepted = accepts()
                        if (closed || inputEpoch != epoch) return true
                        if (!accepted) { bound.cancelInput(); return true }
                        admission = accepts
                    } catch (failure: Throwable) {
                        if (!closed && ownerEpoch == owner) retireController(failure)
                        throw failure
                    }
                }
                streamActive = true
                pointer = event.getPointerId(0)
                compactTap = bound.compact && overPuck(event.x, event.y)
                stopFrames()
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
                val epoch = inputEpoch
                update(if (up) 3 else 2, event.x, event.y, input = event)
                if (epoch != inputEpoch) return true
                // The click may synchronously start a new DOWN on this same view.
                if (event.actionMasked == MotionEvent.ACTION_UP) streamActive = false
                if (ownerUp) {
                    val tap = compactTap
                    compactTap = false
                    admission = null
                    pointer = MotionEvent.INVALID_POINTER_ID
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (tap && bound === model && epoch == inputEpoch) performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> cancelInput()
        }
        return true
    }

    override fun performClick(): Boolean = model?.let { dispatchToggle(it) } ?: false

    private fun dispatchToggle(active: NativeFineSeekModel): Boolean {
        if (!admitted()) return false
        val epoch = inputEpoch
        super.performClick()
        if (epoch == inputEpoch && admitted()) active.toggle()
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
        val failure = closePreservingPrimaryFailure(null) { suspendInput() }
        closePreservingPrimaryFailure(failure) { super.onDetachedFromWindow() }?.let { throw it }
    }
    private fun suspendInput() {
        val failure = closePreservingPrimaryFailure(null) { cancelInput() }
        closePreservingPrimaryFailure(failure) { stopFrames() }?.let { throw it }
    }
    override fun close() {
        if (closed) return
        closed = true
        retireController(null)
    }

    private fun retireController(primary: Throwable?, notifyCancellation: Boolean = true) {
        val bound = model
        val resource = gesture
        val permanent = closed
        var cancelBinding = resource != null
        var redrawBeforeCancel = false
        gesture = null
        pointerBinding = null
        clearPointer()
        inputEpoch++
        ownerEpoch++
        generation++
        var failure = closePreservingPrimaryFailure(primary) { stopFrames() }
        if (handle != 0L && bound != null) {
            failure = closePreservingPrimaryFailure(failure) {
                step(bound, 7, state)
                for (i in 0 until state[43].toInt()) {
                    val offset = 44 + 3 * i
                    if (state[offset] == 5f) {
                        cancelBinding = true
                        redrawBeforeCancel = state[offset + 1] != 0f
                    }
                }
                // A still-mounted field can accept a fresh DOWN after the failed run.
                // Restoring its binding is not a new enabled-state notification.
                if (!permanent) step(bound, 0, state)
            }
        }
        if (permanent) {
            val retired = handle
            handle = 0L
            model = null
            state.fill(0f)
            failure = closePreservingPrimaryFailure(failure) { if (retired != 0L) NativeFineSeekRust.close(retired) }
        }
        failure = closePreservingPrimaryFailure(failure) { parent?.requestDisallowInterceptTouchEvent(false) }
        if (redrawBeforeCancel) failure = closePreservingPrimaryFailure(failure) { invalidate() }
        failure = closePreservingPrimaryFailure(failure) { resource?.cancel() }
        if (cancelBinding && notifyCancellation) failure = closePreservingPrimaryFailure(failure) { bound?.cancelInput?.invoke() }
        if (permanent) {
            failure = closePreservingPrimaryFailure(failure) { isEnabled = false }
            failure = closePreservingPrimaryFailure(failure) { isClickable = false }
            failure = closePreservingPrimaryFailure(failure) { isFocusable = false }
        }
        closePreservingPrimaryFailure(failure) { invalidate() }?.let { throw it }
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
