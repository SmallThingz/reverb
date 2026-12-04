package app.smallthingz.reverb

import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** The stationary Library header and the scrolling catalog have separate native mounts.
 * Each toolbar Button keeps its native action token, artwork, keyboard listener and semantics. */
internal class NativeLibraryPinnedToolbar(
    private val open: (FrameLayout, FrameLayout, FrameLayout) -> Long,
    private val present: (Long, List<NativeItem>, Int, Int) -> Unit,
    private val close: (Long) -> Unit,
) {
    companion object {
        fun hasHeader(items: List<NativeItem>) = items.size >= 3 && items[0].id == "nav:back" &&
            items[1].id == "nav:about" && items[2].id == "nav:settings"
    }

    private var handle = 0L
    var layer: FrameLayout? = null
        private set
    private var scroll: NativeCatalogScrollView? = null
    private var blocked = false
    private val clip = Rect()
    private val bodyLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scrollChanged() }

    fun scrollChanged() {
        val viewport = scroll ?: return
        val body = viewport.getChildAt(0) ?: return
        val top = (viewport.scrollY + viewport.pinnedHeaderHeight - body.top).coerceIn(0, body.height)
        clip.set(0, top, body.width, body.height)
        body.clipBounds = clip
    }

    fun bind(host: FrameLayout, viewport: NativeCatalogScrollView, items: List<NativeItem>, width: Int) {
        if (scroll !== viewport) clear()
        val bandHeight = (58f * viewport.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        val bar = layer ?: object : FrameLayout(viewport.context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN && viewport.isThumbDragging) return false
                return if (blocked && event.actionMasked != MotionEvent.ACTION_CANCEL) true else super.dispatchTouchEvent(event)
            }

            // A contact between header actions cannot begin a body pull or press a field below.
            override fun onTouchEvent(event: MotionEvent) = true
        }.also { face ->
            val controls = FrameLayout(face.context)
            val fields = FrameLayout(face.context)
            face.addView(controls)
            face.addView(fields)
            handle = open(controls, face, fields)
            layer = face
            scroll = viewport
            viewport.getChildAt(0).addOnLayoutChangeListener(bodyLayout)
            host.addView(face, host.indexOfChild(viewport) + 1, FrameLayout.LayoutParams(-1, bandHeight))
        }
        if (bar.layoutParams.height != bandHeight) bar.layoutParams = bar.layoutParams.apply { height = bandHeight }
        viewport.pinnedHeaderHeight = bandHeight
        scrollChanged()
        present(handle, items.subList(0, 3), width, bandHeight)
        applyAccess(bar)
    }

    fun suppress(value: Boolean) {
        if (blocked == value) return
        blocked = value
        val bar = layer ?: return
        if (value) {
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { bar.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            bar.cancelPendingInputEvents()
        }
        applyAccess(bar)
    }

    private fun applyAccess(bar: FrameLayout) {
        bar.importantForAccessibility = if (blocked) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        bar.descendantFocusability = if (blocked) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    fun clear() {
        scroll?.getChildAt(0)?.let {
            it.removeOnLayoutChangeListener(bodyLayout)
            it.clipBounds = null
        }
        scroll?.pinnedHeaderHeight = 0
        scroll = null
        val bar = layer ?: return
        layer = null
        try { close(handle) } finally {
            handle = 0
            (bar.parent as? ViewGroup)?.removeView(bar)
        }
    }
}
