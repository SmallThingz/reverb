package app.smallthingz.reverb.nativeui

import android.content.Context
import android.graphics.*
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.annotation.Keep
import app.smallthingz.reverb.ReverbAndroidRuntime
import kotlin.math.abs

@Keep
internal class NativeMeasuredBlob(context: Context) : View(context) {
    private external fun shape(size: Float, compact: Boolean, visuallyEnabled: Boolean, activity: Float, bins: FloatArray, points: FloatArray)
    private val bins = FloatArray(8)
    private val points = FloatArray(128)
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var primary = Color.WHITE
    private var tertiary = Color.WHITE
    private var tint = Color.GRAY
    private var compact = true
    private var visuallyEnabled = true
    private var activity = 0f
    private var suppressed = false
    private var shapeDirty = true
    private var paintDirty = true
    private var lastSize = -1
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var pointer = -1
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var lastDragX = 0f
    var onBufferDragStart: (() -> Unit)? = null
    var onBufferDragDelta: ((Float) -> Unit)? = null
    var onBufferDragFinish: ((cancelled: Boolean) -> Unit)? = null
    private val flipCamera = Camera()
    private var flipDegrees = 0f
    private var depthScale = 1f

    fun setBufferPose(degrees: Float, scale: Float) {
        if (degrees == flipDegrees && scale == depthScale) return
        flipDegrees = degrees
        depthScale = scale
        invalidate()
    }

    var onSeek: ((Float) -> Unit)? = null

