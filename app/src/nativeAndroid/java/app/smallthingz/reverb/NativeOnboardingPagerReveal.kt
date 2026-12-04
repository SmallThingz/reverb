/*
 * Fill/Start specialization of AndroidX foundation 1.11.2 PagerBringIntoViewSpec.
 * Copyright 2022-2025 The Android Open Source Project. Apache License 2.0.
 */
package app.smallthingz.reverb

import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal fun onboardingRevealDistance(
    proposed: Float, offset: Float, size: Float, container: Float,
    pageWidth: Int, firstOffset: Int, rtl: Boolean, lastForward: Boolean,
): Float {
    if (pageWidth == 0) return 0f
    val start = if (rtl) firstOffset - pageWidth else -firstOffset
    val outside = if (offset > 0f) offset + size > container else offset + size <= 1f
    if (proposed != 0f && outside) {
        val pages = (proposed.toDouble() - start) / pageWidth
        val steps = if (proposed > 0f) ceil(pages).coerceAtLeast(0.0) else floor(pages).coerceAtMost(0.0)
        return (start + steps * pageWidth).toFloat()
    }
    if (firstOffset == 0) return 0f
    return (start + if (lastForward != rtl) pageWidth else 0).toFloat().coerceIn(-container, container)
}

internal class NativeOnboardingPagerReveal(
    private val viewport: ViewGroup,
    private val logicalPixels: () -> Long,
    private val lastForward: () -> Boolean,
    private val enabled: () -> Boolean,
    private val animate: (page: Int, live: () -> Boolean) -> Unit,
    private val stopRevealAnimation: () -> Unit,
) {
    private var generation = 0L
    private var pending: Runnable? = null
    private var focusOwner: View? = null

    fun cancel() {
        generation++
        pending?.let(viewport::removeCallbacks)
        pending = null
        focusOwner = null
        stopRevealAnimation()
    }

    fun focusChanged(focused: View?) {
        if (focused === focusOwner) return
        if (focusOwner != null) cancel()
        if (focused != null && focused !== viewport && enabled()) {
            request(focused, rectangle = null, focus = focused)
        }
    }

    fun rectangle(child: View, rect: Rect, focusOrigin: Boolean = false): Boolean {
        if (!enabled() || child.parent !== viewport) return false
        if (focusOrigin) {
            val focused = child.findFocus() ?: return false
            // Android can report an undefined visible rect for a fully offscreen focus.
            // requestChildFocus supplies the actual leaf; keep that request tied to its owner.
            focusChanged(focused)
            return true
        }
        if (rect.isEmpty) return false
        return request(child, Rect(rect), focus = null)
    }

    private fun request(child: View, rectangle: Rect?, focus: View?): Boolean {
        var token = generation
        val bounds = RectF()

        fun target(): Int? {
            if (generation != token || !enabled() || !child.isShown || !child.isAttachedToWindow ||
                (focus != null && viewport.findFocus() !== focus)) return null
            if (rectangle == null) bounds.set(0f, 0f, child.width.toFloat(), child.height.toFloat())
            else bounds.set(rectangle)
            if (bounds.isEmpty) return null
            val width = viewport.width
            if (width <= 0 || viewport.childCount == 0) return null
            val pixels = logicalPixels()
            val rtl = viewport.layoutDirection == View.LAYOUT_DIRECTION_RTL
            var view = child
            while (view !== viewport) {
                val parent = view.parent as? ViewGroup ?: return null
                if (parent === viewport) {
                    // The source measures page origins in integral physical pixels. During an
                    // Android animation the retained page may be a fraction of a pixel from
                    // that origin even after the reported scroll position has rounded to it.
                    val logicalOrigin = viewport.indexOfChild(view).toLong() * width - pixels
                    bounds.offset((if (rtl) -logicalOrigin else logicalOrigin).toFloat(), view.translationY)
                } else if (!view.matrix.isIdentity) view.matrix.mapRect(bounds)
                bounds.offset((view.left - parent.scrollX).toFloat(), (view.top - parent.scrollY).toFloat())
                view = parent
            }
            val leading = bounds.left
            val trailing = bounds.right - width
            val proposed = when {
                leading >= 0f && trailing <= 0f -> 0f
                leading < 0f && trailing > 0f -> 0f
                abs(leading) < abs(trailing) -> leading
                else -> trailing
            }
            val distance = onboardingRevealDistance(proposed, leading, bounds.width(), width.toFloat(),
                width, (pixels % width).toInt(), rtl, lastForward())
            return ((pixels.toDouble() + if (rtl) -distance else distance) / width)
                .roundToInt().coerceIn(0, viewport.childCount - 1)
        }

        fun schedule() {
            val frame = Runnable {
                if (generation != token) return@Runnable
                pending = null
                val destination = target() ?: return@Runnable
                if (destination.toLong() * viewport.width == logicalPixels()) return@Runnable
                animate(destination) {
                    val current = target()
                    if (current != null && current != destination && pending == null) schedule()
                    current == destination
                }
            }
            pending = frame
            viewport.postOnAnimation(frame)
        }

        val destination = target() ?: return false
        val fulfilled = destination.toLong() * viewport.width == logicalPixels()
        // A satisfied focus request must leave an independent caller rectangle in flight.
        if (fulfilled && focus != null) return false
        cancel()
        if (fulfilled) return false
        token = generation
        focusOwner = focus
        schedule()
        return true
    }
}
