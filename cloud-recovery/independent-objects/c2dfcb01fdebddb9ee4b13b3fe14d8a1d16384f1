package app.smallthingz.reverb

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.TypedValue
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ErrorCollector
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.smallthingz.ui.NativeSurfaceMaterial

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeSettingsCurveCutoffTest {
    @get:Rule val comparisons = ErrorCollector()

    @Test fun mountedCurveShadesAndStrokesTheFrequencyLimitInBothThemes() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        val layer = FrameLayout(activity)
        val slots = NativeSettingsCalibrationSlots { _, _ -> error("Drawing dispatched an edit") }
        val width = 720
        val height = 420
        val bounds = intArrayOf(0, 0, 0, width, height)
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val expected = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            activity.setContentView(layer)
            val metrics = activity.resources.displayMetrics
            val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            brush.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, metrics)
            val left = brush.measureText("-96") + 8f * metrics.density
            val right = width - 16f * metrics.density
            val tickHeight = brush.fontMetrics.let { it.bottom - it.top }
            brush.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, metrics)
            val headerHeight = brush.fontMetrics.let { it.bottom - it.top }
            assertTrue(brush.measureText("20000 Hz") + brush.measureText("-96 dBFS") + 12 * metrics.density <= width)
            val top = headerHeight + 8f * metrics.density + tickHeight / 2
            val bottom = height - tickHeight - 8f * metrics.density
            val points = listOf(SilencePoint(20, -96), SilencePoint(20_000, -96))
            fun draw(bitmap: Bitmap, maxHz: Int, dark: Boolean, enabled: Boolean) {
                val model = NativeSettingsCurveModel(points, 0, null, maxHz, 1L)
                slots.bind(layer, NativeItem("curve.graph", "Cutoff", kind = "settings-curve",
                    enabled = enabled, curve = model), dark, bounds, 0)
                layer.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                layer.layout(0, 0, width, height)
                val graph = layer.getChildAt(0) as NativeSettingsCurve
                assertTrue(graph.isAttachedToWindow)
                bitmap.eraseColor(if (dark) Color.BLACK else Color.WHITE)
                graph.draw(Canvas(bitmap))
            }
            // Both handles are at the bottom, so only the cutoff changes this row.
            fun scan(bitmap: Bitmap) = IntArray(width).also {
                bitmap.getPixels(it, 0, width, 0, height / 2, width, 1)
            }
            fun compare(case: String) {
                try { assertArrayEquals(case, scan(expected), scan(frame)) }
                catch (difference: AssertionError) { comparisons.addError(difference) }
            }

            for (dark in listOf(false, true)) for (enabled in listOf(true, false)) {
                draw(expected, 20_000, dark, enabled)
                draw(frame, 24_000, dark, enabled)
                compare("full band dark=$dark enabled=$enabled")
                val muted = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.MUTED_INK)
                fun tint(alpha: Int) = Color.argb(alpha, Color.red(muted), Color.green(muted), Color.blue(muted))
                for (maxHz in listOf(20, 8_000)) {
                    val x = left + (right - left) * silenceFrequencyFraction(maxHz.toDouble()).toFloat()
                    draw(expected, 20_000, dark, enabled)
                    val canvas = Canvas(expected)
                    canvas.clipRect(left, top, right, bottom)
                    brush.color = tint(35)
                    canvas.drawRect(x, top, right, bottom, brush)
                    brush.color = tint(100)
                    brush.strokeWidth = metrics.density
                    canvas.drawLine(x, top, x, bottom, brush)
                    draw(frame, maxHz, dark, enabled)
                    compare("maxHz=$maxHz dark=$dark enabled=$enabled")
                }
            }
        } finally {
            slots.clear()
            frame.recycle()
            expected.recycle()
            controller.close()
        }
    }
}
