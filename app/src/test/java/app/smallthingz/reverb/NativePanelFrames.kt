package app.smallthingz.reverb

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.roundToInt

/** One colored strip across the actual compositor distinguishes retained pixels from logical route state. */
internal class NativePanelFrames(val route: String, width: Int = 500) : AutoCloseable {
    val host = NativeMotionHostFixture()
    private val vertical = route == "library"
    private val motion = host.motion
    private val length = if (vertical) 1000 else width
    private val strip = Bitmap.createBitmap(if (vertical) 1 else length, if (vertical) length else 1,
        Bitmap.Config.ARGB_8888)
    private var start = 0f
    private var end = 1f

    init {
        motion.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
        motion.layout(0, 0, width, 1000)
        color()
    }

    private fun color() = motion.content.setBackgroundColor(if (host.routes.current == "home") Color.BLUE else Color.RED)

    fun open() {
        start = if (motion.moving) host.pose else 0f
        end = 1f
        host.open(route)
        color()
    }

    fun back() {
        start = if (motion.moving) host.pose else 1f
        end = 0f
        host.back()
        color()
    }

    fun commitBack() {
        start = if (motion.moving) host.pose else 1f
        end = 0f
        assertTrue(host.commitBack(::color))
    }

    fun cancel() {
        start = host.pose
        end = 1f
        motion.cancelBack()
    }

    fun begin() = host.startBack()
    fun progress(raw: Float) = motion.progressBack(raw)
    fun settle() = host.settle()

    /** Seek the platform clock through its real easing curve to a requested visual checkpoint. */
    fun seek(pose: Float) {
        val anim = checkNotNull(host.animator)
        val fraction = (pose - start) / (end - start)
        var low = 0f
        var high = 1f
        repeat(24) {
            val middle = (low + high) * .5f
            if (anim.interpolator.getInterpolation(middle) < fraction) low = middle else high = middle
        }
        host.frame((low + high) * .5f)
        checkPose(pose)
    }

    fun checkPose(expected: Float) {
        val observed = if (motion.moving) host.pose else if (host.routes.current == route) 1f else 0f
        assertEquals(expected, observed, .00001f)
        strip.eraseColor(Color.TRANSPARENT)
        motion.draw(Canvas(strip))
        val edge = (length * (1f - expected)).roundToInt()
        val panelColor = if (route == "incidents") incidentsColor(expected) else Color.RED
        val partialLibrary = vertical && expected > 0f && expected < 1f
        val top = (58f * motion.resources.displayMetrics.density).roundToInt()
        val tone = if (partialLibrary && android.os.Build.VERSION.SDK_INT in 31..33)
            motion.context.getColor(android.R.color.system_neutral2_1000) else Color.BLACK
        val coverage = (82f * expected).roundToInt() // Released .32 alpha, then layer pose.
        fun overBlue(component: Int, background: Int) =
            (component * coverage + background * (255 - coverage) + 127) / 255
        val stationary = Color.rgb(overBlue(Color.red(tone), 0), overBlue(Color.green(tone), 0),
            overBlue(Color.blue(tone), 255))
        for (i in 0 until length) {
            if (i < edge - 1 || i >= edge + 1 || expected == 0f || expected == 1f) {
                val pixel = if (vertical) strip.getPixel(0, i) else strip.getPixel(i, 0)
                if (partialLibrary && i >= top && i < edge) {
                    // Only the stationary scrim has an intermediate alpha. Integer premultiplied
                    // source-over can differ from the rounded straight-channel reference by one.
                    assertTrue("scrim pixel $i at $expected: expected $stationary, got $pixel",
                        Color.alpha(pixel) == 255 &&
                            kotlin.math.abs(Color.red(pixel) - Color.red(stationary)) <= 1 &&
                            kotlin.math.abs(Color.green(pixel) - Color.green(stationary)) <= 1 &&
                            kotlin.math.abs(Color.blue(pixel) - Color.blue(stationary)) <= 1)
                } else assertEquals("pixel $i at $expected", if (i < edge) Color.BLUE else panelColor, pixel)
            }
        }
    }

    private fun incidentsColor(pose: Float): Int {
        val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            sample.eraseColor(Color.BLUE)
            val canvas = Canvas(sample)
            canvas.saveLayerAlpha(0f, 0f, 1f, 1f, ((.82 + .18 * pose) * 255).roundToInt())
            canvas.drawColor(Color.RED)
            canvas.restore()
            return sample.getPixel(0, 0)
        } finally {
            sample.recycle()
        }
    }

    fun visible(expected: Boolean) = assertEquals(expected, host.routes.current == route || motion.closingToHome)
    fun stopped() = assertTrue(host.animator == null)
    override fun close() {
        strip.recycle()
        host.close()
    }
}
