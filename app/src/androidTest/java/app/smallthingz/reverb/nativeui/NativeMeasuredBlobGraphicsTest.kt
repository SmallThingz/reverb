package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.runOnDeviceMain
import org.junit.Test
import org.junit.runner.RunWith
import android.view.MotionEvent

/** Exercises the packaged Rust contour and the real Android gesture adapter. */
@RunWith(AndroidJUnit4::class)
class NativeMeasuredBlobGraphicsTest {
    private val checks get() = NativeMeasuredBlobChecks(InstrumentationRegistry.getInstrumentation().targetContext)

    @Test fun materialAndTransparentMargins() = runOnDeviceMain { checks.testCanvasMaterialAndTransparentMarginsAtBothScales() }
    @Test fun tapAndSeekEnd() = runOnDeviceMain { checks.testHorizontalSeekKeepsTapDistinctAndClampsToEnd() }
    @Test fun mouseCancellation() = runOnDeviceMain { checks.testMouseButtonLossCancelsScrub() }
    @Test fun fullBufferGestures() = runOnDeviceMain { checks.testFullBufferCanAuditionAndSwipeWithoutCapture() }
    @Test fun heldScrub() = runOnDeviceMain { checks.testHoldScrubsWithoutChangingBufferOrCapture() }
}

internal class NativeMeasuredBlobChecks(private val context: Context) {
    private fun assertEquals(expected: Any?, actual: Any?) = check(expected == actual) { "Expected $expected, got $actual" }
    private fun assertEquals(expected: Float, actual: Float, delta: Float) =
        check(kotlin.math.abs(expected - actual) <= delta) { "Expected $expected, got $actual" }

    fun testCanvasMaterialAndTransparentMarginsAtBothScales() {
        val view = NativeMeasuredBlob(context)
        for (size in listOf(256, 64)) {
            view.layout(0, 0, size * 2, size)
            val pixels = Bitmap.createBitmap(size * 2, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(pixels)
            for (compact in listOf(true, false)) {
                pixels.eraseColor(Color.TRANSPARENT)
                view.setMaterial(Color.RED, Color.BLUE, Color.GREEN, compact)
                view.draw(canvas)
                val center = pixels.getPixel(size, size / 2)
                if (compact) assertEquals(Color.GREEN, center) else {
                    check(Color.red(center) > 0 && Color.blue(center) > 0)
                    assertEquals(255, Color.alpha(center))
                    val primarySide = pixels.getPixel(size - size / 8, size / 2 + size / 8)
                    val tertiarySide = pixels.getPixel(size + size / 8, size / 2 - size / 8)
                    check(Color.red(primarySide) > Color.red(tertiarySide))
                    check(Color.blue(primarySide) < Color.blue(tertiarySide))
                }
                val outside = if (compact) kotlin.math.ceil(size * .1843).toInt() + 1 else size * 3 / 8
                if (compact) {
                    val inside = (size * .1843).toInt() - 2
                    assertEquals(Color.GREEN, pixels.getPixel(size + inside, size / 2))
                }
                assertEquals(Color.TRANSPARENT, pixels.getPixel(size + outside, size / 2))
                assertEquals(Color.TRANSPARENT, pixels.getPixel(size + outside, size / 2 + outside))
            }
            val probe = size + (size * .37f).toInt()
            assertEquals(Color.TRANSPARENT, pixels.getPixel(probe, size / 2))
            view.submitFrame(1f, floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), false)
            view.draw(canvas)
            assertEquals(255, Color.alpha(pixels.getPixel(probe, size / 2)))
            view.submitFrame(0f, FloatArray(8), false)
        }
    }

