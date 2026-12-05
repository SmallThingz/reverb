package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationWheel
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class,
    shadows = [HomeClearServiceShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeDurationWheelGestureTest : HomeDurationFixture() {
    private fun withWheel(action: (NativeHomeDurationWheel) -> Unit) {
        openRange(600.0)
        select(true, 10.0)
        val item = screen.page().items.single { it.id == "range.duration" }
        val parent = activity.findViewById<FrameLayout>(android.R.id.content)
        val wheel = NativeHomeDurationWheel(activity)
        parent.addView(wheel, FrameLayout.LayoutParams(320, 160))
        try {
            wheel.bind(requireNotNull(item.durationWheel), item.label, item.enabled, false)
            wheel.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY))
            wheel.layout(0, 0, 320, 160)
            assertTrue(wheel.hasWindowFocus() && wheel.isAttachedToWindow)
            action(wheel)
        } finally {
            wheel.release()
            parent.removeView(wheel)
        }
    }

    private fun touch(view: View, action: Int, down: Long, offset: Long, y: Float): Boolean {
        val event = MotionEvent.obtain(down, down + offset, action, view.width * .5f, y, 0)
        return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun releaseCoordinateAdvancesBeyondTheLastMoveBeforeSettlement() = withWheel { wheel ->
        val seconds = wheel.getChildAt(2)
        val down = SystemClock.uptimeMillis()
        assertTrue(touch(seconds, MotionEvent.ACTION_DOWN, down, 0, 120f))
        assertTrue(touch(seconds, MotionEvent.ACTION_MOVE, down, 10, 88f))
        assertEquals(10.0, endpoint(true), 0.0)
        assertTrue(touch(seconds, MotionEvent.ACTION_UP, down, 20, 56f))
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(12.0, endpoint(true), 0.0)
    }

    @Test fun lateCancelFromRetiredMinutesCannotWithdrawNewSecondsGesture() = withWheel { wheel ->
        val minutes = wheel.getChildAt(1)
        val seconds = wheel.getChildAt(2)
        val first = SystemClock.uptimeMillis()
        assertTrue(touch(minutes, MotionEvent.ACTION_DOWN, first, 0, 100f))
        assertTrue(touch(minutes, MotionEvent.ACTION_MOVE, first, 5, 68f))
        val next = first + 10
        assertTrue(touch(seconds, MotionEvent.ACTION_DOWN, next, 0, 100f))
        touch(minutes, MotionEvent.ACTION_CANCEL, first, 15, 68f)
        assertTrue(touch(seconds, MotionEvent.ACTION_UP, next, 15, 68f))
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(11.0, endpoint(true), 0.0)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun settledWheelPaintsReleasedDetails() {
        // c337da02, 283 × 160 mdpi. The 3599.9s selection rounds to 1:00:00
        // against a 3599.8s limit, so the first separator uses the light error role.
        val wheel = NativeHomeDurationWheel(activity)
        val actual = Bitmap.createBitmap(283, 160, Bitmap.Config.ARGB_8888)
        val expected = Bitmap.createBitmap(283, 160, Bitmap.Config.ARGB_8888)
        try {
            wheel.bind(NativeHomeDurationModel(3599.9, 3599.8) { null }, "Duration", false, false)
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            wheel.measure(exact(283), exact(160))
            wheel.layout(0, 0, 283, 160)
            wheel.draw(Canvas(actual))

            val canvas = Canvas(expected)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            fun label(text: String, x: Float, sp: Float, color: Int) {
                paint.textSize = sp
                paint.color = color
                canvas.drawText(text, x, 79.25f - (paint.ascent() + paint.descent()) / 2, paint)
            }
            label(":", 71.74333f, 25f, 0xffb3261e.toInt())
            label("1x", 256.115f, 14f, activity.getColor(android.R.color.system_on_surface_light))
            paint.color = activity.getColor(android.R.color.system_outline_variant_light)
            paint.alpha = 153
            paint.strokeWidth = 1f
            canvas.drawLine(222.23f, 0f, 222.23f, 160f, paint)

            fun crop(name: String, x: Int, y: Int, w: Int, h: Int) {
                fun read(b: Bitmap) = IntArray(w * h).also { b.getPixels(it, 0, w, x, y, w, h) }
                val pixels = read(expected)
                assertTrue("$name has ink", pixels.any { it != 0 })
                assertArrayEquals(name, pixels, read(actual))
            }
            crop("hour overflow separator", 66, 65, 12, 28)
            crop("bold profile", 243, 68, 26, 23)
            crop("fractional divider", 219, 6, 7, 18)
        } finally {
            wheel.release()
            actual.recycle()
            expected.recycle()
        }
    }
}
