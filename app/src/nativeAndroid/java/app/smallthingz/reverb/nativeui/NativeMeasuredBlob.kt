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
    /** The panel may negotiate this contact until the horizontal detector claims it. */
    val trackingHomeSwipe get() = pointer != -1 && !dragging
    private var lastX = 0f
    private var pendingX = 0f
    private var threshold = 0f
    private var mouseButtons = 0
    private var fromBlob = false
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
        isFocusable = action != null
    }

    override fun performClick(): Boolean = isEnabled && isClickable && super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean = handleGesture(event, blobContact = true)

    fun onSwipeSurfaceTouch(event: MotionEvent, dx: Float, dy: Float): Boolean {
        val x = event.x + dx
        val y = event.y + dy
        return handleGesture(event, x >= 0f && x < width && y >= 0f && y < height, dx, dy)
    }

    private fun fraction(x: Float) =
        ((x - paddingLeft) / (width - paddingLeft - paddingRight).coerceAtLeast(1)).coerceIn(0f, 1f)

    private fun handleGesture(event: MotionEvent, blobContact: Boolean, dx: Float = 0f, dy: Float = 0f): Boolean {
        if (!isEnabled) {
            cancelGesture()
            return false
        }
        if (onSeek == null && onSeekRelease == null && onBufferDragStart == null && onAudition == null) return super.onTouchEvent(event)
        // A split, last-contact cancellation arrives as CANCEL. In a full POINTER_UP batch
        // an active horizontal drag can still follow a pressed finger on this same surface.
        val continuingDrag = event.actionMasked == MotionEvent.ACTION_POINTER_UP && dragging && !auditioning &&
            event.findPointerIndex(pointer) >= 0 && event.pointerCount > 1
        if (event.flags and MotionEvent.FLAG_CANCELED != 0 && !continuingDrag) {
            cancelGesture()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelGesture()
                val mouse = event.isFromSource(InputDevice.SOURCE_MOUSE) || event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
                if (mouse && event.buttonState == 0) return false
                mouseButtons = if (mouse) event.buttonState else 0
                threshold = if (mouse) slop / 144f else slop.toFloat()
                pointer = event.getPointerId(0)
                fromBlob = blobContact && (!mouse || mouseButtons == MotionEvent.BUTTON_PRIMARY)
                isPressed = fromBlob && isClickable
                downX = event.x + dx
                downY = event.y + dy
                lastX = downX
                pendingX = 0f
                // Receive the deciding MOVE even inside the renderer's scrolling viewport.
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                isPressed = false
                movePointer(event, dx, dy, up = false)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointer) {
                    val next = if (event.actionIndex == 0) 1 else 0
                    if (next >= event.pointerCount) cancelGesture() else {
                        pointer = event.getPointerId(next)
                        // The replacement's position is its origin, never physical travel.
                        lastX = event.getX(next) + dx
                    }
                } else movePointer(event, dx, dy, up = false)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP ->
                movePointer(event, dx, dy, up = event.actionMasked == MotionEvent.ACTION_UP)
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> cancelGesture()
        }
        return true
    }

    private fun movePointer(event: MotionEvent, dx: Float, dy: Float, up: Boolean) {
        val i = event.findPointerIndex(pointer)
        if (i < 0) {
            cancelGesture()
            return
        }
        if (!up && mouseButtons != 0 && event.buttonState and mouseButtons == 0) {
            cancelGesture()
            return
        }
        val x = event.getX(i) + dx
        val y = event.getY(i) + dy
        var delta = x - lastX
        lastX = x
        var crossing = false
        if (!dragging) {
            pendingX += delta
            if (abs(y - downY) >= slop && abs(pendingX) < threshold) {
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            if (!up && abs(pendingX) >= threshold) {
                crossing = true
                delta = if (pendingX < 0f) pendingX + threshold else pendingX - threshold
                auditioning = fromBlob && onAudition != null &&
                    event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                dragging = true
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(true)
                if (!auditioning) onBufferDragStart?.invoke()
            }
        }
        if (dragging) {
            if (auditioning) {
                if (!up && (crossing || delta != 0f)) onAudition?.invoke(fraction(x), event.eventTime)
            } else {
                if (crossing || delta != 0f) onBufferDragDelta?.invoke(delta)
                if (delta != 0f || up) onSeek?.invoke(fraction(x))
            }
        }
        if (up) {
            val commit = dragging && !auditioning
            val tap = isPressed && abs(pendingX) < threshold && abs(y - downY) < slop
            finishGesture(cancelled = false)
            if (commit) onSeekRelease?.invoke(fraction(downX), fraction(x))
            else if (tap) performClick()
        }
    }

    fun cancelGesture() = finishGesture(cancelled = true)

    private fun finishGesture(cancelled: Boolean) {
        isPressed = false
        if (pointer != -1) parent?.requestDisallowInterceptTouchEvent(false)
        pointer = -1
        val wasSwiping = dragging && !auditioning
        if (auditioning) onAuditionEnd?.invoke()
        auditioning = false
        dragging = false
        if (wasSwiping) onBufferDragFinish?.invoke(cancelled)
    }
}
