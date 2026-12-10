package app.smallthingz.reverb.nativeui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import org.smallthingz.ui.InspectionFooterGeometry
import org.smallthingz.ui.NativeInspection
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMergedActionLayout

/** The inspection backend measures the two real controls. The existing joined surface still
 * paints their dividers, clips hits, and aligns the group above its footer clearance. */
internal class TileDeleteInspectionFooter(
    context: Context,
    private val buttons: List<NativeMaterialButtonView>,
    private var environment: ReverbViewEnvironment,
    title: String,
    message: String,
    cancelLabel: String,
    deleteLabel: String,
) : NativeMergedActionLayout(context, buttons, environment.palette), AutoCloseable {
    private val scene = NativeInspection(1L, true, title, message, cancelLabel, deleteLabel)
    private val result = IntArray(11)
    private val relayout = Runnable { if (!scene.isClosed) requestLayout() }
    private val wakeup = Runnable { post(relayout) }
    private val geometry = InspectionFooterGeometry(scene, buttons.toTypedArray<View>(),
        { (it as NativeMaterialButtonView).actionMinimumWidthPx },
        { action, text -> (action as NativeMaterialButtonView).label.setText(text) }, wakeup)

    init { asActionFooter() }

    fun bindEnvironment(next: ReverbViewEnvironment) {
        if (environment === next) return
        environment = next
        bindPalette(next.palette)
        geometry.invalidateEnvironment()
        requestLayout()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val frame = if (scene.isClosed) null else scene.tryAcquire(wakeup)
        val measured = frame?.use {
            geometry.measure(it, widthSpec, heightSpec, layoutDirection == LAYOUT_DIRECTION_RTL,
                environment.textDensity.density, result)
        } == true
        if (!measured) {
            // Frame release schedules another traversal. Preserve the last published child bounds
            // while waiting, including when the sheet retires with a measurement outstanding.
            setMeasuredDimension(resolveSize(measuredWidth, widthSpec), resolveSize(measuredHeight, heightSpec))
            return
        }
        val contentHeight = result[0]
        val clearance = result[1]
        val stacked = result[2] != 0
        if (paddingBottom != clearance) setPadding(paddingLeft, paddingTop, paddingRight, clearance)
        actionSurface.setRowOrientation(if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL)
        var left = Int.MAX_VALUE
        var right = 0
        buttons.forEachIndexed { index, button ->
            val offset = 3 + 4 * index // canonical output: x, y, width, height in physical pixels
            val x = result[offset]
            val width = result[offset + 2]
            val height = result[offset + 3]
            left = minOf(left, x)
            right = maxOf(right, x + width)
            val params = button.layoutParams as NativeGroupLayout.LayoutParams
            val dividerTop = stacked && index > 0
            val dividerStart = !stacked && index > 0
            if (params.width != width || params.height != height ||
                params.dividerTop != dividerTop || params.dividerStart != dividerStart) {
                params.width = width
                params.height = height
                params.dividerTop = dividerTop
                params.dividerStart = dividerStart
                button.layoutParams = params
            }
        }
        val groupWidth = right - left
        actionSurface.measure(MeasureSpec.makeMeasureSpec(groupWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(contentHeight - clearance, MeasureSpec.EXACTLY))
        val width = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) groupWidth
            else MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(contentHeight, heightSpec))
    }

    override fun close() {
        scene.cancelFrameWait(wakeup)
        removeCallbacks(relayout)
        scene.close()
    }
}
