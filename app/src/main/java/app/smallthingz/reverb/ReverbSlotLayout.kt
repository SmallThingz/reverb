package app.smallthingz.reverb

import android.view.View

/** One retained frame per parent. Rust supplies constraints and origins;
 * Android measures the actual child and keeps its focus and paint identity. */
internal class ReverbSlotLayout {
    private var width = 0
    private var height = 0
    private var density = 1f
    private var left = 0
    private var top = 0
    private var right = 0
    private var bottom = 0

    fun frame(width: Int, height: Int, density: Float,
        left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
        this.width = width
        this.height = height
        this.density = density
        this.left = left
        this.top = top
        this.right = right
        this.bottom = bottom
    }

    fun measure(slot: Int, child: View?, reserved: Int = 0) {
        if (child == null) return
        val specs = LibraryRouter.layout(slot, width, height, density, left, top, right, bottom, reserved, -1, 0)
        child.measure((specs shr 32).toInt(), specs.toInt())
    }

    fun place(slot: Int, child: View?, reserved: Int = 0) {
        if (child == null) return
        val w = child.measuredWidth
        val h = child.measuredHeight
        val origin = LibraryRouter.layout(slot, width, height, density, left, top, right, bottom, reserved, w, h)
        val x = (origin shr 32).toInt()
        val y = origin.toInt()
        child.layout(x, y, x + w, y + h)
    }

    companion object {
        const val FULL = 0
        const val RANGE = 1
        const val SAVE_CUE = 2
        const val LOADING = 3
        const val FEEDBACK = 4
        const val PAGE = 5
        const val FOOTER = 6
        const val HEADER = 7
        const val LIBRARY = 8
        const val REFRESH = 9
        const val UNDO = 10
        const val MAIN_FEEDBACK = 11
    }
}
