package app.smallthingz.reverb

import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ScrollView
import kotlin.math.roundToInt

/** Clip the expanded touch target and subtract later semantic siblings in draw order. */
internal object NativeOnboardingRowAccessibility : View.AccessibilityDelegate() {
    private fun bounds(view: View): Rect {
        val origin = IntArray(2)
        view.getLocationOnScreen(origin)
        return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
    }

    private fun target(view: View, minimum: Float): Rect {
        val rect = RectF(bounds(view))
        rect.inset(-((minimum - rect.width()) / 2f).coerceAtLeast(0f),
            -((minimum - rect.height()) / 2f).coerceAtLeast(0f))
        var layer = view.parent as? ViewGroup
        while (layer != null) {
            if (layer is ScrollView || layer is NativeOnboardingPagerViewport) {
                val clip = bounds(layer)
                if (rect.right < clip.left || rect.left > clip.right ||
                    rect.bottom < clip.top || rect.top > clip.bottom) return Rect()
                val underWidth = (minimum - rect.width()) / 2f
                val underHeight = (minimum - rect.height()) / 2f
                val left = if (underWidth > 0) rect.left - underWidth else maxOf(rect.left, clip.left - minimum / 2)
                val top = if (underHeight > 0) rect.top - underHeight else maxOf(rect.top, clip.top - minimum / 2)
                val right = minOf(clip.right + minimum, maxOf(clip.right.toFloat(), left + minimum))
                val bottom = minOf(clip.bottom + minimum, maxOf(clip.bottom.toFloat(), top + minimum))
                if (!rect.intersect(left, top, right, bottom)) return Rect()
            }
            if (layer is NativeOnboardingPagerHost) break
            layer = layer.parent as? ViewGroup
        }
        return Rect(rect.left.roundToInt(), rect.top.roundToInt(), rect.right.roundToInt(), rect.bottom.roundToInt())
    }

    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        val minimum = 48f * host.resources.displayMetrics.density
        val area = Region(target(host, minimum))
        var child = host
        var parent = child.parent as? ViewGroup
        while (parent != null && !area.isEmpty) {
            for (index in parent.indexOfChild(child) + 1 until parent.childCount) {
                val sibling = parent.getChildAt(index)
                if (sibling is Button && sibling.isShown) area.op(target(sibling, minimum), Region.Op.DIFFERENCE)
            }
            if (parent is NativeOnboardingPagerHost) {
                area.op(bounds(parent), Region.Op.INTERSECT)
                val footer = parent.findViewWithTag<ViewGroup>("onboarding.footer")
                if (footer != null) for (i in 0 until footer.childCount) {
                    val item = footer.getChildAt(i)
                    if (item.isShown) area.op(target(item, minimum), Region.Op.DIFFERENCE)
                }
                break
            }
            child = parent
            parent = child.parent as? ViewGroup
        }
        info.isVisibleToUser = !area.isEmpty && host.getLocalVisibleRect(Rect())
        info.setBoundsInScreen(area.bounds)
    }
}
