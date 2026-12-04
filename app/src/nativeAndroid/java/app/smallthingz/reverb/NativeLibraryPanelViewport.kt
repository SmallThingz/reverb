package app.smallthingz.reverb

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs

internal fun nativeLibraryDismissEdge(x: Float, width: Int): Boolean =
    width > 0 && x.isFinite() && (x <= .13f * width || x >= width - .13f * width)

/** Reserve vertical edge pulls on the top-level Library list. Keep toolbar contacts routable
 * while the body recognizer holds an edge pointer; a canceled lift belongs only to its ID. */
internal open class NativeLibraryPanelViewport(
    context: Context,
    private val admitsDismiss: NativeLibraryPanelViewport.() -> Boolean,
    private val dismiss: () -> Unit,
) : NativeCatalogScrollView(context) {
    private val density get() = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var slop = touchSlop
    private var reserved = false
    private var revoked = false
    private var ownerId = -1
    private var toolbarId = -1
    private var ownerDownSent = false
    private var draggingDown = false
    private var originY = 0f
    private var lastY = 0f
    private var distance = 0f
    private var toolbarDown = 0L

    fun revokeBodyDismiss() {
        if (reserved) revoked = true
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) revokeBodyDismiss()
    }

    protected fun inBody(y: Float) = if (pinnedHeaderHeight > 0) y >= maxOf(paddingTop, pinnedHeaderHeight)
        else y + scrollY >= paddingTop + 58f * density

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // A waveform or player gesture can claim the original DOWN or its first MOVE.
        if (disallowIntercept && reserved && !revoked && ownerDownSent) {
            reserved = false
            ownerDownSent = false
            ownerId = -1
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        if (reserved && event.actionMasked == MotionEvent.ACTION_MOVE) false else super.onInterceptTouchEvent(event)

    override fun onTouchEvent(event: MotionEvent): Boolean =
        if (reserved && event.actionMasked == MotionEvent.ACTION_MOVE) true else super.onTouchEvent(event)

    /** ScrollView gets a proper one-pointer stream for the contact it currently owns. */
    private fun forward(event: MotionEvent, i: Int, action: Int, down: Long = event.downTime) {
        if (i < 0) return
        val props = MotionEvent.PointerProperties().also { event.getPointerProperties(i, it) }
        val coords = MotionEvent.PointerCoords().also { event.getPointerCoords(i, it) }
        val copy = MotionEvent.obtain(down, event.eventTime, action, 1, arrayOf(props), arrayOf(coords),
            event.metaState, event.buttonState, event.xPrecision, event.yPrecision, event.deviceId,
            event.edgeFlags, event.source, 0)
        try { super.dispatchTouchEvent(copy) } finally { copy.recycle() }
    }

    private fun cancelOwnerDown(event: MotionEvent) {
        if (ownerDownSent) forward(event, event.findPointerIndex(ownerId), MotionEvent.ACTION_CANCEL)
        ownerDownSent = false
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val i = event.actionIndex
        if (action == MotionEvent.ACTION_DOWN) {
            ownerId = -1
            toolbarId = -1
            revoked = false
            reserved = inBody(event.y) && nativeLibraryDismissEdge(event.x, width) &&
                admitsDismiss() && !canStartThumbDrag(event.x, event.y)
            if (reserved) {
                slop = if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) touchSlop * (.125f / 18f) else touchSlop
                ownerId = event.getPointerId(0)
                originY = event.y
                lastY = originY
                distance = 0f
                draggingDown = false
                ownerDownSent = true
                // The reserved edge owns the drag. Its child can still receive a tap during a catalog fling.
                cancelCatalogMotion()
                super.dispatchTouchEvent(event)
                return true
            }
        }
        if (!reserved) return super.dispatchTouchEvent(event)
        if (!admitsDismiss()) revokeBodyDismiss()
        if (revoked || action == MotionEvent.ACTION_CANCEL) {
            cancelOwnerDown(event)
            forward(event, event.findPointerIndex(toolbarId), MotionEvent.ACTION_CANCEL, toolbarDown)
            ownerId = -1
            toolbarId = -1
            if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) reserved = false
            return true
        }
        when (action) {
            MotionEvent.ACTION_POINTER_DOWN -> if (!inBody(event.getY(i)) && toolbarId < 0 &&
                !canStartThumbDrag(event.getX(i), event.getY(i))) {
                cancelOwnerDown(event)
                toolbarId = event.getPointerId(i)
                toolbarDown = event.eventTime
                forward(event, i, MotionEvent.ACTION_DOWN, toolbarDown)
            }
            MotionEvent.ACTION_MOVE -> {
                val owner = event.findPointerIndex(ownerId)
                if (owner >= 0) {
                    if (ownerDownSent) {
                        forward(event, owner, MotionEvent.ACTION_MOVE)
                        if (!reserved || revoked) return true
                    }
                    val y = event.getY(owner)
                    val travel = y - originY
                    if (draggingDown) {
                        distance = (distance + y - lastY).coerceAtLeast(0f)
                    } else if (abs(travel) >= slop) {
                        cancelOwnerDown(event)
                        if (travel > slop) {
                            draggingDown = true
                            distance = travel - slop
                        } else {
                            // The click is canceled. A new downward crossing still owes slop.
                            originY = y
                        }
                    }
                    lastY = y
                }
                forward(event, event.findPointerIndex(toolbarId), MotionEvent.ACTION_MOVE, toolbarDown)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(i)
                val canceled = event.flags and MotionEvent.FLAG_CANCELED != 0
                if (id == toolbarId) {
                    forward(event, i, if (canceled) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, toolbarDown)
                    toolbarId = -1
                } else if (id == ownerId) {
                    val next = (0 until event.pointerCount).firstOrNull {
                        it != i && event.getPointerId(it) != toolbarId && inBody(event.getY(it))
                    }
                    if (ownerDownSent) {
                        forward(event, i, if (canceled || next != null) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
                        ownerDownSent = false
                    }
                    ownerId = -1
                    if (!canceled && next != null) {
                        ownerId = event.getPointerId(next)
                        originY += event.getY(next) - lastY
                        lastY = event.getY(next)
                    } else if (!canceled && !revoked && draggingDown && distance >= 64f * density && admitsDismiss()) {
                        forward(event, event.findPointerIndex(toolbarId), MotionEvent.ACTION_CANCEL, toolbarDown)
                        toolbarId = -1
                        dismiss()
                    }
                }
                if (action == MotionEvent.ACTION_UP) reserved = false
            }
        }
        return true
    }
}
