package app.smallthingz.reverb

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** The ordinary toolbar is mounted only while Back exposes it. Its paint goes between the
 * backend's decoration and control planes, preserving the original four selection children. */
internal class NativeLibrarySelectionToolbar(
    private val open: (FrameLayout, FrameLayout, FrameLayout) -> Long,
    private val present: (Long, List<NativeItem>, Int, Int) -> Unit,
    private val close: (Long) -> Unit,
) {
    private class Underlay(context: Context) : FrameLayout(context) {
        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        }
        override fun dispatchTouchEvent(ev: MotionEvent) = false
        // This remains an ordinary attached/measured child. The decoration-plane overlay
        // controls its drawing order without inserting foreign children into native-ui.
        override fun draw(canvas: Canvas) = Unit
        fun paint(canvas: Canvas) = super.draw(canvas)
    }

    private class Part(val view: View) {
        private val x = view.translationX
        private val alpha = view.alpha
        private val sx = view.scaleX
        private val sy = view.scaleY
        private val px = view.pivotX
        private val py = view.pivotY
        private val explicitPivot = android.os.Build.VERSION.SDK_INT < 28 || view.isPivotSet
        fun apply(progress: Float, dx: Float, width: Int, height: Int) {
            val bounds = view.layoutParams as FrameLayout.LayoutParams
            view.pivotX = width * .5f - bounds.leftMargin
            view.pivotY = height * .5f - bounds.topMargin
            view.translationX = x + dx
            view.alpha = alpha * (1f - .18f * progress)
            view.scaleX = sx * (1f - .015f * progress)
            view.scaleY = sy * (1f - .015f * progress)
        }
        fun reset() {
            view.translationX = x
            view.alpha = alpha
            view.scaleX = sx
            view.scaleY = sy
            if (!explicitPivot && android.os.Build.VERSION.SDK_INT >= 28) view.resetPivot()
            else { view.pivotX = px; view.pivotY = py }
        }
    }

    private var target: NativeLibrarySelectionBackTarget? = null
    private var plane: ViewGroup? = null
    private var layer: Underlay? = null
    private var handle = 0L
    private var parts = emptyList<Part>()
    private var width = 0
    private var height = 0
    private var progress = 0f
    private var edge = 0
    private val paint = object : Drawable() {
        override fun draw(canvas: Canvas) { layer?.paint(canvas) }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(filter: ColorFilter?) = Unit
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun frame(caller: NativeLibrarySelectionBackTarget, active: Boolean, value: Float, edge: Int,
              host: FrameLayout?) {
        val p = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        if (!active || p == 0f || host == null) {
            if (target === caller) clear()
            return
        }
        if (target !== caller) clear()
        target = caller
        progress = p
        this.edge = edge
        if (layer == null) rebind(host) else apply()
    }

    fun beforeLayout() {
        parts.forEach(Part::reset)
        parts = emptyList()
    }

    fun rebind(host: FrameLayout?) {
        val owner = target ?: return
        val root = host?.getChildAt(0) as? ViewGroup
        val decorations = root?.getChildAt(0) as? ViewGroup
        val controls = root?.getChildAt(1) as? ViewGroup
        if (host == null || controls == null || decorations == null || host.width <= 0) { clear(); return }
        beforeLayout()
        val ids = listOf("library.selection.clear", "library.selection.count", "library.selection.share", "library.selection.delete")
        parts = ids.mapNotNull { controls.findViewWithTag<View>(it)?.let(::Part) }
        if (parts.size != ids.size) { clear(); return }
        width = host.width
        height = (58f * host.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        val view = layer ?: Underlay(host.context).also {
            layer = it
            val content = FrameLayout(host.context)
            val fields = FrameLayout(host.context)
            it.addView(content)
            it.addView(fields)
            host.addView(it, FrameLayout.LayoutParams(-1, height))
            handle = open(content, it, fields)
        }
        if (view.layoutParams.height != height) view.layoutParams = FrameLayout.LayoutParams(-1, height)
        present(handle, owner.normalToolbar, width, height)
        for (item in owner.normalToolbar) view.findViewWithTag<View>(item.id)?.apply {
            isFocusable = false
            setOnClickListener(null)
            isClickable = false
        }
        if (plane !== decorations) {
            plane?.overlay?.remove(paint)
            plane = decorations
            decorations.overlay.add(paint)
        }
        paint.setBounds(0, 0, width, height)
        decorations.invalidate()
        apply()
    }

    private fun apply() {
        val dx = horizontalPanelSign(edge, rtl = false) * width * progress
        parts.forEach { it.apply(progress, dx, width, height) }
    }

    fun clear() {
        beforeLayout()
        target = null
        plane?.overlay?.remove(paint)
        plane = null
        if (handle != 0L) close(handle)
        handle = 0L
        layer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        layer = null
    }
}
