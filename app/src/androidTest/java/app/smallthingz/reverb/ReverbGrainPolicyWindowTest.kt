package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownSlots
import app.smallthingz.nativecomponents.reverb.NativeSettingsPreviewFaces
import app.smallthingz.nativecomponents.reverb.settingsDropdownRow
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.content.Intent
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.smallthingz.ui.ChoiceStyle
import org.smallthingz.ui.NativeReaderPalette

/** Draw an interior strip away from borders and corners, using device Skia for both paths. */
internal fun materialStrip(drawable: Drawable): IntArray {
    val image = Bitmap.createBitmap(192, 64, Bitmap.Config.ARGB_8888)
    val original = drawable.copyBounds()
    try {
        drawable.setBounds(0, 0, image.width, image.height)
        drawable.draw(Canvas(image))
        return IntArray(128 * 6).also { image.getPixels(it, 0, 128, 32, 24, 128, 6) }
    } finally {
        drawable.bounds = original
        image.recycle()
    }
}

internal fun expectedMaterialStrip(fill: Int, shader: Shader, alpha: Int): IntArray {
    val image = Bitmap.createBitmap(192, 64, Bitmap.Config.ARGB_8888)
    try {
        image.eraseColor(fill)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = shader
        paint.alpha = alpha
        Canvas(image).drawRect(0f, 0f, 192f, 64f, paint)
        return IntArray(128 * 6).also { image.getPixels(it, 0, 128, 32, 24, 128, 6) }
    } finally { image.recycle() }
}

/** Independent reference from released ProceduralNoise: keep only the bitmap footprint
 * used for this comparison, but advance the generator through every 1024-pixel row. */
internal fun releasedMaterialStrip(fill: Int, alpha: Int): IntArray {
    val width = 192
    val height = 64
    val pixels = IntArray(width * height)
    var state = 0x52455642
    for (y in 0 until height) {
        for (x in 0 until 1024) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            if (x < width) {
                val sample = (state ushr 1) % 26
                pixels[y * width + x] = ((5 + sample % 13) shl 24) or
                    (if (sample < 13) 0 else 0x00ffffff)
            }
        }
    }
    val reference = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    return try {
        reference.density = Bitmap.DENSITY_NONE
        expectedMaterialStrip(fill, BitmapShader(reference, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT), alpha)
    } finally { reference.recycle() }
}

