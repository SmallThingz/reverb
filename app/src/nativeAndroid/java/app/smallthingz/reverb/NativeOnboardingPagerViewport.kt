package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.OnboardingViewport

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal class NativeOnboardingPagerViewport(context: Context) : FrameLayout(context) {
    private var model: NativeOnboardingPagerModel? = null
    private var lastForward = false
    private var position = 0f
        set(value) {
            val before = (field * width).roundToLong()
            val after = (value * width).roundToLong()
            if (after != before) lastForward = after > before
            field = value
        }
    private var revealAnimation: ValueAnimator? = null
    private var animation: ValueAnimator? = null
    private var requested: Int? = null
    private var handledModelTarget: Int? = null
    private data class PageRequest(val index: Int, val fraction: Float)
    private var pendingPlacement: PageRequest? = null
    private var hasLayout = false
    private var fling: FlingFrame? = null
    private val moving get() = dragging || animation != null || fling != null
    val targetPage: Int get() = if (!moving) currentPage else fling?.explicitTarget ?: requested ?:
        if (width > 0 && abs(currentPageOffsetFraction) >=
            OnboardingViewport.positionThresholdFraction(width, resources.displayMetrics.density)) {
            (OnboardingViewport.viewportFirst(geometry) + if (lastForward) 1 else 0).coerceIn(0, childCount - 1)
        } else currentPage
    private var fractionalDelta = 0f
    private var backPreview = false
    private var dragging = false
    private var rejected = false
    private var downX = 0f
    private var downY = 0f
    private var start = 0f
    private var velocity: VelocityTracker? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val sign get() = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1
    private val pixels get() = (position * width).roundToLong()
    private var geometryWidth = -1
    private var geometryPixels = 0L
    private var geometryBits = 0L
    private val geometry: Long get() {
        val w = width
        val px = (position * w).roundToLong()
        if (w != geometryWidth || px != geometryPixels) {
            geometryBits = OnboardingViewport.geometry(px, w)
            geometryWidth = w
            geometryPixels = px
        }
        return geometryBits
    }
    private val placedPages get() = geometry.let { OnboardingViewport.viewportFirst(it)..OnboardingViewport.viewportLast(it) }
    private val page get() = if (width > 0) OnboardingViewport.viewportPage(geometry) else position.roundToInt()
    val exposesSettledPage get() = pendingPlacement == null && !backPreview && !moving &&
        isShown && isAttachedToWindow && windowVisibility == VISIBLE && width > 0 && height > 0
    val admitsActions get() = model?.enabled == true && exposesSettledPage
    val currentPage get() = pendingPlacement?.index ?: page
    val currentPageOffsetFraction get() = pendingPlacement?.fraction ?: if (width > 0) Float.fromBits(geometry.toInt()) else position - page
    var settledPage = 0
        private set
    private data class Report(val page: Int, val offset: Float, val moving: Boolean, val visible: Boolean, val target: Int)
    private var last: Report? = null

    private val reveal = NativeOnboardingPagerReveal(this, { pixels }, { lastForward },
        { model?.enabled == true && model?.targetPage == null && !dragging && fling == null && !backPreview &&
            isAttachedToWindow && isShown && windowVisibility == VISIBLE && width > 0 && height > 0 &&
            (animation == null || animation === revealAnimation) },
        { target, live -> animateToPage(target, live) },
        ::stopRevealAnimation)

    private fun stopRevealAnimation() {
        if (revealAnimation == null || animation !== revealAnimation) return
        stopAnimation()
        // A replacement request runs on the next frame. Reconcile a lone revocation
        // after those callbacks, so a takeover never sees an intermediate idle page.
        postOnAnimation {
            post {
                if (isAttachedToWindow && model != null && !backPreview && !moving &&
                    last?.moving == true) update()
            }
        }
    }

    override fun requestChildFocus(child: View, focused: View) {
        super.requestChildFocus(child, focused)
        reveal.focusChanged(focused)
    }

    override fun clearChildFocus(child: View) {
        super.clearChildFocus(child)
        reveal.focusChanged(findFocus())
    }

    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean =
        reveal.rectangle(child, rectangle)

    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean, source: Int): Boolean =
        reveal.rectangle(child, rectangle, source == View.RECTANGLE_ON_SCREEN_REQUEST_SOURCE_INPUT_FOCUS)

    init {
        tag = "onboarding.pager"
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun bind(next: NativeOnboardingPagerModel) {
        val initial = model == null
        model = next
        if (initial) {
            settledPage = next.settledPage
            requestScrollToPage(next.currentPage, next.offsetFraction)
            handledModelTarget = null
        }
        if (next.targetPage == null) handledModelTarget = null
        if (!next.enabled) {
            reveal.cancel()
            stopAnimation()
            dragging = false
        }
        update()
    }

    fun requestScrollToPage(page: Int, fraction: Float = 0f) {
        require(fraction in -0.5f..0.5f)
        if (backPreview) return
        val lastPage = model?.pages?.lastIndex ?: childCount - 1
        if (lastPage < 0) return
        reveal.cancel()
        stopAnimation()
        dragging = false
        rejected = true
        requested = null
        handledModelTarget = model?.targetPage
        fractionalDelta = 0f
        pendingPlacement = PageRequest(page.coerceIn(0, lastPage), fraction)
        requestLayout()
    }

    fun startBackPlacement(source: Int) {
        pendingPlacement = null
        backPreview = true
        reveal.cancel()
        stopAnimation()
        dragging = false
        rejected = true
        requested = null
        position = source.toFloat()
        settledPage = source
        placePages()
    }

    fun endBackPlacement(page: Int) {
        position = page.toFloat()
        settledPage = page
        requested = model?.targetPage
        last = null
        backPreview = false
        placePages()
    }

    private fun placePages() {
        val placed = if (width == 0) childCount - 1..childCount - 1 else placedPages
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val translation = sign * (i.toLong() * width - pixels).toFloat()
            if (child.translationX != translation) child.translationX = translation
            val importance = if (hasLayout && i in placed) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (child.importantForAccessibility != importance) child.importantForAccessibility = importance
        }
    }

    private fun update() {
        val current = model ?: return
        if (backPreview) return
        val visible = isAttachedToWindow && isShown && windowVisibility == VISIBLE && width > 0 && height > 0
        if (pendingPlacement == null) placePages()
        val target = current.targetPage
        if (visible && pendingPlacement == null && current.enabled && target != null &&
            target != handledModelTarget && childCount > 0) {
            handledModelTarget = target
            val destination = target.coerceIn(0, childCount - 1)
            if (!dragging && (destination != page || currentPageOffsetFraction != 0f)) {
                animateToPage(destination)
                return
            }
        }
        publishPosition()
        if (animation == null) requested = null
    }

    private fun publishPosition(force: Boolean = false) {
        val current = model ?: return
        if (backPreview) return
        val visible = isAttachedToWindow && isShown && windowVisibility == VISIBLE && width > 0 && height > 0
        val report = Report(currentPage, currentPageOffsetFraction, moving, visible && pendingPlacement == null, targetPage)
        if (!report.moving && report.visible) settledPage = page
        if (force || report != last) {
            last = report
            current.onPosition(report.page, report.offset, report.moving, report.visible)
        }
    }

    fun consumeLogicalDelta(deltaPx: Float): Float {
        if (width <= 0 || childCount == 0 || pendingPlacement != null || backPreview ||
            model?.enabled != true || !deltaPx.isFinite()) return 0f
        val accumulated = deltaPx + fractionalDelta
        val rounded = accumulated.roundToLong()
        fractionalDelta = accumulated - rounded
        if (abs(deltaPx) < 1e-4f) return deltaPx
        val before = pixels
        val applied = rounded.coerceIn(-before, (childCount - 1L) * width - before)
        if (applied != 0L) {
            position = (before + applied).toFloat() / width
            update()
        }
        return if (applied == rounded) deltaPx else applied.toFloat()
    }

    private inner class FlingFrame(val motion: NativeOnboardingPagerMotion) : Choreographer.FrameCallback {
        var explicitTarget: Int? = null
            private set

        fun reportRemainingTarget() {
            val displacement = if (width > 0) motion.remainingDistancePx / width else 0f
            val next = (currentPage + displacement.roundToInt()).coerceIn(0, childCount - 1)
            if (explicitTarget == next) return
            explicitTarget = next
            publishPosition(force = true)
        }

        private val clock = Choreographer.getInstance()

        fun schedule() = clock.postFrameCallback(this)
        fun cancel() = clock.removeFrameCallback(this)

        override fun doFrame(frameTimeNanos: Long) {
            if (fling !== this) return
            val residual = motion.frame(frameTimeNanos, ValueAnimator.getDurationScale(), ::consumeLogicalDelta)
            if (fling !== this) return
            reportRemainingTarget()
            if (fling !== this) return
            if (residual == null) schedule() else {
                fling = null
                publishPosition()
            }
        }
    }

    private fun stopAnimation() {
        fling?.cancel()
        fling = null
        val old = animation
        animation = null
        revealAnimation = null
        old?.cancel()
    }

    private fun animateToPage(target: Int, live: (() -> Boolean)? = null) {
        if (model?.enabled != true || width <= 0 || target !in 0 until childCount) return
        if (live == null) reveal.cancel() else if (!live()) return
        stopAnimation()
        requested = target
        if (position == target.toFloat()) {
            update()
            return
        }
        val animator = ValueAnimator.ofFloat(position, target.toFloat())
        animation = animator
        if (live != null) revealAnimation = animator
        animator.duration = 240
        animator.addUpdateListener {
            if (animation !== it) return@addUpdateListener
            if (live != null && !live()) {
                stopAnimation()
                update()
                return@addUpdateListener
            }
            position = it.animatedValue as Float
            update()
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(value: Animator) {
                if (animation !== value) return
                val maySnap = live?.invoke() != false
                animation = null
                revealAnimation = null
                if (maySnap) position = target.toFloat()
                update()
            }
        })
        update()
        if (animation === animator) animator.start()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val request = pendingPlacement
        hasLayout = true
        pendingPlacement = null
        if (width == 0 && childCount > 0) {
            requested = null
            stopAnimation()
            dragging = false
            position = (childCount - 1).toFloat()
            settledPage = childCount - 1
        } else if (request != null && width > 0) {
            position = OnboardingViewport.requestedPosition(request.index, request.fraction, width, childCount - 1)
            settledPage = page
            lastForward = false
        }
        update()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        update()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        update()
    }

    fun retire() {
        val current = model ?: return
        model = null
        reveal.cancel()
        stopAnimation()
        dragging = false
        velocity?.recycle()
        velocity = null
        current.onPosition(page, position - page, false, false)
        last = null
    }

    override fun onDetachedFromWindow() {
        reveal.cancel()
        stopAnimation()
        dragging = false
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
        last = null
        model?.onPosition?.invoke(page, position - page, false, false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        update()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (backPreview) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            downY = event.y
            start = position
            rejected = false
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        velocity?.addMovement(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            rejected = true
            if (dragging) finishDrag(event, true)
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            velocity?.recycle()
            velocity = null
        }
        return handled
    }

    private fun move(event: MotionEvent): Boolean {
        if (rejected || model?.enabled != true || width <= 0) return false
        val dx = event.x - downX
        val dy = event.y - downY
        if (!dragging) {
            if (abs(dy) > slop && abs(dy) >= abs(dx)) rejected = true
            if (rejected || abs(dx) <= slop || abs(dx) <= abs(dy)) return false
            dragging = true
            requested = null
            reveal.cancel()
            stopAnimation()
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        val debit = dx.coerceIn(-slop.toFloat(), slop.toFloat())
        position = (start - sign * (dx - debit) / width).coerceIn(0f, (childCount - 1).toFloat())
        update()
        return true
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        event.actionMasked == MotionEvent.ACTION_MOVE && move(event)

    private fun finishDrag(event: MotionEvent, cancel: Boolean) {
        dragging = false
        val physicalVelocity = if (cancel) 0f else {
            velocity?.computeCurrentVelocity(1000)
            velocity?.xVelocity ?: 0f
        }
        val speed = -sign * physicalVelocity
        val dx = event.x - downX
        val dy = event.y - downY
        if (width > 0 && childCount > 0 && model?.enabled == true) {
            val delta = OnboardingViewport.snapDistance(pixels, width, position < childCount - 1, position > 0,
                speed, dx, dy, resources.displayMetrics.density, sign < 0)
            stopAnimation()
            // The sampler pins physical direction and converts release velocity exactly once.
            val frame = FlingFrame(NativeOnboardingPagerMotion(delta, physicalVelocity, sign < 0))
            fractionalDelta = 0f
            fling = frame
            publishPosition(force = true)
            if (fling !== frame) return
            frame.reportRemainingTarget()
            if (fling === frame) frame.schedule()
            return
        }
        update()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (model?.enabled != true) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> move(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) finishDrag(event, event.actionMasked == MotionEvent.ACTION_CANCEL)
        }
        return true
    }

    private fun step(delta: Int): Boolean {
        if (backPreview) return false
        if ((delta < 0 && pixels <= 0) || (delta > 0 && pixels >= (childCount - 1L) * width)) return false
        if (model?.enabled != true || width <= 0) return false
        val target = page + delta
        if (target in 0 until childCount) animateToPage(target)
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.view.View"
        info.collectionInfo = AccessibilityNodeInfo.CollectionInfo.obtain(1, childCount, false)
        info.isScrollable = model?.enabled == true && childCount > 1
        info.actionList.toList().forEach { info.removeAction(it) }
        info.addAction(if (info.isAccessibilityFocused) AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
        if (!info.isScrollable) return
        if (pixels > 0 || (hasLayout && width == 0 && childCount > 1)) {
            info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
            info.addAction(if (sign > 0) AccessibilityAction.ACTION_SCROLL_LEFT else AccessibilityAction.ACTION_SCROLL_RIGHT)
        }
        if (pixels < (childCount - 1L) * width) {
            info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(if (sign > 0) AccessibilityAction.ACTION_SCROLL_RIGHT else AccessibilityAction.ACTION_SCROLL_LEFT)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            info.addAction(AccessibilityAction.ACTION_PAGE_LEFT)
            info.addAction(AccessibilityAction.ACTION_PAGE_RIGHT)
        }
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean = when (action) {
        android.R.id.accessibilityActionScrollLeft -> step(-sign)
        android.R.id.accessibilityActionScrollRight -> step(sign)
        android.R.id.accessibilityActionPageLeft, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> step(-1)
        android.R.id.accessibilityActionPageRight, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step(1)
        else -> super.performAccessibilityAction(action, args)
    }

    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (width <= 0) return
        for (index in placedPages) {
            getChildAt(index)?.addFocusables(views, direction, focusableMode)
        }
    }

    private fun focusCandidate(body: android.view.ViewGroup, direction: Int): View? {
        val focused = body.findFocus()
        if (direction == FOCUS_FORWARD || direction == FOCUS_BACKWARD || focused == null) {
            val controls = body.getFocusables(FOCUS_FORWARD).filter { it.isClickable && it.isEnabled }
            val reverse = direction == FOCUS_BACKWARD || direction == FOCUS_UP ||
                (direction == FOCUS_LEFT && sign > 0) || (direction == FOCUS_RIGHT && sign < 0)
            if (focused == null || focused !in controls) return if (reverse) controls.lastOrNull() else controls.firstOrNull()
            return controls.getOrNull(controls.indexOf(focused) + if (reverse) -1 else 1)
        }
        return android.view.FocusFinder.getInstance().findNextFocus(body, focused, direction)
            ?.takeIf { it !== focused && it.isClickable && it.isEnabled }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (backPreview) return true
        if (super.dispatchKeyEvent(event)) return true
        if (event.action != KeyEvent.ACTION_DOWN || width <= 0) return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_TAB -> if (event.isShiftPressed) FOCUS_BACKWARD else FOCUS_FORWARD
            KeyEvent.KEYCODE_NAVIGATE_NEXT -> FOCUS_FORWARD
            KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> FOCUS_BACKWARD
            KeyEvent.KEYCODE_DPAD_LEFT -> FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> FOCUS_RIGHT
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> FOCUS_DOWN
            else -> return false
        }
        val body = getChildAt(page) as? android.view.ViewGroup ?: return false
        val next = focusCandidate(body, direction)
        if (next != null && next !== body.findFocus() && next.requestFocus(direction)) return true
        val forward = when (direction) {
            FOCUS_RIGHT -> sign > 0
            FOCUS_LEFT -> sign < 0
            else -> direction == FOCUS_FORWARD || direction == FOCUS_DOWN
        }
        val placed = placedPages
        for (index in (if (forward) placed else placed.reversed())) {
            if (index == page || index !in 0 until childCount) continue
            val neighbor = getChildAt(index) as android.view.ViewGroup
            val candidate = focusCandidate(neighbor, direction)
            if (candidate != null && candidate.requestFocus(direction)) return true
        }
        if (direction == FOCUS_UP || direction == FOCUS_DOWN) return false
        var candidates = OnboardingViewport.beyondBoundsIndices(placed.first, placed.last, forward, model?.enabled == true, childCount)
        repeat(2) {
            val index = candidates.toInt()
            if (index < 0) return false
            candidates = candidates shr 32
            val other = getChildAt(index) as android.view.ViewGroup
            val candidate = focusCandidate(other, direction) ?: return@repeat
            if (candidate.requestFocus(direction)) return true
        }
        return false
    }
}
