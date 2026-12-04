package app.smallthingz.reverb

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/** Per-presentation bindings on the stock buttons mounted by Rust. */
internal class NativeLibraryRecordingRows {
    private val cleanup = mutableListOf<() -> Unit>()

    @SuppressLint("ClickableViewAccessibility")
    fun bind(button: Button, id: String, selected: Boolean, selectionLabel: String, dispatch: (String, String) -> Unit) {
        val gravity = button.gravity
        val alignment = button.textAlignment
        val wasSelected = button.isSelected
        val drawables = button.compoundDrawablesRelative
        val marker = if (selected) android.R.drawable.radiobutton_on_background
            else android.R.drawable.radiobutton_off_background
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(marker, 0, 0, 0)
        button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        button.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        button.isSelected = selected
        if (button.isEnabled) {
            var leadingPress = false
            button.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val fromStart = if (button.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                            button.width - event.x else event.x
                        leadingPress = fromStart < 48 * button.resources.displayMetrics.density
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> leadingPress = false
                }
                false
            }
            button.setOnLongClickListener {
                dispatch(id, if (leadingPress) "select" else "long-press")
                true
            }
            val action = if (selected) AccessibilityNodeInfo.ACTION_CLEAR_SELECTION else AccessibilityNodeInfo.ACTION_SELECT
            button.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(action, selectionLabel))
                }

                override fun performAccessibilityAction(host: View, requested: Int, args: Bundle?): Boolean {
                    if (requested != action) return super.performAccessibilityAction(host, requested, args)
                    dispatch(id, "select")
                    return true
                }
            }
        }
        cleanup += {
            button.setOnTouchListener(null)
            button.setOnLongClickListener(null)
            button.isLongClickable = false
            button.accessibilityDelegate = null
            button.setCompoundDrawablesRelative(drawables[0], drawables[1], drawables[2], drawables[3])
            button.isSelected = wasSelected
            button.gravity = gravity
            button.textAlignment = alignment
        }
    }

    fun clear() {
        cleanup.forEach { it() }
        cleanup.clear()
    }
}
