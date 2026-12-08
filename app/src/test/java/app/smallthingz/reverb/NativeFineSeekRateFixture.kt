package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import app.smallthingz.nativecomponents.reverb.NativeFineSeekClock
import app.smallthingz.nativecomponents.reverb.NativeWindowFineSeek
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.util.ReflectionHelpers

/** Mounted production puck and its registered display callback, in a 300 x 120 mdpi field. */
internal class NativeFineSeekRateFixture(
    private val durationSeconds: Float,
    slop: Float = 10f,
    initialEnabled: Boolean = true,
    onInvalidate: () -> Unit = {},
    private val windowSlot: NativeWindowFineSeek? = null,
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
        val queuedCount get() = if (pending == null) 0 else 1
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

    private class ObservedPuck(context: Activity, clock: Frames) : NativeFineSeekPuck(context, R.string.player_play, R.string.player_pause, clock) {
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
    val resourceCancels = mutableListOf<String>()
    val commits = mutableListOf<Float>()
    val pending = mutableListOf<Float>()
    val beginRates = mutableListOf<Float>()
    val shuttleRates = mutableListOf<Float>()
    private val activity = run {
        // The legacy WindowSession samples the app-visible flag when this Activity registers its decor.
        val option = "robolectric.areWindowsMarkedVisible"
        val previous = System.setProperty(option, "true")
        try {
            Robolectric.buildActivity(Activity::class.java).setup().visible()
        } finally {
            if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
        }
    }
    private val frames = Frames()
    private val root = FrameLayout(activity.get())
    private lateinit var puck: NativeFineSeekPuck
    private val downTime = SystemClock.uptimeMillis()

    init {
        try {
            activity.get().setContentView(root)
            if (windowSlot == null) {
                puck = ObservedPuck(activity.get(), frames)
                root.addView(puck, FrameLayout.LayoutParams(geometry.width, geometry.height))
                measure(geometry)
                // The original controller binding supplies 10 physical pixels of slop.
                ReflectionHelpers.setField(puck, "slop", slop)
            }
            bind(binding("old", enabled = initialEnabled))
            activity.windowFocusChanged(true)
            assertMounted(puck, "fixture setup")
            assertEquals(geometry.density, puck.resources.displayMetrics.density, 0f)
            (puck as? ObservedPuck)?.afterInvalidate = onInvalidate
        } catch (failure: Throwable) {
            closePreservingPrimaryFailure(failure) { close() }
            throw failure
        }
    }

    private fun measure(g: Geometry) {
        val lp = puck.layoutParams
        if (lp.width != g.width || lp.height != g.height) {
            lp.width = g.width
            lp.height = g.height
            puck.layoutParams = lp
        }
        val decor = activity.get().window.decorView
        val metrics = decor.resources.displayMetrics
        fun exact(pixels: Int) = View.MeasureSpec.makeMeasureSpec(pixels, View.MeasureSpec.EXACTLY)
        decor.measure(exact(maxOf(metrics.widthPixels, g.width)), exact(maxOf(metrics.heightPixels, g.height)))
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        assertEquals("laid-out puck width", g.width, puck.width)
        assertEquals("laid-out puck height", g.height, puck.height)
    }

    fun assertMounted(target: NativeFineSeekPuck, context: String) {
        val status = "$context: handle=$handle, enabled=${target.isEnabled}, attached=${target.isAttachedToWindow}, " +
            "shown=${target.isShown}, windowVisibility=${target.windowVisibility}, focus=${target.hasWindowFocus()}"
        assertSame(status, puck, target)
        assertSame(status, root, target.parent)
        if (windowSlot != null) assertSame(status, target, windowSlot.view)
        assertTrue(status, target.isAttachedToWindow && target.isShown &&
            target.windowVisibility == View.VISIBLE && target.hasWindowFocus())
    }

    private val packet: FloatArray get() = ReflectionHelpers.getField(puck, "state")
    val handle: Long get() = ReflectionHelpers.getField(puck, "handle")
    private fun snapshot(): FloatArray = NativeFineSeekPhaseProbe.snapshot(handle).also {
        assertEquals("No controller pull snapshot for handle $handle", 4, it.size)
    }
    val horizontalPull get() = snapshot()[0]
    val rawVerticalPull get() = snapshot()[1]
    val dragging get() = packet[11] != 0f
    val needsFrames get() = packet[10] != 0f
    val queuedFrames get() = frames.queuedCount

    fun assertClosedAndCleared(retiredHandle: Long) {
        assertTrue("the retired control owned a native controller", retiredHandle != 0L)
        assertEquals("closed view handle", 0L, handle)
        assertTrue("retired native controller removed", NativeFineSeekPhaseProbe.snapshot(retiredHandle).isEmpty())
        assertEquals("cached frame request after close", 0f, packet[10], 0f)
        assertEquals("cached drag after close", 0f, packet[11], 0f)
        assertEquals("callbacks remaining on the display clock", 0, queuedFrames)
    }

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
                override fun cancel() { resourceCancels += label }
            }
        })
    fun bind(model: NativeFineSeekModel) {
        val slot = windowSlot
        if (slot == null) {
            puck.bind(model, dark = false)
            return
        }
        val item = NativeItem("library.fine-seek", "Fine adjust", kind = "fine-seek", fineSeek = model)
        slot.bind(root, item.id, item.label, model, false, intArrayOf(0, 0, 0, geometry.width, geometry.height), 0, null)
        val mounted = checkNotNull(slot.preview(item.id, item.fineSeek))
        if (!::puck.isInitialized || puck !== mounted) {
            puck = mounted
            // Install the clock on the slot's actual replacement before its first DOWN.
            ReflectionHelpers.setField(puck, "clock", frames)
            measure(geometry)
        }
    }
    fun frame(nanos: Long) = frames.at(nanos)
    fun closePuck() = puck.close()
    fun cancel() {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { puck.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    override fun close() {
        try {
            if (windowSlot != null) windowSlot.clear() else if (::puck.isInitialized) {
                (puck as? ObservedPuck)?.afterInvalidate = null
                puck.close()
            }
        } finally {
            activity.pause().stop().destroy()
        }
    }

    fun send(changes: List<Contact>, size: Geometry = geometry, expectClosed: Boolean = false) {
        if (!expectClosed && (puck.width != size.width || puck.height != size.height)) measure(size)
        val target = puck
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
        val description = "${MotionEvent.actionToString(action)} contacts=${changes.map { it.id }} handle=$live"
        var armed = false
        try {
            if (moving) event.addBatch(now + 1, coordinates(previous = false), 0)
            if (expectClosed) {
                assertEquals(description, 0L, live)
                assertFalse(description, target.isEnabled)
                assertFalse("retired puck accepted $description", target.dispatchTouchEvent(event))
                return
            }
            assertMounted(target, description)
            assertTrue("expected enabled puck with a live controller for $description", target.isEnabled && live != 0L)
            val consumed = changes.singleOrNull { it.consumed }
            NativeFineSeekPhaseProbe.arm(live, consumed?.id?.toLong() ?: -1L)
            armed = true
            val accepted = target.dispatchTouchEvent(event)
            assertTrue("mounted puck rejected $description", accepted)
            assertMounted(target, "after accepted $description")
            assertEquals("controller changed during $description", live, handle)
            val trace = NativeFineSeekPhaseProbe.read(live)
            check(trace.size % 9 == 0)
            val main = trace.indices.step(9).filter { trace[it] == 1f }
            assertEquals("Contacts reaching the controller on Main for $description", changes.map { it.id },
                main.map { trace[it + 1].toInt() })
            changes.zip(main).forEach { (contact, offset) ->
                assertEquals("Consumed before controller", contact.consumed, trace[offset + 2] != 0f)
                contact.consumed = trace[offset + 3] != 0f
            }
        } finally {
            if (armed) NativeFineSeekPhaseProbe.clear(live)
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
