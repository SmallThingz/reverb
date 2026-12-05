package app.smallthingz.reverb

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** The inline player and its controls occupy different native planes in the same content coordinates. */
internal class NativeLibraryDetailBackVisuals(private val mount: (NativeLibraryDetailBackTarget) -> Mount?) {
    internal class Mount(val fields: FrameLayout, val controls: ViewGroup, val groups: ViewGroup,
                         val catalog: NativeLibraryWindow, val slot: Int)

    private class Part(val view: View, val id: String?, val top: Int, val width: Int, val height: Int,
                       val body: Boolean, val decoration: Boolean) {
        val alpha = view.alpha
        val x = view.translationX
        val y = view.translationY
        val scale = view.scaleY
        val clip = view.clipBounds
        val visible = Rect()

        fun clipHeight(h: Float) {
            visible.set(0, 0, width, h.roundToInt().coerceIn(0, height))
            if (clip != null && !visible.intersect(clip)) visible.setEmpty()
            view.clipBounds = visible
        }

        fun reset() {
            view.alpha = alpha
            view.translationX = x
            view.translationY = y
            view.scaleY = scale
            view.clipBounds = clip
        }
    }

    private var owner: NativeLibraryDetailBackTarget? = null
    private var parts = emptyList<Part>()
    private var progress = 0f
    private var edge = 0
    private var top = 0
    private var bottom = 0
    private var width = 0

    fun frame(target: NativeLibraryDetailBackTarget, active: Boolean, value: Float, edge: Int) {
        if (!active) {
            if (owner === target) clear()
            return
        }
        val mounted = mount(target)
        if (mounted == null) {
            if (owner === target) clear()
            return
        }
        if (owner !== target) {
            clear()
            owner = target
        }
        progress = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        this.edge = edge
        if (parts.isEmpty()) capture(target, mounted)
        apply(target)
    }

    fun beforeLayout() {
        parts.forEach { it.reset() }
        parts = emptyList()
    }

    fun afterLayout() {
        owner?.let { frame(it, true, progress, edge) }
    }

    fun clear() {
        beforeLayout()
        owner = null
    }

    private fun capture(target: NativeLibraryDetailBackTarget, mounted: Mount) {
        val collected = mutableListOf<Part>()
        fun collect(plane: ViewGroup, decoration: Boolean = false) {
            for (i in 0 until plane.childCount) {
                val child = plane.getChildAt(i)
                val rect = child.layoutParams as? FrameLayout.LayoutParams ?: continue
                if (rect.width <= 0 || rect.height <= 0) continue
                val id = child.tag as? String
                val body = id != null && id != target.rowKey + ".name" && mounted.catalog.itemRows[id] == mounted.slot
                collected.add(Part(child, id, rect.topMargin, rect.width, rect.height, body, decoration))
            }
        }
        collect(mounted.controls)
        collect(mounted.fields)
        collect(mounted.groups, decoration = true)
        val body = collected.filter { it.body }
        if (body.none { it.view === target.view }) return
        top = body.minOf { it.top }
        bottom = body.maxOf { it.top + it.height }
        width = body.maxOf { it.width }
        parts = collected.filter { it.body || it.top >= bottom || (it.decoration && it.top + it.height > top) }
    }

    private fun apply(target: NativeLibraryDetailBackTarget) {
        val p = progress
        val trimmed = target.detail.trimming
        val dx = horizontalPanelSign(edge, rtl = false) * width * .08f * p
        val removed = ((bottom - top) * p).roundToInt()
        val scale = 1f - .04f * p
        for (part in parts) {
            val v = part.view
            if (trimmed) {
                if (!part.body) continue
                val role = part.id?.substringAfterLast('.')
                val toolbar = role == "save" || role == "cancel" || role == "apply"
                v.translationX = part.x + dx * if (toolbar) 2f else 1f
                if (toolbar || role == "start" || role == "end" || role == "trim-heading" ||
                    part.id?.endsWith(".trim-heading.interval") == true) v.alpha = part.alpha * (1f - p)
            } else if (part.body) {
                // Express one top-origin group transform on children of the two separate planes.
                val localTop = part.top - top
                v.alpha = part.alpha * (1f - p)
                v.scaleY = part.scale * scale
                v.translationY = part.y - (1f - scale) * (localTop + part.scale * v.pivotY)
                part.clipHeight((bottom - removed - top) / scale - localTop)
            } else if (part.top >= bottom) {
                v.translationY = part.y - removed
            } else if (part.decoration) {
                part.clipHeight((part.height - removed).toFloat())
            }
        }
    }
}
