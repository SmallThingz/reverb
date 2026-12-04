/*
 * Derived from AndroidX Material3 1.4.0 PullToRefresh.kt, Copyright 2023 The Android
 * Open Source Project, Apache-2.0. See pull-refresh/SOURCE.md and incidents/APACHE-2.0.txt.
 */
package app.smallthingz.reverb

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import kotlin.math.exp
import kotlin.math.roundToInt

import kotlin.math.abs
import kotlin.math.pow

/** Physical Y drag accumulator. No View, dispatcher, refresh work or additional input policy. */
internal class NativePullRefreshDrag(val thresholdPx: Int) {
    var distancePulled = 0f
        private set
    var verticalOffset = 0f
        private set
    val adjustedDistance get() = distancePulled * .5f
    val shouldRefresh get() = adjustedDistance > thresholdPx

    fun attach(refreshing: Boolean) {
        // Source onAttach resets the visible offset, but retains this node's distance accumulator.
        verticalOffset = if (refreshing) thresholdPx.toFloat() else 0f
    }

    fun consume(availableY: Float, refreshing: Boolean): Float {
        if (refreshing) return 0f
        val next = (distancePulled + availableY).coerceAtLeast(0f)
        val consumed = next - distancePulled
        distancePulled = next
        verticalOffset = nativePullRefreshOffset(adjustedDistance, thresholdPx)
        return consumed
    }

    fun consumedReleaseVelocity(availableY: Float): Float = when {
        distancePulled == 0f -> 0f
        availableY < 0f -> 0f
        else -> availableY
    }

    fun hidden() { distancePulled = 0f; verticalOffset = 0f }
    fun atThreshold() { distancePulled = thresholdPx.toFloat(); verticalOffset = thresholdPx.toFloat() }
}

internal fun nativePullRefreshOffset(adjustedDistance: Float, thresholdPx: Int): Float {
    if (adjustedDistance <= thresholdPx) return adjustedDistance
    val overshootPercent = abs(adjustedDistance / thresholdPx) - 1f
    val linearTension = overshootPercent.coerceIn(0f, 2f)
    val tensionPercent = linearTension - linearTension.pow(2) / 4
    return thresholdPx + thresholdPx * tensionPercent
}

/** The viewport supplies physical pixels. A release owns its hidden spring and its velocity
 * until settlement. A new binding, focus loss or detach can retire that release. */
internal class NativeLibraryRefreshPull(threshold: Int, private val invalidate: () -> Unit) {
    private val drag = NativePullRefreshDrag(threshold)
    private var request: (() -> Unit)? = null
    private var refreshing = false
    private var start = 0L
    private var from = 0f
    private var target = 0f
    private var completion: (() -> Unit)? = null
    var settling = false
        private set
    var fraction = 0f
        private set

    fun bind(busy: Boolean, action: (() -> Unit)?) {
        val newlyBound = request == null
        request = action
        if (action == null || newlyBound) {
            reset()
            refreshing = busy && action != null
            if (refreshing) { drag.atThreshold(); fraction = 1f }
        } else if (refreshing != busy) {
            refreshing = busy
            animate(if (busy) 1f else 0f)
        }
    }

    fun reset() {
        completion = null
        settling = false
        drag.hidden()
        fraction = if (refreshing && request != null) 1f else 0f
        invalidate()
    }

    private fun consume(y: Float, touch: Boolean): Float {
        if (request == null || settling || !touch || refreshing) return 0f
        val result = drag.consume(y, false)
        fraction = drag.verticalOffset / drag.thresholdPx
        invalidate()
        return result
    }

    fun pre(y: Float, touch: Boolean, parent: (Float) -> Float): Float {
        val ancestor = parent(y)
        return ancestor + consume((y - ancestor).coerceAtMost(0f), touch)
    }

    fun post(used: Float, left: Float, touch: Boolean, parent: (Float, Float) -> Float): Float {
        val own = consume(left, touch)
        return own + parent(used + own, left - own)
    }

    fun release(y: Float, done: (Float) -> Unit) {
        val current = request
        if (current == null || refreshing || settling || drag.distancePulled == 0f) { done(0f); return }
        val consumed = drag.consumedReleaseVelocity(y)
        val admitted = drag.shouldRefresh
        animate(0f)
        completion = { done(consumed) }
        if (admitted) current()
    }

    private fun animate(value: Float) {
        start = SystemClock.uptimeMillis()
        from = fraction
        target = value
        settling = true
        invalidate()
    }

    fun frame(now: Long) {
        if (!settling) return
        val t = (now - start).coerceAtLeast(0) / 1000f
        val scaled = 38.73f * t // critically damped spring, stiffness 1500
        fraction = target + (from - target) * (1f + scaled) * exp(-scaled)
        if (abs(fraction - target) < .001f) {
            fraction = target
            settling = false
            if (target == 0f) drag.hidden() else drag.atThreshold()
            val finished = completion
            completion = null
            finished?.invoke()
        }
        invalidate()
    }
}

/** Edges and thumb remain owned by NativeLibraryPanelViewport. Ordinary ScrollView receives
 * the original stream until a downward body drag exhausts the available scroll distance. */
