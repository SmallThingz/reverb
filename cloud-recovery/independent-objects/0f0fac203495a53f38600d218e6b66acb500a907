package app.smallthingz.reverb

import android.annotation.SuppressLint
import android.graphics.PointF
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import java.util.WeakHashMap

/** Adds long-press actions to the backend widgets. Click, focus and scrolling stay with the widget. */
internal object NativeIncidentGestures {
    // Keep the touch origin on equal rebind. A reused holder must wait for the old stream to end.
    private class Contact(val id: String, var blocked: Boolean) {
        var origin: PointF? = null
    }
    private val contacts = WeakHashMap<View, Contact>()

    /** The optional scene title precedes the controls for the published page. */
    @SuppressLint("ClickableViewAccessibility")
    fun bind(
        root: ViewGroup,
        items: List<NativeItem>,
        onMenuAnchor: (View, String, PointF?) -> Unit = { _, _, _ -> },
        onAction: (String, String) -> Unit,
    ) {
        val first = root.childCount - items.size
        check(first in 0..1) { "Incident controls no longer match the mounted page" }
        for ((index, item) in items.withIndex()) {
            val view = root.getChildAt(first + index)
            val topic = item.id.startsWith("group.")
            if (!item.enabled || (!topic && !item.id.startsWith("row."))) {
                uninstall(view)
                continue
            }
            val previous = contacts[view]
            val contact = if (previous != null && previous.id == item.id) previous else {
                uninstall(view)
                Contact(item.id, previous?.origin != null || previous?.blocked == true).also { contacts[view] = it }
            }
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        contact.blocked = false
                        contact.origin = PointF(event.x, event.y)
                    }
                    MotionEvent.ACTION_MOVE -> contact.origin?.set(event.x, event.y)
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        contact.origin = null
                        contact.blocked = true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        contact.origin = null
                        contact.blocked = false
                    }
                }
                false
            }
            view.setOnLongClickListener {
                if (!view.isAttachedToWindow || view.parent !== root || contacts[view] !== contact || contact.blocked) {
                    return@setOnLongClickListener false
                }
                if (topic) onAction(item.id, "context.select")
                else {
                    onMenuAnchor(view, item.id, contact.origin?.let { PointF(it.x, it.y) })
                    onAction(item.id, "context.open")
                }
                true
            }
        }
    }

    fun clear(root: ViewGroup) {
        for (i in 0 until root.childCount) uninstall(root.getChildAt(i))
    }

    private fun uninstall(view: View) {
        if (contacts.remove(view) == null) return
        view.cancelLongPress()
        view.setOnTouchListener(null)
        view.setOnLongClickListener(null)
        view.isLongClickable = false
    }
}