    private var auditioning = false
    var onAudition: ((Float, Long) -> Unit)? = null
    var onAuditionEnd: (() -> Unit)? = null
    var onSeekRelease: ((Float, Float) -> Unit)? = null
    var mounted = false
        private set
    var onPresentationChanged: (() -> Unit)? = null

    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) cancelGesture()
        onPresentationChanged?.invoke()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture()
        onPresentationChanged?.invoke()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        mounted = true
        onPresentationChanged?.invoke()
    }

    override fun onDetachedFromWindow() {
        mounted = false
        cancelGesture()
        super.onDetachedFromWindow()
        onPresentationChanged?.invoke()
    }

    override fun onCancelPendingInputEvents() {
        super.onCancelPendingInputEvents()
        cancelGesture()
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        if (!hasCapture) cancelGesture()
    }

    fun setMaterial(primary: Int, tertiary: Int, compactTint: Int, compact: Boolean, visuallyEnabled: Boolean = true) {
        if (this.primary == primary && this.tertiary == tertiary && tint == compactTint && this.compact == compact &&
            this.visuallyEnabled == visuallyEnabled) return
        this.primary = primary
        this.tertiary = tertiary
        tint = compactTint
        this.visuallyEnabled = visuallyEnabled
        this.compact = compact
        shapeDirty = true
        paintDirty = true
        invalidate()
    }

    fun submitFrame(activity: Float, bins: FloatArray, silenceSuppressed: Boolean) {
        fun unit(x: Float) = if (x.isFinite()) x.coerceIn(0f, 1f) else 0f
        val level = unit(activity)
        var changed = this.activity != level
        this.activity = level
        for (i in this.bins.indices) {
            val next = unit(bins.getOrElse(i) { 0f })
            changed = changed || this.bins[i] != next
            this.bins[i] = next
        }
        if (suppressed != silenceSuppressed) {
            suppressed = silenceSuppressed
            paintDirty = true
            changed = true
        }
        if (changed && !compact) {
            shapeDirty = true
            if (mounted && isShown && hasWindowFocus() && windowVisibility == VISIBLE) postInvalidateOnAnimation()
        }
    }

    private fun muted(color: Int): Int {
        val luminance = Color.red(color) * .2126f + Color.green(color) * .7152f + Color.blue(color) * .0722f
        fun channel(value: Int) = ((.58f * value + .42f * luminance) * .72f + .5f).toInt()
        return Color.rgb(channel(Color.red(color)), channel(Color.green(color)), channel(Color.blue(color)))
    }

    private fun activeShader(size: Int): Shader {
        // The large material runs from lower left to upper right around the measured center.
        val axisX = size * .9f / 1.1125f
        val axisY = -size * .55f / 1.1125f
        fun gradient(start: Int, end: Int) = LinearGradient(-.46f * axisX, -.46f * axisY,
            .54f * axisX, .54f * axisY, start, end, Shader.TileMode.CLAMP)
        val original = gradient(primary, tertiary)
        if (!suppressed) return original
        val edgeWeight = RadialGradient(0f, 0f, size * .23f, 0x59000000, Color.BLACK, Shader.TileMode.CLAMP)
        val silence = ComposeShader(gradient(muted(primary), muted(tertiary)), edgeWeight, PorterDuff.Mode.DST_IN)
        return ComposeShader(original, silence, PorterDuff.Mode.SRC_OVER)
    }

    /** Ask the same contour engine for the base radius without the directional band folds. */
    fun measuredBaseRadius(): Float {
        val size = minOf(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom)
        if (size <= 0) return 0f
        val circle = FloatArray(points.size)
        ReverbAndroidRuntime.ensureLoaded()
        shape(size.toFloat(), compact, visuallyEnabled, activity, FloatArray(bins.size), circle)
        return circle[0]
    }

    override fun onDraw(canvas: Canvas) {
        val w = width - paddingLeft - paddingRight
        val h = height - paddingTop - paddingBottom
        val size = minOf(w, h)
        if (size <= 0) return
        if (shapeDirty || size != lastSize) {
            ReverbAndroidRuntime.ensureLoaded()
            shape(size.toFloat(), compact, visuallyEnabled, activity, bins, points)
            path.rewind()
            path.moveTo(points[0], points[1])
            for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
            path.close()
            shapeDirty = false
        }
        if (paintDirty || size != lastSize) {
            paint.color = if (compact) tint else Color.WHITE
            paint.shader = if (compact) null else activeShader(size)
            paintDirty = false
        }
        lastSize = size
        canvas.save()
        canvas.translate(paddingLeft + w * .5f, paddingTop + h * .5f)
        if (flipDegrees != 0f || depthScale != 1f) {
            val metrics = resources.displayMetrics
            flipCamera.save()
            flipCamera.setLocation(0f, 0f, -24f * metrics.density)
            flipCamera.rotateY(-flipDegrees)
            flipCamera.applyToCanvas(canvas)
            flipCamera.restore()
            canvas.scale(1f, depthScale)
        }
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    fun bindCaptureAction(action: View.OnClickListener?) {
        setOnClickListener(action)
        isClickable = action != null
    }

    override fun performClick(): Boolean = isEnabled && isClickable && super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean = handleGesture(event, blobContact = true)

    fun onSwipeSurfaceTouch(event: MotionEvent): Boolean = handleGesture(event, blobContact = false)

    private fun handleGesture(event: MotionEvent, blobContact: Boolean): Boolean {
        if (!isEnabled) {
            cancelGesture()
            return false
        }
        if (onSeek == null && onSeekRelease == null && onBufferDragStart == null && onAudition == null) return super.onTouchEvent(event)
        if (event.flags and MotionEvent.FLAG_CANCELED != 0) {
            cancelGesture()
            return true
        }
        val mouse = event.isFromSource(InputDevice.SOURCE_MOUSE)
        fun fraction(x: Float) = ((x - paddingLeft) / (width - paddingLeft - paddingRight).coerceAtLeast(1)).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (mouse && event.buttonState != MotionEvent.BUTTON_PRIMARY) return false
                pointer = event.getPointerId(0)
                isPressed = blobContact && isClickable
                downX = event.x
                downY = event.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val i = event.findPointerIndex(pointer)
                if (i < 0) return true
                val x = event.getX(i)
                val dx = abs(x - downX)
                val dy = abs(event.getY(i) - downY)
                if (mouse && event.actionMasked == MotionEvent.ACTION_MOVE && event.buttonState != MotionEvent.BUTTON_PRIMARY ||
                    !dragging && dy > slop && dy > dx) {
                    cancelGesture()
                    return true
                }
                if (!dragging && dx > slop && dx >= dy) {
                    auditioning = blobContact && onAudition != null && event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                    isPressed = false
                    dragging = true
                    if (!auditioning) {
                        lastDragX = downX + if (x > downX) slop else -slop
                        onBufferDragStart?.invoke()
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) {
                    if (auditioning) {
                        if (event.actionMasked == MotionEvent.ACTION_MOVE) onAudition?.invoke(fraction(x), event.eventTime)
                    } else {
                        val amount = x - lastDragX
                        lastDragX = x
                        if (amount != 0f) onBufferDragDelta?.invoke(amount)
                        onSeek?.invoke(fraction(x))
                    }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val commit = dragging && !auditioning
                    val tap = !dragging && dx <= slop && dy <= slop
                    finishGesture(cancelled = false)
                    if (commit) onSeekRelease?.invoke(fraction(downX), fraction(x))
                    else if (blobContact && tap && isClickable) performClick()
                }
            }
            MotionEvent.ACTION_BUTTON_PRESS -> if (event.actionButton != MotionEvent.BUTTON_PRIMARY) cancelGesture()
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_POINTER_DOWN -> cancelGesture()
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) cancelGesture()
        }
        return true
    }

    fun cancelGesture() = finishGesture(cancelled = true)

    private fun finishGesture(cancelled: Boolean) {
        isPressed = false
        pointer = -1
        val wasSwiping = dragging && !auditioning
        if (auditioning) onAuditionEnd?.invoke()
        auditioning = false
        if (dragging) parent?.requestDisallowInterceptTouchEvent(false)
        dragging = false
        if (wasSwiping) onBufferDragFinish?.invoke(cancelled)
    }
}
