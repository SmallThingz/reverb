package app.smallthingz.reverb

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.Button
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReverbToolbarIconsTest {
    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Reverb_Dark)
    private val normalEdge = Color.rgb(38, 38, 38)
    private fun bind(button: Button, role: String?, sizeDp: Int, leading: Boolean) =
        ReverbToolbarIcons.bind(button, role, sizeDp, leading, normalEdge)

    private fun render(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }

    @Test fun centeredArtKeepsButtonSemanticsAndRebindingRestoresVisibleLabels() {
        val button = Button(context).apply { isAllCaps = false }
        val ink = Color.CYAN
        val freshInk = Color.YELLOW
        var clicks = 0
        button.text = "Bibliothèque"
        button.setTextColor(ink)
        button.setOnClickListener { clicks++ }
        bind(button, "library", 25, false)
        val centered = button.foreground as LayerDrawable
        assertEquals(25, centered.getLayerWidth(0))
        assertEquals(25, centered.getLayerHeight(0))
        assertEquals(Color.TRANSPARENT, button.currentTextColor)
        assertEquals("Bibliothèque", button.createAccessibilityNodeInfo().text.toString())
        assertTrue(button.performClick())
        assertEquals(1, clicks)
        bind(button, "library", 25, false)
        assertSame(centered, button.foreground)
        val picture = render(centered, 54)
        assertTrue((0 until 54).any { y -> (0 until 54).any { x -> picture.getPixel(x, y) == ink } })

        val attr = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorError))
        val error = try { attr.getColor(0, 0) } finally { attr.recycle() }
        assertNotEquals(0, error)
        bind(button, "discard", 25, false)
        val discard = render(requireNotNull(button.foreground), 54)
        assertTrue((0 until 54).any { y -> (0 until 54).any { x -> discard.getPixel(x, y) == error } })
        button.isEnabled = false
        bind(button, "discard", 25, false)
        val unavailable = render(requireNotNull(button.foreground), 54)
        val maxAlpha = (0 until 54).maxOf { y -> (0 until 54).maxOf { x -> Color.alpha(unavailable.getPixel(x, y)) } }
        assertEquals(71, maxAlpha)

        button.text = "Supprimer"
        button.setTextColor(freshInk)
        bind(button, "delete", 18, true)
        assertNull(button.foreground)
        assertEquals(18, button.compoundDrawablesRelative[0].bounds.width())
        assertEquals(freshInk, button.currentTextColor)
        assertEquals("Supprimer", button.createAccessibilityNodeInfo().text.toString())
        assertFalse(button.isEnabled)
        bind(button, null, 0, false)
        assertTrue(button.compoundDrawablesRelative.all { it == null })
        assertEquals(freshInk, button.currentTextColor)
    }

    @Test fun brandUsesActualLauncherLayersInsideAnOutlinedCircle() {
        val button = Button(context)
        val background = button.background
        val ink = button.textColors
        button.text = "Reverb"
        bind(button, "brand", 46, false)
        val extent = View.MeasureSpec.makeMeasureSpec(46, View.MeasureSpec.EXACTLY)
        button.measure(extent, extent)
        button.layout(0, 0, 46, 46)
        val picture = Bitmap.createBitmap(46, 46, Bitmap.Config.ARGB_8888)
        button.draw(Canvas(picture))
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
        bind(button, null, 0, false)
        assertSame(background, button.background)
        assertSame(ink, button.textColors)
    }

    @Test fun incidentHistoryChangesGlyphAndOutlineWithoutChangingButtonSemantics() {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val themed = ContextThemeWrapper(host.get(), R.style.Theme_Reverb_Dark)
            val button = Button(themed).apply { isAllCaps = false }
            button.text = "Incidents"
            button.setTextColor(Color.WHITE)
            var clicks = 0
            button.setOnClickListener { clicks++ }
            host.get().setContentView(button, ViewGroup.LayoutParams(46, 46))
            assertTrue(button.isAttachedToWindow)
            assertTrue(button.createAccessibilityNodeInfo().isClickable)
            val attrs = themed.obtainStyledAttributes(intArrayOf(android.R.attr.colorError))
            val error = try { attrs.getColor(0, 0) } finally { attrs.recycle() }
            assertNotEquals(0, error)
            for (alert in listOf(false, true, false)) {
                bind(button, if (alert) "incidents-alert" else "incidents", 23, false)
                val picture = render(requireNotNull(button.foreground), 46)
                val expectedInk = if (alert) error else Color.WHITE
                assertTrue((12 until 34).any { y -> (12 until 34).any { x -> picture.getPixel(x, y) == expectedInk } })
                val border = picture.getPixel(23, 0)
                assertTrue(kotlin.math.abs(Color.alpha(border) - if (alert) 140 else 255) <= 2)
                val expectedEdge = if (alert) error else normalEdge
                for (shift in listOf(0, 8, 16)) {
                    assertTrue(kotlin.math.abs((border ushr shift and 255) - (expectedEdge ushr shift and 255)) <= 2)
                }
                val node = button.createAccessibilityNodeInfo()
                assertEquals("Incidents", node.text.toString())
                assertFalse(node.isCheckable)
                assertFalse(node.isChecked)
                assertTrue(node.isClickable)
                assertTrue(AccessibilityAction.ACTION_CLICK in node.actionList)
            }
            button.performClick()
            assertEquals(1, clicks)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun centeredBackMirrorsTheGlyphAndKeepsItsCenterInRtl() {
        val button = Button(context)
        button.setTextColor(Color.WHITE)
        bind(button, "back", 24, false)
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
