package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Picture
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun admitsNativeHomePull(route: String, page: NativePage?): Boolean =
    route == "home" && page != null && page.sheet == null &&
        page.items.any { it.id == "nav:settings" && it.enabled } &&
        page.items.any { it.id == "nav:library" && it.enabled } &&
        page.items.none { it.id == "draft.cancel" || it.kind == "edit" }

/** The first vertical slop crossing fixes the panel. Replacement fingers supply deltas in their own coordinates. */
internal class NativePanelDrag(private val slop: Float) {
    var pointer = MotionEvent.INVALID_POINTER_ID
        private set
    private var lastY = 0f
    private var accumulated = 0f
    private var threshold = 0f
    private var height = 0f
    private var sign = 0
    var claimed = false
        private set
    var progress = 0f
        private set
    val pending get() = pointer != MotionEvent.INVALID_POINTER_ID
    val route: String? get() = when (sign) {
        1 -> "settings"
        -1 -> "library"
        else -> null
    }

    fun begin(pointerId: Int, y: Float, viewportHeight: Float, admitted: Boolean, mouse: Boolean = false) {
        cancel()
        if (!admitted || viewportHeight <= 0f) return
        pointer = pointerId
        lastY = y
        height = viewportHeight
        threshold = if (mouse) slop / 144f else slop
    }

    fun handOff(pointerId: Int, y: Float) {
        pointer = pointerId
        lastY = y
    }

    fun move(y: Float, heldPose: Float = 0f): Boolean {
        if (!pending) return false
        var delta = y - lastY
        lastY = y
        if (!claimed) {
            accumulated += delta
            if (abs(accumulated) < threshold) return false
            claimed = true
            sign = when {
                y <= height * .48f -> 1
                y >= height * .52f -> -1
                else -> 0
            }
            delta = accumulated - kotlin.math.sign(accumulated) * threshold
            progress = heldPose
        }
        if (sign != 0) progress = panelRevealProgress(progress * height + sign * delta, height)
        return true
    }

    fun finish(): String? {
        val target = route.takeIf { claimed && shouldCommitPanelReveal(progress) }
        cancel()
        return target
    }

