package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Picture
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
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
    private var base = 0f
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
        progress = panelRevealProgress(base * height + travel - slop, height)
        return true
    }

    fun anchor(pose: Float, x: Float, y: Float) {
        base = pose
        move(x, y)
    }

    fun finish(): String? {
        val target = route.takeIf { claimed && shouldCommitPanelReveal(progress) }
        cancel()
        return target
    }

    fun cancel() {
        sign = 0
        base = 0f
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
    var trackingHomeSwipe: () -> Boolean = { false }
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
    private var openingOverLibrary = false
    private var rawStart = 0f
    private var backStart = 1f
    private val libraryGlyph = NativeLibraryToolbarGlyph(context)
    private var pose = 0f
        set(value) {
            val crossedEndpoint = (field > 0f) != (value > 0f)
            val coveredLibrary = openingOverLibrary && ((field < 1f) != (value < 1f))
            field = value
            if (panel == "library") {
                libraryGlyph.sample(value, !entering && !committed, terminalBack != null)
            }
            if (coveredLibrary || (crossedEndpoint && (panel == "incidents" || panel == "library"))) movementChanged()
        }
    private var edgeSign = 1
    private var animator: ValueAnimator? = null
    private var terminalBack: (() -> Unit)? = null
    private var ownsStream = false
    private var beganOnHomeSwipe = false
    val moving get() = panel != null
    val ownsPanelBack get() = moving && !entering && (!committed || terminalBack != null)
    val closingToHome get() = moving && !entering && committed

    fun feedbackRoute(current: String): String = when {
        current == "incidents" || (panel == "incidents" && pose > 0f) -> "incidents"
        current == "library" || (panel == "library" && pose > 0f) || (openingOverLibrary && pose < 1f) -> "library"
        else -> current
    }

    init { addView(content, LayoutParams(-1, -1)) }

    internal fun recordContent() = Picture().apply {
        val canvas = beginRecording(content.width, content.height)
        try { content.draw(canvas) } finally { endRecording() }
    }

    private fun begin(route: String, opening: Boolean, edge: Int = BackEventCompat.EDGE_NONE,
                      leavingHome: Boolean = opening) {
        if (route == "library" && opening && panel != route) libraryGlyph.clearFaces()
        val interrupted = if (panel == route) pose else if (opening) 0f else 1f
        reset()
        if (width == 0 || height == 0 || !hasWindowFocus()) return
        panel = route
        entering = opening
        openingOverLibrary = opening && !leavingHome
        backStart = interrupted
        pose = interrupted
        edgeSign = horizontalPanelSign(edge, layoutDirection == LAYOUT_DIRECTION_RTL)
        if (route == "library") libraryGlyph.separate(content, opening) else libraryGlyph.clear()
        source = recordContent()
        content.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (leavingHome) home = source
        destination = if (opening) null else home
        movementChanged()
        invalidate()
    }

    fun startBack(route: String?, edge: Int, progress: Float = 0f) {
        if (route != null && (!moving || (route == panel && (destinationPresented || !committed)))) {
            if (route == "library") libraryGlyph.predictiveBack()
            rawStart = progress.coerceIn(0f, 1f)
            begin(route, false, edge)
            if (destination == null && moving) {
                destination = preview("home")
                if (destination == null) reset()
            }
        }
    }

    fun progressBack(progress: Float) {
        if (moving && !entering && !committed && animator == null) {
            val raw = progress.coerceIn(0f, 1f)
            pose = when {
                raw == rawStart -> backStart
                raw < rawStart -> 1f - (1f - backStart) * raw / rawStart
                else -> backPanelPose(backStart, (raw - rawStart) / (1f - rawStart))
            }
            invalidate()
        }
    }

    fun cancelBack() {
        if (moving && !entering && !committed && animator == null) settle(1f)
    }

    /** Hold the outgoing route until the last frame of a top-level Back. */
    fun commitBack(route: String, onSettled: () -> Unit): Boolean {
        if (route !in panels || width == 0 || height == 0 || !hasWindowFocus()) return false
        if (terminalBack != null) return true
        if (panel != route || entering) begin(route, false)
        if (destination == null) destination = preview("home")
        if (destination == null) {
            reset()
            return false
        }
        committed = true
        terminalBack = onSettled
        movementChanged()
        settle(0f)
        return true
    }

    fun revokePanelBack() {
        if (ownsPanelBack) reset()
    }

    fun discardHomePicture() {
        home = null
    }

    fun retireCoveredHome() {
        home = null
        // The retired Range can be the source of the Library opening or the destination of Back.
        if (ownsPanelBack) finishSettlement()
        else if (entering && panel == "library" && !openingOverLibrary) reset()
    }

    /** Called before the renderer switches pages, after the navigation owner accepts. */
    fun changed(from: String, to: String) {
        if ((from == "home" && to == "library") || (from == "library" && to == "home")) {
            libraryGlyph.navigation(from, to)
        } else libraryGlyph.clear()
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
        importantForAccessibility = if (entryBackAvailable) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        val previous = animator
        animator = null
        previous?.cancel()
        invalidate()
    }

    /** The real destination replaces its preview before settling the accepted gesture. */
    fun presented() {
        if (committed && !destinationPresented && terminalBack == null) {
            destinationPresented = true
            settle(if (entering) 1f else 0f)
        }
    }

    private fun settle(end: Float) {
        animator?.let { animator = null; it.cancel() }
        if (pose == end || !ValueAnimator.areAnimatorsEnabled()) { pose = end; finishSettlement(); return }
        // ValueAnimator applies the platform duration scale, including changes while running.
        animator = ValueAnimator.ofFloat(pose, end).apply {
            duration = (220 * abs(end - pose)).roundToLong().coerceAtLeast(1)
            interpolator = android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f)
            addUpdateListener { pose = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) finishSettlement()
                }
            })
        }
        animator?.start()
    }

    private fun finishSettlement() {
        val complete = terminalBack
        reset()
        complete?.invoke()
    }

    private val entryBackAvailable get() = panel == "incidents" && entering && committed

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (entryBackAvailable) {
            info.isClickable = true
            info.contentDescription = context.getString(R.string.back)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (entryBackAvailable && action == AccessibilityNodeInfo.ACTION_CLICK) {
            val activity = context as? ComponentActivity ?: return false
            activity.onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    internal fun prepareLibraryGlyphPreview(route: String, root: ViewGroup) {
        if (panel == "library" && (route == "home" || route == "library")) {
            libraryGlyph.separate(root, route == "home", detached = true)
        }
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
            if (!original && destinationPresented) {
                if (route == "library") libraryGlyph.separate(content, homeLayer)
                super.dispatchDraw(canvas)
            }
            else (if (original) source else destination)?.let(canvas::drawPicture)
            canvas.restoreToCount(save)
        }
        when (route) {
            "settings" -> { draw(false); draw(true, dy = height * pose) }
            "library" -> {
                draw(true)
                draw(false, dy = height * (1f - pose))
                libraryGlyph.draw(canvas, pose, !entering && !committed)
            }
            else -> { draw(true); draw(false, dx = edgeSign * width * (1f - pose)) }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        var deliveredToSwipe: Boolean? = null
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                beganOnHomeSwipe = false
                ownsStream = moving
                val canRetake = animator != null && ((entering && !committed) || (!entering && destinationPresented))
                drag.begin(event.x, event.y, height.toFloat(), (!moving || canRetake) && hasWindowFocus() &&
                    admitsHome(event.rawX, event.rawY))
                if (moving && drag.route != panel) drag.cancel()
            }
            MotionEvent.ACTION_MOVE -> {
                if (drag.pending && (!admitsHomeOrigin() ||
                        beganOnHomeSwipe && !drag.claimed && !trackingHomeSwipe())) {
                    if (drag.claimed) settle(0f)
                    drag.cancel()
                }
                if (drag.pending && !drag.claimed && !ownsStream && trackingHomeSwipe()) {
                    // Horizontal slop is evaluated by the child first on this same sample.
                    // A vertical claim below still ends the child's pending press with CANCEL.
                    deliveredToSwipe = super.dispatchTouchEvent(event)
                    if (!trackingHomeSwipe()) drag.cancel()
                }
                val wasClaimed = drag.claimed
                if (drag.move(event.x, event.y)) {
                    if (!wasClaimed) {
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                        ownsStream = true
                        begin(drag.route, true)
                        if (moving) {
                            drag.anchor(pose, event.x, event.y)
                            destination = preview(drag.route)
                        }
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
                if (drag.claimed && event.flags and MotionEvent.FLAG_CANCELED != 0) {
                    drag.cancel()
                    settle(0f)
                } else if (drag.claimed) {
                    drag.move(event.x, event.y)
                    pose = drag.progress
                    val target = drag.finish()
                    if (target != null) navigate(target)
                    if (!committed) settle(0f)
                } else drag.cancel()
            }
        }
        if (ownsStream) return true
        val handled = deliveredToSwipe ?: super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) beganOnHomeSwipe = trackingHomeSwipe()
        return handled || drag.pending
    }

    // Re-evaluate the page admission for a pending stream when a route or dialog changes.
    lateinit var admitsHomeOrigin: () -> Boolean

    private fun reset() {
        libraryGlyph.releaseArt()
        terminalBack = null
        val wasMoving = moving
        val running = animator
        animator = null
        running?.cancel()
        if (panel != null && ((entering && !committed) || (!entering && committed))) home = null
        destinationPresented = false
        openingOverLibrary = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        content.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        source = null
        destination = null
        panel = null
        committed = false
        if (wasMoving) movementChanged()
        invalidate()
    }

    fun retire() {
        libraryGlyph.clear()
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
