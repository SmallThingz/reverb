package app.smallthingz.reverb.nativeui

import android.app.Activity
import android.app.Application
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.QUICK_SAVE_TILE_COUNT
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.QuickSaveTileOption
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [TileSurfaceShadow::class, TileTypeScaleShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.nativeui.ReverbAndroidTypography", "org.smallthingz.ui.NativeSurfaceMaterial"])
class QuickTileRowCacheTest {
    private fun option(slot: Int, revision: Char) = QuickSaveTileOption(slot, revision.toString().repeat(32))

    @Test
    fun reorderAndSameRevisionEditsReuseRowsWhileReplacementRetiresOldRevision() = Fixture().use { f ->
        val a = option(7, 'a')
        val b = option(2, 'b')
        f.bind(a, b)
        val firstA = f.views(a)
        val firstB = f.views(b)
        f.bind(b, a)
        assertEquals(firstA, f.views(a))
        assertEquals(firstB, f.views(b))
        assertTrue(firstB.first().top < firstA.first().top)
        assertTrue(f.retired.isEmpty())
        val edited = a.copy(amount = 3)
        f.bind(b, edited)
        assertEquals(firstA, f.views(edited))
        assertTrue(firstA.first().text.toString().endsWith(edited.seconds.toString()))
        assertEquals(6, f.layer.childCount)
        f.bind(b, edited, interactive = false)
        firstA.last().performClick()
        assertTrue(f.clicks.isEmpty())

        val replacement = option(2, 'c')
        f.bind(replacement, a)
        assertEquals(firstB, f.retired)
        val newB = f.views(replacement)
        for (i in newB.indices) assertNotSame(firstB[i], newB[i])
        assertEquals(firstA, f.views(a))
        assertFalse(firstB.last().performClick())
        assertTrue(newB.last().performClick())
        assertEquals(listOf(newB.last().tag), f.clicks)
        f.rows.clear()
        assertEquals(firstB + firstA + newB, f.retired)
        f.rows.clear()
        assertEquals(9, f.retired.size)
        assertEquals(0, f.layer.childCount)
    }

    @Test
    fun removalsKeepOriginalCreationOrderAcrossDisplayedReordering() = Fixture().use { f ->
        val options = arrayOf(option(7, 'a'), option(0, 'b'), option(4, 'c'))
        f.bind(*options)
        val original = options.map(f::views)
        f.bind(*options.reversedArray())
        assertEquals(original.reversed(), options.reversed().map(f::views))
        assertEquals(original.reversed(), original.sortedBy { it.first().top })
        f.bind()
        assertEquals(original.flatten(), f.retired)
        f.rows.clear()
        assertEquals(original.flatten(), f.retired)
        assertEquals(0, f.layer.childCount)

        var previous = emptyList<TextView>()
        for (generation in 0 until 4) {
            val full = Array(QUICK_SAVE_TILE_COUNT) { slot ->
                QuickSaveTileOption(slot, (generation * QUICK_SAVE_TILE_COUNT + slot).toString(16).padStart(32, '0'))
            }
            f.bind(*full)
            assertEquals(3 * QUICK_SAVE_TILE_COUNT, f.layer.childCount)
            assertTrue(previous.all { it.parent == null && !it.hasOnClickListeners() })
            previous = full.flatMap(f::views)
        }
        f.rows.clear()
        assertEquals(0, f.layer.childCount)
        assertTrue(previous.all { it.parent == null && !it.hasOnClickListeners() })
    }

    @Test
    fun invalidDuplicateSlotsCannotPartiallyRetireTheCurrentRows() = Fixture().use { f ->
        val original = option(3, 'a')
        f.bind(original)
        val before = f.views(original)
        assertThrows(IllegalArgumentException::class.java) {
            f.bind(option(3, 'b'), original.copy(amount = 3))
        }
        assertTrue(f.retired.isEmpty())
        assertEquals(before, f.views(original))
        assertEquals(3, f.layer.childCount)
        assertTrue(before.first().text.toString().endsWith(original.seconds.toString()))
        assertTrue(before.last().performClick())
        assertEquals(listOf(before.last().tag), f.clicks)
        f.rows.clear()
        assertEquals(before, f.retired)
    }

    private class Fixture : AutoCloseable {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val layer = FrameLayout(activity.get())
        val clicks = mutableListOf<String>()
        val retired = mutableListOf<View>()
        val rows = NativeSettingsTileRows { id, _ -> clicks.add(id) }
        init {
            activity.get().setContentView(layer)
            layer.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View, child: View) = Unit
                override fun onChildViewRemoved(parent: View, child: View) { retired.add(child) }
            })
        }

        fun views(option: QuickSaveTileOption): List<TextView> {
            val key = "${option.slot}.${option.revision}"
            return listOf(layer.findViewWithTag<TextView>("tile.$key"), layer.findViewWithTag<Button>("tile.pin.$key"),
                layer.findViewWithTag<Button>("tile.delete.$key")).requireNoNulls().onEach { assertTrue(it.isAttachedToWindow) }
        }

        fun bind(vararg options: QuickSaveTileOption, interactive: Boolean = true) {
            val items = options.flatMap { option ->
                val key = "${option.slot}.${option.revision}"
                listOf(NativeItem("tile.$key", "Slot ${option.slot}", option.seconds.toString(), "text"),
                    NativeItem("tile.pin.$key", "Pin"), NativeItem("tile.delete.$key", "Delete"))
            }
            val geometry = mutableListOf(600)
            for (i in items.indices) geometry.addAll(listOf(i, 0, i * 48, 320, (i + 1) * 48))
            rows.bind(layer, items, geometry.toIntArray(), interactive, false)
            layer.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            layer.layout(0, 0, 320, 600)
        }

        override fun close() {
            try { rows.clear() } finally { activity.pause().stop().destroy() }
        }
    }
}

// SDK 35 resolves real system color resources. Skip the Android ELF probe and supply font unit conversion.
@Implements(className = "org.smallthingz.ui.NativeSurfaceMaterial", isInAndroidSdk = false)
class TileSurfaceShadow {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() = Unit
    }
}

@Implements(className = "app.smallthingz.reverb.nativeui.ReverbAndroidTypography", isInAndroidSdk = false)
class TileTypeScaleShadow {
    companion object {
        @JvmStatic @Implementation fun convert(value: Float, density: Float, fontScale: Float, inverse: Boolean) =
            if (inverse) value / (density * fontScale) else value * density * fontScale
    }
}
