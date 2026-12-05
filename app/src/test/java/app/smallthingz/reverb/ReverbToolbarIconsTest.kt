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
import app.smallthingz.nativecomponents.reverb.ButtonPresentation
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
    private fun bind(button: Button, role: Int, sizeDp: Int, leading: Boolean) =
        reverbButtonPresentation.bind(button, role, sizeDp, leading, normalEdge)

    @Test fun stockBackgroundToStorage() = mountedReentry(restore = false, plain = false)
    @Test fun stockBackgroundToPlain() = mountedReentry(restore = false, plain = true)
    @Test fun stockRestoreToStorage() = mountedReentry(restore = true, plain = false)
    @Test fun stockRestoreToPlain() = mountedReentry(restore = true, plain = true)

    private fun mountedReentry(restore: Boolean, plain: Boolean) {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val themed = ContextThemeWrapper(host.get(), R.style.Theme_Reverb_Dark)
            val parent = object : android.widget.LinearLayout(themed) {
                var once: (() -> Unit)? = null
                override fun requestLayout() {
                    val action = once
                    once = null // Disarm before any nested framework call.
                    super.requestLayout()
                    action?.invoke()
                }
            }
            val first = reverbButtonPresentation
            val next = ButtonPresentation(
                app.smallthingz.reverb.nativeui.ReverbAndroidTypography.port(),
                R.id.reverb_toolbar_icon_binding,
                R.id.native_settings_storage,
                R.drawable.reverb_icon_warning,
                R.drawable.reverb_icon_settings,
                R.drawable.reverb_icon_format_list_bulleted,
                R.drawable.reverb_icon_arrow_back,
                R.drawable.reverb_icon_save,
                R.drawable.reverb_icon_export_range,
                R.drawable.reverb_icon_delete,
                R.drawable.reverb_icon_close,
                R.drawable.reverb_icon_check,
                R.drawable.reverb_icon_undo,
                R.drawable.reverb_icon_share,
                R.drawable.reverb_icon_select_all,
                R.drawable.reverb_icon_info,
                R.drawable.reverb_icon_edit,
                R.drawable.reverb_icon_content_cut,
                R.drawable.reverb_icon_folder,
                R.drawable.reverb_icon_restart_alt,
                R.drawable.reverb_brand_plate,
                R.drawable.ic_launcher_foreground,
                R.color.reverb_brand_outline,
            )
            val tag = R.id.native_settings_storage
            val p0 = intArrayOf(3, 5, 7, 11)
            fun padding(b: Button) = intArrayOf(b.paddingStart, b.paddingTop, b.paddingEnd, b.paddingBottom)
            fun mount() = Button(themed).also {
                it.background = null // null -> non-null forces View.setBackgroundDrawable to request layout
                it.setPaddingRelative(3, 5, 7, 11)
                parent.addView(it, 80, 60)
            }
            val target = mount()
            val sibling = mount()
            val control = mount()
            host.get().setContentView(parent)
            fun outer(b: Button) = first.bindStorage(b, ButtonPresentation.PLAIN, 0, false, normalEdge,
                true, Color.BLACK, Color.WHITE, 0)
            fun successor(b: Button) {
                if (plain) next.bind(b, ButtonPresentation.PLAIN, 0, false, normalEdge)
                else next.bindStorage(b, ButtonPresentation.BACK, 19, true, normalEdge,
                    false, Color.BLUE, Color.GRAY, 0)
            }
            val move = intArrayOf(12, 0, 12, 0)
            outer(control)
            val oldControl = control.getTag(tag) as IntArray
            successor(control)
            val expected = control.getTag(tag) as IntArray?
            if (plain) assertNull(expected) else {
                assertNotSame(oldControl, expected)
                assertArrayEquals(p0, expected)
            }
            assertArrayEquals(p0, oldControl)
            if (restore) outer(target)
            val prior = target.getTag(tag) as IntArray?
            if (restore) {
                assertArrayEquals(p0, prior)
                assertArrayEquals(move, padding(target))
            } else assertNull(prior)
            val exact = View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY)
            parent.measure(exact, exact)
            parent.layout(0, 0, 300, 300)
            assertTrue(target.isAttachedToWindow)
            assertFalse(parent.isLayoutRequested)
            var hits = 0
            var published: IntArray? = null
            parent.once = {
                hits++
                val frames = Thread.currentThread().stackTrace
                fun inCall(type: String, name: String) = frames.any { it.className == type && it.methodName == name }
                assertTrue(inCall("android.view.View", "requestLayout"))
                if (restore) {
                    // TextView delegates to View; internalSetPadding writes all four sides, then
                    // requests layout before ButtonStorage.restore can clear the published receipt.
                    assertTrue(inCall("android.widget.TextView", "setPaddingRelative"))
                    assertTrue(inCall("android.view.View", "internalSetPadding"))
                    assertTrue(inCall("app.smallthingz.nativecomponents.reverb.ButtonStorage", "restore"))
                    assertSame(prior, target.getTag(tag))
                } else {
                    // The first non-null background is installed before its layout request;
                    // the outer storage call has published the receipt but not set move padding.
                    assertTrue(inCall("android.view.View", "setBackgroundDrawable"))
                    assertNotNull(target.background)
                }
                published = target.getTag(tag) as IntArray
                assertArrayEquals(p0, published)
                assertArrayEquals(p0, padding(target))
                outer(sibling)
                assertArrayEquals(move, padding(sibling))
                assertArrayEquals(p0, sibling.getTag(tag) as IntArray)
                // Exercise the public entry directly inside the synchronous parent callback.
                if (plain) next.bind(target, ButtonPresentation.PLAIN, 0, false, normalEdge)
                else successor(target)
            }
            outer(target)
            assertEquals(1, hits)
            val current = target.getTag(tag) as IntArray?
            assertArrayEquals(oldControl, published)
            if (plain) {
                assertNull(current)
                assertNull(target.getTag(R.id.reverb_toolbar_icon_binding))
                assertArrayEquals(p0, padding(control))
            } else {
                assertNotNull(current)
                assertNotSame(published, current)
                assertNotSame(sibling.getTag(tag), current)
                assertArrayEquals(expected, current)
                assertArrayEquals(intArrayOf(0, 0, 0, 0), padding(control))
                assertNotNull(target.compoundDrawablesRelative[0])
            }
            assertArrayEquals(padding(control), padding(target))
            next.bind(target, ButtonPresentation.PLAIN, 0, false, normalEdge)
            assertArrayEquals(p0, padding(target))
            assertNull(target.getTag(tag))
            assertArrayEquals(move, padding(sibling))
            assertSame(expected, control.getTag(tag))
        } finally {
            host.pause().stop().destroy()
        }
    }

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
        bind(button, ButtonPresentation.LIBRARY, 25, false)
        val centered = button.foreground as LayerDrawable
        assertEquals(25, centered.getLayerWidth(0))
        assertEquals(25, centered.getLayerHeight(0))
        assertEquals(Color.TRANSPARENT, button.currentTextColor)
        assertEquals("Bibliothèque", button.createAccessibilityNodeInfo().text.toString())
        assertTrue(button.performClick())
        assertEquals(1, clicks)
        bind(button, ButtonPresentation.LIBRARY, 25, false)
        assertSame(centered, button.foreground)
        val picture = render(centered, 54)
        assertTrue((0 until 54).any { y -> (0 until 54).any { x -> picture.getPixel(x, y) == ink } })

        val attr = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorError))
        val error = try { attr.getColor(0, 0) } finally { attr.recycle() }
        assertNotEquals(0, error)
        bind(button, ButtonPresentation.DISCARD, 25, false)
        val discard = render(requireNotNull(button.foreground), 54)
        assertTrue((0 until 54).any { y -> (0 until 54).any { x -> discard.getPixel(x, y) == error } })
        button.isEnabled = false
        bind(button, ButtonPresentation.DISCARD, 25, false)
        val unavailable = render(requireNotNull(button.foreground), 54)
        val maxAlpha = (0 until 54).maxOf { y -> (0 until 54).maxOf { x -> Color.alpha(unavailable.getPixel(x, y)) } }
        assertEquals(71, maxAlpha)

        button.text = "Supprimer"
        button.setTextColor(freshInk)
        bind(button, ButtonPresentation.DELETE, 18, true)
        assertNull(button.foreground)
        assertEquals(18, button.compoundDrawablesRelative[0].bounds.width())
        assertEquals(freshInk, button.currentTextColor)
        assertEquals("Supprimer", button.createAccessibilityNodeInfo().text.toString())
        assertFalse(button.isEnabled)
        bind(button, ButtonPresentation.PLAIN, 0, false)
        assertTrue(button.compoundDrawablesRelative.all { it == null })
        assertEquals(freshInk, button.currentTextColor)
    }

    @Test fun brandUsesActualLauncherLayersInsideAnOutlinedCircle() {
        val button = Button(context)
        val background = button.background
        val ink = button.textColors
        button.text = "Reverb"
        bind(button, ButtonPresentation.BRAND, 46, false)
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
        bind(button, ButtonPresentation.PLAIN, 0, false)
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
                bind(button, if (alert) ButtonPresentation.INCIDENTS_ALERT else ButtonPresentation.INCIDENTS, 23, false)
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
        bind(button, ButtonPresentation.BACK, 24, false)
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
