package app.smallthingz.reverb

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import kotlin.math.roundToInt

/** Physical-right scroll thumb. ScrollView owns row gestures, fling, focus and accessibility. */
internal open class NativeCatalogScrollView(context: Context) : ScrollView(context) {
    private val density get() = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var visibleUntil = 0L
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var grab = 0f
    val detailReveal = NativeLibraryReveal()
    private fun userScrolled() {
        detailReveal.cancel()
        onUserScroll?.invoke()
    }
    var onUserScroll: (() -> Unit)? = null
    private var touchScrollReported = false
    private var handlingScrollKey = false
    var darkThumb = false
    var catalogThumb = false
        set(value) {
            if (field == value) return
            field = value
            isVerticalScrollBarEnabled = !value
            endDrag()
            reveal()
        }

    private val extent get() = (height - paddingTop - paddingBottom).coerceAtLeast(0)
    private val maximum get() = ((getChildAt(0)?.height ?: 0) - extent).coerceAtLeast(0)
    private val thumbHeight get() = (extent.toFloat() * extent / (extent + maximum).coerceAtLeast(1))
        .coerceIn((24 * density).coerceAtMost(extent.toFloat()), extent.toFloat())
    private val travel get() = extent - thumbHeight
    private val thumbTop get() = paddingTop + travel * scrollY.coerceIn(0, maximum) / maximum.coerceAtLeast(1)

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
        val right = scrollX + width - 2 * density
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

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchScrollReported = false
            endDrag()
            if (catalogThumb && maximum > 0 && travel > 0 && event.x >= width - 18 * density &&
                event.y in (thumbTop - 6 * density)..(thumbTop + thumbHeight + 6 * density)) {
                // Let ScrollView interrupt its own active fling before the thumb takes over.
                super.onTouchEvent(event)
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.onTouchEvent(cancel)
                cancel.recycle()
                pointer = event.getPointerId(0)
                grab = event.y - thumbTop
                parent?.requestDisallowInterceptTouchEvent(true)
                reveal()
                reportTouchScroll()
                return true
            }
        }
        if (pointer == MotionEvent.INVALID_POINTER_ID) return super.dispatchTouchEvent(event)
        val index = event.findPointerIndex(pointer)
        if (event.actionMasked == MotionEvent.ACTION_MOVE && index >= 0 && travel > 0) {
            val fraction = ((event.getY(index) - paddingTop - grab) / travel).coerceIn(0f, 1f)
            scrollTo(0, (fraction * maximum).roundToInt())
        }
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.getPointerId(event.actionIndex) == pointer) {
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
        if (intercepted && maximum > 0 && event.actionMasked == MotionEvent.ACTION_MOVE) reportTouchScroll()
        return intercepted
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val previousY = scrollY
        val handled = super.onTouchEvent(event)
        if (handled && event.actionMasked == MotionEvent.ACTION_MOVE && scrollY != previousY) reportTouchScroll()
        return handled
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val handled = super.onGenericMotionEvent(event)
        if (catalogThumb && handled && event.actionMasked == MotionEvent.ACTION_SCROLL &&
            (event.getAxisValue(MotionEvent.AXIS_VSCROLL) != 0f || event.getAxisValue(MotionEvent.AXIS_SCROLL) != 0f)) {
            userScrolled()
        }
        return handled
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
        val handled = super.performAccessibilityAction(action, arguments)
        if (catalogThumb && handled && (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
            action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
            action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id ||
            action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)) userScrolled()
        return handled
    }
}
