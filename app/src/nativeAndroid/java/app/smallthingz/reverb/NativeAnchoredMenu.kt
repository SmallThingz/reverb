package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.DialogFeedbackJni
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuPanel
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import kotlin.math.roundToInt

internal data class NativeAnchoredMenuModel(
    val anchorId: String,
    val actions: List<NativeItem>,
    val dismissId: String? = null,
)

/** The screen owns action IDs. Each physical mount has a separate input lifetime. */
@Keep
internal class NativeAnchoredMenu(private val activity: ComponentActivity) : AutoCloseable {
    private var current: Mount? = null
    val panel: ScrollView? get() = current?.surface

    fun show(anchor: View, origin: PointF?, model: NativeAnchoredMenuModel, dark: Boolean,
             admitted: () -> Boolean, dispatch: (String) -> Unit): Boolean {
        close()
        if (!admitted() || !anchor.isAttachedToWindow || !anchor.isShown ||
            anchor.windowToken != activity.window.decorView.windowToken || model.actions.isEmpty()) return false
        ReverbAndroidRuntime.ensureLoaded()
        val point = origin?.takeIf { it.x.isFinite() && it.y.isFinite() }?.let { PointF(it.x, it.y) }
        val mount = Mount(anchor, point, model.copy(actions = model.actions.toList()), admitted, dispatch)
        current = mount
        try {
            if (mount.open(dark)) return true
        } finally {
            if (current === mount && !mount.window.isShowing) close()
        }
        return false
    }

    fun bindPalette(dark: Boolean, flatFill: Int? = null) {
        current?.surface?.bindPalette(dark, flatFill)
    }

    override fun close() {
        val mount = current ?: return
        current = null
        mount.release()
    }

    private inner class Mount(
        val anchor: View, val origin: PointF?, val model: NativeAnchoredMenuModel,
        val admitted: () -> Boolean, val dispatch: (String) -> Unit,
    ) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        val surface = NativeAnchoredMenuPanel(anchor.context) { finish(model.dismissId) }
        val window = PopupWindow(surface, 1, 1, true)
        private val keys = NativeWindowActionFocus()
        private val safe = Rect()
        private val visible = Rect()
        private val location = IntArray(2)
        private val point = FloatArray(4)
        private val placement = Rect()
        private var measuredWidthLimit = 0
        private var measuredHeightLimit = 0
        private var menuWidth = 0
        private var menuHeight = 0
        private var observer: ViewTreeObserver? = null

