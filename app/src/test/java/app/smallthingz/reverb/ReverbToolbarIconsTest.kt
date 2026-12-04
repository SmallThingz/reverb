package app.smallthingz.reverb

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.Button
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReverbToolbarIconsTest {
    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Reverb_Dark)
    private fun render(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }

    @Test fun centeredArtKeepsButtonSemanticsAndRebindingRestoresVisibleLabels() {
        val button = Button(context)
        val ink = Color.CYAN
        val freshInk = Color.YELLOW
        var clicks = 0
        button.text = "Bibliothèque"
        button.setTextColor(ink)
        button.setOnClickListener { clicks++ }
        ReverbToolbarIcons.bind(button, "library", 25, false)
        val centered = button.foreground as LayerDrawable
        assertEquals(25, centered.getLayerWidth(0))
        assertEquals(25, centered.getLayerHeight(0))
        assertEquals(Color.TRANSPARENT, button.currentTextColor)
        assertEquals("Bibliothèque", button.createAccessibilityNodeInfo().text.toString())
        assertTrue(button.performClick())
        assertEquals(1, clicks)
        ReverbToolbarIcons.bind(button, "library", 25, false)
        assertSame(centered, button.foreground)
        val picture = render(centered, 54)
        assertTrue((0 until 54).any { y -> (0 until 54).any { x -> picture.getPixel(x, y) == ink } })

        button.text = "Supprimer"
        button.isEnabled = false
        button.setTextColor(freshInk)
        ReverbToolbarIcons.bind(button, "delete", 18, true)
        assertNull(button.foreground)
        assertEquals(18, button.compoundDrawablesRelative[0].bounds.width())
        assertEquals(freshInk, button.currentTextColor)
        assertEquals("Supprimer", button.createAccessibilityNodeInfo().text.toString())
        assertFalse(button.isEnabled)
        ReverbToolbarIcons.bind(button, null, 0, false)
        assertTrue(button.compoundDrawablesRelative.all { it == null })
        assertEquals(freshInk, button.currentTextColor)
    }

    @Test fun brandUsesActualLauncherLayersInsideAnOutlinedCircle() {
        val button = Button(context)
        val background = button.background
        val ink = button.textColors
        button.text = "Reverb"
        ReverbToolbarIcons.bind(button, "brand", 46, false)
        val picture = render(requireNotNull(button.foreground), 46)
        assertEquals(Color.TRANSPARENT, picture.getPixel(0, 0))
        assertEquals(Color.TRANSPARENT, picture.getPixel(45, 45))
        val reference = render(LayerDrawable(arrayOf(
            context.getDrawable(R.drawable.reverb_brand_plate)!!,
            context.getDrawable(R.drawable.ic_launcher_foreground)!!,
        )), 46)
        val colors = mutableSetOf<Int>()
        for (y in 7 until 39) for (x in 7 until 39) {
            if ((x - 23) * (x - 23) + (y - 23) * (y - 23) > 19 * 19) continue
            assertEquals(reference.getPixel(x, y), picture.getPixel(x, y))
            colors.add(picture.getPixel(x, y))
        }
        assertTrue("The inner mark and plate must both be visible", colors.size > 8)
        val edge = picture.getPixel(23, 0)
        assertTrue(Color.alpha(edge) > 220)
        assertTrue(kotlin.math.abs(Color.red(edge) - Color.red(context.getColor(R.color.reverb_brand_outline))) < 5)
        ReverbToolbarIcons.bind(button, null, 0, false)
        assertSame(background, button.background)
        assertSame(ink, button.textColors)
    }

    @Test fun centeredBackMirrorsTheGlyphAndKeepsItsCenterInRtl() {
        val button = Button(context)
        button.setTextColor(Color.WHITE)
        ReverbToolbarIcons.bind(button, "back", 24, false)
        val drawable = requireNotNull(button.foreground)
        drawable.layoutDirection = View.LAYOUT_DIRECTION_LTR
        val left = render(drawable, 48)
        drawable.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val right = render(drawable, 48)
        var changed = 0
        var largeDifferences = 0
        for (y in 0 until 48) for (x in 0 until 48) {
            val alpha = Color.alpha(left.getPixel(x, y))
            if (kotlin.math.abs(alpha - Color.alpha(right.getPixel(x, y))) > 24) changed++
            if (kotlin.math.abs(alpha - Color.alpha(right.getPixel(47 - x, y))) > 24) largeDifferences++
        }
        assertTrue("The arrow must change direction", changed > 20)
        assertTrue("Horizontal reflection must preserve the bounds and shape", largeDifferences < 8)
    }
}
