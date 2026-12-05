package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.TrimAccessibility
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Window-scoped accessibility metadata for the renderer's stock EditText. */
internal class NativeFieldValidation private constructor(
    private var label: String,
    private var error: String?,
    progress: TrimAccessibility?,
) : View.AccessibilityDelegate(), View.OnAttachStateChangeListener {
    private var boundary = WeakReference(progress)

    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.hintText = label
        info.error = error
        info.isContentInvalid = error != null
        if (host.isEnabled) boundary.get()?.populate(info)
    }

    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
        val progress = boundary.get()
        if (action == android.R.id.accessibilityActionSetProgress && progress != null) {
            return host.isEnabled && host.isAttachedToWindow && host.isShown && progress.perform(args)
        }
        return super.performAccessibilityAction(host, action, args)
    }

    override fun onViewAttachedToWindow(view: View) {
        view.accessibilityDelegate = this
    }

    override fun onViewDetachedFromWindow(view: View) {
        view.accessibilityDelegate = null
    }

    companion object {
        private val owners = WeakHashMap<EditText, NativeFieldValidation>()

        fun bind(editor: EditText, label: String, error: String?, trimBoundaryProgress: TrimAccessibility? = null) {
            val owner = owners[editor]
            if (owner == null) {
                val binding = NativeFieldValidation(label, error, trimBoundaryProgress)
                owners[editor] = binding
                editor.addOnAttachStateChangeListener(binding)
                if (editor.isAttachedToWindow) binding.onViewAttachedToWindow(editor)
            } else {
                val changed = owner.label != label || owner.error != error || owner.boundary.get() != trimBoundaryProgress
                if (owner.boundary.get() !== trimBoundaryProgress) owner.boundary = WeakReference(trimBoundaryProgress)
                if (!changed) return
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
