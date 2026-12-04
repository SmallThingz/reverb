package app.smallthingz.reverb

import android.content.Context
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The scrolling parent owns this viewport's animated bounds. Its one child keeps its natural size. */
internal class NativeCompressionClip(context: Context) : FrameLayout(context) {
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipChildren = true
        clipToPadding = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val child = getChildAt(0)
        child?.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        setMeasuredDimension(resolveSize(width, widthMeasureSpec),
            resolveSize(child?.measuredHeight ?: 0, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        getChildAt(0)?.let { it.layout(0, 0, it.measuredWidth, it.measuredHeight) }
    }
}

/** One top-aligned FLAC reveal per live Settings window or Audio pager body. */
internal class NativeCompressionExpansion(
    private val host: View,
    private val changed: () -> Unit,
) : AutoCloseable, View.OnAttachStateChangeListener {
    // NativeExpansionMotion uses the same transition clock for its deferred IntSize and Float fade.
    private val size = ExpansionSpring(1.0)
    private val fade = ExpansionSpring(.01)
    private var fullHeight = 0
    private var toggle: String? = null
    private var retained: NativeItem? = null
    private var firstFrame: Long? = null
    private var playTime = 0L
    private var pending: Choreographer.FrameCallback? = null
    private var closed = false
    private var lifecycle: Lifecycle? = null
    private val observer = LifecycleEventObserver { _, _ -> schedule() }

    var targetVisible = false
        private set
    val alpha get() = fade.value.coerceIn(0f, 1f)

    init {
        host.addOnAttachStateChangeListener(this)
        if (host.isAttachedToWindow) onViewAttachedToWindow(host)
    }

    fun bind(page: NativePage, toggleId: String) {
        if (closed) return
        val index = page.items.indexOfFirst { it.id == toggleId }
        if (index < 0) {
            reset()
            return
        }
        val item = page.items.getOrNull(index + 1)?.takeIf { it.kind == "compression-slider" }
        if (toggle != toggleId) {
            reset()
            toggle = toggleId
            targetVisible = item != null
            fade.snap(if (targetVisible) 1f else 0f)
            retained = item
            return
        }
        if (item != null) retained = item
        if (targetVisible == (item != null)) return
        targetVisible = item != null
        if (!targetVisible) retained = retained?.copy(enabled = false)
        fade.target(if (targetVisible) 1f else 0f, playTime)
        size.target(if (targetVisible) fullHeight.toFloat() else 0f, playTime, integral = true)
        schedule()
    }

    /** Only the renderer sees the retiring placement. The screen retains its authoritative action list. */
    fun visualPage(page: NativePage): NativePage {
        val item = retained ?: return page
        if (targetVisible || page.items.any { it.kind == "compression-slider" }) return page
        val index = page.items.indexOfFirst { it.id == toggle }
        if (index < 0) return page
        return page.copy(items = page.items.toMutableList().apply { add(index + 1, item) })
    }

    fun height(naturalHeightPx: Int): Int {
        if (retained == null) return 0
        if (naturalHeightPx != fullHeight) {
            fullHeight = naturalHeightPx
            if (targetVisible) {
                if (fade.running || size.running) size.target(fullHeight.toFloat(), playTime, integral = true)
                else size.snap(fullHeight.toFloat())
            }
        }
        return size.value.roundToInt().coerceAtLeast(0)
    }

    /** A Picture can measure at a different width without retargeting the live transition. */
    fun previewHeight(naturalHeightPx: Int): Int {
        if (retained == null) return 0
        if (!size.running && !fade.running) return if (targetVisible) naturalHeightPx else 0
        if (fullHeight == 0) return 0
        return (size.value * naturalHeightPx / fullHeight).roundToInt().coerceAtLeast(0)
    }

    private fun schedule() {
        if (closed || !host.isAttachedToWindow ||
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == false) {
            cancelFrame()
            return
        }
        if (pending != null || !(size.running || fade.running)) return
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (pending !== this) return
                val scale = Settings.Global.getFloat(host.context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
                deliver(this, frameTimeNanos, scale)
            }
        }
        pending = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private fun deliver(callback: Choreographer.FrameCallback, time: Long, scale: Float) {
        if (pending !== callback) return
        pending = null
        val start = firstFrame ?: time.also { firstFrame = it }
        playTime = if (scale > 0f) ((time - start) / scale.toDouble()).roundToLong() else 0L
        size.frame(playTime, scale <= 0f)
        fade.frame(playTime, scale <= 0f)
        if (!size.running && !fade.running) {
            firstFrame = null
            playTime = 0
            if (!targetVisible) {
                retained = null
                fullHeight = 0
            }
        }
        changed()
        schedule()
    }

    override fun onViewAttachedToWindow(v: View) {
        lifecycle = host.findViewTreeLifecycleOwner()?.lifecycle
        lifecycle?.addObserver(observer)
        schedule()
    }

    override fun onViewDetachedFromWindow(v: View) {
        cancelFrame()
        lifecycle?.removeObserver(observer)
        lifecycle = null
    }

    private fun cancelFrame() {
        pending?.let { Choreographer.getInstance().removeFrameCallback(it) }
        pending = null
    }

    fun reset() {
        cancelFrame()
        toggle = null
        retained = null
        firstFrame = null
        playTime = 0
        targetVisible = false
        fullHeight = 0
        size.snap(0f)
        fade.snap(0f)
    }

    override fun close() {
        if (closed) return
        closed = true
        host.removeOnAttachStateChangeListener(this)
        onViewDetachedFromWindow(host)
        reset()
    }
}

/** Released stiffness 400, unit mass and critical damping. Retarget from the last delivered value
 * and raw velocity. IntSize rounds that value before launching an interrupted spring. */
private class ExpansionSpring(private val threshold: Double) {
    var value = 0f
        private set
    var running = false
        private set
    private var goal = 0f
    private var velocity = 0f
    private var offset = 0L
    private var displacement = 0.0
    private var slope = 0.0
    private var extremum = 0.0

    fun target(next: Float, playTime: Long, integral: Boolean = false) {
        goal = next
        offset = playTime
        if (integral) value = value.roundToInt().coerceAtLeast(0).toFloat()
        displacement = (value - next).toDouble()
        slope = velocity + 20 * displacement
        extremum = if (slope == 0.0) 0.0 else velocity / (20 * slope)
        running = true
    }

    private fun distance(seconds: Double) = (displacement + slope * seconds) * exp(-20 * seconds)

    fun frame(time: Long, finish: Boolean) {
        if (!running) return
        val millis = (time - offset).coerceAtLeast(0L) / 1_000_000L
        val seconds = millis / 1000.0
        // FloatSpringSpec finishes at the last displacement-threshold crossing, truncated to ms.
        val next = (millis + 1) / 1000.0
        if (finish || abs(distance(next)) <= threshold &&
            (extremum <= next || abs(distance(extremum)) <= threshold)) {
            snap(goal)
            return
        }
        value = (goal + distance(seconds)).toFloat()
        velocity = ((slope - 20 * (displacement + slope * seconds)) * exp(-20 * seconds)).toFloat()
    }

    fun snap(next: Float) {
        value = next
        goal = next
        velocity = 0f
        running = false
    }
}
