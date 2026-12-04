package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.smallthingz.ui.ChoiceStyle
import org.smallthingz.ui.NativeReaderPalette
import org.smallthingz.ui.NativeSurfaceMaterial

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
        val row = settingsDropdownRow(themed, style)
        row.surface(true, true, popup = false)
        assertArrayEquals(expectedMaterialStrip(field, style.shader(), style.grainAlpha), materialStrip(row.background))
        val drawable = ReverbMaterialBinding.windowEdge(row, dark, false)
        val tile = requireNotNull(ReverbMaterialBinding.cachedGrain())
        assertArrayEquals(expectedMaterialStrip(page, BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT),
            reader.pageGrainAlpha), materialStrip(drawable))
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

    @Test fun settingsChoicePopupKeepsFieldFillAcrossThemeChanges() = runOnDeviceMain {
        val themed = ContextThemeWrapper(context, android.R.style.Theme_Material_Light)
        val style = ChoiceStyle(themed, android.R.attr.isLightTheme)
        val row = settingsDropdownRow(themed, style)
        val shader = style.shader()
        var initial: IntArray? = null
        for (dark in listOf(false, true, false)) {
            themed.setTheme(if (dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
            style.refresh()
            row.surface(false, false, popup = true)
            assertSame(shader, style.shader())
            val fill = (if (dark) 0xff0e0e0e else 0xfffcfcfc).toInt()
            val pixels = materialStrip(row.background)
            assertArrayEquals(expectedMaterialStrip(fill, shader, if (dark) 128 else 51), pixels)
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
                val shader = NativeSurfaceMaterial.grainShader()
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
                        assertArrayEquals(expectedMaterialStrip(fill, shader, if (dark) 128 else 51), pixels)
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
