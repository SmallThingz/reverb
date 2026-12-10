package app.smallthingz.reverb

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import kotlin.math.abs

/** A sibling of the viewport. The expanded card keeps its own controls through the cutout. */
internal class NativeLibraryInfoPanel(private val dispatch: (String, String) -> Unit) {
    private var backdrop: Backdrop? = null
    private var anchor: View? = null

    fun bind(viewport: NativeCatalogScrollView, host: FrameLayout, model: NativeLibraryInfoPresentation,
             key: String, items: List<NativeItem>, geometry: IntArray, locationView: View?, above: View = viewport) {
        val old = backdrop
        if (old != null && (old.model !== model || old.viewport !== viewport || old.parent !== host)) clear()
        val view = backdrop ?: Backdrop(viewport, model, key) { dispatch("$key.cancel", "") }.also {
            backdrop = it
            host.addView(it, host.indexOfChild(above).let { index -> if (index < 0) host.childCount else index + 1 },
                FrameLayout.LayoutParams(-1, -1))
            it.open()
        }
        view.card.setEmpty()
        var at = 1
        val prefix = "$key."
        while (at < geometry.size && geometry[at] >= 0) {
            if (items[geometry[at]].id.startsWith(prefix)) {
                view.card.union(geometry[at + 1].toFloat(), geometry[at + 2].toFloat(),
                    geometry[at + 3].toFloat(), geometry[at + 4].toFloat())
            }
            at += 5
        }
        view.invalidate()
        if (anchor !== locationView) anchor?.let(model::unmount)
        anchor = locationView
        locationView?.let(model::mount)
    }

    fun clear() {
        val old = backdrop ?: return
        backdrop = null
        anchor?.let(old.model::unmount)
        anchor = null
        old.retire()
        (old.parent as? FrameLayout)?.removeView(old)
    }

    private class Backdrop(val viewport: NativeCatalogScrollView, val model: NativeLibraryInfoPresentation,
                           key: String, dismiss: () -> Unit) : View(viewport.context), ViewTreeObserver.OnScrollChangedListener {
        val card = RectF()
        private val rect = RectF()
        private val hole = Path()
        private val forward = Matrix()
        private val other = Matrix()
        private val point = FloatArray(2)
        private val previousMode = viewport.overScrollMode
        private var observer: ViewTreeObserver? = null
        private var live = false
        private var stream = false
        private var tap = false
        private var downX = 0f
        private var downY = 0f
        private val slop = ViewConfiguration.get(context).scaledTouchSlop

        init {
            tag = "$key.info-backdrop"
            contentDescription = context.getString(R.string.close)
            isFocusable = true
            setOnClickListener { if (live) dismiss() }
        }

        fun open() {
            live = true
            stopMotion()
            viewport.overScrollMode = OVER_SCROLL_NEVER
            if (Build.VERSION.SDK_INT < 31) viewport.overScrollMode = previousMode
            observer = viewport.viewTreeObserver.also { it.addOnScrollChangedListener(this) }
        }

        private fun stopMotion() {
            viewport.cancelCatalogMotion()
            // ScrollView consumes DOWN to abort an existing OverScroller. Deliver directly to
            // the scroll owner so neither the catalog row nor the panel recognizer gets a click.
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, viewport.width * .5f, viewport.height * .5f, 0)
            try {
                // Adding a sibling does not cancel a DOWN already held by a row or edge recognizer.
                viewport.dispatchTouchEvent(event)
                // An edge fling can leave ScrollView briefly outside its scroll range. Clamp
                // that displacement so the synthetic CANCEL cannot start a new spring-back.
                viewport.scrollTo(viewport.scrollX, viewport.scrollY)
                event.action = MotionEvent.ACTION_DOWN
                viewport.onTouchEvent(event)
                event.action = MotionEvent.ACTION_CANCEL
                viewport.onTouchEvent(event)
            } finally { event.recycle() }
        }

        fun retire() {
            live = false
            stopMotion()
            stream = false
            tap = false
            viewport.overScrollMode = previousMode
            observer?.takeIf { it.isAlive }?.removeOnScrollChangedListener(this)
            observer = null
            setOnClickListener(null)
            isClickable = false
        }

        override fun onScrollChanged() = invalidate()

        // Map through the common root, including ancestor scroll before each child's transform.
        // This also works on API 28, before transformMatrixToGlobal was public.
        private fun toRoot(view: View, matrix: Matrix) {
            val parent = view.parent as? View
            if (parent == null) matrix.reset() else {
                toRoot(parent, matrix)
                matrix.preTranslate((view.left - parent.scrollX).toFloat(), (view.top - parent.scrollY).toFloat())
            }
            if (!view.matrix.isIdentity) matrix.preConcat(view.matrix)
        }

        private fun map(from: View, to: View): Boolean {
            toRoot(to, other)
            if (!other.invert(forward)) return false
            toRoot(from, other)
            forward.preConcat(other)
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val save = canvas.save()
            try {
                if (!card.isEmpty && map(viewport, this)) {
                    rect.set(card)
                    rect.offset(-viewport.scrollX.toFloat(), -viewport.scrollY.toFloat())
                    if (rect.intersect(0f, viewport.pinnedHeaderHeight.toFloat(), viewport.width.toFloat(), viewport.height.toFloat())) {
                        hole.rewind()
                        hole.addRect(rect, Path.Direction.CW)
                        hole.transform(forward)
                        canvas.clipOutPath(hole)
                    }
                }
                canvas.drawColor(0x52000000)
            } finally { canvas.restoreToCount(save) }
        }

        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            if (!live || event.actionMasked != MotionEvent.ACTION_SCROLL) return false
            val axis = when {
                event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) -> MotionEvent.AXIS_VSCROLL
                event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) -> MotionEvent.AXIS_SCROLL
                else -> return false
            }
            if (event.getAxisValue(axis) == 0f) return false
            if (map(this, viewport)) {
                val copy = MotionEvent.obtain(event)
                try {
                    copy.transform(forward)
                    viewport.dispatchGenericMotionEvent(copy)
                } finally { copy.recycle() }
            }
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!live) return false
            val mapped = map(this, viewport)
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                // Android can offer a second pointer to this sibling as a fresh DOWN.
                // Keep it on the viewport's existing thumb stream.
                if (viewport.isThumbDragging) return false
                point[0] = event.x
                point[1] = event.y
                if (mapped) {
                    forward.mapPoints(point)
                    val x = point[0]
                    val y = point[1]
                    if (x >= 0f && x < viewport.width && y >= viewport.pinnedHeaderHeight && y < viewport.height &&
                        (card.contains(x + viewport.scrollX, y + viewport.scrollY) || viewport.canStartThumbDrag(x, y))) {
                        return false
                    }
                }
                stream = true
                tap = mapped
                downX = event.x
                downY = event.y
            }
            if (!stream) return false
            if (!mapped || event.pointerCount > 1 || abs(event.x - downX) > slop || abs(event.y - downY) > slop)
                tap = false
            if (mapped) {
                val copy = MotionEvent.obtain(event)
                try {
                    copy.transform(forward)
                    viewport.onTouchEvent(copy)
                } finally { copy.recycle() }
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                stream = false
                if (action == MotionEvent.ACTION_UP && tap && event.flags and MotionEvent.FLAG_CANCELED == 0)
                    performClick()
            }
            return true
        }
    }
}
