package app.smallthingz.reverb

import android.graphics.Matrix
import android.graphics.Rect
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View

/** Android assigns one stream on DOWN. A later contact cannot inherit an interrupted seek. */
internal class NativeLibraryWaveformInput(
    private val view: NativeLibraryRangeView,
    private val cancelGesture: () -> Unit,
) {
    private data class Binding(
        val begin: (Float, Int) -> Boolean,
        val move: (Float) -> Unit,
        val finish: (Float, Boolean) -> Unit,
    )
    private var binding: Binding? = null
    private var held: Binding? = null
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var last = 0f
    private var trimming = false
    private var halo: Halo? = null

    fun bind(trim: Boolean, begin: (Float, Int) -> Boolean, move: (Float) -> Unit, finish: (Float, Boolean) -> Unit) {
        if (trimming != trim) cancel()
        trimming = trim
        binding = Binding(begin, move, finish)
        syncHalo()
    }

    fun touch(e: MotionEvent): Boolean {
        fun position(index: Int) = (e.getX(index) / view.width).coerceIn(0f, 1f)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            cancel()
            val actions = binding ?: return false
            if (e.pointerCount != 1) return false
            last = position(0)
            held = actions
            pointer = e.getPointerId(0)
            if (!actions.begin(last, view.width) || held !== actions) {
                if (held === actions) release()
                return false
            }
            view.parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        val actions = held ?: return false
        val index = e.findPointerIndex(pointer)
        if (index < 0) {
            cancel()
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                last = position(index)
                actions.move(last)
            }
            MotionEvent.ACTION_POINTER_UP -> if (index == e.actionIndex) cancel()
            MotionEvent.ACTION_UP -> {
                val normal = e.flags and MotionEvent.FLAG_CANCELED == 0
                release()
                actions.finish(if (normal) position(index) else last, normal)
                if (normal) view.performClick()
            }
            MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_CANCEL -> cancel()
        }
        return true
    }

    private fun release() {
        held = null
        pointer = MotionEvent.INVALID_POINTER_ID
        view.parent?.requestDisallowInterceptTouchEvent(false)
    }

    fun cancel() {
        if (held == null) return
        release()
        cancelGesture()
    }

    fun syncHalo() {
        val host = (view.parent as? View)?.takeIf { trimming && view.isAttachedToWindow }
        if (host === halo?.host) return
        detachHalo()
        if (host != null) halo = Halo(host, host.touchDelegate).also { host.touchDelegate = it }
    }

    fun detachHalo() {
        halo?.let { if (it.host.touchDelegate === it) it.host.touchDelegate = it.previous }
        halo = null
    }

    // The parent's delegate runs after its directly hit children. Preserve the actual edge
    // coordinate on delivery (the framework's rectangular delegate recentres every DOWN).
    private inner class Halo(val host: View, val previous: TouchDelegate?) : TouchDelegate(Rect(), view) {
        private val inverse = Matrix()
        private var tracking = false
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                tracking = deliver(event, hitTest = true)
                return tracking || previous?.onTouchEvent(event) == true
            }
            if (!tracking) return previous?.onTouchEvent(event) == true
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) tracking = false
            deliver(event, hitTest = false)
            return true
        }

        private fun deliver(event: MotionEvent, hitTest: Boolean): Boolean {
            val local = MotionEvent.obtain(event)
            try {
                local.offsetLocation((host.scrollX - view.left).toFloat(), (host.scrollY - view.top).toFloat())
                if (!view.matrix.isIdentity) {
                    if (!view.matrix.invert(inverse)) return false
                    local.transform(inverse)
                }
                if (hitTest) {
                    val tool = local.getToolType(0)
                    if (tool != MotionEvent.TOOL_TYPE_FINGER && tool != MotionEvent.TOOL_TYPE_UNKNOWN) return false
                    val margin = 24f * view.resources.displayMetrics.density
                    val inset = view.trimCardInsetPx?.coerceAtLeast(0)?.toFloat()
                    if (inset != null && (local.x < -inset || local.x >= view.width + inset)) return false
                    if (view.width <= 0 || local.y < 0 || local.y >= view.height || local.x < -margin ||
                        local.x > view.width + margin || (local.x >= 0 && local.x < view.width)) return false
                }
                return view.dispatchTouchEvent(local)
            } finally { local.recycle() }
        }
    }
}
