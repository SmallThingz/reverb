package app.smallthingz.reverb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import java.nio.ByteBuffer

/** A single owner for the samples, selected interval and transport cursor. */
internal class NativeLibraryRangeView(context: Context, private val select: (Float, Float) -> Unit) : View(context), AutoCloseable {
    private val handle = run {
        ReverbAndroidRuntime.ensureLoaded()
        NativeLibraryRaster.create()
    }
    private var closed = false
    private var bitmap: Bitmap? = null
    private var pixels: ByteBuffer? = null
    private val target = Rect()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var identity: Any? = null
    private var transport = 0L
    private var downAt = 0f

    init {
        contentDescription = context.getString(R.string.range_export_duration)
        isClickable = true
        // The adjacent labelled editors also expose exact seek/start/end positions.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun samples(coarse: FloatArray, detail: FloatArray) {
        if (!closed) NativeLibraryRaster.waveform(handle, coarse, detail)
    }

    fun bind(duration: Int, start: Int, end: Int, anchor: PlaybackPositionAnchor?) {
        if (closed) return
        if (anchor != null && identity != anchor.transportIdentity) {
            identity = anchor.transportIdentity
            transport++
        }
        NativeLibraryRaster.bind(handle, duration, start, end, if (anchor == null) 0 else transport,
            anchor?.epoch ?: 0, anchor?.positionMillis ?: 0, anchor?.sampledAtElapsedRealtimeMillis ?: 0,
            anchor?.playing ?: false, anchor?.startMillis ?: 0, anchor?.endMillis ?: 0)
        invalidate()
    }

    private fun themeColor(attr: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId != 0) context.getColorStateList(value.resourceId).defaultColor else value.data
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (closed || width <= 0 || height <= 0) return
        val scale = minOf(1.0, 8192.0 / width, 1024.0 / height,
            kotlin.math.sqrt(2_097_152.0 / width / height))
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        var image = bitmap
        if (image == null || image.width != w || image.height != h) {
            image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = image
            pixels = ByteBuffer.allocateDirect(image.byteCount)
        }
        val buffer = checkNotNull(pixels)
        val advance = NativeLibraryRaster.draw(handle, buffer, w, h, resources.displayMetrics.density * scale.toFloat(),
            SystemClock.elapsedRealtime(), themeColor(android.R.attr.textColorPrimary, -1),
            themeColor(android.R.attr.colorAccent, -1))
        buffer.rewind()
        image.copyPixelsFromBuffer(buffer)
        target.set(0, 0, width, height)
        canvas.drawBitmap(image, null, target, paint)
        if (advance && isAttachedToWindow && isShown && windowVisibility == VISIBLE) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || closed || width <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> downAt = event.x
            MotionEvent.ACTION_UP -> {
                performClick()
                // Commit on release. A scrolling parent can cancel without changing playback.
                select((event.x / width).coerceIn(0f, 1f), (downAt / width).coerceIn(0f, 1f))
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun close() {
        if (closed) return
        closed = true
        NativeLibraryRaster.release(handle)
        pixels = null
        bitmap = null
    }
}
