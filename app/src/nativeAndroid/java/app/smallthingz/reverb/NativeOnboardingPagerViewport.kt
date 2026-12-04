package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.os.Bundle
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
    private var position = 0f
    private var animation: ValueAnimator? = null
    private var requested: Int? = null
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
    private val page get() = if (width > 0) nativePagerCurrentPage(pixels, width) else position.roundToInt()
    val admitsActions get() = !backPreview && model?.enabled == true && !dragging && animation == null &&
        isShown && isAttachedToWindow && windowVisibility == VISIBLE && width > 0 && height > 0
    val currentPage get() = page
    val currentPageOffsetFraction get() = if (width > 0) (pixels - page * width.toLong()).toFloat() / width else position - page
    var settledPage = 0
        private set
    private data class Report(val page: Int, val offset: Float, val moving: Boolean, val visible: Boolean)
    private var last: Report? = null

    init {
        tag = "onboarding.pager"
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun bind(next: NativeOnboardingPagerModel) {
        if (model == null) settledPage = next.settledPage
        if (model == null) position = (next.currentPage + next.offsetFraction).coerceIn(0f, next.pages.lastIndex.toFloat())
        model = next
        if (!next.enabled) {
            stopAnimation()
            dragging = false
        }
        update()
    }

    fun startBackPlacement(source: Int) {
        backPreview = true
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
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.translationX = sign * (i - position) * width
            child.importantForAccessibility = if (width > 0 && i in nativeOnboardingPlacedPages(width, pixels)) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }

    private fun update() {
        val current = model ?: return
        if (backPreview) return
        val visible = isAttachedToWindow && isShown && windowVisibility == VISIBLE && width > 0 && height > 0
        placePages()
        val target = current.targetPage
        if (visible && current.enabled && target != null && target != requested) {
            animateToPage(target)
            return
        }
        val report = Report(page, currentPageOffsetFraction, dragging || animation != null, visible)
        if (!report.moving && visible) settledPage = page
        if (report != last) {
            last = report
            current.onPosition(report.page, report.offset, report.moving, report.visible)
        }
        if (target == null) requested = null
    }

    private fun stopAnimation() {
        val old = animation
        animation = null
        old?.cancel()
    }

    private fun animateToPage(target: Int) {
        if (model?.enabled != true || width <= 0 || target !in 0 until childCount) return
        stopAnimation()
        requested = target
        if (position == target.toFloat()) {
            update()
            return
        }
        val animator = ValueAnimator.ofFloat(position, target.toFloat())
        animation = animator
        animator.duration = 240
        animator.addUpdateListener {
            position = it.animatedValue as Float
            update()
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(value: Animator) {
                if (animation !== value) return
                animation = null
                position = target.toFloat()
                update()
            }
        })
        update()
        animator.start()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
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
        stopAnimation()
        dragging = false
        velocity?.recycle()
        velocity = null
        current.onPosition(page, position - page, false, false)
        last = null
    }

    override fun onDetachedFromWindow() {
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
        velocity?.computeCurrentVelocity(1000)
        val speed = -sign * (velocity?.xVelocity ?: 0f)
        val dx = event.x - downX
        val dy = event.y - downY
        val bounds = nativePagerSnapBounds(pixels, width, position < childCount - 1, position > 0,
            nativePagerScrollingForward(speed, dx, dy))
        val delta = nativePagerFinalSnapDistance(bounds, speed, dx, dy, width, resources.displayMetrics.density, sign < 0)
        val target = if (cancel || width <= 0) page else ((pixels + delta) / width).roundToInt()
        animateToPage(target.coerceIn(0, childCount - 1))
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
        if (pixels > 0) {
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
        for (index in nativeOnboardingPlacedPages(width, pixels)) {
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
        val placed = nativeOnboardingPlacedPages(width, pixels)
        for (index in (if (forward) placed.toList() else placed.reversed().toList())) {
            if (index == page || index !in 0 until childCount) continue
            val neighbor = getChildAt(index) as android.view.ViewGroup
            val candidate = focusCandidate(neighbor, direction)
            if (candidate != null && candidate.requestFocus(direction)) return true
        }
        if (direction == FOCUS_UP || direction == FOCUS_DOWN) return false
        val candidates = nativePagerBeyondBoundsIndices(placed.first, placed.last, forward, model?.enabled == true, childCount)
        for (index in candidates) {
            val other = getChildAt(index) as android.view.ViewGroup
            val candidate = focusCandidate(other, direction) ?: continue
            if (candidate.requestFocus(direction)) {
                animateToPage(index)
                return true
            }
        }
        return false
    }
}
