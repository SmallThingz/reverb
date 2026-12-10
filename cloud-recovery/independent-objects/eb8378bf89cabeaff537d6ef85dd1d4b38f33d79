package app.smallthingz.reverb

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

internal data class NativeCaptureControlStyle(
    val preferredWidthDp: Int = 256, val preferredHeightDp: Int = 112,
    val selectorWidthDp: Int = 242, val selectorHeightDp: Int = 54, val selectorSpacingDp: Int = 6,
    val segmentWidthDp: Int = 112, val actionHeightDp: Int = 70, val actionSpacingDp: Int = 8,
    val actionSizeDp: Int = 54,
) {
    fun inputs(one: Int, loop: Int) = intArrayOf(preferredWidthDp, preferredHeightDp,
        selectorWidthDp, selectorHeightDp, selectorSpacingDp, segmentWidthDp,
        actionHeightDp, actionSpacingDp, actionSizeDp, one, loop)
    init {
        require(selectorWidthDp in 1..preferredWidthDp && selectorHeightDp in 1..preferredHeightDp)
        require(actionHeightDp in 1..preferredHeightDp && selectorHeightDp >= preferredHeightDp - actionHeightDp)
        require(selectorSpacingDp >= 0 && segmentWidthDp >= 0 && actionSpacingDp >= 0 && actionSizeDp >= 0)
    }
}

/** The pin computes both row widths and the height limit. Only Android measures the actual text children. */
internal class NativeCaptureControlMeasure {
    var bounds: Rect? = null
        private set
    private var oneWidth = 0
    private var loopWidth = 0
    private var limit = 0
    private var oneHeight = -1
    private var loopHeight = -1

    fun inputs(style: NativeCaptureControlStyle) = style.inputs(oneHeight, loopHeight)

    fun accept(packet: IntArray) {
        val i = packet.size - 10
        if (i < 1 || packet[i] != -4 || packet[i + 5] != -5) {
            clear()
            return
        }
        bounds = Rect(packet[i + 1], packet[i + 2], packet[i + 3], packet[i + 4])
        oneWidth = packet[i + 6]
        loopWidth = packet[i + 7]
        limit = packet[i + 8]
    }

    fun measure(content: ViewGroup?): Boolean {
        if (bounds == null || content == null) return false
        val one = content.findViewWithTag<TextView>("home.select.one") ?: return false
        val loop = content.findViewWithTag<TextView>("home.select.loop") ?: return false
        val height = View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
        one.measure(View.MeasureSpec.makeMeasureSpec(oneWidth, View.MeasureSpec.EXACTLY), height)
        loop.measure(View.MeasureSpec.makeMeasureSpec(loopWidth, View.MeasureSpec.EXACTLY), height)
        val changed = one.measuredHeight != oneHeight || loop.measuredHeight != loopHeight
        oneHeight = one.measuredHeight
        loopHeight = loop.measuredHeight
        return changed
    }

    fun clear() {
        bounds = null
        oneHeight = -1
        loopHeight = -1
    }
}
