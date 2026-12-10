package app.smallthingz.reverb

import android.view.View

/** A manual expansion can start ordinary service playback once, on its physical range slot. */
internal class NativeLibraryAttachPlayback {
    private var pending: View.OnAttachStateChangeListener? = null
    private var target: View? = null

    fun arm(view: View, onFirstAttachment: () -> Unit) {
        retire()
        val grant = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (pending !== this || target !== v) return
                retire()
                onFirstAttachment()
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        pending = grant
        target = view
        view.addOnAttachStateChangeListener(grant)
        if (view.isAttachedToWindow) grant.onViewAttachedToWindow(view)
    }

    fun retire() {
        pending?.let { target?.removeOnAttachStateChangeListener(it) }
        target = null
        pending = null
    }
}
