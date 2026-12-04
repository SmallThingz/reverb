package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Picture
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import kotlin.math.abs
import kotlin.math.roundToLong

internal fun admitsNativeHomePull(route: String, page: NativePage?): Boolean =
    route == "home" && page != null && page.sheet == null &&
        page.items.any { it.id == "nav:settings" && it.enabled } &&
        page.items.any { it.id == "nav:library" && it.enabled } &&
        page.items.none { it.id == "draft.cancel" || it.kind == "edit" }

/** Distances use viewport pixels. Axis and destination lock once slop is crossed. */
internal class NativePanelDrag(private val slop: Float) {
    private var sign = 0
    private var originX = 0f
    private var originY = 0f
    private var height = 0f
    var claimed = false
        private set
    var progress = 0f
        private set
    val pending get() = sign != 0
    val route get() = if (sign > 0) "settings" else "library"

    fun begin(x: Float, y: Float, viewportHeight: Float, admitted: Boolean) {
        cancel()
        originX = x
        originY = y
        height = viewportHeight
        if (admitted && height > 0) sign = when {
            y <= height * .48f -> 1
            y >= height * .52f -> -1
            else -> 0
        }
    }

    fun move(x: Float, y: Float): Boolean {
        if (sign == 0) return false
        val travel = (y - originY) * sign
        if (!claimed) {
            val horizontal = abs(x - originX)
            if (maxOf(horizontal, abs(travel)) <= slop) return false
            if (travel <= horizontal) { cancel(); return false }
            claimed = true
        }
        progress = panelRevealProgress(travel - slop, height)
        return true
    }

    fun finish(): String? {
        val target = route.takeIf { claimed && shouldCommitPanelReveal(progress) }
        cancel()
        return target
    }

    fun cancel() {
        sign = 0
        claimed = false
        progress = 0f
    }
}

internal fun backPanelPose(start: Float, progress: Float): Float =
    start.coerceIn(0f, 1f) * (1f - progress.coerceIn(0f, 1f))

internal fun horizontalPanelSign(edge: Int, rtl: Boolean): Int = when (edge) {
    BackEventCompat.EDGE_RIGHT -> -1
    BackEventCompat.EDGE_LEFT -> 1
    else -> if (rtl) -1 else 1
}

/** Only the renderer child is live. Pictures are input-inert and stay in this window. */
internal class NativeScreenMotion(context: Context) : FrameLayout(context) {
    val content = FrameLayout(context)
    private val drag = NativePanelDrag(ViewConfiguration.get(context).scaledTouchSlop.toFloat())
    lateinit var admitsHome: (Float, Float) -> Boolean
    var movementChanged: () -> Unit = {}
    lateinit var navigate: (String) -> Unit
    lateinit var preview: (String) -> Picture?
    private var panel: String? = null
    private var entering = false
    private var committed = false
    private var source: Picture? = null
    private var destination: Picture? = null
    private var home: Picture? = null
    private var destinationPresented = false
    private var backStart = 1f
    private var pose = 0f
    private var edgeSign = 1
    private var animator: ValueAnimator? = null
    private var ownsStream = false
    val moving get() = panel != null

    init { addView(content, LayoutParams(-1, -1)) }

    private fun recordContent() = Picture().apply {
        val canvas = beginRecording(width, height)
        try { content.draw(canvas) } finally { endRecording() }
    }

    private fun begin(route: String, opening: Boolean, edge: Int = BackEventCompat.EDGE_NONE,
                      leavingHome: Boolean = opening) {
        val interrupted = if (!opening && panel == route &&
            ((entering && destinationPresented) || (!entering && !committed))) pose else 1f
        reset()
        if (width == 0 || height == 0 || !hasWindowFocus()) return
        panel = route
        entering = opening
        backStart = interrupted
        pose = if (opening) 0f else interrupted
        edgeSign = horizontalPanelSign(edge, layoutDirection == LAYOUT_DIRECTION_RTL)
        source = recordContent()
        content.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (leavingHome) home = source
        destination = if (opening) null else home
        movementChanged()
        invalidate()
    }

    fun startBack(route: String?, edge: Int) {
        if (route != null && (!moving || (route == panel && (destinationPresented || !committed)))) {
            begin(route, false, edge)
            if (destination == null && moving) destination = preview("home")
        }
    }

