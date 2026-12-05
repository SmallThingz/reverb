package app.smallthingz.reverb

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.Keep
import java.lang.ref.WeakReference

/** The screen owns each view; the window supplies only its physical bounds and current parent. */
@Keep
internal object NativeLibraryRangeSlots {
    private val previewPlane = Any()
    fun markPreview(host: FrameLayout) { host.tag = previewPlane }
    private val ranges = mutableMapOf<String, WeakReference<NativeLibraryRangeView>>()
    fun published(id: String): NativeLibraryRangeView? = ranges[id]?.get()?.takeIf { it.tag == id }
    fun publish(id: String, view: NativeLibraryRangeView) { ranges[id] = WeakReference(view) }
    fun bindTimeReadout(id: String, contentHost: FrameLayout): NativeLibraryTimeReadout? {
        val view = ranges[id]?.get() ?: return null
        val rangePlane = view.parent as? FrameLayout ?: return null
        if (view.tag != id || !view.isAttachedToWindow || !contentHost.isAttachedToWindow ||
            rangePlane.parent !== contentHost.parent) return null
        return view.timeReadout?.also {
            it.bind(contentHost, contentHost.findViewWithTag(id + ".position"), contentHost.findViewWithTag(id + ".duration"))
        }
    }
    fun retire(id: String) {
        val view = ranges.remove(id)?.get() ?: return
        (view.parent as? ViewGroup)?.removeView(view)
    }

    @JvmStatic
    fun mount(host: FrameLayout, id: String, x: Int, y: Int, width: Int, height: Int) {
        if (host.tag === previewPlane) return
        val view = ranges[id]?.get() ?: return
        val bounds = FrameLayout.LayoutParams(width.coerceAtLeast(0), height.coerceAtLeast(0)).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
            leftMargin = x
            topMargin = y
        }
        if (view.parent === host) view.layoutParams = bounds else {
            (view.parent as? ViewGroup)?.removeView(view)
            host.addView(view, bounds)
        }
    }
}
