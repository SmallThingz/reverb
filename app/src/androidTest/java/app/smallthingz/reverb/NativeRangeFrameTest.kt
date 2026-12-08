package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import app.smallthingz.nativecomponents.reverb.NativeLibraryRaster
import app.smallthingz.nativecomponents.reverb.RangeLayers
import org.smallthingz.ui.NativeSurfaceMaterial
import app.smallthingz.nativecomponents.reverb.RangeViewSlots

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
        val view = NativeLibraryRangeView(context, R.string.range_export_duration, R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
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
            val dark = NativeSurfaceMaterial.isDark(context)
            val primary = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.FILLED_FILL)
            val track = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.MUTED_INK)
            val emphasis = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.TERTIARY)
            val markerInk = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.NEUTRAL_INK)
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
                color = (markerInk and 0xffffff) or 0xa0000000.toInt()
            }
            view.layoutDirection = View.LAYOUT_DIRECTION_RTL
            view.layout(0, 0, w, h)
            view.samples(coarse, detail, detailComplete = false)
            view.bind(1000, 0, 1000, null)
            view.draw(canvas)
            fun owned(name: String) = view.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(view)
            val coarseOwner = owned("lastCoarse")
            val detailOwner = owned("lastDetail")
            val coarseBody = owned("bodyWords") as FloatArray
            val coarseGeneration = coarseBody.copyOf()
            assertEquals(0f, coarseBody[6], 0f)
            assertEquals(0, owned("detailBuiltCount"))
            // A completed pass can have identical samples. Metadata must still reach the renderer.
            view.samples(coarse.copyOf(), detail.copyOf(), detailComplete = true)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            view.draw(canvas)
            assertSame(coarseOwner, owned("lastCoarse"))
            assertSame(detailOwner, owned("lastDetail"))
            assertEquals(detail.size, owned("detailBuiltCount"))
            assertSame(coarseBody, owned("bodyWords"))
            assertEquals(1f, coarseBody[6], 0f)
            assertFalse(coarseGeneration.contentEquals(coarseBody))
            NativeLibraryRaster.INSTANCE.waveform(baseline, coarse, detail)
            NativeLibraryRaster.INSTANCE.bind(baseline, 1000, 0, 1000, 0, 0, 0, 0, false, 0, 1000)
            fun raster() {
                pixels.rewind()
                NativeLibraryRaster.INSTANCE.draw(baseline, pixels, w, h, density, 0, ink, accent)
                bitmap.copyPixelsFromBuffer(pixels)
            }
            // Independent handle and explicit released roles check the View's wiring, not the painter itself.
            try {
                val body = checkNotNull(RangeLayers.INSTANCE.libraryBody(baseline, w, h, density,
                    primary, track, emphasis))
                bitmap.copyPixelsFromBuffer(body)
            } finally {
                RangeLayers.INSTANCE.releaseBody(baseline)
            }
            refCanvas.drawBitmap(bitmap, null, bounds, paint)
            assertTrue("static body roles", output.sameAs(reference))
            // Warm the separate legacy benchmark after releaseBody discarded its surface.
            // Its old ink/accent palette is intentionally not the current View's pixel oracle.
            raster()
            val field = view.javaClass.getDeclaredField("bodyPainter").apply { isAccessible = true }
            val cachedOwner = field.get(view)
            val cachedPicture = checkNotNull(owned("bodyPicture"))
            val cachedWords = owned("bodyWords") as FloatArray
            val generation = cachedWords.copyOf()
            // External immutable image is only the composition oracle, not production cached storage.
            val cached = output.copy(Bitmap.Config.ARGB_8888, false)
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
                assertSame(cachedOwner, field.get(view))
                assertSame(cachedWords, owned("bodyWords"))
                assertSame("cursor frame must reuse the framework recording", cachedPicture, owned("bodyPicture"))
                assertArrayEquals("retained native body packet at frame $frame", generation, cachedWords, 0f)
                refCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                // This immutable composition snapshot was independently checked against the raster oracle.
                // It is not evidence that the production Canvas painter retained a Bitmap.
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
            assertSame(cachedWords, owned("bodyWords"))
            assertSame(cachedPicture, owned("bodyPicture"))
            assertArrayEquals(generation, cachedWords, 0f)
            view.samples(coarse.copyOf(), detail.copyOf())
            view.draw(canvas)
            assertSame(cachedWords, owned("bodyWords"))
            assertSame(cachedPicture, owned("bodyPicture"))
            assertArrayEquals(generation, cachedWords, 0f)
            view.bind(1000, 200, 800, null)
            view.draw(canvas)
            val selected = cachedWords.copyOf()
            assertFalse(generation.contentEquals(selected))
            assertNotSame(cachedPicture, owned("bodyPicture"))
            detail[12] = 1f - detail[12]
            view.samples(coarse, detail)
            view.draw(canvas)
            assertFalse(selected.contentEquals(cachedWords))
            view.layout(0, 0, w - 1, h)
            view.draw(canvas)
            assertNotSame(cachedOwner, field.get(view))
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
            Log.i("NativeRangeFrameTest", "640x96, 60 frames: legacy raster=$before ns Android body=$after ns")
        } finally {
            NativeLibraryRaster.INSTANCE.release(baseline)
            view.close()
        }
    }

    @Test
    fun progressiveUploadsKeepOwnedChannelsAcrossCountOnlyDeliveryAndRevoke() = runOnDeviceMain {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val view = NativeLibraryRangeView(context, R.string.range_export_duration,
            R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
        try {
            view.layout(0, 0, 320, 80)
            view.bindLibrary(1000, 0, 1000, null, false)
            val canvas = Canvas(Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888))
            fun field(name: String) = view.javaClass.getDeclaredField(name).apply { isAccessible = true }
            val coarse = floatArrayOf(.2f, .8f, .3f)
            val detail = floatArrayOf(.1f, .9f, .4f, .6f)
            val c = field("lastCoarse")
            val d = field("lastDetail")
            val pending = field("uploadPending")
            view.waveformProgress(coarse, 1, detail, 1, true, false)
            val ownedC = c.get(view) as FloatArray
            val ownedD = d.get(view) as FloatArray
            assertNotSame(coarse, ownedC)
            assertNotSame(detail, ownedD)
            view.waveformProgress(coarse, 3, detail, 2, true, false)
            assertSame(ownedC, c.get(view))
            assertSame(ownedD, d.get(view))
            coarse.fill(0f)
            detail.fill(0f)
            assertArrayEquals(floatArrayOf(.2f, .8f, .3f), ownedC, 0f)
            assertArrayEquals(floatArrayOf(.1f, .9f, .4f, .6f), ownedD, 0f)
            assertEquals(3, field("coarseBuiltCount").getInt(view))
            assertEquals(2, field("detailBuiltCount").getInt(view))
            assertTrue(pending.getBoolean(view))
            view.draw(canvas)
            assertFalse(pending.getBoolean(view))
            view.waveformProgress(ownedC.copyOf(), 3, detail, 4, false, true)
            assertSame(ownedC, c.get(view))
            assertNotSame(ownedD, d.get(view))
            assertTrue(pending.getBoolean(view))
            view.waveformProgress(coarse, 0, detail, 0, false, false)
            assertNull(c.get(view))
            assertNull(d.get(view))
            assertFalse(pending.getBoolean(view))
            view.draw(canvas)
        } finally {
            view.close()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    fun libraryRolePixelsRetargetOnOneRangeWithoutRecoloringHome() = runOnDeviceMain {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = android.content.res.Configuration(base.resources.configuration).apply { densityDpi = 160 }
        val context = base.createConfigurationContext(config)
        val view = NativeLibraryRangeView(context, R.string.range_export_duration,
            R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
        val layers = app.smallthingz.nativecomponents.reverb.RangeLayers.INSTANCE
        try {
            val w = 320
            val h = 128
            view.layoutDirection = View.LAYOUT_DIRECTION_RTL
            view.layout(0, 0, w, h)
            assertEquals(1f, context.resources.displayMetrics.density, 0f)
            val id = view.javaClass.getDeclaredField("handle").apply { isAccessible = true }.getLong(view)
            val anchor = PlaybackPositionAnchor(161, 0L, false, 640, 1L, this)
            fun image() = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            fun frame() = image().also { view.draw(Canvas(it)) }
            fun legacyBody(track: Int, body: Int): Bitmap = image().also {
                try {
                    it.copyPixelsFromBuffer(checkNotNull(layers.body(id, w, h, 1f, track, body)))
                } finally { layers.releaseBody(id) }
            }
            fun rolePixel(actual: Int, color: Int, alpha: Int) {
                assertTrue("alpha ${Color.alpha(actual)} vs $alpha", kotlin.math.abs(Color.alpha(actual) - alpha) <= 1)
                // Low-alpha premultiplied raster: compare stored channel units, not straight RGB.
                for (shift in intArrayOf(0, 8, 16)) {
                    val diff = ((actual ushr shift) and 255) * Color.alpha(actual) -
                        ((color ushr shift) and 255) * alpha
                    assertTrue("channel $shift: $actual vs $color @ $alpha", kotlin.math.abs(diff) <= 2 * 255)
                }
            }
            view.samples(FloatArray(64) { .06f }, FloatArray(128) { .06f })
            view.bind(640, 0, 320, anchor)
            layers.motion(id, 1f, 1f, .5f, 0f) // actual renderer, fixed partial detail, no clock
            val home = frame()
            assertNull("fronts retain destination clipping, not Picture bounds",
                view.javaClass.getDeclaredField("bodyPicture").apply { isAccessible = true }.get(view))
            view.bindLibrary(640, 0, 320, anchor, true)
            for (dark in listOf(false, true)) {
                view.setLibraryPalette(dark)
                val primary = context.getColor(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light)
                val track = context.getColor(if (dark) android.R.color.system_on_surface_variant_dark else android.R.color.system_on_surface_variant_light)
                val emphasis = context.getColor(if (dark) android.R.color.system_tertiary_dark else android.R.color.system_tertiary_light)
                val marker = context.getColor(if (dark) android.R.color.system_on_surface_dark else android.R.color.system_on_surface_light)
                val picture = frame()
                rolePixel(picture.getPixel(162, 40), emphasis, 33) // outside white detail core
                rolePixel(picture.getPixel(80, 24), marker, 160) // x=80.5 even in RTL
                // At x=240 the partially translucent unselected contour overlays the track.
                // Use the unchanged original painter there, far from either vertical line.
                val expected = legacyBody(track, primary).getPixel(240, 64)
                assertEquals(expected, picture.getPixel(240, 64))
                assertNotEquals(expected, legacyBody(track xor 0xffffff, primary).getPixel(240, 64))
                assertNotEquals(expected, legacyBody(track, primary xor 0xffffff).getPixel(240, 64))
            }
            view.bind(640, 0, 320, anchor)
            assertTrue("Home recovers its original complete composition", home.sameAs(frame()))
        } finally { view.close() }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    fun qualifiedLibraryPalettePaintsBeforeFirstRangeBind() = runOnDeviceMain {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration)
            .apply { densityDpi = 160 })
        val view = NativeLibraryRangeView(context, R.string.range_export_duration,
            R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
        try {
            view.layout(0, 0, 320, 128)
            view.setLibraryPalette(false)
            view.samples(FloatArray(64) { .06f }, FloatArray(128) { .06f })
            val handle = view.javaClass.getDeclaredField("handle").apply { isAccessible = true }.getLong(view)
            // Supply geometry, not palette, to the actual handle. A pristine handle with
            // neither frame nor data would be empty regardless of the chosen painter.
            app.smallthingz.nativecomponents.reverb.RangeLayers.INSTANCE.motion(handle, 1f, 1f, .5f, 0f)
            for (dark in listOf(false, true)) {
                if (dark) view.setLibraryPalette(true)
                val bitmap = Bitmap.createBitmap(320, 128, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                val shoulder = bitmap.getPixel(162, 40)
                val ink = context.getColor(if (dark) android.R.color.system_tertiary_dark else android.R.color.system_tertiary_light)
                assertEquals(33, Color.alpha(shoulder))
                for (shift in intArrayOf(0, 8, 16)) {
                    val delta = ((shoulder ushr shift) and 255) - ((ink ushr shift) and 255)
                    assertTrue("tertiary shoulder before bind ($dark)", kotlin.math.abs(delta) <= 8)
                }
            }
        } finally { view.close() }
    }

    @Test fun onlyTheMatchingLiveMountMayChangeTheRangeInsetAtUnchangedBounds() = runOnDeviceMain {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wave = NativeLibraryRangeView(context, R.string.range_export_duration,
            R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
        val live = android.widget.FrameLayout(context)
        val preview = android.widget.FrameLayout(context).also(RangeViewSlots::markPreview)
        val other = android.widget.FrameLayout(context)
        val id = "test.trim-inset.range"
        fun mount(host: android.widget.FrameLayout, inset: Int) =
            RangeViewSlots.mountWithTrimInset(host, id, 9, 6, 40, 12, inset)
        try {
            wave.tag = id
            RangeViewSlots.publish(id, wave)
            mount(live, 7)
            val spec = View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY)
            live.measure(spec, spec)
            live.layout(0, 0, 100, 100)
            assertEquals(7, wave.trimCardInsetPx)
            val params = wave.layoutParams
            mount(live, 0)
            assertSame(params, wave.layoutParams)
            assertEquals(0, wave.trimCardInsetPx) // zero is a measured inset, not the absent sentinel
            assertEquals(Rect(9, 6, 49, 18), Rect(wave.left, wave.top, wave.right, wave.bottom))
            mount(preview, 11)
            assertEquals(0, preview.childCount)
            assertSame(live, wave.parent)
            assertEquals(0, wave.trimCardInsetPx)
            wave.tag = "retagged"
            mount(other, 13)
            assertEquals(0, other.childCount)
            assertSame(live, wave.parent)
            assertEquals(0, wave.trimCardInsetPx)
            wave.tag = id
            RangeViewSlots.mount(other, id, 2, 3, 30, 20)
            assertSame(other, wave.parent)
            assertEquals(0, wave.trimCardInsetPx) // legacy placement really ran, but did not reset it
            mount(other, -1)
            assertNull(wave.trimCardInsetPx)
        } finally {
            try { RangeViewSlots.retire(id) } finally { wave.close() }
        }
    }
}