    fun testHorizontalSeekKeepsTapDistinctAndClampsToEnd() {
        val view = NativeMeasuredBlob(context)
        view.layout(0, 0, 400, 120)
        var position = -1f
        var commits = 0
        view.onSeekRelease = { _, _ -> commits++ }
        var taps = 0
        view.onSeek = { position = it }
        view.setOnClickListener { taps++ }
        fun touch(action: Int, x: Float) {
            val event = MotionEvent.obtain(0, 0, action, x, 60f, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 200f)
        touch(MotionEvent.ACTION_UP, 200f)
        assertEquals(1, taps)
        assertEquals(-1f, position, 0f)
        touch(MotionEvent.ACTION_DOWN, 200f)
        touch(MotionEvent.ACTION_MOVE, 300f)
        assertEquals(.75f, position, .001f)
        touch(MotionEvent.ACTION_UP, 450f)
        assertEquals(1f, position, 0f)
        assertEquals(1, commits)
        touch(MotionEvent.ACTION_DOWN, 200f)
        touch(MotionEvent.ACTION_MOVE, 300f)
        touch(MotionEvent.ACTION_CANCEL, 320f)
        touch(MotionEvent.ACTION_UP, 350f)
        assertEquals(1, commits)
        assertEquals("android.widget.Button", view.accessibilityClassName)
        assertEquals(1, taps)
    }
    fun testMouseButtonLossCancelsScrub() {
        val view = NativeMeasuredBlob(context)
        view.layout(0, 0, 400, 120)
        var commits = 0
        var taps = 0
        view.setOnClickListener { taps++ }
        view.onSeekRelease = { _, _ -> commits++ }
        fun mouse(action: Int, x: Float, buttons: Int): Boolean {
            val properties = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
            val coords = MotionEvent.PointerCoords().apply { this.x = x; y = 60f }
            val event = MotionEvent.obtain(0L, 0L, action, 1, arrayOf(properties), arrayOf(coords),
                0, buttons, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
            return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        val deltas = mutableListOf<Float>()
        view.onBufferDragDelta = { deltas += it }
        check(mouse(MotionEvent.ACTION_DOWN, 50f, MotionEvent.BUTTON_SECONDARY))
        mouse(MotionEvent.ACTION_MOVE, 51f, MotionEvent.BUTTON_SECONDARY)
        val threshold = android.view.ViewConfiguration.get(context).scaledTouchSlop / 144f
        assertEquals(1f - threshold, deltas.single(), 0f)
        mouse(MotionEvent.ACTION_UP, 51f, 0)
        assertEquals(1, commits)
        mouse(MotionEvent.ACTION_DOWN, 50f, MotionEvent.BUTTON_SECONDARY)
        mouse(MotionEvent.ACTION_UP, 50f, 0)
        assertEquals(0, taps)
        mouse(MotionEvent.ACTION_DOWN, 50f, MotionEvent.BUTTON_PRIMARY)
        mouse(MotionEvent.ACTION_MOVE, 200f, MotionEvent.BUTTON_PRIMARY)
        mouse(MotionEvent.ACTION_MOVE, 230f, 0)
        mouse(MotionEvent.ACTION_UP, 250f, 0)
        assertEquals(1, commits)
        assertEquals(0, taps)
        mouse(MotionEvent.ACTION_DOWN, 50f, MotionEvent.BUTTON_PRIMARY)
        mouse(MotionEvent.ACTION_MOVE, 200f, MotionEvent.BUTTON_PRIMARY)
        mouse(MotionEvent.ACTION_UP, 250f, 0)
        assertEquals(2, commits)
        assertEquals(0, taps)
    }

    fun testFullBufferCanAuditionAndSwipeWithoutCapture() {
        val view = NativeMeasuredBlob(context)
        view.layout(0, 0, 400, 120)
        var captures = 0
        view.bindCaptureAction { captures++ }
        view.bindCaptureAction(null)
        var swipes = 0
        var position = -1f
        var ends = 0
        view.onSeekRelease = { _, _ -> swipes++ }
        view.onAudition = { fraction, _ -> position = fraction }
        view.onAuditionEnd = { ends++ }
        fun event(action: Int, time: Long, x: Float) {
            val e = MotionEvent.obtain(0L, time, action, x, 60f, 0)
            try { check(view.dispatchTouchEvent(e)) } finally { e.recycle() }
        }
        check(view.isEnabled && !view.isClickable)
        check(!view.performClick())
        event(MotionEvent.ACTION_DOWN, 0, 200f)
        event(MotionEvent.ACTION_UP, 1, 200f)
        event(MotionEvent.ACTION_DOWN, 0, 200f)
        event(MotionEvent.ACTION_MOVE, 1, 300f)
        event(MotionEvent.ACTION_UP, 2, 300f)
        assertEquals(1, swipes)
        val held = 1L + android.view.ViewConfiguration.getLongPressTimeout()
        event(MotionEvent.ACTION_DOWN, 0, 200f)
        event(MotionEvent.ACTION_MOVE, held, 300f)
        event(MotionEvent.ACTION_UP, held + 1, 300f)
        assertEquals(.75f, position, .001f)
        assertEquals(1, ends)
        assertEquals(1, swipes)
        assertEquals(0, captures)
    }

    fun testHoldScrubsWithoutChangingBufferOrCapture() {
        val view = NativeMeasuredBlob(context)
        view.layout(0, 0, 400, 120)
        var position = -1f
        var ended = 0
        view.onAudition = { fraction, _ -> position = fraction }
        view.onAuditionEnd = { ended++ }
        view.onSeekRelease = { _, _ -> error("Audition navigated buffers") }
        view.setOnClickListener { error("Audition toggled capture") }
        val held = 10L + android.view.ViewConfiguration.getLongPressTimeout()
        fun touch(action: Int, time: Long, x: Float) {
            val event = MotionEvent.obtain(0L, time, action, x, 60f, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        for (terminal in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
            touch(MotionEvent.ACTION_DOWN, 0L, 200f)
            touch(MotionEvent.ACTION_MOVE, held, 300f)
            assertEquals(.75f, position, .001f)
            touch(terminal, held + 1, 300f)
        }
        assertEquals(2, ended)
    }

}
