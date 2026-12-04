package app.smallthingz.reverb

import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.smallthingz.reverb.nativeui.NativeMeasuredBlob
import java.io.Closeable

/** Shared by one activity's Home service owner and retained renderer. All methods run on the UI thread. */
internal class NativeBlobBinding(private val activity: ComponentActivity) {
    private val owner = CaptureServiceUiOwner()
    private val audition = NativeBlobAudition()
    private var view: NativeMeasuredBlob? = null
    private var recorder: ReverbService? = null
    private var slot: ReverbService.BufferSlot? = null
    private var generation = Long.MIN_VALUE
    private var mountedId = ""
    private var recording = false
    private var full = false
    private var bufferEnabled = false
    private var auditionSlot: ReverbService.BufferSlot? = null
    private var lease: Closeable? = null

    init {
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) view?.cancelGesture()
        })
    }

    fun captureOpeningSource(): NativeHomeRangeSource? {
        val blob = view ?: return null
        if (!blob.isAttachedToWindow || !blob.isShown) return null
        val radius = blob.measuredBaseRadius()
        if (radius <= 0f) return null
        val location = IntArray(2)
        blob.getLocationInWindow(location)
        val cx = location[0] + (blob.width + blob.paddingLeft - blob.paddingRight) * .5f
        val cy = location[1] + (blob.height + blob.paddingTop - blob.paddingBottom) * .5f
        return NativeHomeRangeSource(cx, cy, radius, blob.windowToken)
    }

    fun hit(rawX: Float, rawY: Float): Boolean {
        val bounds = android.graphics.Rect()
        val blob = view ?: return false
        if (!blob.getLocalVisibleRect(bounds)) return false
        val origin = IntArray(2)
        blob.getLocationOnScreen(origin)
        bounds.offset(origin[0], origin[1])
        return bounds.contains(rawX.toInt(), rawY.toInt())
    }

    fun source(service: ReverbService?, active: ReverbService.BufferSlot?, generation: Long, filled: Boolean,
               bufferEnabled: Boolean, auditionSlot: ReverbService.BufferSlot?) {
        if (service !== recorder || active != slot || generation != this.generation) {
            view?.cancelGesture()
            retire()
            recorder = service
            slot = active
            this.generation = generation
        }
        if (this.auditionSlot != auditionSlot) view?.cancelGesture()
        this.auditionSlot = auditionSlot
        this.bufferEnabled = bufferEnabled
        full = filled
        sync()
    }

    private fun retire() {
        lease?.close()
        lease = null
        view?.submitFrame(0f, ReverbService.VisualizationFrame.EMPTY.bins, false)
    }

    private fun sync() {
        val target = view
        val service = recorder
        val expected = slot
        val matches = expected != null && mountedId == if (expected == ReverbService.BufferSlot.ONE_SHOT)
            "home.capture.one" else "home.capture.loop"
        if (target == null || service == null || !recording || !matches || !target.mounted ||
            !target.isShown || target.windowVisibility != View.VISIBLE || !target.hasWindowFocus()) {
            if (lease != null) retire()
            return
        }
        if (lease != null) return
        val callback = ReverbService.VisualizationCallback { frame ->
            if (target === view && recorder === service && slot == frame.bufferSlot && frame.captureCommandGeneration == generation)
                target.submitFrame(frame.activity, frame.bins, frame.silenceSuppressed)
        }
        lease = owner.visualizationLease(service, activity, target, callback, true) {
            target.submitFrame(0f, ReverbService.VisualizationFrame.EMPTY.bins, false)
        }
    }

    fun mount(layer: FrameLayout, item: NativeItem, left: Int, top: Int, right: Int, bottom: Int,
              dark: Boolean, dispatch: (String, String) -> Unit) {
        val target = view ?: NativeMeasuredBlob(activity).also {
            view = it
            it.isFocusable = true
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            it.onPresentationChanged = ::sync
            layer.addView(it, 0)
        }
        if (mountedId != item.id || target.isClickable != item.enabled) target.cancelGesture()
        mountedId = item.id
        recording = item.checked
        val width = right - left
        val height = bottom - top
        val params = target.layoutParams as FrameLayout.LayoutParams
        if (params.width != width || params.height != height || params.leftMargin != left || params.topMargin != top) {
            params.gravity = Gravity.LEFT or Gravity.TOP
            params.width = width
            params.height = height
            params.leftMargin = left
            params.topMargin = top
            target.layoutParams = params
        }
        target.contentDescription = listOf(item.label, item.value).filter(String::isNotBlank).joinToString(", ")
        target.bindCaptureAction(if (item.enabled) View.OnClickListener { dispatch(item.id, item.value) } else null)
        val displayed = if (item.id == "home.capture.one") ReverbService.BufferSlot.ONE_SHOT else ReverbService.BufferSlot.LOOPING
        target.onAudition = if (auditionSlot != displayed) null else { position, time ->
            if (auditionSlot == displayed && target.hasWindowFocus() && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                recorder?.let { audition.seek(it, displayed, position, time) }
        }
        target.onAuditionEnd = audition::cancel
        target.onSeekRelease = { start, end ->
            val forward = (end < start) != (target.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            dispatch(if (forward) "home.select.loop" else "home.select.one", "")
        }
        val colors = blobColors(dark, full)
        target.setMaterial(colors[0], colors[1], colors[2], !recording, bufferEnabled || full)
        sync()
    }

    fun unmount() {
        val old = view ?: return
        old.cancelGesture()
        old.onPresentationChanged = null
        retire()
        view = null
        mountedId = ""
        (old.parent as? FrameLayout)?.removeView(old)
    }

    private fun blobColors(dark: Boolean, filled: Boolean): IntArray {
        return if (Build.VERSION.SDK_INT >= 34) {
            intArrayOf(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light,
                if (dark) android.R.color.system_tertiary_dark else android.R.color.system_tertiary_light,
                if (filled && dark) android.R.color.system_primary_container_dark
                else if (filled) android.R.color.system_primary_container_light
                else if (dark) android.R.color.system_surface_container_highest_dark
                else android.R.color.system_surface_container_highest_light).map(activity::getColor).toIntArray()
        } else if (Build.VERSION.SDK_INT >= 31) {
            intArrayOf(if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600,
                if (dark) android.R.color.system_accent3_200 else android.R.color.system_accent3_600,
                if (filled && dark) android.R.color.system_accent1_700 else if (filled) android.R.color.system_accent1_100
                else if (dark) android.R.color.system_neutral2_600 else android.R.color.system_neutral2_100)
                .map(activity::getColor).toIntArray().also {
                    if (dark && !filled) it[2] = android.content.res.ColorStateList.valueOf(it[2]).withLStar(22f).defaultColor
                }
        } else if (dark) intArrayOf(0xffd0bcff.toInt(), 0xffefb8c8.toInt(), if (filled) 0xff4f378b.toInt() else 0xff36343b.toInt())
        else intArrayOf(0xff6750a4.toInt(), 0xff7d5260.toInt(), if (filled) 0xffeaddff.toInt() else 0xffe6e0e9.toInt())
    }
}
