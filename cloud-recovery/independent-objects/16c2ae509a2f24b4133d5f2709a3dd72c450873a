package app.smallthingz.reverb.nativeui

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativeWindowActionFocus
import app.smallthingz.reverb.QUICK_SAVE_TILE_COUNT
import org.smallthingz.ui.NativeSurfaceMaterial

/** The caption and its two actions have one slot/revision lifetime in the Settings window. */
internal class NativeSettingsTileRows(private val dispatch: (String, String) -> Unit) {
    private class Row(layer: FrameLayout) {
        val caption = TextView(layer.context)
        val pin = Button(layer.context)
        val delete = Button(layer.context)
        val faces = listOf(caption, pin, delete)
        var rippleInk: Int? = null

        fun detach(face: TextView) {
            face.setOnClickListener(null)
            face.isClickable = false
            face.isEnabled = false
            face.cancelPendingInputEvents()
            face.isPressed = false
            (face.parent as? FrameLayout)?.removeView(face)
        }

        fun retire() = faces.forEach(::detach)
    }

    private val rows = linkedMapOf<String, Row>()
    private val keys = NativeWindowActionFocus()

    companion object {
        private val tileId = Regex("""tile\.(?:(pin|delete)\.)?([0-9]+)\.([0-9a-f]{32})""")
        fun kind(item: NativeItem): String? {
            if (!item.id.startsWith("tile.")) return null
            val match = tileId.matchEntire(item.id) ?: return null
            return if (match.groups[1] == null) "settings-tile-label" else "settings-tile-action"
        }
    }

    fun bind(layer: FrameLayout, items: List<NativeItem>, geometry: IntArray, interactive: Boolean, dark: Boolean) {
        // Validate the entire publication before retiring even one previous revision.
        val positions = linkedMapOf<String, IntArray>()
        val slots = mutableSetOf<Int>()
        var offset = 1
        while (offset < geometry.size && geometry[offset] >= 0) {
            val item = items[geometry[offset]]
            val match = if (item.id.startsWith("tile.")) tileId.matchEntire(item.id) else null
            if (match != null) {
                val slot = match.groupValues[2].toInt()
                val key = match.groupValues[2] + "." + match.groupValues[3]
                val parts = positions.getOrPut(key) {
                    require(slot in 0 until QUICK_SAVE_TILE_COUNT && slots.add(slot)) { "Duplicate or invalid tile slot $slot" }
                    IntArray(3)
                }
                val index = when (match.groupValues[1]) { "pin" -> 1; "delete" -> 2; else -> 0 }
                require(parts[index] == 0) { "Duplicate tile control ${item.id}" }
                parts[index] = offset
            }
            offset += 5
        }
        require(positions.values.all { parts -> parts[0] > 0 && parts[2] > 0 }) { "Incomplete tile row" }
        keys.begin(layer.findFocus())
        val iterator = rows.iterator()
        while (iterator.hasNext()) {
            val (key, row) = iterator.next()
            if (key !in positions || row.caption.parent !== layer) {
                iterator.remove()
                row.retire()
            }
        }
        for ((key, parts) in positions) {
            val row = rows.getOrPut(key) { Row(layer) }
            val ink = NativeSurfaceMaterial.color(layer.context, dark, NativeSurfaceMaterial.NEUTRAL_INK)
            for ((index, at) in parts.withIndex()) {
                val face = row.faces[index]
                if (at == 0) {
                    // An added definition has no Add action. Its caption and Delete keep their identity.
                    if (face.parent != null) row.detach(face)
                    continue
                }
                val item = items[geometry[at]]
                val fresh = face.parent == null
                face.tag = item.id
                val label = if (item.value.isEmpty()) item.label else "${item.label}\n${item.value}"
                if (face.text.toString() != label) face.text = label
                face.isEnabled = item.enabled && (interactive || face !is Button)
                face.setTextColor(if (face.isEnabled) ink else NativeSurfaceMaterial.color(layer.context, dark, NativeSurfaceMaterial.MUTED_INK))
                if (face is Button) {
                    if (fresh) {
                        face.isAllCaps = false
                        face.setOnClickListener {
                            if (face.isEnabled && face.isShown && face.isAttachedToWindow && rows[key] === row)
                                dispatch(face.tag as String, "")
                        }
                    }
                    if (fresh || row.rippleInk != ink) {
                        face.backgroundTintList = null
                        val tint = ColorStateList.valueOf((ink and 0xffffff) or 0x1f000000)
                        face.background = RippleDrawable(tint, null, ColorDrawable(Color.WHITE))
                    }
                    keys.bind(face, "settings", item.id)
                }
                ReverbAndroidTypography.bind(face, item.kind)
                val left = geometry[at + 1]
                val top = geometry[at + 2]
                val width = geometry[at + 3] - left
                val height = geometry[at + 4] - top
                val old = face.layoutParams as? FrameLayout.LayoutParams
                if (fresh || old == null || old.leftMargin != left || old.topMargin != top ||
                    old.width != width || old.height != height) {
                    val params = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP)
                    params.leftMargin = left
                    params.topMargin = top
                    if (fresh) layer.addView(face, params) else face.layoutParams = params
                }
            }
            row.rippleInk = ink
        }
        keys.end()
    }

    fun drawPreview(canvas: Canvas, items: List<NativeItem>, geometry: IntArray) {
        var at = 1
        while (at < geometry.size && geometry[at] >= 0) {
            val item = items[geometry[at]]
            val match = tileId.matchEntire(item.id)
            if (match != null) {
                val row = rows[match.groupValues[2] + "." + match.groupValues[3]]
                val face = when (match.groupValues[1]) { "pin" -> row?.pin; "delete" -> row?.delete; else -> row?.caption }
                if (face != null && face.width > 0 && face.height > 0) {
                    val save = canvas.save()
                    try {
                        canvas.translate(geometry[at + 1].toFloat(), geometry[at + 2].toFloat())
                        canvas.scale((geometry[at + 3] - geometry[at + 1]).toFloat() / face.width,
                            (geometry[at + 4] - geometry[at + 2]).toFloat() / face.height)
                        canvas.clipRect(0, 0, face.width, face.height)
                        face.draw(canvas)
                    } finally { canvas.restoreToCount(save) }
                }
            }
            at += 5
        }
    }

    fun clear() {
        keys.clear()
        rows.values.forEach { it.retire() }
        rows.clear()
    }
}
