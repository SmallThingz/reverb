package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.reverbTypography

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.app.Application
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.QUICK_SAVE_TILE_COUNT
import app.smallthingz.reverb.R
import app.smallthingz.reverb.ReverbService
import app.smallthingz.reverb.formatDurationInput
import app.smallthingz.nativecomponents.reverb.reverbQuickTileBitmap
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileBitmapFactory
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileRowModel
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.QuickSaveTileOption
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileRows
import app.smallthingz.nativecomponents.reverb.ReverbNativeLibraries
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [TileSurfaceShadow::class],
    instrumentedPackages = ["org.smallthingz.ui.NativeSurfaceMaterial"])
class QuickTileRowCacheTest {
    @Before fun loadRenderer() = ReverbNativeLibraries.loadRenderer()

    private fun option(slot: Int, revision: Char) = QuickSaveTileOption(slot, revision.toString().repeat(32))

    @Test
    fun reorderAndSameRevisionEditsReuseRowsWhileReplacementRetiresOldRevision() = Fixture().use { f ->
        val a = option(7, 'a')
        val b = option(2, 'b')
        f.bind(a, b)
        val firstA = f.views(a)
        val firstB = f.views(b)
        assertTrue(firstA.last().requestFocusFromTouch())
        f.bind(b, a)
        assertSame(firstA.last(), f.layer.findFocus())
        assertEquals(firstA, f.views(a))
        assertEquals(firstB, f.views(b))
        assertTrue(firstB.first().top < firstA.first().top)
        assertTrue(f.retired.isEmpty())
        val edited = a.copy(amount = 3)
        f.bind(b, edited)
        assertEquals(firstA, f.views(edited))
        assertEquals(formatDurationInput(edited.seconds), (firstA[2] as TextView).text.toString())
        assertEquals(10, f.layer.childCount)
        f.bind(b, edited, interactive = false)
        assertFalse(firstA.last().isEnabled)
        firstA.last().performClick()
        assertTrue(f.clicks.isEmpty())

        val replacement = option(2, 'c')
        f.bind(replacement, a)
        assertEquals(firstB, f.retired)
        val newB = f.views(replacement)
        for (i in newB.indices) assertNotSame(firstB[i], newB[i])
        assertEquals(firstA, f.views(a))
        assertFalse(firstB.last().performClick())
        assertTrue(newB.last().isEnabled)
        assertTrue(newB.last().performClick())
        assertEquals(listOf(newB.last().tag), f.clicks)
        f.rows.clear()
        assertEquals(firstB + firstA + newB, f.retired)
        f.rows.clear()
        assertEquals(15, f.retired.size)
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

        var previous = emptyList<View>()
        for (generation in 0 until 4) {
            val full = Array(QUICK_SAVE_TILE_COUNT) { slot ->
                QuickSaveTileOption(slot, (generation * QUICK_SAVE_TILE_COUNT + slot).toString(16).padStart(32, '0'))
            }
            f.bind(*full)
            assertEquals(5 * QUICK_SAVE_TILE_COUNT, f.layer.childCount)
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
        val factoryCalls = f.artworkCalls
        assertThrows(IllegalArgumentException::class.java) {
            f.bind(option(3, 'b'), original.copy(amount = 3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            f.bind(original, deleteKey = "4.${original.revision}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            f.bind(original.copy(amount = 3), option(0, 'b'), lastSlotText = "00")
        }
        assertTrue(f.retired.isEmpty())
        assertEquals(factoryCalls, f.artworkCalls)
        assertEquals(before, f.views(original))
        assertEquals(5, f.layer.childCount)
        assertEquals(formatDurationInput(original.seconds), (before[2] as TextView).text.toString())
        assertTrue(before.last().performClick())
        assertEquals(listOf(before.last().tag), f.clicks)
        f.rows.clear()
        assertEquals(before, f.retired)
    }

    @Test
    fun detachedPreviewWithSameKeyDoesNotStealLiveActionsOrRetireLiveFaces() = Fixture().use { live ->
        val option = option(1, 'd')
        live.bind(option)
        val original = live.views(option)
        Fixture(preview = true).use { detached ->
            detached.bind(option.copy(amount = 3), interactive = false)
            val copy = detached.views(option)
            for (i in original.indices) assertNotSame(original[i], copy[i])
            assertEquals(formatDurationInput(option.copy(amount = 3).seconds), (copy[2] as TextView).text.toString())
            assertFalse(copy.last().isEnabled || copy.last().hasOnClickListeners())
            assertFalse(copy.last().performClick())
            detached.rows.clear()
            assertEquals(copy, detached.retired)
        }
        assertEquals(original, live.views(option))
        assertEquals(formatDurationInput(option.seconds), (original[2] as TextView).text.toString())
        assertTrue(original.last().performClick())
        assertEquals(listOf(original.last().tag), live.clicks)
    }

    @Test
    fun physicalTileActionsAdmitRoundPointerFaceAndExpandedFingerTarget() = Fixture().use { f ->
        val option = option(3, 'a')
        f.bind(option)
        val buttons = f.views(option).takeLast(2).map { it as Button }
        val expected = mutableListOf<String>()
        fun downUp(button: Button, tool: Int, fraction: Float): Boolean {
            val source = when (tool) {
                MotionEvent.TOOL_TYPE_MOUSE -> InputDevice.SOURCE_MOUSE
                MotionEvent.TOOL_TYPE_STYLUS -> InputDevice.SOURCE_STYLUS
                else -> InputDevice.SOURCE_TOUCHSCREEN
            }
            val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = tool }
            val coord = MotionEvent.PointerCoords().apply {
                x = button.width * fraction
                y = button.height * fraction
                pressure = 1f
            }
            val t = SystemClock.uptimeMillis()
            fun send(action: Int): Boolean {
                val buttonsDown = if (source == InputDevice.SOURCE_MOUSE &&
                    action == MotionEvent.ACTION_DOWN) MotionEvent.BUTTON_PRIMARY else 0
                val e = MotionEvent.obtain(t, SystemClock.uptimeMillis(), action, 1,
                    arrayOf(pointer), arrayOf(coord), 0, buttonsDown, 1f, 1f, 0, 0, source, 0)
                return try { button.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            val accepted = send(MotionEvent.ACTION_DOWN)
            if (accepted) send(MotionEvent.ACTION_UP)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            return accepted
        }
        val finger = MotionEvent.TOOL_TYPE_FINGER
        for (button in buttons) {
            val density = button.resources.displayMetrics.density
            val size = (48f * density + .5f).toInt()
            assertEquals(size, button.width)
            assertEquals(size, button.height)
            // .18 is inside even the centered 40dp *square*, outside its inscribed circle,
            // but inside the measured 48dp finger target. No sibling dispatch is inferred.
            for (tool in intArrayOf(finger, MotionEvent.TOOL_TYPE_MOUSE, MotionEvent.TOOL_TYPE_STYLUS)) {
                assertTrue(downUp(button, tool, .5f))
                expected.add(button.tag as String)
                assertEquals(expected, f.clicks)
                assertEquals(tool == finger, downUp(button, tool, .18f))
                if (tool == finger) expected.add(button.tag as String)
                assertEquals(expected, f.clicks)
            }
        }
        f.bind(option, interactive = false)
        buttons.forEach {
            assertFalse(it.isEnabled)
            downUp(it, finger, .5f)
        }
        assertEquals(expected, f.clicks)
        f.bind(option)
        assertTrue(buttons.all { it.isEnabled && it.isAttachedToWindow })
        f.bind(option.copy(revision = "b".repeat(32)))
        buttons.forEach {
            assertNull(it.parent)
            downUp(it, finger, .5f)
        }
        assertEquals(expected, f.clicks)
    }

    @Test
    @Config(qualifiers = "mdpi")
    fun retainedSavedOptionLabelsKeepReleasedBreakPolicyAfterWidthChange() = Fixture().use { f ->
        val saved = option(2, 'b')
        f.bind(saved, rowWidth = 320)
        val wide = f.views(saved)
        f.bind(saved, rowWidth = 200)
        val narrow = f.views(saved)
        assertEquals(200, f.layer.width)
        // 200 minus insets 16+4, art 32, actions 48+48 and label gaps 12+12.
        for (index in 1..2) {
            val label = narrow[index] as TextView
            assertSame(wide[index], label)
            assertTrue(label.isAttachedToWindow && label.width in 1..28 && label.text.isNotEmpty())
            assertEquals(android.text.Layout.BREAK_STRATEGY_SIMPLE, label.breakStrategy)
            assertEquals(android.text.Layout.HYPHENATION_FREQUENCY_NONE, label.hyphenationFrequency)
        }
    }

    @Test
    @Config(qualifiers = "mdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun narrowSavedRemoveFitsTheSameSquareVectorInsideItsMeasuredButton() = Fixture().use { f ->
        val saved = option(2, 'b')
        fun alpha(w: Int, h: Int, draw: (android.graphics.Canvas) -> Unit): IntArray {
            val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                draw(android.graphics.Canvas(bitmap))
                return IntArray(w * h).also { a ->
                    bitmap.getPixels(a, 0, w, 0, 0, w, h)
                    for (i in a.indices) a[i] = a[i] ushr 24
                }
            } finally { bitmap.recycle() }
        }
        var wide: Button? = null
        for (narrow in listOf(false, true)) {
            f.bind(saved, rowWidth = if (narrow) 117 else 320)
            val face = f.views(saved).last() as Button
            if (narrow) assertSame(wide, face) else wide = face
            assertEquals(1f, face.resources.displayMetrics.density, 0f)
            // Real row subtracts 16+4 insets, 32 art and 48 pin before measuring Remove.
            val w = if (narrow) 17 else 48
            assertEquals(w, face.width)
            assertEquals(48, face.height)
            assertTrue(face.isAttachedToWindow && face.isEnabled && !face.isPressed && !face.isFocused)
            val actual = alpha(w, 48) { face.draw(it) }
            fun mask(x: Int, y: Int, gw: Int, gh: Int) = alpha(w, 48) { canvas ->
                val drawable = requireNotNull(face.context.getDrawable(R.drawable.reverb_icon_delete)).mutate()
                drawable.setTint(android.graphics.Color.WHITE)
                drawable.setBounds(x, y, x + gw, y + gh)
                drawable.draw(canvas)
            }
            // Independent released placement: visual in outer, glyph box in visual, FIT in glyph box.
            // Narrow Y = 4 + 8 + round((24-17)/2); ordinary X/Y = 4 + 8 + 0.
            val fit = if (narrow) mask(0, 16, 17, 17) else mask(12, 12, 24, 24)
            val stretched = if (narrow) mask(0, 12, 17, 24) else mask(12, 12, 24, 24)
            assertTrue(fit.any { it == 255 } && fit.any { it == 0 })
            assertEquals("old bounds must differ precisely in the constrained case",
                narrow, fit.indices.any { fit[it] != stretched[it] })
            assertArrayEquals("mounted Delete alpha at width $w", fit, actual)
        }
    }

    private class Fixture(private val preview: Boolean = false) : AutoCloseable {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val layer = FrameLayout(activity.get())
        val clicks = mutableListOf<String>()
        val retired = mutableListOf<View>()
        var artworkCalls = 0
            private set
        val rows = NativeSettingsTileRows(reverbTypography, QUICK_SAVE_TILE_COUNT,
            NativeSettingsTileBitmapFactory { looping, amount, unit ->
                artworkCalls++
                reverbQuickTileBitmap(looping, amount, unit)
            },
            R.drawable.reverb_icon_add, R.drawable.reverb_icon_settings, R.drawable.reverb_icon_delete,
            if (preview) null else { id, _ -> clicks.add(id); Unit })
        init {
            if (!preview) activity.get().setContentView(layer)
            layer.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View, child: View) = Unit
                override fun onChildViewRemoved(parent: View, child: View) { retired.add(child) }
            })
        }

        fun views(option: QuickSaveTileOption): List<View> {
            val key = "${option.slot}.${option.revision}"
            val title = requireNotNull(layer.findViewWithTag<TextView>("tile.$key"))
            val at = layer.indexOfChild(title)
            val icon = layer.getChildAt(at - 1)
            val duration = layer.getChildAt(at + 1) as TextView
            assertFalse(icon.isClickable || duration.isClickable)
            return listOf(icon, title, duration, requireNotNull(layer.findViewWithTag<Button>("tile.pin.$key")),
                requireNotNull(layer.findViewWithTag<Button>("tile.delete.$key"))).onEach { assertSame(layer, it.parent); assertEquals(!preview, it.isAttachedToWindow) }
        }

        fun bind(vararg options: QuickSaveTileOption, interactive: Boolean = true,
                 deleteKey: String? = null, lastSlotText: String? = null, rowWidth: Int = 320) {
            val items = options.flatMapIndexed { index, option ->
                val slot = if (index == options.lastIndex && lastSlotText != null) lastSlotText else option.slot.toString()
                val key = "$slot.${option.revision}"
                val model = NativeSettingsTileRowModel(option.buffer == ReverbService.BufferSlot.LOOPING,
                    option.amount, option.unit.symbol, formatDurationInput(option.seconds),
                    NativeSettingsTileRowModel.PIN_ADD, "Slot ${option.slot}", "Not added")
                listOf(NativeItem("tile.$key", "Looping", kind = "text", tileRow = model),
                    NativeItem("tile.pin.$key", "Pin"), NativeItem("tile.delete.${deleteKey ?: key}", "Delete"))
            }
            // This fixture supplies only row origins; production measure supplies every face rect.
            val geometry = IntArray(1 + 5 * items.size)
            geometry[0] = 600
            for (i in items.indices) {
                val at = 1 + 5 * i
                geometry[at] = i
                geometry[at + 3] = rowWidth
            }
            val packet = rows.prepare(layer, items, geometry, interactive, false) ?: IntArray(0)
            var y = 0
            for (at in packet.indices step 10) {
                val caption = 1 + 5 * packet[at]
                geometry[caption + 2] = y
                geometry[caption + 4] = y + packet[at + 1]
                for (action in 0..1) {
                    val dest = caption + 5 * (action + 1) + 1
                    packet.copyInto(geometry, dest, at + 2 + 4 * action, at + 6 + 4 * action)
                    geometry[dest + 1] += y
                    geometry[dest + 3] += y
                }
                y += packet[at + 1]
            }
            rows.bind(layer, items, geometry)
            layer.measure(View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            layer.layout(0, 0, rowWidth, 600)
        }

        override fun close() {
            try { rows.clear() } finally { activity.pause().stop().destroy() }
        }
    }
}

// SDK 35 resolves real system color resources. Skip only the Android surface-material ELF probe.
@Implements(className = "org.smallthingz.ui.NativeSurfaceMaterial", isInAndroidSdk = false)
class TileSurfaceShadow {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() = Unit
    }
}
