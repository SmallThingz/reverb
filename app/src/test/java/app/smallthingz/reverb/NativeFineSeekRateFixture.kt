package app.smallthingz.reverb

import android.app.Activity
import android.graphics.PointF
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.cosh
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.tanh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.util.ReflectionHelpers

/** Mounted production puck and its registered display callback, in a 300 x 120 mdpi field. */
internal class NativeFineSeekRateFixture(
    private val durationSeconds: Float,
    slop: Float = 10f,
    initialEnabled: Boolean = true,
    onInvalidate: () -> Unit = {},
) : Closeable {
    data class Geometry(val width: Int, val height: Int, val density: Float) {
        fun horizontal(pull: Float = 0f, elapsed: Long = 0L): FloatArray {
            return FloatArray(4).also { NativeFineSeekProbe.sampleHorizontal(width, height, -1, density, pull, elapsed, it) }
        }
        val inputHorizontalTravel get() = horizontal()[0]
        val drawHorizontalTravel get() = horizontal()[1]
        fun puckLeft(pull: Float) = horizontal(pull)[2].toInt()
        val hitWidth: Int
            get() {
                val sample = FloatArray(7)
                NativeFineSeekProbe.geometry(width, height, -1, density, 0f, 0f, sample)
                return sample[4].toInt()
            }
    }

    data class Contact(
        val id: Int,
        val x: Float,
        val y: Float,
        val pressed: Boolean,
        val previouslyPressed: Boolean,
        var consumed: Boolean,
        val previous: PointF,
    )

    private class Frames : NativeFineSeekClock {
        private var pending: Choreographer.FrameCallback? = null
        override fun post(frame: Choreographer.FrameCallback) {
            check(pending == null) { "Duplicate frame request" }
            pending = frame
        }
        override fun remove(frame: Choreographer.FrameCallback) {
            if (pending === frame) pending = null
        }
        fun at(nanos: Long) {
            val callback = checkNotNull(pending) { "No frame requested at $nanos" }
            pending = null
            callback.doFrame(nanos)
        }
    }

    private class ObservedPuck(context: Activity, clock: Frames) : NativeFineSeekPuck(context, clock) {
        var afterInvalidate: (() -> Unit)? = null
        override fun invalidate() {
            super.invalidate()
            afterInvalidate?.invoke()
        }
    }

    private val geometry = Geometry(300, 120, 1f)
    private val verticalTravel by lazy {
        FloatArray(7).also { NativeFineSeekProbe.geometry(geometry.width, geometry.height, -1,
            geometry.density, 0f, 0f, it) }[1]
    }

    val events = mutableListOf<String>()
    val commits = mutableListOf<Float>()
    val pending = mutableListOf<Float>()
    val beginRates = mutableListOf<Float>()
    val shuttleRates = mutableListOf<Float>()
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
    private val frames = Frames()
    private val root = FrameLayout(activity.get())
    private val puck = ObservedPuck(activity.get(), frames)
    private val downTime = SystemClock.uptimeMillis()

    init {
        activity.get().setContentView(root)
        root.addView(puck, FrameLayout.LayoutParams(geometry.width, geometry.height))
        measure(geometry)
        activity.windowFocusChanged(true)
        assertTrue(puck.isAttachedToWindow && puck.hasWindowFocus())
        assertEquals(geometry.density, puck.resources.displayMetrics.density, 0f)
        // The original controller binding supplies 10 physical pixels of slop.
        ReflectionHelpers.setField(puck, "slop", slop)
        bind(binding("old", enabled = initialEnabled))
        puck.afterInvalidate = onInvalidate
    }

    private fun measure(g: Geometry) {
        val w = View.MeasureSpec.makeMeasureSpec(g.width, View.MeasureSpec.EXACTLY)
        val h = View.MeasureSpec.makeMeasureSpec(g.height, View.MeasureSpec.EXACTLY)
        puck.measure(w, h)
        puck.layout(0, 0, g.width, g.height)
    }

    private val packet: FloatArray get() = ReflectionHelpers.getField(puck, "state")
    private val handle: Long get() = ReflectionHelpers.getField(puck, "handle")
    private fun snapshot(): FloatArray = NativeFineSeekPhaseProbe.snapshot(handle).also {
        assertEquals("No controller pull snapshot for handle $handle", 4, it.size)
    }
    val horizontalPull get() = snapshot()[0]
    val rawVerticalPull get() = snapshot()[1]
    val dragging get() = packet[11] != 0f
    val needsFrames get() = packet[10] != 0f

    fun binding(
        label: String,
        key: Any = "recording",
        enabled: Boolean = true,
        onEnd: () -> Unit = { events += "$label:end" },
        onCancel: () -> Unit = { events += "$label:cancel" },
    ) = NativeFineSeekModel(key, durationSeconds, playing = false, enabled = enabled,
        compact = true,
        interactionStart = { events += "$label:start" },
        toggle = { events += "$label:toggle" },
        cancelInput = onCancel,
        begin = { initialRate ->
            beginRates += initialRate
            events += "$label:begin"
            object : NativeFineSeekGesture {
                override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
                    assertEquals(.04f, toleranceSeconds, 0f)
                    events += "$label:commit"
                    commits += deltaSeconds
                    return true
                }
                override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
                    shuttleRates += rate
                    pending += pendingSeconds
                    return true
                }
                override fun finish(): Boolean {
                    onEnd()
                    return true
                }
                // Resource retirement and notification of the current binding are
                // distinct effects. cancelInput above records the latter.
                override fun cancel() = Unit
            }
        })
    fun bind(model: NativeFineSeekModel) = puck.bind(model, dark = false)
    fun frame(nanos: Long) = frames.at(nanos)
    fun closePuck() = puck.close()
    fun cancel() {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { puck.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    override fun close() {
        puck.afterInvalidate = null
        try { puck.close() } finally { activity.pause().stop().destroy() }
    }

    fun send(changes: List<Contact>, size: Geometry = geometry) {
        if (puck.width != size.width || puck.height != size.height) measure(size)
        val released = changes.indexOfFirst { !it.pressed && it.previouslyPressed }
        val added = changes.indexOfFirst { it.pressed && !it.previouslyPressed }
        val action = when {
            released >= 0 && changes.size == 1 -> MotionEvent.ACTION_UP
            released >= 0 -> MotionEvent.ACTION_POINTER_UP or (released shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            added >= 0 && changes.size == 1 -> MotionEvent.ACTION_DOWN
            added >= 0 -> MotionEvent.ACTION_POINTER_DOWN or (added shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> MotionEvent.ACTION_MOVE
        }
        val properties = changes.map {
            MotionEvent.PointerProperties().apply {
                id = it.id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }.toTypedArray()
        fun coordinates(previous: Boolean) = changes.map {
            MotionEvent.PointerCoords().apply {
                x = if (previous) it.previous.x else it.x
                y = if (previous) it.previous.y else it.y
                pressure = if (it.pressed) 1f else 0f
                this.size = 1f
            }
        }.toTypedArray()
        val moving = action == MotionEvent.ACTION_MOVE
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downTime, now, action, changes.size, properties,
            coordinates(previous = moving), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        val live = handle
        val observe = live != 0L && puck.isEnabled
        try {
            if (moving) event.addBatch(now + 1, coordinates(previous = false), 0)
            if (observe) {
                val consumed = changes.singleOrNull { it.consumed }
                NativeFineSeekPhaseProbe.arm(live, consumed?.id?.toLong() ?: -1L)
            }
            puck.dispatchTouchEvent(event)
            if (observe && handle == live) {
                val trace = NativeFineSeekPhaseProbe.read(live)
                check(trace.size % 9 == 0)
                val main = trace.indices.step(9).filter { trace[it] == 1f }
                assertEquals("Contacts reaching the controller on Main", changes.map { it.id },
                    main.map { trace[it + 1].toInt() })
                changes.zip(main).forEach { (contact, offset) ->
                    assertEquals("Consumed before controller", contact.consumed, trace[offset + 2] != 0f)
                    contact.consumed = trace[offset + 3] != 0f
                }
            }
        } finally {
            if (observe && handle == live) NativeFineSeekPhaseProbe.clear(live)
            event.recycle()
        }
    }

    val displaySeconds: Double
        get() = commits.sumOf { it.toDouble() } + (pending.lastOrNull() ?: 0f)

    private var downY = geometry.height * .5f

    private fun pointer(horizontalPull: Float, rawVerticalPull: Float, down: Boolean) {
        val x = geometry.width * .5f + horizontalPull * geometry.inputHorizontalTravel
        val y = downY + rawVerticalPull * verticalTravel * 2.35f
        send(listOf(Contact(1, x, y, true, !down, false, PointF(x, y))))
    }

    fun press(horizontalPull: Float, anchorY: Float = geometry.height * .5f) {
        downY = anchorY
        pointer(horizontalPull, 0f, down = true)
    }
    fun move(horizontalPull: Float, rawVerticalPull: Float) = pointer(horizontalPull, rawVerticalPull, down = false)
}

// Released expression before the extraction to the Kotlin UI library (13fad6e8^).
// Used only for expected distances. Both production command and display are observed separately.
internal fun releasedFineSeekDisplayDelta(pull: Float, vertical: Float, duration: Float, dt: Float): Float {
    val seek = (pull * (1f / .62f)).coerceIn(-1f, 1f)
    if (abs(seek) <= .002f) return 0f
    val n = ((abs(seek) - .002f) / .998f).coerceIn(0f, 1f)
    val horizontal = .00002f + .00040f * n + .0040f * n.pow(3) + .055f * n.pow(7)
    val y = vertical.coerceIn(-1f, 1f)
    val scale = if (y <= 0f) 1f + 5f * (-y).pow(1.45f) else .018f + .982f * (1f - y).pow(3.1f)
    return sign(seek) * horizontal * scale * duration.coerceAtLeast(0f) * dt.coerceAtLeast(0f)
}

internal fun releasedFineSeekConstrainedY(horizontalPull: Float, rawVerticalPull: Float): Float {
    val stiffness = cosh(1.65f * abs(horizontalPull.coerceIn(-1f, 1f)))
    val radius = .72f / stiffness.pow(.28f)
    return radius * tanh(rawVerticalPull / (radius * 1.18f * stiffness.pow(.72f)))
}
