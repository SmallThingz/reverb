package app.smallthingz.reverb

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import java.util.WeakHashMap

/** Adds the context menu to genuine backend widgets. Their normal click, focus and scroll remain native. */
internal object NativeIncidentGestures {
    private val installed = WeakHashMap<View, Unit>()

    /** root is the mounted scene frame. Its optional title precedes the incident page items. */
    @SuppressLint("ClickableViewAccessibility")
    fun bind(root: ViewGroup, items: List<NativeItem>, onAction: (String, String) -> Unit) {
        val first = root.childCount - items.size
        check(first in 0..1) { "Incident controls no longer match the mounted page" }
        for ((index, item) in items.withIndex()) {
            val view = root.getChildAt(first + index)
            uninstall(view)
            if (!item.enabled) continue
            val topic = item.id.startsWith("group.")
            if (!topic && !item.id.startsWith("row.")) continue
            installed[view] = Unit
            if (topic) {
                view.setOnLongClickListener {
                    if (view.isAttachedToWindow && view.parent === root) onAction(item.id, "context.select")
                    true
                }
                continue
            }
            var held = false
            var x = 0f
            var y = 0f
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { held = true; x = event.x; y = event.y }
                    MotionEvent.ACTION_MOVE -> if (held) { x = event.x; y = event.y }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> held = false
                }
                false
            }
            view.setOnCreateContextMenuListener { menu, _, _ ->
                fun entry(label: String, command: String) {
                    menu.add(label).setOnMenuItemClickListener { onAction(item.id, command); true }
                }
                entry(view.context.getString(R.string.incident_copy), "context.copy")
                entry("Details", "context.details")
                entry(view.context.getString(R.string.delete_recording), "context.delete")
            }
            view.setOnLongClickListener {
                if (!view.isAttachedToWindow || view.parent !== root) false
                else if (held) view.showContextMenu(x, y) else view.showContextMenu()
            }
        }
    }

    /** Clear any reused scene children before publishing a different route. */
    fun clear(root: ViewGroup) {
        for (i in 0 until root.childCount) uninstall(root.getChildAt(i))
    }

    private fun uninstall(view: View) {
        if (installed.remove(view) == null) return
        view.setOnTouchListener(null)
        view.setOnCreateContextMenuListener(null)
        view.setOnLongClickListener(null)
        view.isLongClickable = false
    }
}
