package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRaster

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.util.Log
import android.util.TypedValue
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeRangeFrameTest {
    @Test
    fun sixtyTransportFramesReuseTheBodyAndMatchComposition() = runOnDeviceMain {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val view = NativeLibraryRangeView(context, { _, _ -> }, {}, {})
        val baseline = NativeLibraryRaster.INSTANCE.create()
        try {
            val w = 640
            val h = 96
            val density = context.resources.displayMetrics.density
            val coarse = FloatArray(64) { (it * 7 % 61) / 61f }
            val detail = FloatArray(512) { (it * 19 % 113) / 113f }
            fun color(attr: Int): Int {
                val value = TypedValue()
                if (!context.theme.resolveAttribute(attr, value, true)) return -1
                return if (value.resourceId == 0) value.data else context.getColorStateList(value.resourceId).defaultColor
            }
            val ink = color(android.R.attr.textColorPrimary)
            val accent = color(android.R.attr.colorAccent)
            fun image() = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val output = image()
            val canvas = Canvas(output)
            val reference = image()
            val refCanvas = Canvas(reference)
            val bitmap = image()
            val pixels = ByteBuffer.allocateDirect(bitmap.byteCount)
            val bounds = Rect(0, 0, w, h)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = density.coerceAtMost(w.toFloat())
                color = (ink and 0xffffff) or 0xa0000000.toInt()
            }
            view.layoutDirection = View.LAYOUT_DIRECTION_RTL
            view.layout(0, 0, w, h)
            view.samples(coarse, detail)
            view.bind(1000, 0, 1000, null)
            view.draw(canvas)
            NativeLibraryRaster.INSTANCE.waveform(baseline, coarse, detail)
            NativeLibraryRaster.INSTANCE.bind(baseline, 1000, 0, 1000, 0, 0, 0, 0, false, 0, 1000)
            fun raster() {
                pixels.rewind()
                NativeLibraryRaster.INSTANCE.draw(baseline, pixels, w, h, density, 0, ink, accent)
                bitmap.copyPixelsFromBuffer(pixels)
            }
            raster()
            refCanvas.drawBitmap(bitmap, null, bounds, paint)
            assertTrue("static raster", output.sameAs(reference))
            val field = view.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }
            val cached = field.get(view) as Bitmap
            val generation = cached.generationId
            var before = 0L
            var after = 0L
            val top = (h - h * 0.97f) * 0.5f
            repeat(60) { frame ->
                val ms = frame * 1000 / 59
                val anchor = PlaybackPositionAnchor(ms, 0L, false, 1000, frame.toLong(), this)
                view.bind(1000, 0, 1000, anchor)
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                val begin = System.nanoTime()
                view.draw(canvas)
                after += System.nanoTime() - begin
                assertSame(cached, field.get(view))
                assertEquals("bitmap content generation at frame $frame", generation, cached.generationId)
                refCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                // The cached bitmap was independently checked against the original body's pixels.
                refCanvas.drawBitmap(cached, null, bounds, paint)
                val inset = marker.strokeWidth * 0.5f
                val x = (w * (ms / 1000f)).coerceIn(inset, w - inset)
                refCanvas.drawLine(x, top, x, h - top, marker)
                assertTrue("composed frame $frame", output.sameAs(reference))

                NativeLibraryRaster.INSTANCE.bind(baseline, 1000, 0, 1000, 1, frame.toLong(), ms, 0, false, 0, 1000)
                refCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                val start = System.nanoTime()
                raster()
                refCanvas.drawBitmap(bitmap, null, bounds, paint)
                before += System.nanoTime() - start
            }
            // Clearing hides the cursor but retains ordering for this transport. A stale
            // sample cannot revive it. A different transport may restart from epoch zero.
            fun drawAnchor(anchor: PlaybackPositionAnchor?) {
                view.bind(1000, 0, 1000, anchor)
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                view.draw(canvas)
            }
            refCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            refCanvas.drawBitmap(cached, null, bounds, paint)
            drawAnchor(null)
            assertTrue(output.sameAs(reference))
            drawAnchor(PlaybackPositionAnchor(500, Long.MAX_VALUE, false, 1000, 58, this))
            assertTrue(output.sameAs(reference))
            drawAnchor(PlaybackPositionAnchor(Int.MAX_VALUE, Long.MAX_VALUE, true, 1000, 0, Any()))
            val right = w - marker.strokeWidth * 0.5f
            refCanvas.drawLine(right, top, right, h - top, marker)
            assertTrue(output.sameAs(reference))
            view.samples(coarse, FloatArray(513))
            view.draw(canvas)
            assertEquals(generation, cached.generationId)
            view.samples(coarse.copyOf(), detail.copyOf())
            view.draw(canvas)
            assertEquals(generation, cached.generationId)
            view.bind(1000, 200, 800, null)
            view.draw(canvas)
            val selected = cached.generationId
            assertNotEquals(generation, selected)
            detail[12] = 1f - detail[12]
            view.samples(coarse, detail)
            view.draw(canvas)
            assertNotEquals(selected, cached.generationId)
            view.layout(0, 0, w - 1, h)
            view.draw(canvas)
            assertNotSame(cached, field.get(view))
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            view.draw(canvas)
            val beforeStop = output.copy(Bitmap.Config.ARGB_8888, false)
            view.dispatchWindowVisibilityChanged(View.GONE)
            assertNull(field.get(view))
            view.dispatchWindowVisibilityChanged(View.VISIBLE)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            view.draw(canvas)
            assertTrue("restored waveform and selection", output.sameAs(beforeStop))
            view.close()
            view.bind(1000, 0, 1000, null)
            view.draw(canvas)
            assertNull(field.get(view))
            Log.i("NativeRangeFrameTest", "640x96, 60 frames: original=$before ns cached=$after ns")
        } finally {
            NativeLibraryRaster.INSTANCE.release(baseline)
            view.close()
        }
    }
}