@RunWith(AndroidJUnit4::class)
class ReverbGrainPolicyWindowTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun preset(dark: Boolean) {
        val themed = ContextThemeWrapper(context, if (dark) android.R.style.Theme_Material
            else android.R.style.Theme_Material_Light)
        val style = ChoiceStyle(themed, android.R.attr.isLightTheme)
        val reader = NativeReaderPalette.resolve(themed, dark)
        val field = (if (dark) 0xff0e0e0e else 0xfffcfcfc).toInt()
        val page = (if (dark) 0xff000000 else 0xfff6f6f6).toInt()
        assertEquals(page, reader.background)
        assertEquals(reader.onSurface, style.ink)
        assertEquals(reader.onSurfaceVariant, style.muted)
        assertEquals(if (dark) 0xff262626.toInt() else (reader.onSurface and 0xffffff) or 0x24000000, style.edge)
        assertEquals(field, style.field)
        assertEquals(if (dark) 128 else 51, style.grainAlpha)
        assertEquals(if (dark) 255 else 56, reader.pageGrainAlpha)
        val layer = FrameLayout(themed)
        val slots = NativeSettingsDropdownSlots(R.string.open_options, R.string.native_dropdown_previous_option, R.string.native_dropdown_next_option) { _, _ -> error("Unexpected Settings action") }
        val item = NativeItem("choice.rate", "Rate", "48 kHz", kind = "settings-dropdown",
            dropdown = NativeSettingsDropdownModel(listOf("44", "48"), listOf("44.1 kHz", "48 kHz"), 1))
        val bounds = intArrayOf(64, 0, 0, 0, 192, 64)
        val expected = releasedMaterialStrip(field, style.grainAlpha)
        slots.bind(layer, item, bounds, 1)
        val row = requireNotNull(layer.findViewWithTag<View>(item.id))
        assertArrayEquals(expected, materialStrip(row.background))
        fun edgePixels(face: View): List<Int> {
            val image = Bitmap.createBitmap(192, 64, Bitmap.Config.ARGB_8888)
            val original = face.background.copyBounds()
            return try {
                face.background.setBounds(0, 0, 192, 64)
                face.background.draw(Canvas(image))
                listOf(image.getPixel(0, 0), image.getPixel(96, 63), image.getPixel(0, 32))
            } finally {
                face.background.bounds = original
                image.recycle()
            }
        }
        val middle = edgePixels(row)
        val grouped = settingsDropdownRow(themed, style, first = true, last = true)
        assertArrayEquals(expected, materialStrip(grouped.background))
        val rounded = edgePixels(grouped)
        val option = edgePixels(settingsDropdownRow(themed, style, popup = true))
        assertEquals(0, rounded[0])
        assertEquals(255, android.graphics.Color.alpha(middle[0]))
        assertEquals("Middle row leaves the lower seam open", option[1], middle[1])
        assertNotEquals("Last row closes the lower seam", option[1], rounded[1])
        assertNotEquals("Anchor retains its side border", option[2], middle[2])
        val previewLayer = FrameLayout(themed)
        val preview = NativeSettingsPreviewFaces(
                previewLayer, ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources,
                R.string.compression_faster, R.string.compression_smaller, reverbTypography,
            )
        try {
            preview.place(listOf(item), bounds, dark, 1f)
            val face = previewLayer.getChildAt(0)
            assertFalse(face.hasOnClickListeners())
            assertArrayEquals(expected, materialStrip(face.background))
        } finally {
            preview.close()
            slots.clear()
        }
        val drawable = ReverbMaterialBinding.windowEdge(row, dark, false)
        val pageGrain = (drawable as LayerDrawable).getDrawable(1) as ShapeDrawable
        assertSame(pageGrain.paint.shader, ReverbMaterialBinding.foregroundGrain(row))
        val tile = requireNotNull(ReverbMaterialBinding.cachedGrain())
        assertEquals(1024, tile.width)
        assertEquals(1024, tile.height)
        assertEquals(Bitmap.DENSITY_NONE, tile.density)
        // Goldens from main v1, including the old 128px seam and the final generated strip.
        assertEquals(0x0bffffff, tile.getPixel(38, 24))
        assertEquals(0x0e000000, tile.getPixel(48, 24))
        assertEquals(0x07ffffff, tile.getPixel(128, 24))
        assertEquals(0x11ffffff, tile.getPixel(0, 128))
        assertEquals(0x07000000, tile.getPixel(1023, 1023))
        if (!dark) {
            // Released full-tile SHA-256, in row-major ARGB byte order. Read one row at a time.
            val digest = MessageDigest.getInstance("SHA-256")
            val rowPixels = IntArray(tile.width)
            val bytes = ByteBuffer.allocate(tile.width * Int.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
            for (y in 0 until tile.height) {
                tile.getPixels(rowPixels, 0, tile.width, 0, y, tile.width, 1)
                bytes.clear()
                for (pixel in rowPixels) bytes.putInt(pixel)
                digest.update(bytes.array())
            }
            assertEquals("04bafc239a3167b4169e12ac5b3d4b402024bc9bf76256226fd928c7e210420a",
                digest.digest().joinToString("") { "%02x".format(it) })
        }
        assertArrayEquals(releasedMaterialStrip(page, reader.pageGrainAlpha), materialStrip(drawable))
    }

    @Test fun lightNeutralSurfacesPreserveMaterialInkOutlinesAndPresetPropagation() = runOnDeviceMain { preset(false) }

    @Test fun darkPolicyAndGenericLightOptOutStayUnchanged() = runOnDeviceMain {
        preset(true)
        val plain = View(context)
        val fill = 0xffebe7ef.toInt()
        val background = ColorDrawable(fill)
        plain.background = background
        ReverbMaterialBinding.windowEdge(plain, false, false)
        ReverbMaterialBinding.release(plain)
        assertSame(background, plain.background)
        assertEquals(setOf(fill), materialStrip(plain.background).toSet())
    }

