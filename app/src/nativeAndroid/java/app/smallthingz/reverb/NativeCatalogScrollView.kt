package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.DisplayWaveformClock
import app.smallthingz.nativecomponents.reverb.NativeWaveformClock
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import androidx.core.view.NestedScrollingChildHelper
import androidx.core.view.ViewCompat
import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollMotion
import kotlin.math.abs
import kotlin.math.roundToInt

/** The platform ScrollView routes row touches and keys. Catalog motion consumes measured pixels. */
internal open class NativeCatalogScrollView @JvmOverloads constructor(
    context: Context,
    clock: NativeWaveformClock = DisplayWaveformClock(),
    durationScale: () -> Float = ValueAnimator::getDurationScale,
) : ScrollView(context) {
    private val density get() = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var visibleUntil = 0L
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var grab = 0f
    private var residual = 0f
    private val nested = NestedScrollingChildHelper(this).apply { isNestedScrollingEnabled = true }
    private val parentPixels = IntArray(2)
    private val motion = NativeCatalogScrollMotion(density, clock::post, clock::remove, { durationScale() },
        { nested.startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, ViewCompat.TYPE_NON_TOUCH) },
        { nested.stopNestedScroll(ViewCompat.TYPE_NON_TOUCH) },
        ::dispatchPhysicalScroll,
        ::flingAtEdge)

    private var interruptingMotion = false
    private var pendingThumbY: Float? = null
    private var drainThumbStream = false
    private var excludedThumbs = 0
    val isThumbDragging get() = pointer != MotionEvent.INVALID_POINTER_ID
    val hasPendingThumbPlacement get() = pendingThumbY != null
    var thumbRightInsetDp = 2f
        set(value) {
            require(value.isFinite() && value >= 0f)
            field = value
            invalidate()
        }
    // The Library header overlays the preamble; scrolling and saved row coordinates stay
    // in the full catalog. Only the indicator's paint, hit and drag track start below it.
    var pinnedHeaderHeight = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    val detailReveal = NativeLibraryReveal()
    private fun userScrolled() {
        detailReveal.cancel()
        onUserScroll?.invoke()
    }
    var onUserScroll: (() -> Unit)? = null
    private var touchAnchorY = Float.NaN
    private var androidTouchY = 0
    private var touchScrollReported = false
    private var handlingScrollKey = false
    var darkThumb = false
    var catalogThumb = false
        set(value) {
            if (field == value) return
            field = value
            isVerticalScrollBarEnabled = !value
            retireThumb()
            reveal()
        }

    private val extent get() = (height - paddingTop - paddingBottom).coerceAtLeast(0)
    private val maximum get() = ((getChildAt(0)?.height ?: 0) - extent).coerceAtLeast(0)
    private val trackTop get() = maxOf(paddingTop, pinnedHeaderHeight)
    private val trackHeight get() = (height - trackTop - paddingBottom).coerceAtLeast(0)
    private val thumbHeight get() = (trackHeight.toFloat() * trackHeight / (trackHeight + maximum).coerceAtLeast(1))
        .coerceIn((24 * density).coerceAtMost(trackHeight.toFloat()), trackHeight.toFloat())
    private val travel get() = trackHeight - thumbHeight
    private val thumbTop get() = trackTop + travel * scrollY.coerceIn(0, maximum) / maximum.coerceAtLeast(1)

    private fun reveal() {
        visibleUntil = android.os.SystemClock.uptimeMillis() + scrollBarDefaultDelayBeforeFade
        invalidate()
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (catalogThumb) reveal()
    }

    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        if (!catalogThumb || maximum == 0) return
        val remaining = visibleUntil - android.os.SystemClock.uptimeMillis()
        val duration = ViewConfiguration.getScrollBarFadeDuration().coerceAtLeast(1)
        val alpha = if (pointer != MotionEvent.INVALID_POINTER_ID) 1f
            else (1f + remaining.toFloat() / duration).coerceIn(0f, 1f)
        if (alpha <= 0f) return
        paint.color = if (darkThumb) android.graphics.Color.WHITE else android.graphics.Color.BLACK
        paint.alpha = (145 * alpha).roundToInt()
        val right = scrollX + width - thumbRightInsetDp * density
        val top = scrollY + thumbTop
        canvas.drawRoundRect(right - 3 * density, top, right, top + thumbHeight, 2 * density, 2 * density, paint)
        if (pointer == MotionEvent.INVALID_POINTER_ID) {
            if (remaining > 0) postInvalidateDelayed(remaining) else postInvalidateOnAnimation()
        }
    }

    private fun endDrag() {
        if (pointer != MotionEvent.INVALID_POINTER_ID) parent?.requestDisallowInterceptTouchEvent(false)
        pointer = MotionEvent.INVALID_POINTER_ID
    }

    // The renderer insets rows by 16dp. At the overlapping edge of the enlarged hit
    // target, a real enabled row control keeps its tap.
    private fun hitsControl(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != View.VISIBLE || x < 0 || y < 0 || x >= view.width || y >= view.height) return false
        if (view.isEnabled && view.isClickable) return true
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i)
                if (hitsControl(child, x + view.scrollX - child.x, y + view.scrollY - child.y)) return true
            }
        }
        return false
    }

    internal fun canStartThumbDrag(x: Float, y: Float): Boolean {
        if (!catalogThumb || maximum <= 0 || travel <= 0 || (pinnedHeaderHeight > 0 && y < pinnedHeaderHeight) ||
            android.os.SystemClock.uptimeMillis() >= visibleUntil + ViewConfiguration.getScrollBarFadeDuration()) return false
        val right = width - thumbRightInsetDp * density
        if (x !in (right - 16 * density)..width.toFloat() ||
            y !in (thumbTop - 6 * density)..(thumbTop + thumbHeight + 6 * density)) return false
        val content = getChildAt(0) ?: return false
        return !hitsControl(content, x + scrollX - content.x, y + scrollY - content.y)
    }

    private fun retireThumb() {
        motion.cancel()
        pendingThumbY = null
        drainThumbStream = false
        excludedThumbs = 0
        endDrag()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) retireThumb()
    }

    override fun onDetachedFromWindow() {
        retireThumb()
        residual = 0f
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val y = pendingThumbY ?: return
        pendingThumbY = null
        if (travel > 0 && catalogThumb) {
            val fraction = ((y - trackTop - grab) / travel).coerceIn(0f, 1f)
            scrollTo(0, (fraction * maximum).roundToInt())
        }
    }

    private fun queueThumb(y: Float) {
        pendingThumbY = y
        requestLayout()
    }

    // A thumb DOWN cannot take over an existing body stream. Keep all the other IDs
    // and their event history, including lifts from a different Android pointer index.
    private fun dispatchBody(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val index = event.actionIndex
        val bit = 1 shl event.getPointerId(index)
        if (action == MotionEvent.ACTION_POINTER_DOWN && canStartThumbDrag(event.getX(index), event.getY(index))) {
            excludedThumbs = excludedThumbs or bit
            return true
        }
        if (excludedThumbs == 0) return super.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_POINTER_UP && excludedThumbs and bit != 0) {
            excludedThumbs = excludedThumbs and bit.inv()
            return true
        }
        val kept = (0 until event.pointerCount).filter { excludedThumbs and (1 shl event.getPointerId(it)) == 0 }
        if (kept.isEmpty()) return true
        val forwardedAction = when (action) {
            MotionEvent.ACTION_POINTER_UP -> if (kept.size == 1) {
                drainThumbStream = true
                if (event.flags and MotionEvent.FLAG_CANCELED == 0) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL
            } else action or (kept.indexOf(index) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            MotionEvent.ACTION_POINTER_DOWN -> action or (kept.indexOf(index) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> action
        }
        val props = Array(kept.size) { i -> MotionEvent.PointerProperties().also { event.getPointerProperties(kept[i], it) } }
        fun coords(history: Int) = Array(kept.size) { i ->
            MotionEvent.PointerCoords().also {
                if (history == event.historySize) event.getPointerCoords(kept[i], it)
                else event.getHistoricalPointerCoords(kept[i], history, it)
            }
        }
        fun time(history: Int) = if (history == event.historySize) event.eventTime else event.getHistoricalEventTime(history)
        val first = if (action == MotionEvent.ACTION_MOVE) 0 else event.historySize
        val copy = MotionEvent.obtain(event.downTime, time(first), forwardedAction, kept.size, props, coords(first),
            event.metaState, event.buttonState, event.xPrecision, event.yPrecision, event.deviceId,
            event.edgeFlags, event.source, event.flags)
        try {
            for (history in first + 1..event.historySize) copy.addBatch(time(history), coords(history), event.metaState)
            super.dispatchTouchEvent(copy)
        } finally { copy.recycle() }
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            interruptingMotion = motion.running
            retireThumb()
            touchScrollReported = false
            if (canStartThumbDrag(event.x, event.y)) {
                super.onTouchEvent(event)
                val cancel = MotionEvent.obtain(event)
                try {
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.onTouchEvent(cancel)
                } finally { cancel.recycle() }
                pointer = event.getPointerId(0)
                grab = event.y - thumbTop
                parent?.requestDisallowInterceptTouchEvent(true)
                reveal()
                reportTouchScroll()
                return true
            }
        }
        if (drainThumbStream) return true
        if (!isThumbDragging) return dispatchBody(event)
        val index = event.findPointerIndex(pointer)
        if (action == MotionEvent.ACTION_MOVE && index >= 0) queueThumb(event.getY(index))
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP ||
            action == MotionEvent.ACTION_POINTER_UP && event.actionIndex == index) {
            if (action == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0) pendingThumbY = null
            else if (index >= 0) queueThumb(event.getY(index))
            drainThumbStream = action == MotionEvent.ACTION_POINTER_UP
            endDrag()
            reveal()
        }
        return true
    }

    private fun reportTouchScroll() {
        if (catalogThumb && !touchScrollReported) {
            touchScrollReported = true
            userScrolled()
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        val intercepted = super.onInterceptTouchEvent(event)
        if (intercepted && maximum > 0 && event.actionMasked == MotionEvent.ACTION_MOVE) {
            if (catalogThumb && event.pointerCount == 1) alignTouch(event.y)
            reportTouchScroll()
        }
        return intercepted || event.actionMasked == MotionEvent.ACTION_DOWN && interruptingMotion
    }

    private fun alignTouch(y: Float) {
        touchAnchorY = y
        androidTouchY = y.toInt()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!catalogThumb) return super.onTouchEvent(event)
        if (event.pointerCount != 1) {
            touchAnchorY = Float.NaN
            return super.onTouchEvent(event)
        }
        val y = event.y
        if (event.actionMasked == MotionEvent.ACTION_DOWN || !touchAnchorY.isFinite()) alignTouch(y)
        if (event.actionMasked != MotionEvent.ACTION_MOVE || !y.isFinite()) return super.onTouchEvent(event)
        // ScrollView truncates each absolute Y before subtracting the last one. Feed its
        // normal touch/slop/nested path whole pixels only once the physical remainder crosses
        // half a pixel. Android keeps velocity tracking, edge effects and child cancellation.
        val delta = y - touchAnchorY
        if (abs(delta) > .5f) {
            val pixels = delta.roundToInt()
            touchAnchorY += pixels
            androidTouchY += pixels
        }
        val before = scrollY
        val copy = MotionEvent.obtain(event)
        val handled = try {
            copy.offsetLocation(0f, androidTouchY - y)
            super.onTouchEvent(copy)
        } finally { copy.recycle() }
        if (delta != 0f && !canScrollVertically(if (delta < 0f) 1 else -1)) alignTouch(y)
        if (handled && scrollY != before) reportTouchScroll()
        return handled
    }

    /** Fractional physical Y is consumed only to the extent Android actually moved. */
    internal open fun dispatchPhysicalScroll(distance: Float): Float {
        if (!distance.isFinite() || distance == 0f ||
            !nested.hasNestedScrollingParent(ViewCompat.TYPE_NON_TOUCH) &&
            !canScrollVertically(if (distance < 0f) 1 else -1)) return 0f
        residual += distance
        if (abs(residual) > .5f) {
            val pixels = -residual.roundToInt().coerceAtLeast(-Int.MAX_VALUE)
            parentPixels.fill(0)
            nested.dispatchNestedPreScroll(0, pixels, parentPixels, null, ViewCompat.TYPE_NON_TOUCH)
            val beforeParent = parentPixels[1]
            val available = pixels - beforeParent
            val before = scrollY
            if (available != 0) scrollBy(0, available)
            val self = scrollY - before
            parentPixels.fill(0)
            nested.dispatchNestedScroll(0, self, 0, available - self, null, ViewCompat.TYPE_NON_TOUCH, parentPixels)
            residual += (beforeParent + self + parentPixels[1]).toFloat()
        }
        if (abs(residual) <= .5f) return distance
        val used = distance - residual
        residual = 0f
        return used
    }

    override fun fling(velocityY: Int) {
        if (catalogThumb) motion.fling(velocityY) else super.fling(velocityY)
    }

    private fun flingAtEdge(velocityY: Int) {
        if (overScrollMode == OVER_SCROLL_NEVER || (overScrollMode == OVER_SCROLL_IF_CONTENT_SCROLLS && maximum == 0)) return
        if (velocityY < 0 && scrollY == 0 || velocityY > 0 && scrollY == maximum) {
            // ScrollView owns the platform edge effects. Give it only the outward residual.
            super.fling(velocityY)
        }
    }

    fun cancelCatalogMotion() = motion.cancel()

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (catalogThumb && event.actionMasked == MotionEvent.ACTION_SCROLL && (event.metaState and KeyEvent.META_SHIFT_ON) == 0) {
            val axis = when {
                event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) -> MotionEvent.AXIS_VSCROLL
                event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) -> MotionEvent.AXIS_SCROLL
                else -> return super.onGenericMotionEvent(event)
            }
            val value = event.getAxisValue(axis)
            if (value != 0f) {
                motion.cancel()
                val used = dispatchPhysicalScroll(value * ViewConfiguration.get(context).scaledVerticalScrollFactor)
                if (used != 0f) userScrolled()
                return used != 0f
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun executeKeyEvent(event: KeyEvent): Boolean {
        handlingScrollKey = catalogThumb && event.action == KeyEvent.ACTION_DOWN
        try { return super.executeKeyEvent(event) } finally { handlingScrollKey = false }
    }

    override fun pageScroll(direction: Int): Boolean = super.pageScroll(direction).also {
        if (it && handlingScrollKey) userScrolled()
    }

    override fun fullScroll(direction: Int): Boolean = super.fullScroll(direction).also {
        if (it && handlingScrollKey) userScrolled()
    }

    override fun arrowScroll(direction: Int): Boolean {
        val before = findFocus()
        val oldY = scrollY
        val handled = super.arrowScroll(direction)
        if (handlingScrollKey && handled) {
            val focus = findFocus()
            // Directional keys can move focus between two fully visible rows without scrolling.
            if (oldY != scrollY || before === focus) userScrolled()
            else if (focus != null && focus !== this) {
                val bounds = Rect()
                focus.getDrawingRect(bounds)
                offsetDescendantRectToMyCoords(focus, bounds)
                if (computeScrollDeltaToGetChildRectOnScreen(bounds) != 0) userScrolled()
            }
        }
        return handled
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!catalogThumb) return super.performAccessibilityAction(action, arguments)
        val direction = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!isEnabled || !isAttachedToWindow || !canScrollVertically(direction)) return false
        val visible = Rect()
        val page = if (matrix.isIdentity && getGlobalVisibleRect(visible)) visible.height() - paddingTop - paddingBottom else extent
        val target = (scrollY + direction * page.coerceAtLeast(0)).coerceIn(0, maximum)
        if (target == scrollY) return false
        userScrolled()
        motion.page((target - scrollY).toFloat())
        return true
    }
}
