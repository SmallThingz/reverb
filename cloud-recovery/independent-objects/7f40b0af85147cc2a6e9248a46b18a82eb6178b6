package app.smallthingz.reverb

import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout

/** The editor owns the model. Only its visible slot owns a live input surface. */
internal class NativeWindowFineSeek {
    var view: NativeFineSeekPuck? = null
        private set
    private var current: NativeFineSeekModel? = null

    fun bind(layer: FrameLayout, item: NativeItem, model: NativeFineSeekModel, dark: Boolean,
             geometry: IntArray, offset: Int, logicalHeight: Int?) {
        if (view?.tag != item.id || current?.interactionKey != model.interactionKey) clear()
        val puck = view ?: NativeFineSeekPuck(layer.context).also {
            view = it
            it.tag = item.id
            layer.addView(it)
        }
        current = model
        val left = geometry[offset + 1]
        val top = geometry[offset + 2]
        val width = geometry[offset + 3] - left
        val height = geometry[offset + 4] - top
        val bounds = puck.layoutParams as FrameLayout.LayoutParams
        if (bounds.leftMargin != left || bounds.topMargin != top || bounds.width != width || bounds.height != height) {
            puck.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP).apply {
                leftMargin = left
                topMargin = top
            }
        }
        puck.verticalGestureHeightPx = logicalHeight
        puck.contentDescription = item.label
        val visible = width > 0 && height > 0
        puck.visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE
        puck.bind(if (!visible && model.enabled) model.copy(enabled = false) else model, dark)
    }

    fun preview(item: NativeItem) = view?.takeIf {
        item.fineSeek != null && it.tag == item.id && current?.interactionKey == item.fineSeek.interactionKey
    }

    fun clear() {
        current = null
        val puck = view ?: return
        view = null
        try { puck.close() } finally { (puck.parent as? ViewGroup)?.removeView(puck) }
    }
}