        fun open(dark: Boolean): Boolean {
            surface.layoutDirection = anchor.layoutDirection
            surface.accessibilityPaneTitle = anchor.contentDescription ?: (anchor as? android.widget.TextView)?.text
            for (item in model.actions) {
                val button = DialogFeedbackJni.mountAction(surface.column, item.label, item.enabled, View.OnClickListener { row ->
                    if (row.isEnabled && row.isAttachedToWindow && row.isShown && surface.hasWindowFocus() &&
                        current === this && anchorVisible()) finish(item.id)
                })
                surface.addAction(button, item.id, item.checked)
                keys.bind(button, model.anchorId, item.id)
            }
            surface.bindPalette(dark, null)
            window.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                isOutsideTouchable = true
                inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
                elevation = surface.dp(3).toFloat()
                animationStyle = 0
                setOnDismissListener { finish(model.dismissId) }
            }
            if (!position(show = true)) return false
            anchor.addOnAttachStateChangeListener(this)
            observer = anchor.viewTreeObserver.also { it.addOnPreDrawListener(this) }
            if (!surface.isInTouchMode) surface.focusFirstAction()
            return true
        }

        // Invalidate the entire input lifetime before callbacks can publish another model.
        private fun finish(id: String?) {
            if (current !== this) return
            val deliver = id != null && admitted()
            close()
            if (deliver) dispatch(requireNotNull(id))
        }

        private fun anchorVisible() = anchor.isShown && anchor.isAttachedToWindow &&
            anchor.windowToken == activity.window.decorView.windowToken && anchor.getLocalVisibleRect(visible)

        override fun onPreDraw(): Boolean {
            if (current === this) {
                if (!admitted()) close()
                else if (!position(show = false)) finish(model.dismissId)
            }
            return true
        }

        override fun onViewAttachedToWindow(view: View) {}
        override fun onViewDetachedFromWindow(view: View) = finish(model.dismissId)

        // Return the transformed local press in screen coordinates, including on API 28.
        private fun pressLocation(origin: PointF) {
            point[0] = origin.x
            point[1] = origin.y
            point[2] = 0f
            point[3] = 0f
            var child = anchor
            while (true) {
                val parent = child.parent as? View ?: break
                child.matrix.mapPoints(point, 0, point, 0, 1)
                point[0] += child.left - parent.scrollX
                point[1] += child.top - parent.scrollY
                child = parent
            }
            child.matrix.mapPoints(point)
            child.getLocationOnScreen(location)
            location[0] += (point[0] - point[2]).roundToInt()
            location[1] += (point[1] - point[3]).roundToInt()
        }

        private fun position(show: Boolean): Boolean {
            if (!anchorVisible()) return false
            anchor.getWindowVisibleDisplayFrame(safe)
            if (safe.isEmpty) return false
            val widthLimit = minOf(safe.width(), surface.dp(280))
            val heightLimit = safe.height()
            if (widthLimit != measuredWidthLimit || heightLimit != measuredHeightLimit || show) {
                measuredWidthLimit = widthLimit
                measuredHeightLimit = heightLimit
                fun atMost(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.AT_MOST)
                surface.measure(atMost(widthLimit), atMost(heightLimit))
                menuWidth = surface.measuredWidth
                menuHeight = surface.measuredHeight
            }
            if (menuWidth < 1 || menuHeight < 1) return false
            anchor.getLocationOnScreen(location)
            val anchorX = location[0]
            val anchorBottom = location[1] + anchor.height
            visible.offset(anchorX, location[1])
            if (!visible.intersect(safe)) return false
            origin?.let {
                pressLocation(it)
                visible.set(location[0], location[1], location[0], location[1])
            }
            val rtl = anchor.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val start = if (rtl) visible.right - menuWidth else visible.left
            val end = if (rtl) visible.left else visible.right - menuWidth
            val maxX = safe.right - menuWidth
            val x = when {
                start in safe.left..maxX -> start
                end in safe.left..maxX -> end
                visible.centerX() < safe.centerX() -> safe.left
                else -> maxX
            }
            val margin = minOf(surface.dp(48), (heightLimit - menuHeight) / 2)
            val top = safe.top + margin
            val bottom = safe.bottom - margin - menuHeight
            val above = visible.top - menuHeight
            val center = visible.top - (menuHeight / 2f).roundToInt()
            val y = when {
                visible.bottom in top..bottom -> visible.bottom
                above in top..bottom -> above
                center in top..bottom -> center
                visible.centerY() < safe.centerY() -> top
                else -> bottom
            }
            // Android positions dropdown offsets against the physical bottom-left of the row.
            val dx = x - anchorX
            val dy = y - anchorBottom
            if (show) {
                window.width = menuWidth
                window.height = menuHeight
                window.showAsDropDown(anchor, dx, dy, Gravity.LEFT)
            } else if (placement.left != dx || placement.top != dy ||
                placement.width() != menuWidth || placement.height() != menuHeight) {
                window.update(anchor, dx, dy, menuWidth, menuHeight)
            }
            placement.set(dx, dy, dx + menuWidth, dy + menuHeight)
            return true
        }

        fun release() {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
            anchor.removeOnAttachStateChangeListener(this)
            window.setOnDismissListener(null)
            keys.clear()
            surface.retire()
            window.dismiss()
        }
    }
}