    fun progressBack(progress: Float) {
        if (moving && !entering && !committed && animator == null) {
            pose = backPanelPose(backStart, progress)
            invalidate()
        }
    }

    fun cancelBack() {
        if (moving && !entering && !committed) settle(1f)
    }

    /** Called before the renderer switches pages, after the navigation owner accepts. */
    fun changed(from: String, to: String) {
        drag.cancel()
        val opening = from == "home" || (from == "library" && (to == "settings" || to == "incidents"))
        val target = if (opening) to else from
        if ((!opening && to != "home") || target !in panels || !hasWindowFocus()) {
            reset()
            home = null
            return
        }
        if (panel != target || entering != opening || committed) begin(target, opening, leavingHome = from == "home")
        if (!moving) return
        committed = true
        val previous = animator
        animator = null
        previous?.cancel()
        invalidate()
    }

    /** The real destination replaces its preview before settling the accepted gesture. */
    fun presented() {
        if (committed && !destinationPresented) {
            destinationPresented = true
            settle(if (entering) 1f else 0f)
        }
    }

    private fun settle(end: Float) {
        animator?.let { animator = null; it.cancel() }
        if (pose == end || !ValueAnimator.areAnimatorsEnabled()) { reset(); return }
        // ValueAnimator applies the platform duration scale, including changes while running.
        animator = ValueAnimator.ofFloat(pose, end).apply {
            duration = (220 * abs(end - pose)).roundToLong().coerceAtLeast(1)
            addUpdateListener { pose = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) reset()
                }
            })
        }
        animator?.start()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val route = panel
        if (route == null) { super.dispatchDraw(canvas); return }
        fun draw(homeLayer: Boolean, dx: Float = 0f, dy: Float = 0f) {
            val original = homeLayer == entering
            val save = canvas.save()
            canvas.translate(dx, dy)
            canvas.clipRect(0, 0, width, height)
            // Each translated page has the same opaque window material as the live host.
            background?.draw(canvas)
            if (!original && destinationPresented) super.dispatchDraw(canvas)
            else (if (original) source else destination)?.let(canvas::drawPicture)
            canvas.restoreToCount(save)
        }
        when (route) {
            "settings" -> { draw(false); draw(true, dy = height * pose) }
            "library" -> { draw(true); draw(false, dy = height * (1f - pose)) }
            else -> { draw(true); draw(false, dx = edgeSign * width * (1f - pose)) }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ownsStream = moving
                drag.begin(event.x, event.y, height.toFloat(), !moving && hasWindowFocus() &&
                    admitsHome(event.rawX, event.rawY))
            }
            MotionEvent.ACTION_MOVE -> {
                if (drag.pending && !admitsHomeOrigin()) {
                    if (drag.claimed) settle(0f)
                    drag.cancel()
                }
                if (drag.move(event.x, event.y)) {
                    if (!ownsStream) {
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                        ownsStream = true
                        begin(drag.route, true)
                        if (moving) destination = preview(drag.route)
                    }
                    pose = drag.progress
                    invalidate()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                if (drag.claimed) settle(0f)
                drag.cancel()
            }
            MotionEvent.ACTION_UP -> {
                if (drag.claimed) {
                    drag.move(event.x, event.y)
                    val target = drag.finish()
                    if (target != null) navigate(target)
                    if (!committed) settle(0f)
                } else drag.cancel()
            }
        }
        if (ownsStream) return true
        return super.dispatchTouchEvent(event) || drag.pending
    }

    // Re-evaluate the page admission for a pending stream when a route or dialog changes.
    lateinit var admitsHomeOrigin: () -> Boolean

    private fun reset() {
        val wasMoving = moving
        val running = animator
        animator = null
        running?.cancel()
        if (panel != null && ((entering && !committed) || (!entering && committed))) home = null
        destinationPresented = false
        content.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        source = null
        destination = null
        panel = null
        committed = false
        if (wasMoving) movementChanged()
        invalidate()
    }

    fun retire() {
        drag.cancel()
        reset()
        home = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        retire()
    }

    private companion object { val panels = setOf("settings", "library", "incidents") }
}
