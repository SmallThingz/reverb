package app.smallthingz.reverb

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeHomeBufferProjectionWindowTest {
    @Test fun controllingFingerCanTransferBetweenBlobAndSwipeMargin() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val layer = FrameLayout(activity)
                activity.setContentView(layer)
                val binding = NativeBlobBinding(activity)
                try {
                    binding.mount(layer, NativeItem("home.capture.one", "Capture", kind = "blob"),
                        120, 20, 360, 220, false, Rect(0, 0, 480, 240)) { _, _ -> fail("Drag activated capture") }
                    val exactly = View.MeasureSpec.EXACTLY
                    layer.measure(View.MeasureSpec.makeMeasureSpec(480, exactly), View.MeasureSpec.makeMeasureSpec(240, exactly))
                    layer.layout(0, 0, 480, 240)
                    val blob = descendants(layer).filterIsInstance<NativeMeasuredBlob>().single()
                    val deltas = mutableListOf<Float>()
                    val ends = mutableListOf<Boolean>()
                    val move = checkNotNull(blob.onBufferDragDelta)
                    val finish = checkNotNull(blob.onBufferDragFinish)
                    blob.onBufferDragDelta = { deltas += it; move(it) }
                    blob.onBufferDragFinish = { ends += it; finish(it) }
                    val slop = ViewConfiguration.get(activity).scaledTouchSlop
                    // Transfer before slop from margin to blob, then after slop from blob to margin.
                    for (beforeSlop in listOf(true, false)) {
                        val origin = if (beforeSlop) 40f else 160f
                        val replacement = if (beforeSlop) 160f else 40f
                        val down = SystemClock.uptimeMillis()
                        fun send(action: Int, elapsed: Long, vararg contacts: Pair<Int, Float>) {
                            val props = contacts.map { (pointerId, _) -> MotionEvent.PointerProperties().apply {
                                id = pointerId
                                toolType = MotionEvent.TOOL_TYPE_FINGER
                            } }.toTypedArray()
                            val coords = contacts.map { (_, position) -> MotionEvent.PointerCoords().apply {
                                x = position
                                y = 100f
                                pressure = 1f
                            } }.toTypedArray()
                            val event = MotionEvent.obtain(down, down + elapsed, action, contacts.size,
                                props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                            try { assertTrue(layer.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        val first = 7 to (origin + slop + if (beforeSlop) -4f else 2f)
                        send(MotionEvent.ACTION_DOWN, 0, 7 to origin)
                        send(MotionEvent.ACTION_MOVE, 10, first)
                        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                            20, first, 19 to replacement)
                        send(MotionEvent.ACTION_POINTER_UP, 30, first, 19 to replacement)
                        val next = 19 to (replacement + if (beforeSlop) 5f else 4f)
                        send(MotionEvent.ACTION_MOVE, 40, next)
                        send(MotionEvent.ACTION_UP, 50, next)
                        assertEquals(if (beforeSlop) listOf(1f) else listOf(2f, 4f), deltas)
                        assertEquals(listOf(false), ends)
                        deltas.clear()
                        ends.clear()
                    }
                } finally { binding.unmount() }
            }
        }
    }

    @Test fun bodyMarginDragProjectsReadoutsAndGlyphsWhileActionTargetsStayStill() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var frame: FrameLayout
            lateinit var window: NativeReverbWindow
            val actions = mutableListOf<String>()
            fun awaitMeasuredButton(id: String) {
                val deadline = SystemClock.uptimeMillis() + 5000
                do {
                    var measured = false
                    scenario.onActivity {
                        val button = frame.findViewWithTag<Button>(id)
                        measured = button != null && button.width > 0 && button.height > 0 && button.hasWindowFocus()
                    }
                    if (measured) return
                    SystemClock.sleep(16)
                } while (SystemClock.uptimeMillis() < deadline)
                fail("No measured, focused window for $id")
            }
            fun page(suffix: String) = NativePage("Home", listOf(
                NativeItem("home.capture.$suffix", "Capture", kind = "blob"),
                NativeItem("home.primary", "00:30", kind = "text"),
                NativeItem("home.secondary", "512 KB", kind = "text"),
                NativeItem("home.select.one", "One-shot", kind = "choice"),
                NativeItem("home.select.loop", "Loop", kind = "choice"),
                NativeItem("home.full.$suffix", "Save all"), NativeItem("home.range.$suffix", "Range"),
                NativeItem("home.clear.$suffix", "Clear"), NativeItem("nav:library", "Library"),
            ))
            scenario.onActivity { activity ->
                frame = FrameLayout(activity)
                activity.setContentView(frame)
                val blob = NativeBlobBinding(activity)
                window = NativeReverbWindow(activity, frame, blob) { id, _ -> actions.add(id) }
                blob.bindBufferSelection(ReverbService.BufferSlot.ONE_SHOT, false)
                window.setStarted(true)
                window.present("home", page("one"))
            }
            try {
                awaitMeasuredButton("home.full.one")
                val down = SystemClock.uptimeMillis()
                var lastX = 0f
                var y = 0f
                fun touch(action: Int, atX: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, atX, y, 0)
                    try { assertTrue(frame.dispatchTouchEvent(event)) } finally { event.recycle() }
                    lastX = atX
                }
                scenario.onActivity {
                    fun view(id: String) = requireNotNull(frame.findViewWithTag<View>(id))
                    fun bounds(v: View) = Rect(0, 0, v.width, v.height).also {
                        frame.offsetDescendantRectToMyCoords(v, it)
                    }
                    val blob = checkNotNull(descendants(frame).filterIsInstance<NativeMeasuredBlob>().singleOrNull())
                    val blobRect = bounds(blob)
                    val readouts = listOf(view("home.primary"), view("home.secondary"))
                    val ids = listOf("home.full.one", "home.range.one", "home.clear.one")
                    val buttons = ids.map { view(it) as Button }
                    val stationary = buttons + listOf(view("nav:library"), view("home.select.one"), view("home.select.loop"))
                    val targets = stationary.associateWith(::bounds)
                    val originalArt = buttons.map(::foregroundPixels)
                    assertTrue(originalArt.all { pixels -> pixels.any { it ushr 24 != 0 } })
                    val gutter = (18f * frame.resources.displayMetrics.density).roundToInt()
                    val swipeWidth = frame.width - 2 * gutter
                    val x = frame.width - gutter - 1f
                    y = blobRect.exactCenterY()
                    assertTrue("Start inside the swipe body and outside the square blob", x >= blobRect.right)
                    for (v in readouts) {
                        val r = bounds(v)
                        assertEquals(blobRect.exactCenterX(), r.left + v.pivotX, 1f)
                        assertEquals(blobRect.exactCenterY(), r.top + v.pivotY, 1f)
                    }
                    val slop = ViewConfiguration.get(frame.context).scaledTouchSlop
                    touch(MotionEvent.ACTION_DOWN, x)
                    touch(MotionEvent.ACTION_MOVE, x - slop - swipeWidth * .25f)
                    for (v in readouts) {
                        assertEquals(-45f, v.rotationY, .05f)
                        assertEquals(.97f, v.scaleY, .001f)
                    }
                    for ((v, r) in targets) {
                        assertTrue(v.matrix.isIdentity)
                        assertEquals(r, bounds(v))
                    }
                    buttons.forEachIndexed { i, button ->
                        assertFalse(originalArt[i].contentEquals(foregroundPixels(button)))
                    }
                    touch(MotionEvent.ACTION_MOVE, x - slop - swipeWidth * .6f)
                    assertTrue(readouts.all { it.alpha == 0f })
                    assertTrue(buttons.all { foregroundPixels(it).all { pixel -> pixel ushr 24 == 0 } })
                    window.present("home", page("loop"))
                }
                awaitMeasuredButton("home.full.loop")
                scenario.onActivity {
                    assertTrue(requireNotNull(frame.findViewWithTag<View>("home.primary")).alpha > 0f)
                    for (id in listOf("home.full.loop", "home.range.loop", "home.clear.loop")) {
                        assertTrue(foregroundPixels(requireNotNull(frame.findViewWithTag<Button>(id))).any { it ushr 24 != 0 })
                    }
                    touch(MotionEvent.ACTION_CANCEL, lastX)
                    assertTrue(actions.isEmpty())
                }
            } finally { scenario.onActivity { window.close() } }
        }
    }

    private fun descendants(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(descendants(v.getChildAt(i)))
    }

    private fun foregroundPixels(button: Button): IntArray {
        val bitmap = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            button.draw(canvas) // Let the Button lay out its actual foreground.
            bitmap.eraseColor(0)
            checkNotNull(button.foreground).draw(canvas)
            return IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally { bitmap.recycle() }
    }
}