    @Test fun dropdownGrainIsFaceLocalAndRestoresTheCallerCanvasOnFailure() = runOnDeviceMain {
        val themed = ContextThemeWrapper(context, android.R.style.Theme_Material_Light)
        val style = ChoiceStyle(themed, android.R.attr.isLightTheme)
        val sentinel = 0xffd01371.toInt()
        for (popup in listOf(false, true)) {
            val face = settingsDropdownRow(themed, style, first = true, last = false, popup = popup)
            val drawable = face.background
            val translated = Bitmap.createBitmap(215, 85, Bitmap.Config.ARGB_8888)
            try {
                translated.eraseColor(sentinel)
                drawable.setBounds(11, 9, 203, 73)
                val canvas = Canvas(translated)
                val count = canvas.saveCount
                drawable.draw(canvas)
                assertEquals(count, canvas.saveCount)
                assertEquals(sentinel, translated.getPixel(10, 9))
                assertEquals(sentinel, translated.getPixel(203, 72))
                val strip = IntArray(128 * 6)
                translated.getPixels(strip, 0, 128, 11 + 32, 9 + 24, 128, 6)
                assertArrayEquals(releasedMaterialStrip(style.field, style.grainAlpha), strip)
                val failure = IllegalStateException("grain paint")
                var passes = 0
                val fault = object : Canvas(translated) {
                    override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
                        assertTrue(paint.isAntiAlias && paint.isDither && paint.isFilterBitmap)
                        if (++passes == 2) {
                            assertSame(ReverbMaterialBinding.foregroundGrain(face), paint.shader)
                            throw failure
                        }
                        super.drawRect(left, top, right, bottom, paint)
                    }
                }
                val before = fault.saveCount
                assertSame(failure, runCatching { drawable.draw(fault) }.exceptionOrNull())
                assertEquals(2, passes)
                assertEquals(before, fault.saveCount)
            } finally { translated.recycle() }
        }
    }

    @Test fun settingsChoicePopupKeepsFieldFillAcrossThemeChanges() = runOnDeviceMain {
        val themed = ContextThemeWrapper(context, android.R.style.Theme_Material_Light)
        val style = ChoiceStyle(themed, android.R.attr.isLightTheme)
        val row = settingsDropdownRow(themed, style, popup = true)
        val shader = ReverbMaterialBinding.foregroundGrain(row)
        var initial: IntArray? = null
        for (dark in listOf(false, true, false)) {
            themed.setTheme(if (dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
            style.refresh()
            assertSame(shader, ReverbMaterialBinding.foregroundGrain(row))
            val fill = (if (dark) 0xff0e0e0e else 0xfffcfcfc).toInt()
            val pixels = materialStrip(row.background)
            assertArrayEquals(releasedMaterialStrip(fill, if (dark) 128 else 51), pixels)
            assertTrue(pixels.toSet().size > 1)
            if (initial == null) initial = pixels else if (!dark) assertArrayEquals(initial, pixels)
        }
    }

    @Test fun retainedMenusCarryLightElevationAndThemeGrainWithGenericOptOut() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var anchor: Button
        lateinit var menu: NativeAnchoredMenu
        val model = NativeAnchoredMenuModel("anchor", listOf(NativeItem("one", "First"), NativeItem("two", "Second")))
        val actions = mutableListOf<String>()
        try {
            runOnDeviceMain {
                anchor = Button(activity).apply { text = "Menu"; tag = model.anchorId }
                activity.setContentView(anchor, android.view.ViewGroup.LayoutParams(240, 80))
                menu = NativeAnchoredMenu(activity)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertTrue(anchor.isAttachedToWindow && anchor.width > 0 && anchor.height > 0)
                assertTrue(menu.show(anchor, null, model, false, { true }, { actions.add(it) }))
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var focused = false
            do {
                runOnDeviceMain {
                    val panel = menu.panel
                    focused = panel != null && panel.isLaidOut && panel.hasWindowFocus()
                }
                if (!focused) SystemClock.sleep(16)
            } while (!focused && SystemClock.uptimeMillis() < deadline)
            assertTrue("The retained menu must acquire window focus before selecting an action", focused)
            runOnDeviceMain {
                val panel = requireNotNull(menu.panel)
                val second = requireNotNull(panel.findViewWithTag<View>("two"))
                assertTrue(second.requestFocusFromTouch())
                val generic = 0xffebe7ef.toInt()
                var firstLight: IntArray? = null
                for ((dark, flat) in listOf(false to null, true to null, false to null, false to generic)) {
                    menu.bindPalette(dark, flat)
                    assertSame(panel, menu.panel)
                    assertSame(second, panel.findViewWithTag<View>("two"))
                    assertSame(second, panel.findFocus())
                    val pixels = materialStrip(panel.background)
                    if (flat != null) {
                        assertTrue(pixels.all { it == flat })
                    } else {
                        val fill = if (dark) 0xff181818.toInt() else android.graphics.Color.WHITE
                        assertArrayEquals(releasedMaterialStrip(fill, if (dark) 128 else 51), pixels)
                        assertTrue(pixels.toSet().size > 1)
                        if (firstLight == null) firstLight = pixels else if (!dark) assertArrayEquals(firstLight, pixels)
                    }
                }
                assertTrue(actions.isEmpty())
                assertTrue(second.performClick())
                assertEquals(listOf("two"), actions)
            }
        } finally {
            runOnDeviceMain { try { menu.close() } finally { activity.finish() } }
        }
    }
}