internal open class NativeLibraryRefreshViewport(context: Context, admitsDismiss: () -> Boolean, dismiss: () -> Unit) :
    NativeLibraryPanelViewport(context, admitsDismiss, dismiss) {
    private val density = resources.displayMetrics.density
    private val pull = NativeLibraryRefreshPull((80f * density).roundToInt().coerceAtLeast(1)) { postInvalidateOnAnimation() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var refreshing = false
    private var stream = 0L
    private var admitted = false
    private var candidate = false
    private var owned = false
    private var draining = false
    private var originX = 0f
    private var originY = 0f
    private var lastY = 0f
    private var velocity: VelocityTracker? = null
    private val ancestor = IntArray(2)

    fun bindRefresh(refreshing: Boolean, action: (() -> Unit)?) {
        this.refreshing = action != null && refreshing
        admitted = action != null && !refreshing
        if (!admitted) {
            candidate = false
            if (owned) {
                draining = true
                clearPointer()
                pull.reset()
            }
        }
        pull.bind(refreshing, action)
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            stream++
            clearPointer()
            draining = false
            originX = e.x
            originY = e.y
            lastY = e.y
            candidate = admitted && !pull.settling && e.y + scrollY >= paddingTop + 58f * density &&
                width > 0 && e.x.isFinite() && !nativeLibraryDismissEdge(e.x, width)
        }
        if (owned && (!admitted || e.pointerCount != 1 || action == MotionEvent.ACTION_CANCEL ||
                e.flags and MotionEvent.FLAG_CANCELED != 0)) {
            pull.reset()
            clearPointer()
            draining = true
        }
        if (draining) return true
        if (candidate && !owned && (e.pointerCount != 1 || action == MotionEvent.ACTION_CANCEL)) candidate = false
        if (candidate && !owned && action == MotionEvent.ACTION_MOVE) {
            val dy = e.y - originY
            if (abs(e.x - originX) > slop && abs(e.x - originX) >= abs(dy)) candidate = false
            if (candidate && dy > slop && e.y > lastY && !canScrollVertically(-1)) {
                val cancel = MotionEvent.obtain(e)
                try { cancel.action = MotionEvent.ACTION_CANCEL; super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                owned = true
                lastY = maxOf(lastY, originY + slop)
                isNestedScrollingEnabled = true
                startNestedScroll(SCROLL_AXIS_VERTICAL)
                velocity = VelocityTracker.obtain()
            }
        }
        if (!owned) {
            lastY = e.y
            return super.dispatchTouchEvent(e)
        }
        velocity?.addMovement(e)
        if (action == MotionEvent.ACTION_MOVE) {
            val delta = e.y - lastY
            lastY = e.y
            val pre = pull.pre(delta, true) { y ->
                ancestor.fill(0)
                dispatchNestedPreScroll(0, -y.roundToInt(), ancestor, null)
                -ancestor[1].toFloat()
            }
            val remaining = delta - pre
            val before = scrollY
            if (remaining < 0) scrollBy(0, -remaining.roundToInt())
            val scrolled = (before - scrollY).toFloat()
            pull.post(scrolled, remaining - scrolled, true) { used, left ->
                dispatchNestedScroll(0, -used.roundToInt(), 0, -left.roundToInt(), null)
                0f
            }
        } else if (action == MotionEvent.ACTION_UP) {
            velocity?.computeCurrentVelocity(1000)
            val speed = velocity?.yVelocity ?: 0f
            val ancestorConsumed = dispatchNestedPreFling(0f, -speed)
            clearPointer()
            val releasedStream = stream
            pull.release(if (ancestorConsumed) 0f else speed) { consumed ->
                if (releasedStream == stream && speed < 0 && admitted && !ancestorConsumed && consumed == 0f) fling(-speed.roundToInt())
            }
        }
        return true
    }

    private fun clearPointer() {
        if (owned) stopNestedScroll()
        velocity?.recycle()
        velocity = null
        candidate = false
        owned = false
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) { draining = owned; clearPointer(); pull.reset() }
    }

    override fun onDetachedFromWindow() {
        clearPointer()
        bindRefresh(false, null)
        super.onDetachedFromWindow()
    }

    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        pull.frame(SystemClock.uptimeMillis())
        if (pull.fraction <= 0f) return
        val cx = scrollX + width / 2f
        val cy = scrollY + paddingTop + (58f + 40f * pull.fraction) * density
        val size = 9f * density
        paint.style = Paint.Style.FILL
        paint.color = if (darkThumb) 0xff333333.toInt() else 0xfffafafa.toInt()
        canvas.drawCircle(cx, cy, 18f * density, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * density
        paint.color = if (darkThumb) -1 else 0xff444444.toInt()
        val angle = if (refreshing) (SystemClock.uptimeMillis() % 1000L) * .36f else 0f
        canvas.drawArc(cx - size, cy - size, cx + size, cy + size, angle - 90f,
            300f * pull.fraction.coerceAtMost(1f), false, paint)
        if (refreshing) postInvalidateOnAnimation()
    }
}
