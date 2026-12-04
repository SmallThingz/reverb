package app.smallthingz.reverb

import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal class NativeOnboardingPreviewLayers(val preview: View, val viewport: View, val foreground: View)

// Released resetToPivotedTransform scales the negative center, adds translation, then restores
// the center. Combining the pivot terms first changes the low bits of the paragraph origin.
internal fun onboardingPreviewCoordinate(local: Float, extent: Int, translation: Float, scale: Float): Float {
    val pivot = extent / 2f
    return local * scale + ((-pivot * scale + translation) + pivot)
}

/** The source and previous page share a stationary pager. Only its previous page uses this transform. */
internal class NativeOnboardingPreviewText(
    private val projection: () -> NativeOnboardingPreviewLayers?,
) : View.AccessibilityDelegate() {
    fun bind(content: FrameLayout) = bindChildren(content)

    private fun bindChildren(group: ViewGroup) {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child.javaClass == TextView::class.java) child.accessibilityDelegate = this
            else if (child is ViewGroup) bindChildren(child)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        val layers = projection() ?: return
        val exposed = visibleParagraph(host as TextView, layers)
        info.setBoundsInScreen(exposed)
        info.isVisibleToUser = !exposed.isEmpty
    }

    private fun visibleParagraph(label: TextView, layers: NativeOnboardingPreviewLayers): Rect {
        val preview = layers.preview
        val viewport = layers.viewport
        val layout = label.layout ?: return Rect()
        if (!label.isAttachedToWindow || !label.isShown || label.windowVisibility != View.VISIBLE ||
            preview.parent !== viewport || layers.foreground.parent !== viewport) return Rect()
        // Layout belongs to the mounted label. The baseline includes vertical gravity/font padding.
        val x = (label.compoundPaddingLeft - label.scrollX).toFloat()
        val y = (label.baseline - layout.getLineBaseline(0) - label.scrollY).toFloat()
        val bounds = RectF(x, y, x + layout.width, y + layout.height)
        if (!bounds.intersect(0f, 0f, label.width.toFloat(), label.height.toFloat())) return Rect()
        var child: View = label
        while (child !== preview) {
            if (child.alpha <= 0f) return Rect()
            val parent = child.parent as? ViewGroup ?: return Rect()
            if (!child.matrix.isIdentity) child.matrix.mapRect(bounds)
            bounds.offset((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
            if (parent.clipChildren &&
                !bounds.intersect(0f, 0f, parent.width.toFloat(), parent.height.toFloat())) return Rect()
            child = parent
        }
        if (preview.alpha <= 0f) return Rect()
        fun horizontal(value: Float) = onboardingPreviewCoordinate(value, preview.width, preview.translationX,
            preview.scaleX) + (preview.left - viewport.scrollX)
        fun vertical(value: Float) = onboardingPreviewCoordinate(value, preview.height, preview.translationY,
            preview.scaleY) + (preview.top - viewport.scrollY)
        val area = Region(horizontal(bounds.left).roundToInt(), vertical(bounds.top).roundToInt(),
            horizontal(bounds.right).roundToInt(), vertical(bounds.bottom).roundToInt())
        val visible = Rect()
        if (!viewport.getLocalVisibleRect(visible) || !area.op(visible, Region.Op.INTERSECT)) return Rect()
        val front = layers.foreground
        if (front.isShown && front.alpha > 0f) {
            val left = (front.left - viewport.scrollX + front.translationX).roundToInt()
            val top = (front.top - viewport.scrollY + front.translationY).roundToInt()
            area.op(Rect(left, top, left + front.width, top + front.height), Region.Op.DIFFERENCE)
        }
        if (area.isEmpty) return Rect()
        val origin = IntArray(2)
        viewport.getLocationOnScreen(origin)
        return area.bounds.apply { offset(origin[0], origin[1]) }
    }
}
