package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeScreenMotionPictureTest {
    @Test fun outgoingFrameRetainsContentSizeAndPixels() {
        val motion = NativeScreenMotion(
            RuntimeEnvironment.getApplication(), R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
        ) { reverbButtonPresentation }
        motion.content.layout(0, 0, 83, 47)
        motion.content.setBackgroundColor(Color.RED)
        val frame = motion.recordContent()
        assertEquals(83, frame.width)
        assertEquals(47, frame.height)
        val bitmap = Bitmap.createBitmap(83, 47, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawPicture(frame)
            assertEquals(Color.RED, bitmap.getPixel(82, 46))
        } finally {
            bitmap.recycle()
        }
    }

    @Test @Config(qualifiers = "mdpi") @org.robolectric.annotation.LooperMode(org.robolectric.annotation.LooperMode.Mode.PAUSED)
    fun libraryScrimIsStationaryBetweenPagePlanesAndBelowSeparatedGlyph() {
        NativeMotionHostFixture().use { host ->
            val motion = host.motion
            assertEquals(1f, motion.resources.displayMetrics.density, 0f)
            val frame = Bitmap.createBitmap(motion.width, motion.height, Bitmap.Config.ARGB_8888)
            try {
                // Move the genuine separated toolbar vector into the overlapping region as a z-order probe.
                val mark = android.widget.Button(host.activity).apply {
                    tag = "nav:incidents"
                    background = null
                    stateListAnimator = null
                    setTextColor(Color.GREEN)
                }
                reverbButtonPresentation.bind(mark, app.smallthingz.nativecomponents.reverb.ButtonPresentation.INCIDENTS,
                    32, false, Color.TRANSPARENT)
                motion.content.addView(mark, android.widget.FrameLayout.LayoutParams(80, 80,
                    android.view.Gravity.TOP or android.view.Gravity.LEFT).apply { leftMargin = 40; topMargin = 740 })
                val exact = android.view.View.MeasureSpec.EXACTLY
                motion.content.measure(android.view.View.MeasureSpec.makeMeasureSpec(motion.width, exact),
                    android.view.View.MeasureSpec.makeMeasureSpec(motion.height, exact))
                motion.content.layout(0, 0, motion.width, motion.height)
                motion.content.setBackgroundColor(Color.BLUE)
                host.open("library")
                motion.content.removeView(mark)
                motion.content.setBackgroundColor(Color.RED)
                fun checkMiddle(opening: Boolean) {
                    val curve = requireNotNull(host.animator).interpolator
                    var lo = 0f
                    var hi = 1f
                    repeat(24) {
                        val f = (lo + hi) / 2
                        if (curve.getInterpolation(f) < .5f) lo = f else hi = f
                    }
                    host.frame((lo + hi) / 2)
                    val p = host.pose
                    assertEquals(.5f, p, .00001f)
                    frame.eraseColor(Color.TRANSPARENT)
                    motion.draw(Canvas(frame))
                    val edge = (motion.height * (1f - p)).toInt()
                    val x = frame.width - 2
                    assertEquals(Color.BLUE, frame.getPixel(x, 57))
                    // Released SDK35 scrim role BLACK, .32 alpha = 82/255, multiplied by pose.
                    val expectedBlue = 255 - Math.round(82 * p)
                    for (y in intArrayOf(58, edge - 2)) {
                        val c = frame.getPixel(x, y)
                        assertEquals(255, Color.alpha(c))
                        assertEquals(0, Color.red(c))
                        assertEquals(0, Color.green(c))
                        org.junit.Assert.assertTrue("uncovered home at $y: $c",
                            kotlin.math.abs(Color.blue(c) - expectedBlue) <= 1)
                    }
                    assertEquals(Color.RED, frame.getPixel(x, edge + 2))
                    assertEquals(Color.RED, frame.getPixel(x, frame.height - 1))
                    if (opening) org.junit.Assert.assertTrue("separated glyph must overpaint opaque Library",
                        (740 until 820).any { y -> (40 until 120).any { xx -> frame.getPixel(xx, y) == Color.GREEN } })
                }
                checkMiddle(true)
                host.settle()
                motion.layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
                host.back()
                motion.content.setBackgroundColor(Color.BLUE)
                checkMiddle(false)
            } finally { frame.recycle() }
        }
    }
}
