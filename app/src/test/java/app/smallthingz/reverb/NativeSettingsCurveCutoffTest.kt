package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve
import app.smallthingz.nativecomponents.reverb.NativeSettingsCalibrationSlots
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel
import app.smallthingz.nativecomponents.reverb.SilencePoint
import app.smallthingz.nativecomponents.reverb.silenceFrequencyFraction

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
        val slots = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources) { _, _ -> error("Drawing dispatched an edit") }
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

    @Test fun curveUsesReleasedRolesAndKeepsHistogramUntilRebound() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        val host = FrameLayout(activity)
        val slots = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources) { _, _ -> error("Drawing must not edit the graph") }
        val width = 720
        val height = 420
        val bounds = intArrayOf(0, 0, 0, width, height)
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            activity.setContentView(host)
            val dm = activity.resources.displayMetrics
            val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            brush.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, dm)
            val left = brush.measureText("-96") + 8 * dm.density
            val right = width - 16 * dm.density
            val tick = brush.fontMetrics.let { it.bottom - it.top }
            brush.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, dm)
            val top = brush.fontMetrics.let { it.bottom - it.top } + 8 * dm.density + tick / 2
            val bottom = height - tick - 8 * dm.density
            val midY = Math.round((top + bottom) / 2)
            val x = Math.round(left + .37f * (right - left))
            val binY = Math.round(top + .33f * (bottom - top))
            val levels = MutableList(3) { -10f }
            val graphItem = NativeItem("curve.graph", "Threshold", kind = "settings-curve", curve =
                NativeSettingsCurveModel(listOf(SilencePoint(20, -48), SilencePoint(20_000, -48)),
                    0, levels, 20_000, 1L))
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                host.layoutDirection = direction
                for (dark in listOf(false, true)) {
                    val base = if (dark) Color.BLACK else Color.WHITE
                    val primary = activity.getColor(if (dark) android.R.color.system_primary_dark
                        else android.R.color.system_primary_light)
                    val muted = activity.getColor(if (dark) android.R.color.system_on_surface_variant_dark
                        else android.R.color.system_on_surface_variant_light)
                    levels.fill(-10f)
                    slots.bind(host, graphItem, dark, bounds, 0)
                    host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    host.layout(0, 0, width, height)
                    val graph = host.getChildAt(0) as NativeSettingsCurve
                    assertTrue(graph.isAttachedToWindow && graph.layoutDirection == direction)
                    fun render() {
                        frame.eraseColor(base)
                        graph.draw(Canvas(frame))
                    }
                    render()
                    org.junit.Assert.assertEquals(primary, frame.getPixel(x, midY))
                    org.junit.Assert.assertEquals(primary, frame.getPixel(Math.round(left), midY))
                    val filled = frame.getPixel(x, binY)
                    assertTrue("Expected a filled histogram above the curve", filled != base)
                    levels.fill(-96f)
                    render()
                    org.junit.Assert.assertEquals("Redraw must preserve the bound histogram", filled, frame.getPixel(x, binY))
                    slots.bind(host, graphItem, dark, bounds, 0)
                    render()
                    org.junit.Assert.assertEquals("Rebind must sample even the same list", base, frame.getPixel(x, binY))
                    slots.bind(host, graphItem.copy(enabled = false), dark, bounds, 0)
                    assertTrue(host.getChildAt(0) === graph && !graph.isEnabled)
                    render()
                    org.junit.Assert.assertEquals(muted, frame.getPixel(Math.round(left), midY))
                    org.junit.Assert.assertEquals(primary, frame.getPixel(x, midY))
                }
            }
        } finally {
            slots.clear()
            frame.recycle()
            controller.close()
        }
    }

    @Test fun invalidatedDragConsumesOnlyItsOwnRemainingStream() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        val host = FrameLayout(activity)
        val edits = mutableListOf<Pair<String, String>>()
        val slots = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources) { id, payload -> edits += id to payload }
        val bounds = intArrayOf(0, 0, 0, 720, 420)
        try {
            activity.setContentView(host)
            val points = listOf(SilencePoint(20, -48), SilencePoint(20_000, -48))
            fun bind(rev: Long) = slots.bind(host, NativeItem("curve.graph", "Threshold", kind = "settings-curve",
                curve = NativeSettingsCurveModel(points, 0, null, 20_000, rev)), false, bounds, 0)
            bind(1L)
            host.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(420, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, 720, 420)
            val graph = host.getChildAt(0) as NativeSettingsCurve
            val dm = activity.resources.displayMetrics
            val pen = Paint(Paint.ANTI_ALIAS_FLAG)
            pen.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, dm)
            val x = pen.measureText("-96") + 8 * dm.density
            val tick = pen.fontMetrics.let { it.bottom - it.top }
            pen.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, dm)
            val y = (420 + pen.fontMetrics.bottom - pen.fontMetrics.top - tick / 2) / 2
            var now = android.os.SystemClock.uptimeMillis()
            var start = now
            fun deliver(action: Int, atY: Float = y): Boolean {
                now++
                if (action == android.view.MotionEvent.ACTION_DOWN) start = now
                val event = android.view.MotionEvent.obtain(start, now, action, x, atY, 0)
                return try { graph.onTouchEvent(event) } finally { event.recycle() }
            }
            val down = android.view.MotionEvent.ACTION_DOWN
            val move = android.view.MotionEvent.ACTION_MOVE
            val up = android.view.MotionEvent.ACTION_UP
            val cancel = android.view.MotionEvent.ACTION_CANCEL
            assertTrue(!deliver(move))
            assertTrue(deliver(down))
            assertTrue(deliver(move, y + 48f))
            bind(2L)
            assertTrue(host.getChildAt(0) === graph)
            assertTrue(deliver(move, y + 64f))
            assertTrue(deliver(up, y + 64f))
            assertTrue(!deliver(up) && edits.isEmpty())
            assertTrue(deliver(down))
            graph.cancelDrag()
            assertTrue(deliver(cancel))
            assertTrue(!deliver(move) && edits.isEmpty())
            assertTrue(deliver(down) && deliver(up))
            org.junit.Assert.assertEquals(listOf("curve.graph" to "2:0:20:-48"), edits)
        } finally {
            slots.clear()
            controller.close()
        }
    }

    @Test fun shortValuesKeepTheReleasedHeaderLineBreakAndDbLabelGutter() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val activity = controller.get()
            for ((fontScale, direction) in listOf(1f to View.LAYOUT_DIRECTION_LTR, 1.6f to View.LAYOUT_DIRECTION_RTL)) {
                val config = android.content.res.Configuration(activity.resources.configuration)
                config.fontScale = fontScale
                val context = activity.createConfigurationContext(config)
                val host = FrameLayout(context)
                host.layoutDirection = direction
                activity.setContentView(host)
                val dm = context.resources.displayMetrics
                val dp = dm.density
                val pen = Paint(Paint.ANTI_ALIAS_FLAG)
                pen.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, dm)
                val tick = pen.fontMetrics
                val tickHeight = tick.bottom - tick.top
                val gutter = pen.measureText("-96")
                val zeroWidth = pen.measureText("0")
                pen.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, dm)
                val header = pen.fontMetrics
                val line = header.bottom - header.top
                val max = pen.measureText("20000 Hz") + pen.measureText("-96 dBFS") + 12 * dp
                val current = pen.measureText("20 Hz") + pen.measureText("-48 dBFS") + 12 * dp
                val width = ((current + max) / 2).toInt()
                assertTrue(current <= width && width < max)
                val h = Math.round(480 * dp)
                val preferred = Math.round(maxOf(245 * dp, 2 * line + 4 * dp + 16 * dp + tickHeight * 1.5f +
                    maxOf(160 * dp, 4 * (tickHeight + 8 * dp))))
                val slots = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources) { _, _ -> error("Drawing dispatched an edit") }
                val actual = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
                val expected = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
                try {
                    val model = NativeSettingsCurveModel(listOf(SilencePoint(20, -48), SilencePoint(20_000, -48)),
                        0, null, 20_000, 1L)
                    slots.bind(host, NativeItem("curve.graph", "Curve", kind = "settings-curve", curve = model),
                        false, intArrayOf(0, 0, 0, width, h), 0)
                    val graph = host.getChildAt(0) as NativeSettingsCurve
                    val spec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                    graph.measure(spec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    org.junit.Assert.assertEquals(preferred, graph.measuredHeight)
                    host.measure(spec, View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    host.layout(0, 0, width, h)
                    assertTrue(graph.isAttachedToWindow && graph.layoutDirection == direction)
                    actual.eraseColor(Color.WHITE)
                    expected.eraseColor(Color.WHITE)
                    graph.draw(Canvas(actual))
                    val canvas = Canvas(expected)
                    pen.color = context.getColor(android.R.color.system_on_surface_light)
                    canvas.drawText("20 Hz", 0f, -header.top, pen)
                    canvas.drawText("-48 dBFS", maxOf(0f, width - pen.measureText("-48 dBFS")),
                        line + 4 * dp - header.top, pen)
                    fun crop(bitmap: Bitmap, y: Int, w: Int, rows: Int) = IntArray(w * rows).also {
                        bitmap.getPixels(it, 0, w, 0, y, w, rows)
                    }
                    val headerRows = (2 * line + 4 * dp).toInt()
                    val wantHeader = crop(expected, 0, width, headerRows)
                    assertTrue(wantHeader.any { it != Color.WHITE })
                    assertArrayEquals(wantHeader, crop(actual, 0, width, headerRows))
                    pen.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, dm)
                    pen.color = context.getColor(android.R.color.system_on_surface_variant_light)
                    val labelTop = 2 * line + 4 * dp + 8 * dp
                    canvas.drawText("0", gutter - zeroWidth, labelTop - tick.top, pen)
                    val col = kotlin.math.ceil(gutter + dp).toInt()
                    val top = labelTop.toInt()
                    val rows = kotlin.math.ceil(tickHeight).toInt()
                    val wantTick = crop(expected, top, col, rows)
                    assertTrue(wantTick.any { it != Color.WHITE })
                    assertArrayEquals(wantTick, crop(actual, top, col, rows))
                } finally {
                    actual.recycle()
                    expected.recycle()
                    slots.clear()
                }
            }
        } finally {
            controller.close()
        }
    }
}
