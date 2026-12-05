package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import org.smallthingz.ui.ChoiceRow
import org.smallthingz.ui.ChoiceStyle

/** Keys identify Settings enum values or integer settings across localized label and option updates. */
internal data class NativeSettingsDropdownModel(val keys: List<String>, val labels: List<String>, val selected: Int)

/** Reverb's caption/value rows are single-line, including the repeated faces on the wheel. */
internal fun settingsDropdownRow(
    context: Context, style: ChoiceStyle, first: Boolean = false, last: Boolean = false, popup: Boolean = false,
): ChoiceRow {
    fun clipLabels(view: View) {
        if (view is TextView) {
            view.maxLines = 1
            view.ellipsize = null
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) clipLabels(view.getChildAt(i))
        }
    }
    return ChoiceRow(context, style).also { row ->
        clipLabels(row)
        row.background = ReverbChoiceSurface(style, ReverbMaterialBinding.foregroundGrain(row), first, last, popup)
    }
}

internal fun ChoiceRow.bindSettingsAnchor(item: NativeItem) {
    val model = requireNotNull(item.dropdown)
    bind(item.label, item.value, option = false, marked = false)
    isEnabled = item.enabled && model.selected in model.keys.indices
}

internal class NativeSettingsDropdownSlots(private val dispatch: (String, String) -> Unit) {
    private class Slot(val face: ChoiceRow, val style: ChoiceStyle, var item: NativeItem)
    private val slots = mutableMapOf<String, Slot>()
    private var popup: NativeSettingsDropdownWindow? = null
    private val openOptions = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            if (host.isEnabled && host.isClickable) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,
                    host.resources.getString(R.string.open_options)))
            }
        }
    }

    fun bind(layer: FrameLayout, item: NativeItem, bounds: IntArray, offset: Int) {
        if (item.dropdown == null) return
        val slot = slots.getOrPut(item.id) {
            val style = ChoiceStyle(layer.context, android.R.attr.isLightTheme)
            val face = settingsDropdownRow(layer.context, style)
            Slot(face, style, item).also { created ->
                face.tag = item.id
                face.setOnClickListener { open(created) }
                face.accessibilityDelegate = openOptions
                layer.addView(face)
            }
        }
        popup?.takeIf { it.anchor === slot.face }?.let { if (!it.accepts(item)) it.close() }
        slot.item = item
        slot.face.bindSettingsAnchor(item)
        val left = bounds[offset + 1]
        val top = bounds[offset + 2]
        val width = bounds[offset + 3] - left
        val height = bounds[offset + 4] - top
        val params = slot.face.layoutParams as FrameLayout.LayoutParams
        if (params.leftMargin != left || params.topMargin != top || params.width != width || params.height != height) {
            slot.face.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP).also {
                it.leftMargin = left
                it.topMargin = top
            }
        }
    }

    private fun open(slot: Slot) {
        val anchor = slot.face
        if (!anchor.isEnabled || !anchor.isShown || !anchor.hasWindowFocus() || !anchor.isAttachedToWindow) return
        val host = anchor.rootView.findViewById<FrameLayout>(android.R.id.content) ?: return
        if (popup != null) return
        val window = NativeSettingsDropdownWindow(anchor, slot.style, host, slot.item, { key ->
            if (slots[slot.item.id] === slot && slot.item.enabled) dispatch(slot.item.id, key)
        }, { closed -> if (popup === closed) popup = null })
        popup = window
        try { window.show() } catch (e: Throwable) { window.close(); throw e }
    }

    fun retain(ids: Set<String>) {
        val iterator = slots.iterator()
        while (iterator.hasNext()) {
            val (id, slot) = iterator.next()
            if (id in ids) continue
            popup?.takeIf { it.anchor === slot.face }?.close()
            slot.face.setOnClickListener(null)
            (slot.face.parent as? FrameLayout)?.removeView(slot.face)
            iterator.remove()
        }
    }

    fun clear() = retain(emptySet())
}
