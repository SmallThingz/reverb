package app.smallthingz.reverb

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import java.util.IdentityHashMap

/** Keep pointer ownership on a stock Android button while its exact recording stays mounted. */
internal class NativeLibraryRecordingRows(private val onMenuAnchor: (View, String, PointF?) -> Unit = { _, _, _ -> }) {
    private val mounted = IdentityHashMap<Button, Binding>()
    private val seen = mutableSetOf<Button>()

    fun begin() {
        seen.clear()
    }

    fun owns(view: View, id: String): Boolean = view is Button && mounted[view]?.id == id

    fun bind(button: Button, id: String, selected: Boolean, selectionLabel: String, rippleColor: Int, dispatch: (String, String) -> Unit) {
        seen.add(button)
        val old = mounted[button]
        val binding = if (old != null && old.id == id) old else {
            old?.close()
            Binding(button, id, rippleColor).also { mounted[button] = it }
        }
        binding.update(selected, selectionLabel, rippleColor, dispatch)
    }

    fun end() {
        val entries = mounted.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (entry.key !in seen) {
                entry.value.close()
                entries.remove()
            }
        }
        seen.clear()
    }

    fun clear() {
        mounted.values.forEach(Binding::close)
        mounted.clear()
        seen.clear()
    }

    private inner class Binding(private val button: Button, val id: String, private var rippleColor: Int) {
        private val ripple = RippleDrawable(ColorStateList.valueOf(rippleColor), null, ColorDrawable(Color.WHITE))
        init {
            button.backgroundTintList = null
            button.background = ripple
            button.isAllCaps = false
        }

        private val gravity = button.gravity
        private val alignment = button.textAlignment
        private val originalSelection = button.isSelected
        private val originalLongClickable = button.isLongClickable
        private val drawables = button.compoundDrawablesRelative
        private var selection: Boolean? = null
        private var enabled: Boolean? = null
        private var label = ""
        private var dispatch: ((String, String) -> Unit)? = null
        private var leadingPress = false
        private var touchOrigin: PointF? = null
        private val action get() = if (selection == true) AccessibilityNodeInfo.ACTION_CLEAR_SELECTION else AccessibilityNodeInfo.ACTION_SELECT

        fun update(selected: Boolean, selectionLabel: String, color: Int, callback: (String, String) -> Unit) {
            if (rippleColor != color) {
                ripple.setColor(ColorStateList.valueOf(color))
                rippleColor = color
            }
            label = selectionLabel
            dispatch = callback
            button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            button.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            button.isSelected = selected
            if (selection != selected) {
                selection = selected
                val marker = if (selected) android.R.drawable.radiobutton_on_background else android.R.drawable.radiobutton_off_background
                button.setCompoundDrawablesRelativeWithIntrinsicBounds(marker, 0, 0, 0)
            }
            if (enabled != button.isEnabled) {
                enabled = button.isEnabled
                if (button.isEnabled) listen() else unlisten()
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun listen() {
            button.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchOrigin = PointF(event.x, event.y)
                        val x = if (button.layoutDirection == View.LAYOUT_DIRECTION_RTL) button.width - event.x else event.x
                        leadingPress = x < 48 * button.resources.displayMetrics.density
                    }
                    MotionEvent.ACTION_MOVE -> touchOrigin?.set(event.x, event.y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        leadingPress = false
                        touchOrigin = null
                    }
                }
                false
            }
            button.setOnLongClickListener {
                val callback = dispatch ?: return@setOnLongClickListener false
                if (!button.isEnabled) return@setOnLongClickListener false
                if (!leadingPress) onMenuAnchor(button, id, touchOrigin)
                callback(id, if (leadingPress) "select" else "long-press")
                true
            }
            button.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (button.isEnabled) info.addAction(AccessibilityNodeInfo.AccessibilityAction(action, label))
                }
                override fun performAccessibilityAction(host: View, requested: Int, args: Bundle?): Boolean {
                    val callback = dispatch ?: return false
                    if (!button.isEnabled) return false
                    if (requested != AccessibilityNodeInfo.ACTION_SELECT &&
                        requested != AccessibilityNodeInfo.ACTION_CLEAR_SELECTION)
                        return super.performAccessibilityAction(host, requested, args)
                    if (requested != action) return false
                    callback(id, "select")
                    return true
                }
            }
        }

        private fun unlisten() {
            leadingPress = false
            touchOrigin = null
            button.cancelLongPress()
            button.setOnTouchListener(null)
            button.setOnLongClickListener(null)
            button.isLongClickable = false
            button.accessibilityDelegate = null
        }

        fun close() {
            dispatch = null
            unlisten()
            button.isLongClickable = originalLongClickable
            button.setCompoundDrawablesRelative(drawables[0], drawables[1], drawables[2], drawables[3])
            button.isSelected = originalSelection
            button.gravity = gravity
            button.textAlignment = alignment
        }
    }
}
