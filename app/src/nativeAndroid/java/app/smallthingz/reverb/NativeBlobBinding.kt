package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import app.smallthingz.nativecomponents.reverb.HomeRangeRootGeometry
import app.smallthingz.nativecomponents.reverb.HomeBufferMotion as Motion
import android.view.Choreographer
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import java.io.Closeable

private fun ReverbService.BufferSlot.motionSlot() = when (this) {
    ReverbService.BufferSlot.ONE_SHOT -> Motion.ONE_SHOT
    ReverbService.BufferSlot.LOOPING -> Motion.LOOPING
}

private fun bufferSlot(slot: Int) = when (slot) {
    Motion.ONE_SHOT -> ReverbService.BufferSlot.ONE_SHOT
    Motion.LOOPING -> ReverbService.BufferSlot.LOOPING
    else -> error("Invalid Home motion slot: $slot")
}

/** Shared by one activity's Home service owner and retained renderer. All methods run on the UI thread. */
internal class NativeBlobBinding(
    private val activity: ComponentActivity,
    private val geometryRoot: () -> View? = { null },
) {
    private val owner = CaptureServiceUiOwner()
    private val audition = NativeBlobAudition()
    private var view: NativeMeasuredBlob? = null
    private var recorder: ReverbService? = null
    private var slot: ReverbService.BufferSlot? = null
    private var generation = Long.MIN_VALUE
    private var swipeSurface: View? = null
    val trackingHomeSwipe get() = view?.trackingHomeSwipe == true
    private var mountedId = ""
    private var recording = false
    private var full = false
    private var bufferEnabled = false
    private var auditionSlot: ReverbService.BufferSlot? = null
    private var lease: Closeable? = null

    private var selectedBuffer = ReverbService.BufferSlot.ONE_SHOT
    private var saving = false
    private val motion = Motion.create(selectedBuffer.motionSlot())
    val renderedBuffer get() = bufferSlot(Motion.renderedBuffer(motion))
    val bufferSettled get() = Motion.settled(motion)
    var onRenderedBufferChanged: (() -> Unit)? = null
    var onBufferPose: ((ReverbService.BufferSlot, Float, Float) -> Unit)? = null
    private var presentedBuffer = selectedBuffer
    private var swiping = false
    private var framePending = false
    var onBufferSelectionCommitted: ((ReverbService.BufferSlot) -> Unit)? = null
    private val frames = Choreographer.getInstance()
    private val frame = Choreographer.FrameCallback { time ->
        framePending = false
        val commit = Motion.frame(motion, time, durationScale())
        renderBufferPose()
        if (commit != Motion.NONE) {
            val slot = bufferSlot(commit)
            onBufferSelectionCommitted?.invoke(slot)
            // Home synchronously publishes its selected slot on acceptance.
            if (selectedBuffer != slot) resetMotion()
        }
        scheduleMotion()
    }

    private fun durationScale() = android.provider.Settings.Global.getFloat(activity.contentResolver,
        android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

    fun bindBufferSelection(selectedBuffer: ReverbService.BufferSlot, isSaving: Boolean) {
        val retirePointer = this.selectedBuffer != selectedBuffer || saving != isSaving
        this.selectedBuffer = selectedBuffer
        saving = isSaving
        if (view?.mounted != true && !Motion.running(motion)) Motion.reset(motion, selectedBuffer.motionSlot())
        Motion.bind(motion, selectedBuffer.motionSlot(), isSaving, durationScale())
        // Install the new motion owner before cancelling the previous physical stream.
        if (retirePointer) view?.cancelGesture()
        renderBufferPose()
        scheduleMotion()
    }

    fun requestBufferSelection(next: ReverbService.BufferSlot): Boolean {
        if (view?.mounted != true) return false
        Motion.requestSelection(motion, next.motionSlot(), durationScale())
        renderBufferPose()
        scheduleMotion()
        return true
    }

    private fun renderBufferPose() {
        val degrees = Motion.degrees(motion)
        val depth = Motion.depthScale(motion)
        view?.setBufferPose(degrees, depth)
        onBufferPose?.invoke(renderedBuffer, degrees, depth)
        if (renderedBuffer != presentedBuffer) {
            presentedBuffer = renderedBuffer
            onRenderedBufferChanged?.invoke()
        }
    }

    private fun scheduleMotion() {
        val target = view ?: return
        if (Motion.running(motion) && !framePending && target.mounted && target.isShown && target.hasWindowFocus()) {
            framePending = true
            frames.postFrameCallback(frame)
        }
    }

    private fun suspendFrames() {
        if (framePending) frames.removeFrameCallback(frame)
        framePending = false
    }

    private fun resetMotion() {
        suspendFrames()
        swiping = false
        Motion.reset(motion, selectedBuffer.motionSlot())
        renderBufferPose()
    }

    init {
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { view?.cancelGesture(); resetMotion() }
        })
    }

    fun captureOpeningSource(): NativeHomeRangeSource? {
        val blob = view ?: return null
        if (!blob.isAttachedToWindow || !blob.isShown) return null
        val radius = blob.measuredBaseRadius()
        if (radius <= 0f) return null
        val root = geometryRoot()
        val capturedGeometry = root?.let { HomeRangeRootGeometry.Capture.from(blob, it) }
        val location = IntArray(2)
        blob.getLocationInWindow(location)
        val cx = location[0] + (blob.width + blob.paddingLeft - blob.paddingRight) * .5f
        val cy = location[1] + (blob.height + blob.paddingTop - blob.paddingBottom) * .5f
        if (view !== blob || !blob.isAttachedToWindow || !blob.isShown) return null
        val geometry = capturedGeometry.takeIf { geometryRoot() === root && it?.window == blob.windowToken }
        return NativeHomeRangeSource(cx, cy, radius, blob.windowToken, geometry)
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
            if (!swiping) view?.cancelGesture()
            retire()
            recorder = service
            slot = active
            this.generation = generation
        }
        if (!swiping && this.auditionSlot != auditionSlot) view?.cancelGesture()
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

    /** Certifies the direct layer order without lending any of the owned views. */
    fun ownsSavingLayers(layers: FrameLayout, content: FrameLayout, fields: FrameLayout,
                         id: String, receiptCard: View?, requireMountedBlob: Boolean): Boolean {
        if (id != "home.capture.one" && id != "home.capture.loop") return false
        val blob = view
        val swipe = swipeSurface
        if (blob == null && (requireMountedBlob || swipe != null || receiptCard != null)) return false
        if (blob != null && (mountedId != id || !blob.isAttachedToWindow)) return false
        fun stationary(child: View): Boolean = child.matrix.isIdentity &&
            child.translationX == 0f && child.translationY == 0f &&
            child.elevation == 0f && child.translationZ == 0f && child.scrollX == 0 && child.scrollY == 0
        fun at(index: Int, child: View): Boolean =
            child.parent === layers && layers.getChildAt(index) === child && stationary(child)
        if (!stationary(layers) || content.left != 0 || content.top != 0 || fields.left != 0 || fields.top != 0) return false
        var index = 0
        if (blob != null && !at(index++, blob)) return false
        if (swipe != null && !at(index++, swipe)) return false
        if (receiptCard != null && !at(index++, receiptCard)) return false
        return at(index++, content) && at(index, fields) && layers.childCount == index + 1
    }

    fun mount(layer: FrameLayout, item: NativeItem, left: Int, top: Int, right: Int, bottom: Int,
              dark: Boolean, dispatch: (String, String) -> Unit) =
        mount(layer, item, left, top, right, bottom, dark, Rect(left, top, right, bottom), dispatch)

    fun mount(layer: FrameLayout, item: NativeItem, left: Int, top: Int, right: Int, bottom: Int,
              dark: Boolean, swipeBounds: Rect, dispatch: (String, String) -> Unit) {
        val target = view ?: NativeMeasuredBlob(activity).also {
            view = it
            it.isFocusable = true
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            it.onPresentationChanged = {
                sync()
                if (it.mounted && it.hasWindowFocus() && it.isShown) scheduleMotion()
                else suspendFrames()
            }
            layer.addView(it, 0)
        }
        val expanded = swipeBounds.left != left || swipeBounds.top != top ||
            swipeBounds.right != right || swipeBounds.bottom != bottom
        if (expanded) {
            val surface = swipeSurface ?: View(activity).also { surface ->
                swipeSurface = surface
                surface.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                // One stationary input surface keeps both fingers in the same Android stream
                // when one lands on the blob and the other lands elsewhere in the swipe body.
                surface.setOnTouchListener { _, event ->
                    target.onSwipeSurfaceTouch(event, (surface.left - target.left).toFloat(), (surface.top - target.top).toFloat())
                }
                layer.addView(surface, layer.indexOfChild(target) + 1)
            }
            val bounds = surface.layoutParams as FrameLayout.LayoutParams
            if (bounds.width != swipeBounds.width() || bounds.height != swipeBounds.height() ||
                bounds.leftMargin != swipeBounds.left || bounds.topMargin != swipeBounds.top) {
                bounds.gravity = Gravity.LEFT or Gravity.TOP
                bounds.width = swipeBounds.width()
                bounds.height = swipeBounds.height()
                bounds.leftMargin = swipeBounds.left
                bounds.topMargin = swipeBounds.top
                surface.layoutParams = bounds
            }
        } else {
            swipeSurface?.let(layer::removeView)
            swipeSurface = null
        }
        if (!swiping && (mountedId != item.id || target.isClickable != item.enabled)) target.cancelGesture()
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
        target.onBufferDragStart = {
            swiping = true
            Motion.dragStarted(motion)
            renderBufferPose()
        }
        target.onBufferDragDelta = { amount ->
            Motion.dragged(motion, amount, (swipeSurface ?: target).width.toFloat())
            renderBufferPose()
        }
        target.onBufferDragFinish = { cancelled ->
            swiping = false
            if (cancelled) Motion.dragCancelled(motion, durationScale()) else Motion.dragEnded(motion, durationScale())
            renderBufferPose()
            scheduleMotion()
        }
        target.setBufferPose(Motion.degrees(motion), Motion.depthScale(motion))
        scheduleMotion()
        target.bindHomeMaterial(dark, full, !recording, bufferEnabled || full)
        sync()
    }

    fun unmount() {
        val old = view ?: return
        old.cancelGesture()
        resetMotion()
        old.bindCaptureAction(null)
        old.onPresentationChanged = null
        retire()
        view = null
        mountedId = ""
        swipeSurface?.let { (it.parent as? FrameLayout)?.removeView(it) }
        swipeSurface = null
        (old.parent as? FrameLayout)?.removeView(old)
    }
}
