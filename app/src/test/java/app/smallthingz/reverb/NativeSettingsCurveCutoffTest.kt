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
import org.junit.Test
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
    @Test fun mountedCurveShadesAndStrokesTheFrequencyLimitInBothThemes() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        val layer = FrameLayout(activity)
        val slots = NativeSettingsCalibrationSlots { _, _ -> error("Drawing dispatched an edit") }
        val width = 720
        val height = 420
        val bounds = intArrayOf(0, 0, 0, width, height)
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val expected = Bitmap.createBitmap(width, 1, Bitmap.Config.ARGB_8888)
        try {
            activity.setContentView(layer)
            val metrics = activity.resources.displayMetrics
            val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            brush.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, metrics)
            val left = brush.measureText("-96") + 8f * metrics.density
            val right = width - 16f * metrics.density
            val points = listOf(SilencePoint(20, -96), SilencePoint(20_000, -96))
            fun scan(maxHz: Int, dark: Boolean, enabled: Boolean): IntArray {
                val model = NativeSettingsCurveModel(points, 0, null, maxHz, 1L)
                slots.bind(layer, NativeItem("curve.graph", "Cutoff", kind = "settings-curve",
                    enabled = enabled, curve = model), dark, bounds, 0)
                layer.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                layer.layout(0, 0, width, height)
                val graph = layer.getChildAt(0) as NativeSettingsCurve
                assertTrue(graph.isAttachedToWindow)
                frame.eraseColor(if (dark) Color.BLACK else Color.WHITE)
                graph.draw(Canvas(frame))
                // Both thresholds are at the bottom of the plot, well below this scanline.
                return IntArray(width).also { frame.getPixels(it, 0, width, 0, height / 2, width, 1) }
            }

            for (dark in listOf(false, true)) for (enabled in listOf(true, false)) {
                val fullBand = scan(20_000, dark, enabled)
                assertArrayEquals(fullBand, scan(24_000, dark, enabled))
                val muted = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.MUTED_INK)
                for (maxHz in listOf(20, 8_000)) {
                    val x = left + (right - left) * silenceFrequencyFraction(maxHz.toDouble()).toFloat()
                    expected.setPixels(fullBand, 0, width, 0, 0, width, 1)
                    val canvas = Canvas(expected)
                    canvas.clipRect(left, 0f, right, 1f)
                    brush.color = muted
                    brush.alpha = 35
                    canvas.drawRect(x, 0f, right, 1f, brush)
                    brush.alpha = 100
                    brush.strokeWidth = metrics.density
                    canvas.drawLine(x, -1f, x, 2f, brush)
                    val pixels = IntArray(width)
                    expected.getPixels(pixels, 0, width, 0, 0, width, 1)
                    assertArrayEquals("maxHz=$maxHz dark=$dark enabled=$enabled",
                        pixels, scan(maxHz, dark, enabled))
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
