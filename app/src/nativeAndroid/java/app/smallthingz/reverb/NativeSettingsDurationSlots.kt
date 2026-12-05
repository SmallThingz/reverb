package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationWheel
import android.content.Context
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout

/** The notification and inline tile editor may both be visible, and have independent edit owners. */
internal class NativeSettingsDurationSlots {
    private class Slot(val wheel: NativeSettingsDurationWheel, var model: NativeSettingsDurationModel, var dark: Boolean)
    private val slots = mutableMapOf<String, Slot>()

    val hasMountedWheels get() = slots.isNotEmpty()

    fun retain(items: List<NativeItem>) {
        for ((id, slot) in slots.toMap()) {
            if (items.none { it.id == id && it.kind == "settings-duration" &&
                    it.settingsDuration?.interaction === slot.model.interaction }) retire(id)
        }
    }

    fun bind(layer: FrameLayout, item: NativeItem, geometry: IntArray, at: Int, interactive: Boolean, dark: Boolean) {
        val model = item.settingsDuration ?: return
        val slot = slots.getOrPut(item.id) {
            Slot(NativeSettingsDurationWheel(layer.context).apply { tag = item.id }, model, dark)
        }
        check(slot.model.interaction === model.interaction)
        slot.model = model
        slot.dark = dark
        val wheel = slot.wheel
        val left = geometry[at + 1]
        val top = geometry[at + 2]
        val width = geometry[at + 3] - left
        val height = geometry[at + 4] - top
        val old = wheel.layoutParams as? FrameLayout.LayoutParams
        if (old == null || old.width != width || old.height != height || old.leftMargin != left || old.topMargin != top) {
            val params = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP).apply {
                leftMargin = left
                topMargin = top
            }
            if (wheel.parent == null) layer.addView(wheel, params) else wheel.layoutParams = params
        }
        wheel.bind(model, item.label, interactive && item.enabled && width > 0 && height > 0, dark)
    }

    fun drawPreview(canvas: Canvas, context: Context, items: List<NativeItem>, geometry: IntArray, dark: Boolean, direction: Int) {
        for (at in 1 until geometry.size step 5) {
            val index = geometry[at]
            if (index < 0) break
            val item = items[index]
            val model = item.settingsDuration ?: continue
            val left = geometry[at + 1]
            val top = geometry[at + 2]
            val width = geometry[at + 3] - left
            val height = geometry[at + 4] - top
            if (width <= 0 || height <= 0) continue
            val live = slots[item.id]?.takeIf { it.model.interaction === model.interaction &&
                it.model.seconds == model.seconds && it.model.maximum == model.maximum && it.dark == dark && it.wheel.isEnabled == item.enabled &&
                it.wheel.width == width && it.wheel.height == height && it.wheel.layoutDirection == direction }?.wheel
            // A preview of another Settings owner must never claim or clear its pending gesture.
            val face = live ?: NativeHomeDurationWheel(context, settingsInput = true).apply {
                layoutDirection = direction
                bind(NativeHomeDurationModel(model.seconds.toDouble(), model.maximum.toDouble()) { null },
                    item.label, item.enabled, dark)
                measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                layout(0, 0, width, height)
            }
            val save = canvas.save()
            try {
                canvas.translate(left.toFloat(), top.toFloat())
                canvas.clipRect(0, 0, width, height)
                face.draw(canvas)
            } finally {
                canvas.restoreToCount(save)
                if (live == null) face.release()
            }
        }
    }

    private fun retire(id: String) {
        val wheel = slots.remove(id)?.wheel ?: return
        try { wheel.release() } finally { (wheel.parent as? FrameLayout)?.removeView(wheel) }
    }

    fun clear() { slots.keys.toList().forEach(::retire) }
}