    fun cancel() {
        pointer = MotionEvent.INVALID_POINTER_ID
        accumulated = 0f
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

    private fun begin(route: String, opening: Boolean, leavingHome: Boolean = opening) {
        if (route == "library" && opening && panel != route) libraryGlyph.clearFaces()
        val interrupted = if (panel == route) pose else if (opening) 0f else 1f
        reset()
        if (width == 0 || height == 0 || !hasWindowFocus()) return
        panel = route
        entering = opening
        openingOverLibrary = opening && !leavingHome
        backStart = interrupted
        pose = interrupted
        if (route == "library") libraryGlyph.separate(content, opening) else libraryGlyph.clear()
        source = recordContent()
        content.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (leavingHome) home = source
        destination = if (opening) null else home
        movementChanged()
        invalidate()
    }

    // Top-level panels keep their physical direction for Back from either edge.
    fun startBack(route: String?, @Suppress("UNUSED_PARAMETER") edge: Int, progress: Float = 0f) {
        if (route != null && (!moving || (route == panel && (destinationPresented || !committed)))) {
            if (route == "library") libraryGlyph.predictiveBack()
            rawStart = progress.coerceIn(0f, 1f)
            begin(route, false)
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
        if (moving && !entering && !committed && animator == null) {
            settle(1f, durationMillis = if (panel == "library") 160L else null)
        }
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

    private fun settle(end: Float, durationMillis: Long? = null) {
        animator?.let { animator = null; it.cancel() }
        if (pose == end || !ValueAnimator.areAnimatorsEnabled()) { pose = end; finishSettlement(); return }
        // ValueAnimator applies the platform duration scale, including changes while running.
        animator = ValueAnimator.ofFloat(pose, end).apply {
            duration = durationMillis ?: (220 * abs(end - pose)).roundToLong().coerceAtLeast(1)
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
        reset(terminalBack)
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
        fun draw(homeLayer: Boolean, dx: Float = 0f, dy: Float = 0f, alpha: Int = 255) {
            val original = homeLayer == entering
            val save = canvas.save()
            canvas.translate(dx, dy)
            canvas.clipRect(0, 0, width, height)
            if (alpha < 255) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), alpha)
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
            "incidents" -> {
                draw(true)
                draw(false, dx = width * (1f - pose), alpha = ((.82f + .18f * pose) * 255).roundToInt())
            }
        }
    }

    private fun cancelHomePull() {
        val returning = drag.claimed && moving && entering && !committed && drag.route == panel
        drag.cancel()
        if (returning) settle(0f)
    }

    private fun moveHomePull(y: Float, event: MotionEvent) {
        val first = !drag.claimed
        if (!drag.move(y, if (moving) pose else 0f)) return
        val target = drag.route
        if (moving && target != panel) {
            drag.cancel()
            return
        }
        if (first) {
            val cancelChild = !ownsStream
            ownsStream = true
            if (cancelChild) {
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                if (!drag.claimed || drag.route != target) return
            }
            if (target != null) {
                begin(target, true)
                if (drag.claimed && entering && !committed && panel == target) destination = preview(target)
            }
        }
        if (target != null && drag.claimed && entering && !committed && panel == target) {
            pose = drag.progress
            invalidate()
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        var deliveredToSwipe: Boolean? = null
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val interrupted = drag.pending
                cancelHomePull()
                beganOnHomeSwipe = false
                ownsStream = moving
                val canRetake = animator != null && ((entering && !committed) || (!entering && destinationPresented))
                val mouseSource = event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
                val mouse = mouseSource || event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
                val indirect = mouse && android.os.Build.VERSION.SDK_INT >= 34 &&
                    (event.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE ||
                        event.classification == MotionEvent.CLASSIFICATION_PINCH)
                drag.begin(event.getPointerId(0), event.y, height.toFloat(), !interrupted && (!moving || canRetake) &&
                    hasWindowFocus() && !indirect && (!mouseSource || event.buttonState != 0) &&
                    admitsHome(event.rawX, event.rawY), mouse)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> if (drag.pending) {
                val index = event.findPointerIndex(drag.pointer)
                val action = event.actionMasked
                if (index < 0 || !admitsHomeOrigin() ||
                    (action == MotionEvent.ACTION_POINTER_DOWN && index == event.actionIndex) ||
                    (beganOnHomeSwipe && !drag.claimed && !trackingHomeSwipe())) {
                    cancelHomePull()
                } else if (action == MotionEvent.ACTION_POINTER_UP && index == event.actionIndex) {
                    val next = (0 until event.pointerCount).firstOrNull { event.getPointerId(it) != drag.pointer }
                    if (next == null) cancelHomePull() else drag.handOff(event.getPointerId(next), event.getY(next))
                } else {
                    if (!drag.claimed && !ownsStream && trackingHomeSwipe()) {
                        // Let the horizontal child claim the sample before the vertical detector sees it.
                        deliveredToSwipe = super.dispatchTouchEvent(event)
                        if (!trackingHomeSwipe()) drag.cancel()
                    }
                    moveHomePull(event.getY(index), event)
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> cancelHomePull()
            MotionEvent.ACTION_UP -> {
                if (event.flags and MotionEvent.FLAG_CANCELED != 0 || event.getPointerId(0) != drag.pointer ||
                    (drag.claimed && !admitsHomeOrigin())) {
                    cancelHomePull()
                } else if (drag.claimed && drag.route != null) {
                    drag.move(event.y)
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

    private fun reset(onSettled: (() -> Unit)? = null) {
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
        // A committed Back still owns its outgoing route until the navigation callback.
        // Publish the settled route and motion together so Library Undo cannot briefly
        // suppress feedback that was already visible during the exit.
        try {
            onSettled?.invoke()
        } finally {
            if (wasMoving) movementChanged()
            invalidate()
        }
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
