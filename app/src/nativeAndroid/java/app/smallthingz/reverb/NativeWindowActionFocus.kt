package app.smallthingz.reverb

import android.view.KeyEvent
import android.view.View
import android.widget.Button
import java.util.IdentityHashMap

/** A backend slot can be rebound between a hardware key's DOWN and UP. */
internal class NativeWindowActionFocus {
    private data class Action(val route: String, val id: String)
    private class Binding(val button: Button, val action: Action) : View.OnKeyListener {
        private var down: Int? = null
        private var downTime = 0L
        private var device = 0

        override fun onKey(view: View, code: Int, event: KeyEvent): Boolean {
            if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER &&
                code != KeyEvent.KEYCODE_NUMPAD_ENTER && code != KeyEvent.KEYCODE_SPACE) return false
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount != 0 || (down != null && button.isPressed)) return true
                    down = code
                    downTime = event.downTime
                    device = event.deviceId
                }
                KeyEvent.ACTION_UP -> {
                    if (down != code || downTime != event.downTime || device != event.deviceId) return true
                    down = null
                    if (event.isCanceled) {
                        cancelPress()
                        return true
                    }
                }
                else -> return false
            }
            // Use the actual Button for its pressed drawable, long click and activation.
            // SPACE is also an activation key in Reverb's keyboard contract.
            if (code == KeyEvent.KEYCODE_SPACE) {
                return if (event.action == KeyEvent.ACTION_DOWN)
                    button.onKeyDown(KeyEvent.KEYCODE_DPAD_CENTER, event)
                else button.onKeyUp(KeyEvent.KEYCODE_DPAD_CENTER, event)
            }
            return false
        }

        fun cancelPress() {
            down = null
            button.cancelPendingInputEvents()
            button.cancelLongPress()
            button.isPressed = false
        }

        fun retire() {
            cancelPress()
            button.setOnKeyListener(null)
        }
    }

    private val bindings = IdentityHashMap<Button, Binding>()
    private val seen = mutableSetOf<Button>()
    private var focused: Action? = null

    fun owns(view: View, route: String, id: String): Boolean =
        view is Button && bindings[view]?.action?.let { it.route == route && it.id == id } == true

    fun begin(currentFocus: View?) {
        focused = (currentFocus as? Button)?.let { bindings[it]?.action }
        seen.clear()
    }

    fun bind(button: Button, route: String, id: String) {
        seen.add(button)
        val old = bindings[button]
        if (old != null && old.action.route == route && old.action.id == id) {
            if (!button.isEnabled) old.cancelPress()
            return
        }
        old?.retire()
        val next = Binding(button, Action(route, id))
        bindings[button] = next
        button.setOnKeyListener(next)
    }

    fun end() {
        val iterator = bindings.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in seen) {
                entry.value.retire()
                iterator.remove()
            }
        }
        val previous = focused ?: return
        focused = null
        val restored = bindings.values.firstOrNull { it.action == previous }?.button
        if (restored != null && restored.isEnabled && !restored.isFocused) restored.requestFocus()
    }

    fun clear() {
        bindings.values.forEach { it.retire() }
        bindings.clear()
        seen.clear()
        focused = null
    }
}
