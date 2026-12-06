package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.nativecomponents.reverb.NativeLibraryWaveformInput
import app.smallthingz.nativecomponents.reverb.NativeLibraryWaveformMotion
import app.smallthingz.nativecomponents.reverb.WaveformTrimHost
import app.smallthingz.nativecomponents.reverb.HomeRangeEndpointGeometry
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.TypedValue
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import app.smallthingz.nativecomponents.reverb.NativeLibraryRaster.INSTANCE as raster
import app.smallthingz.nativecomponents.reverb.RangeLayers.INSTANCE as layers
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A single owner for the samples, selected interval and transport cursor. */
internal class NativeLibraryRangeView(
    context: Context,
    private val beginGesture: (Float, Int) -> Unit,
    private val cancelGesture: () -> Unit,
    private val finishGesture: (Float) -> Unit,
    private val onUnavailable: () -> Unit = {},
) : View(context), AutoCloseable, HomeRangeEndpointGeometry, WaveformTrimHost {
    private val handle = run {
        ReverbAndroidRuntime.ensureLoaded()
        raster.create()
    }
    private var closed = false
    var hostResumed = true
        private set
    // A Library card is painted in the scene underneath the full-window input layer.
    // Its measured inset supplies the horizontal clip when there is no card ViewGroup.
    override var trimCardInsetPx: Int? = null
    private var waveformInput: NativeLibraryWaveformInput<NativeLibraryRangeView>? = null
    var timeReadout: LibraryTimeReadout? = null
    private var touchPointer = MotionEvent.INVALID_POINTER_ID
    private var bitmap: Bitmap? = null
    private val geometry = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG)
    private val themeValue = TypedValue()
    private var ink = 0
    private var accent = 0
    private var bodyDirty = true
    private var rasterDensity = 0f
    private var rangeStart = Float.NaN
    private var rangeEnd = Float.NaN
    private var samplesRetired = false
    private var uploadPending = false
    private var lastCoarse: FloatArray? = null
    private var lastDetail: FloatArray? = null
    private var coarseBuiltCount = 0
    private var detailBuiltCount = 0
    private var waveformMotion: NativeLibraryWaveformMotion? = null
    private val target = Rect()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var identity: Any? = null
    private var transport = 0L
    private var libraryDisplayBound = false
    private var lastOwnerMode = 0

    init {
        contentDescription = context.getString(R.string.range_export_duration)
        isClickable = true
        // The adjacent labelled editors also expose exact seek/start/end positions.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun endpointDragWidthPixels(): Float {
        val controls = nativeHomeTimelineControls(this)
        return if (controls != null) controls.timelineWidthPixels() else width.toFloat()
    }

    fun bindWaveformInput(trimming: Boolean, begin: (Float, Int) -> Boolean, move: (Float) -> Unit,
                          finish: (Float, Boolean) -> Unit) {
        if (closed) return
        val owner = waveformInput ?: NativeLibraryWaveformInput(this, cancelGesture).also { waveformInput = it }
        owner.bind(trimming, begin, move, finish)
    }

    fun samples(coarse: FloatArray, detail: FloatArray) {
        if (closed || coarse.size !in 1..512 || detail.size !in 1..512) return
        if (coarse.contentEquals(lastCoarse) && detail.contentEquals(lastDetail)) return
        raster.waveform(handle, coarse, detail)
        samplesRetired = false
        lastCoarse = coarse.copyOf()
        lastDetail = detail.copyOf()
        bodyDirty = true
        invalidate()
    }

    fun waveformProgress(coarse: FloatArray, coarseBuilt: Int, detail: FloatArray, detailBuilt: Int,
                         loading: Boolean, morphStarted: Boolean) {
        if (closed || coarse.size !in 1..512 || detail.size !in 1..512 ||
            coarseBuilt !in 0..coarse.size || detailBuilt !in 0..detail.size) return
        if (!loading && !morphStarted && coarseBuilt == 0 && detailBuilt == 0) {
            // Revoked catalog proof discards even a partial reveal and its queued callback.
            waveformMotion?.close()
            waveformMotion = null
            if (lastDetail != null && !samplesRetired) layers.retireWaveform(handle)
            lastCoarse = null
            lastDetail = null
            coarseBuiltCount = 0
            detailBuiltCount = 0
            uploadPending = false
            samplesRetired = false
            bodyDirty = true
            invalidate()
            return
        }
        val motion = waveformMotion ?: NativeLibraryWaveformMotion { morph, coarseFraction, detailFraction, phase ->
            layers.motion(handle, morph, coarseFraction, detailFraction, phase)
            bodyDirty = true
            invalidate()
        }.also { waveformMotion = it }
        syncWaveformMotion()
        if (coarseBuiltCount != coarseBuilt || detailBuiltCount != detailBuilt ||
            !coarse.contentEquals(lastCoarse) || !detail.contentEquals(lastDetail)) {
            lastCoarse = coarse.copyOf()
            lastDetail = detail.copyOf()
            coarseBuiltCount = coarseBuilt
            detailBuiltCount = detailBuilt
            // Multiple progress deliveries before a draw need only upload the latest snapshot.
            uploadPending = true
            bodyDirty = true
            invalidate()
        }
        motion.bind(coarseBuilt.toFloat() / coarse.size, detailBuilt.toFloat() / detail.size, loading, morphStarted)
    }

    private fun syncWaveformMotion() {
        waveformMotion?.setPresentationActive(!closed && hostResumed && isAttachedToWindow && isShown && windowVisibility == VISIBLE)
    }

    // Home and the legacy raster-composition control do not have a Library screen owner.
    fun bind(duration: Int, start: Int, end: Int, anchor: PlaybackPositionAnchor?) =
        bindRange(duration, start, end, anchor, 0)

    fun bindLibrary(duration: Int, start: Int, end: Int, anchor: PlaybackPositionAnchor?, trim: Boolean) =
        bindRange(duration, start, end, anchor, if (trim) 2 else 1)

    private fun bindRange(duration: Int, start: Int, end: Int, anchor: PlaybackPositionAnchor?, mode: Int) {
        if (closed) return
        // Each range owns a single immutable recording revision and renderer handle. Null
        // removes the visible anchor but must not reset the preceding non-null owner/order.
        if (anchor != null && (identity != anchor.transportIdentity || lastOwnerMode != mode)) {
            lastOwnerMode = mode
            identity = anchor.transportIdentity
            transport++
        }
        val lower = start.coerceIn(0, duration.coerceAtLeast(0))
        val upper = end.coerceIn(lower, duration.coerceAtLeast(0))
        val total = duration.coerceAtLeast(1).toFloat()
        if (rangeStart != lower / total || rangeEnd != upper / total) bodyDirty = true
        rangeStart = lower / total
        rangeEnd = upper / total
        if (mode == 0 || hostResumed) refreshPalette()
        if (mode != 0) {
            libraryDisplayBound = true
            layers.bindDisplay(handle, duration, start, end, if (anchor == null) 0 else transport,
                anchor?.epoch ?: 0, anchor?.positionMillis ?: 0, anchor?.sampledAtElapsedRealtimeMillis ?: 0,
                anchor?.playing ?: false, anchor?.startMillis ?: 0, anchor?.endMillis ?: 0,
                hostResumed, SystemClock.elapsedRealtime())
        } else raster.bind(handle, duration, start, end, if (anchor == null) 0 else transport,
            anchor?.epoch ?: 0, anchor?.positionMillis ?: 0, anchor?.sampledAtElapsedRealtimeMillis ?: 0,
            anchor?.playing ?: false, anchor?.startMillis ?: 0, anchor?.endMillis ?: 0)
        if (hostResumed) invalidate()
    }

    private fun themeColor(attr: Int, fallback: Int): Int {
        val value = themeValue
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId != 0) context.getColorStateList(value.resourceId).defaultColor else value.data
    }

    private fun refreshPalette() {
        val primary = themeColor(android.R.attr.textColorPrimary, -1)
        val highlight = themeColor(android.R.attr.colorAccent, -1)
        if (primary != ink || highlight != accent) bodyDirty = true
        ink = primary
        accent = highlight
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshPalette()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        waveformInput?.syncHalo()
        syncWaveformMotion()
        refreshPalette()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            waveformMotion?.setPresentationActive(false)
            retireBody()
        } else syncWaveformMotion()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncWaveformMotion()
        if (visibility != VISIBLE && isAttachedToWindow) cancelInput()
    }

    override fun setEnabled(enabled: Boolean) {
        if (!enabled && isEnabled && isAttachedToWindow) cancelInput()
        super.setEnabled(enabled)
    }

    private fun retireBody() {
        cancelInput()
        bitmap = null
        bodyDirty = true
        if (!closed && !samplesRetired && lastDetail != null) {
            layers.retireWaveform(handle)
            samplesRetired = true
        }
    }

    override fun onDetachedFromWindow() {
        timeReadout?.unbind()
        waveformInput?.detachHalo()
        waveformMotion?.setPresentationActive(false)
        retireBody()
        super.onDetachedFromWindow()
    }

    fun setResumed(resumed: Boolean) {
        if (closed || hostResumed == resumed) return
        hostResumed = resumed
        if (libraryDisplayBound) layers.displayActive(handle, resumed, SystemClock.elapsedRealtime())
        syncWaveformMotion()
        if (resumed) invalidate() else cancelInput()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (closed || width <= 0 || height <= 0) return
        val scale = minOf(minOf(1.0, 8192.0 / width, 1024.0 / height),
            kotlin.math.sqrt(2_097_152.0 / width / height))
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        var image = bitmap
        if (image == null || image.width != w || image.height != h) {
            image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = image
            bodyDirty = true
        }
        val density = resources.displayMetrics.density
        val scaledDensity = density * scale.toFloat()
        if (bodyDirty || scaledDensity != rasterDensity) {
            if (samplesRetired || uploadPending) {
                val coarse = checkNotNull(lastCoarse)
                val detail = checkNotNull(lastDetail)
                if (waveformMotion == null) raster.waveform(handle, coarse, detail)
                else layers.progress(handle, coarse, coarseBuiltCount, detail, detailBuiltCount)
                samplesRetired = false
                uploadPending = false
            }
            try {
                val pixels = layers.body(handle, w, h, scaledDensity, ink, accent) ?: return
                image.copyPixelsFromBuffer(pixels)
            } finally {
                layers.releaseBody(handle)
            }
            bodyDirty = false
            rasterDensity = scaledDensity
        }
        target.set(0, 0, width, height)
        canvas.drawBitmap(image, null, target, paint)
        val sampledAt = SystemClock.elapsedRealtime()
        val tint = layers.line(handle, geometry, width, height, density, sampledAt, ink)
        if (tint != 0) {
            marker.color = tint
            marker.strokeWidth = geometry.getFloat(12)
            val x = geometry.getFloat(0)
            canvas.drawLine(x, geometry.getFloat(4), x, geometry.getFloat(8), marker)
            if (hostResumed && isAttachedToWindow && isShown && windowVisibility == VISIBLE &&
                layers.needsFrameAfterDraw(handle, sampledAt, SystemClock.elapsedRealtime())) postInvalidateOnAnimation()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (closed || !hostResumed || !isEnabled || !isAttachedToWindow || !isShown || windowVisibility != VISIBLE || width <= 0) {
            cancelTouch()
            return false
        }
        waveformInput?.let { return it.touch(event) }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.pointerCount != 1 ||
                    (event.isFromSource(InputDevice.SOURCE_MOUSE) && event.buttonState != MotionEvent.BUTTON_PRIMARY)) {
                    cancelTouch()
                    return false
                }
                touchPointer = event.getPointerId(0)
                beginGesture((event.getX(0) / width).coerceIn(0f, 1f), width)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == touchPointer) cancelTouch()
            }
            MotionEvent.ACTION_UP -> {
                if (event.getPointerId(0) != touchPointer || event.flags and MotionEvent.FLAG_CANCELED != 0) {
                    cancelTouch()
                    return true
                }
                touchPointer = MotionEvent.INVALID_POINTER_ID
                finishGesture((event.getX(0) / width).coerceIn(0f, 1f))
                performClick()
            }
            MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
        return true
    }

    private fun cancelTouch() {
        waveformInput?.let { it.cancel(); return }
        touchPointer = MotionEvent.INVALID_POINTER_ID
        cancelGesture()
    }

    private fun cancelInput() {
        cancelTouch()
        onUnavailable()
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun close() {
        if (closed) return
        closed = true
        timeReadout?.unbind()
        timeReadout = null
        waveformInput?.detachHalo()
        waveformMotion?.close()
        cancelInput()
        raster.release(handle)
        lastCoarse = null
        lastDetail = null
        bitmap = null
    }
}
