package app.smallthingz.reverb

import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ScrollView

/** Keep the declared title and actions in the viewport. Native-ui retains ownership of their
 * styles, listeners, semantics and parentage. Only the Android window's own planes gain children. */
internal class NativeSettingsPinnedToolbar {
    private var frame: ViewGroup? = null
    private var scroll: ScrollView? = null
    private var plate: View? = null
    private var touch: View? = null
    private var title: View? = null
    private var navigation: View? = null
    private var done: View? = null
    private var pressed: View? = null
    private var navigationId: String? = null
    private var lastY = -1
    private var lastHeight = -1
    private val previousClips = java.util.WeakHashMap<View, Rect?>()
    private val pointerRect = Rect()
    private val origin = IntArray(2)
    private val target = IntArray(2)
    private val update = ViewTreeObserver.OnPreDrawListener { updateGeometry(); true }

    fun bind(controls: ViewGroup, viewport: ScrollView, items: List<NativeItem>, dark: Boolean) {
        if (items.firstOrNull()?.id !in setOf("nav:back", "undo") ||
            items.getOrNull(1)?.id != "save" || controls.childCount < 3) {
            clear()
            return
        }
        val layers = viewport.getChildAt(0) as? FrameLayout ?: return
        val outer = viewport.parent as? FrameLayout ?: return
        if (controls !== frame || viewport !== scroll || title !== controls.getChildAt(0) ||
            navigation !== controls.getChildAt(1) || done !== controls.getChildAt(2)) {
            clear()
            frame = controls
            scroll = viewport
            title = controls.getChildAt(0)
            navigation = controls.getChildAt(1)
            done = controls.getChildAt(2)
            plate = View(controls.context).also {
                it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layers.addView(it, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
            }
            // Editors live above all native nodes in a second window plane. Forward toolbar
            // touches to the real buttons, including ripple/cancellation, even over an editor.
            touch = object : View(controls.context) {
                override fun onTouchEvent(event: MotionEvent): Boolean = forwardTouch(this, event)
            }.also {
                it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                outer.addView(it, outer.indexOfChild(viewport) + 1,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
            }
            viewport.viewTreeObserver.addOnPreDrawListener(update)
        }
        if (navigationId != items[0].id || pressed?.isEnabled == false) cancelPress()
        navigationId = items[0].id
        plate?.setBackgroundColor(viewport.context.getColor(
            if (dark) R.color.reverb_window_dark else R.color.reverb_window_light))
        lastY = -1 // New rows may have been mounted at the same scroll offset.
    }

    private fun updateGeometry() {
        val viewport = scroll ?: return
        val controls = frame ?: return
        val barBottom = maxOf(title?.bottom ?: 0, navigation?.bottom ?: 0, done?.bottom ?: 0)
        if (barBottom <= 0) return
        val y = viewport.scrollY
        if (y == lastY && barBottom == lastHeight && !controls.isLayoutRequested) return
        lastY = y
        lastHeight = barBottom
        title?.translationY = y.toFloat()
        navigation?.translationY = y.toFloat()
        done?.translationY = y.toFloat()
        plate?.translationY = y.toFloat()
        for (view in listOfNotNull(plate, touch)) {
            if (view.layoutParams.height != barBottom) {
                view.layoutParams = view.layoutParams.apply { height = barBottom }
            }
        }
        val lowerEdge = y + barBottom
        val scene = controls.parent as? ViewGroup ?: return
        scene.getChildAt(0)?.let { clipBelowToolbar(it, lowerEdge) }
        for (i in 3 until controls.childCount) clipBelowToolbar(controls.getChildAt(i), lowerEdge)
        val layers = viewport.getChildAt(0) as? FrameLayout ?: return
        for (i in 0 until layers.childCount) {
            val layer = layers.getChildAt(i)
            if (layer !== plate && layer !== scene.parent) clipBelowToolbar(layer, lowerEdge)
        }
    }

    private fun clipBelowToolbar(view: View, edge: Int) {
        if (view.width == 0 || view.height == 0) return
        if (view.top >= edge) {
            if (previousClips.containsKey(view)) view.clipBounds = previousClips.remove(view)
            return
        }
        if (!previousClips.containsKey(view)) previousClips[view] = view.clipBounds
        val bounds = previousClips[view]?.let(::Rect) ?: Rect(0, 0, view.width, view.height)
        bounds.top = maxOf(bounds.top, edge - view.top).coerceAtMost(bounds.bottom)
        view.clipBounds = bounds
    }

    private fun forwardTouch(source: View, event: MotionEvent): Boolean {
        source.getLocationOnScreen(origin)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x + origin[0]
            val y = event.y + origin[1]
            pressed = listOfNotNull(navigation, done).firstOrNull { view ->
                view.getLocationOnScreen(target)
                pointerRect.set(target[0], target[1], target[0] + view.width, target[1] + view.height)
                view.isEnabled && pointerRect.contains(x.toInt(), y.toInt())
            }
        }
        pressed?.let { view ->
            view.getLocationOnScreen(target)
            val copy = MotionEvent.obtain(event)
            try {
                copy.offsetLocation((origin[0] - target[0]).toFloat(), (origin[1] - target[1]).toFloat())
                view.dispatchTouchEvent(copy)
            } finally { copy.recycle() }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) pressed = null
        return true
    }

    private fun cancelPress() {
        val view = pressed ?: return
        pressed = null
        val now = android.os.SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { view.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
    }

    fun clear() {
        cancelPress()
        navigationId = null
        scroll?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(update)
        for (view in listOfNotNull(title, navigation, done)) view.translationY = 0f
        for ((view, clip) in previousClips) view.clipBounds = clip
        previousClips.clear()
        for (view in listOfNotNull(plate, touch)) (view.parent as? ViewGroup)?.removeView(view)
        title = null
        navigation = null
        done = null
        pressed = null
        plate = null
        touch = null
        frame = null
        scroll = null
        lastY = -1
        lastHeight = -1
    }
}
