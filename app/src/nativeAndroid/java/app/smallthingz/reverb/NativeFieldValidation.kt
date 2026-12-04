package app.smallthingz.reverb

import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import java.util.WeakHashMap

/** Window-scoped accessibility metadata for the renderer's stock EditText. */
internal class NativeFieldValidation private constructor(
    private var label: String,
    private var error: String?,
) : View.AccessibilityDelegate(), View.OnAttachStateChangeListener {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.hintText = label
        info.error = error
        info.isContentInvalid = error != null
    }

    override fun onViewAttachedToWindow(view: View) {
        view.accessibilityDelegate = this
    }

    override fun onViewDetachedFromWindow(view: View) {
        view.accessibilityDelegate = null
    }

    companion object {
        private val owners = WeakHashMap<EditText, NativeFieldValidation>()

        fun bind(editor: EditText, label: String, error: String?) {
            val owner = owners[editor]
            if (owner == null) {
                val binding = NativeFieldValidation(label, error)
                owners[editor] = binding
                editor.addOnAttachStateChangeListener(binding)
                if (editor.isAttachedToWindow) binding.onViewAttachedToWindow(editor)
            } else if (owner.label == label && owner.error == error) {
                return
            } else {
                owner.label = label
                owner.error = error
            }
            if (editor.isAttachedToWindow) editor.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }

        fun release(editor: EditText) {
            val owner = owners.remove(editor) ?: return
            editor.removeOnAttachStateChangeListener(owner)
            if (editor.isAttachedToWindow) owner.onViewDetachedFromWindow(editor)
        }
    }
}
