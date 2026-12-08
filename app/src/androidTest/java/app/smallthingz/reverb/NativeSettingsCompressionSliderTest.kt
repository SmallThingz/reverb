package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeCompressionSlider
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsCompressionSliderTest {
    private fun NativeDropdownDeviceFixture.sliderItem() = screen.page().items.single { it.kind == "compression-slider" }
    private fun NativeDropdownDeviceFixture.slider(id: String) = anchor(id) as NativeCompressionSlider

    private fun NativeDropdownDeviceFixture.openSlider(direction: Int = View.LAYOUT_DIRECTION_LTR): String {
        await("editable Settings draft and window focus") {
            (surface.findViewWithTag<View>("flac")?.height ?: 0) > 0 && settingsOwner.featureInputReady()
        }
        lateinit var id: String
        runOnDeviceMain {
            surface.layoutDirection = direction
            val draft = settingsOwner.state.displayed
            settingsOwner.draft.edited(draft.copy(snapshot = draft.snapshot.copy(format = ExportFormat.WAV,
                sampleFormat = PcmSampleFormat.PCM_16, flacCompression = 2)))
            assertCollapsedInput()
            val toggle = requireNotNull(surface.findViewWithTag<View>("flac"))
            toggle.requestRectangleOnScreen(Rect(0, 0, toggle.width, toggle.height), true)
        }
        await("visible mounted FLAC switch") {
            surface.findViewWithTag<View>("flac")?.let { it.isEnabled && it.getGlobalVisibleRect(Rect()) } == true
        }
        runOnDeviceMain {
            assertTrue(requireNotNull(surface.findViewWithTag<View>("flac")).performClick())
            val item = sliderItem()
            id = item.id
            assertTrue(id.startsWith("compression.level."))
            assertEquals(ExportFormat.FLAC, settingsOwner.snapshot.format)
            assertEquals("2", item.value)
            assertNull(surface.findViewWithTag<View>("choice.level"))
            actions.clear()
        }
        revealInput(id, direction)
        return id
    }

    private fun NativeDropdownDeviceFixture.revealInput(id: String, direction: Int) {
        await("laid-out compression labels for $id") {
            val face = surface.findViewWithTag<NativeCompressionSlider>(id) ?: return@await false
            val faster = requireNotNull(face.findViewWithTag<TextView>("compression.slider.faster"))
            val smaller = requireNotNull(face.findViewWithTag<TextView>("compression.slider.smaller"))
            val pad = (12 * face.resources.displayMetrics.density).roundToInt()
            faster.height > 0 && smaller.height > 0 && face.height >= maxOf(faster.bottom, smaller.bottom) + pad
        }
        reveal(id)
        await("enabled, fully visible compression input for $id") {
            val input = slider(id).input()
            val visible = Rect()
            input.isEnabled && input.layoutDirection == direction && input.getLocalVisibleRect(visible) &&
                visible == Rect(0, 0, input.width, input.height)
        }
    }

    private fun NativeDropdownDeviceFixture.assertCollapsedInput() {
        assertEquals(ExportFormat.WAV, settingsOwner.snapshot.format)
        assertFalse(screen.page().items.any { it.kind == "compression-slider" && it.enabled })
        val retained = surface.findViewWithTag<View>(INPUT) ?: return
        val before = actions.toList()
        val revision = settingsOwner.state.editRevision
        assertFalse(retained.isEnabled)
        val node = retained.createAccessibilityNodeInfo()
        try {
            assertFalse(node.isEnabled)
            assertFalse(node.actionList.any { it.id == android.R.id.accessibilityActionSetProgress ||
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD })
        } finally { node.recycle() }
        assertFalse(progress(retained, 7f))
        assertFalse(retained.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_END)))
        assertFalse(retained.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MOVE_END)))
        assertEquals(before, actions)
        assertEquals(revision, settingsOwner.state.editRevision)
    }

    private fun NativeCompressionSlider.input(): View = requireNotNull(findViewWithTag<View>(INPUT))

    private fun progress(input: View, value: Float) = input.performAccessibilityAction(
        android.R.id.accessibilityActionSetProgress, Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
        })

    private fun assertRange(input: View, level: Int, enabled: Boolean = true) {
        val node = input.createAccessibilityNodeInfo()
        try {
            assertEquals(SeekBar::class.java.name, node.className.toString())
            assertEquals(input.resources.getString(R.string.compression_level), node.contentDescription.toString())
            assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, node.rangeInfo.type)
            assertEquals(0f, node.rangeInfo.min, 0f)
            assertEquals(8f, node.rangeInfo.max, 0f)
            assertEquals(level.toFloat(), node.rangeInfo.current, 0f)
            assertEquals(level.toFloat().toString(), AccessibilityNodeInfoCompat.wrap(node).stateDescription.toString())
            assertEquals(enabled, node.isEnabled)
            val offered = node.actionList.map { it.id }
            assertEquals(enabled, android.R.id.accessibilityActionSetProgress in offered)
            assertEquals(enabled && level < 8, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in offered)
            assertEquals(enabled && level > 0, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in offered)
        } finally { node.recycle() }
    }

    private fun assertBand(root: NativeCompressionSlider, rtl: Boolean) {
        val input = root.input()
        val faster = requireNotNull(root.findViewWithTag<TextView>("compression.slider.faster"))
        val smaller = requireNotNull(root.findViewWithTag<TextView>("compression.slider.smaller"))
        assertSame(input, root.getChildAt(0))
        assertSame(faster, root.getChildAt(1))
        assertSame(smaller, root.getChildAt(2))
        assertEquals(root.resources.getString(R.string.compression_faster), faster.text.toString())
        assertEquals(root.resources.getString(R.string.compression_smaller), smaller.text.toString())
        val density = root.resources.displayMetrics.density
        val xy = IntArray(2).also(input::getLocationOnScreen)
        val expansion = (10 * density).roundToInt()
        val visualHeight = (44 * density).roundToInt()
        val top = xy[1]
        val bounds = Rect()
        val node = input.createAccessibilityNodeInfo()
        try { node.getBoundsInScreen(bounds) } finally { node.recycle() }
        assertEquals(Rect(xy[0] - expansion, top, xy[0] + input.width + expansion, top + visualHeight), bounds)
        val inset = (16 * density).roundToInt()
        val pad = (12 * density).roundToInt()
        assertEquals(inset, input.left)
        assertEquals(root.width - inset, input.right)
        val rowHeight = maxOf((48 * density).roundToInt(), visualHeight)
        assertEquals(pad + ((rowHeight - visualHeight) / 2f).roundToInt(), input.top)
        assertEquals(visualHeight, input.height)
        assertTrue(faster.isShown && smaller.isShown && faster.height > 0 && smaller.height > 0)
        assertEquals(pad + rowHeight, faster.top)
        assertEquals(pad + rowHeight, smaller.top)
        val left = if (rtl) smaller else faster
        val right = if (rtl) faster else smaller
        assertEquals(inset, left.left)
        assertEquals(root.width - inset, right.right)
        assertTrue(left.right <= right.left)
        assertEquals(maxOf(faster.bottom, smaller.bottom) + pad, root.height)
    }

    private fun materialSample(input: View, fill: Int, dark: Boolean): Bitmap {
        val image = Bitmap.createBitmap(input.width, input.height, Bitmap.Config.ARGB_8888)
        image.eraseColor(fill)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            shader = BitmapShader(releaseTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            alpha = if (dark) 128 else 51
        }
        Canvas(image).drawRect(0f, 0f, input.width.toFloat(), input.height.toFloat(), paint)
        return image
    }

    // Release M3 primary / secondaryContainer. Resolve from platform roles without calling
    // the control's palette, geometry, or JNI raster entry points to calculate expectations.
    private fun assertRaster(input: View, level: Int, dark: Boolean, grabbed: Boolean = false) {
        val context = input.context
        val primary = when {
            Build.VERSION.SDK_INT >= 34 -> context.getColor(if (dark) android.R.color.system_primary_dark
                else android.R.color.system_primary_light)
            Build.VERSION.SDK_INT >= 31 -> context.getColor(if (dark) android.R.color.system_accent1_200
                else android.R.color.system_accent1_600)
            dark -> 0xffd0bcff.toInt()
            else -> 0xff6750a4.toInt()
        }
        val secondary = when {
            Build.VERSION.SDK_INT >= 34 -> context.getColor(if (dark) android.R.color.system_secondary_container_dark
                else android.R.color.system_secondary_container_light)
            Build.VERSION.SDK_INT >= 31 -> context.getColor(if (dark) android.R.color.system_accent2_700
                else android.R.color.system_accent2_100)
            dark -> 0xff4a4458.toInt()
            else -> 0xffe8def8.toInt()
        }
        // Release darkens the inactive rail by 18% black. Its active-side ticks keep
        // the undimmed secondary container color (NativeDiscreteSliderView.targetColors).
        val transmission = 255 - (.18f * 255).roundToInt()
        fun dim(channel: Int) = (channel * transmission + 127) / 255
        val inactive = Color.rgb(dim(Color.red(secondary)), dim(Color.green(secondary)), dim(Color.blue(secondary)))
        val activeSample = materialSample(input, primary, dark)
        val inactiveSample = materialSample(input, inactive, dark)
        val image = Bitmap.createBitmap(input.width, input.height + 2, Bitmap.Config.ARGB_8888)
        try {
            input.draw(Canvas(image).apply { translate(0f, 1f) })
            val density = input.resources.displayMetrics.density
            val thumbWidth = ((if (grabbed) 2 else 4) * density).roundToInt()
            val trackWidth = input.width - thumbWidth
            val trackHeight = (16 * density).roundToInt()
            val radius = trackHeight / 2f
            val centerY = input.height / 2
            fun tick(stop: Float): Float = thumbWidth / 2 + radius + (trackWidth - 2 * radius) * stop / 8f
            val corner = trackHeight / 2
            val thumbLeft = corner + ((trackWidth - 2 * corner) * level / 8f).roundToInt()
            val thumbCenter = thumbLeft + thumbWidth / 2
            val rtl = input.layoutDirection == View.LAYOUT_DIRECTION_RTL
            fun physicalX(logicalX: Int) = if (rtl) input.width - 1 - logicalX else logicalX
            fun pixel(part: String, logicalX: Int, y: Int, color: Int) {
                val x = physicalX(logicalX)
                assertEquals("$part at ($x, $y) for level $level, dark=$dark", color, image.getPixel(x, y + 1))
            }
            val thumbHeight = (44 * density).roundToInt()
            val bodyTop = ((input.height - thumbHeight) / 2f).roundToInt()
            val trackTop = bodyTop + (thumbHeight - trackHeight) / 2
            val trackLeft = if (rtl) input.width - thumbWidth / 2 - trackWidth else thumbWidth / 2
            // The release body draws its thumb in body coordinates and translates the Canvas
            // to the track before filling its two paths. RTL changes placement, never the tile.
            fun thumbPixel(x: Int, y: Int): Int {
                val expected = activeSample.getPixel(physicalX(x), y - bodyTop)
                pixel("textured thumb", x, y, expected)
                return expected
            }
            fun trackPixel(x: Int, sample: Bitmap): Int {
                val expected = sample.getPixel(physicalX(x) - trackLeft, centerY - trackTop)
                pixel("textured track", x, centerY, expected)
                return expected
            }
            val shoulder = centerY - (14 * density).roundToInt()
            thumbPixel(thumbLeft, shoulder)
            thumbPixel(thumbLeft + thumbWidth - 1, shoulder)
            pixel("outside thumb", thumbLeft - 1, shoulder, Color.TRANSPARENT)
            pixel("outside thumb", thumbLeft + thumbWidth, shoulder, Color.TRANSPARENT)
            pixel("above thumb", thumbCenter, bodyTop - 1, Color.TRANSPARENT)
            thumbPixel(thumbCenter, bodyTop + thumbWidth / 2)
            // Inspect several grain cells per face. A solid fill can coincide with one sample.
            val thumbStrip = (shoulder until centerY).map { thumbPixel(thumbCenter, it) }
            assertTrue("Thumb samples must distinguish grain from solid primary", thumbStrip.any { it != primary })
            val gapRadius = thumbWidth / 2f + 6 * density
            val beforeGap = tick(level.toFloat()) - gapRadius
            val afterGap = tick(level.toFloat()) + gapRadius
            trackPixel(beforeGap.toInt() - 2, activeSample)
            pixel("gap before thumb", beforeGap.toInt() + 1, centerY, Color.TRANSPARENT)
            pixel("gap after thumb", afterGap.toInt() - 2, centerY, Color.TRANSPARENT)
            trackPixel(afterGap.toInt() + 1, inactiveSample)
            val activeStrip = (tick(.35f).toInt()..tick(.65f).toInt()).map { trackPixel(it, activeSample) }
            val inactiveStrip = (tick(7.35f).toInt()..tick(7.65f).toInt()).map { trackPixel(it, inactiveSample) }
            assertTrue("Active track samples must distinguish grain from solid primary", activeStrip.any { it != primary })
            assertTrue("Inactive track samples must distinguish grain from its fill", inactiveStrip.any { it != inactive })
            pixel("active tick", tick(1f).toInt(), centerY, secondary)
            pixel("inactive tick", tick(7f).toInt(), centerY, primary)
            pixel("stop indicator", tick(8f).toInt(), centerY, primary)
        } finally {
            image.recycle()
            inactiveSample.recycle()
            activeSample.recycle()
        }
    }

    @Test fun nativePixelsAndSemanticsFollowOnlyThePublishedLevel() = withNativeDropdownDevice {
        val id = openSlider()
        runOnDeviceMain {
            val root = slider(id)
            val input = root.input()
            assertBand(root, rtl = false)
            val viewport = generateSequence(input.parent) { it.parent }.filterIsInstance<ScrollView>().first()
            val oldScroll = viewport.scrollY
            val oldPosition = IntArray(2).also(input::getLocationOnScreen)
            val viewportPosition = IntArray(2).also(viewport::getLocationOnScreen)
            val clipTop = viewportPosition[1] + if (viewport.clipToPadding) viewport.paddingTop else 0
            try {
                viewport.scrollTo(viewport.scrollX, oldScroll + oldPosition[1] - clipTop + 1)
                val visible = Rect()
                assertTrue(input.getLocalVisibleRect(visible))
                assertTrue("Exercise a genuinely clipped physical body", visible.top in 1 until input.height)
                val position = IntArray(2).also(input::getLocationOnScreen)
                val node = input.createAccessibilityNodeInfo()
                try {
                    val bounds = Rect().also(node::getBoundsInScreen)
                    assertEquals(position[1] + visible.top, bounds.top)
                    assertEquals(position[1] + visible.bottom, bounds.bottom)
                } finally { node.recycle() }
            } finally { viewport.scrollTo(viewport.scrollX, oldScroll) }
            renderer.setDark(false)
            assertRaster(input, 2, dark = false)
            val revision = settingsOwner.state.editRevision
            val held = sliderItem()
            presentation = { page -> page.copy(items = page.items.map { if (it.id == id) held else it }) }
            assertTrue(progress(input, 6f))
            assertEquals(listOf(id to "6"), actions)
            assertEquals(6, settingsOwner.snapshot.flacCompression)
            assertEquals(revision + 1, settingsOwner.state.editRevision)
            assertSame(root, slider(id))
            assertRange(input, 2)
            assertRaster(input, 2, dark = false)
            presentation = { it }
            invalidate()
            assertSame(input, slider(id).input())
            assertRange(input, 6)
            assertRaster(input, 6, dark = false)
            assertFalse(progress(input, 6f))
            assertEquals(listOf(id to "6"), actions)
        }
    }

    private fun NativeDropdownDeviceFixture.setProgressThroughAccessibilityWindow(value: Float) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val label = activity.getString(R.string.compression_level)
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            val root = automation.rootInActiveWindow
            if (root != null) try {
                if (root.packageName == activity.packageName) {
                    val matches = root.findAccessibilityNodeInfosByText(label)
                    try {
                        val node = matches.singleOrNull { it.contentDescription == label && it.isVisibleToUser &&
                            it.className == SeekBar::class.java.name && it.isEnabled }
                        if (node != null) {
                            assertTrue(node.performAction(android.R.id.accessibilityActionSetProgress, Bundle().apply {
                                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
                            }))
                            return
                        }
                    } finally { matches.forEach { it.recycle() } }
                }
            } finally { root.recycle() }
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("No visible compression SeekBar in the Settings accessibility window")
    }

    @Test fun talkBackAndFocusedRtlKeysPublishDecimalRequestsAtDiscreteStops() = withNativeDropdownDevice {
        val id = openSlider(View.LAYOUT_DIRECTION_RTL)
        var revision = -1L
        runOnDeviceMain {
            val root = slider(id)
            val input = root.input()
            assertBand(root, rtl = true)
            renderer.setDark(true)
            assertRaster(input, 2, dark = true)
            assertRange(input, 2)
            revision = settingsOwner.state.editRevision
            assertFalse(input.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, Bundle()))
            for (invalid in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, 2f)) {
                assertFalse(progress(input, invalid))
            }
            assertTrue(actions.isEmpty())
        }
        setProgressThroughAccessibilityWindow(2.5f) // A semantic half-tie goes to the higher tick.
        await("Settings accepts accessibility progress") { settingsOwner.snapshot.flacCompression == 3 }
        runOnDeviceMain {
            val input = slider(id).input()
            assertRange(input, 3)
            assertTrue(input.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            assertRange(input, 4)
            assertTrue(input.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
            assertRange(input, 3)
            assertTrue(input.requestFocusFromTouch())
            fun key(code: Int, expected: Int) {
                assertSame(input, surface.findFocus())
                assertTrue(surface.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                assertTrue(surface.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
                assertRange(input, expected)
                assertEquals(expected, settingsOwner.snapshot.flacCompression)
            }
            key(KeyEvent.KEYCODE_DPAD_RIGHT, 2)
            key(KeyEvent.KEYCODE_DPAD_UP, 1)
            key(KeyEvent.KEYCODE_DPAD_LEFT, 2)
            key(KeyEvent.KEYCODE_DPAD_DOWN, 3)
            key(KeyEvent.KEYCODE_PAGE_UP, 2)
            key(KeyEvent.KEYCODE_PAGE_DOWN, 3)
            key(KeyEvent.KEYCODE_MOVE_HOME, 0)
            key(KeyEvent.KEYCODE_MOVE_HOME, 0)
            assertFalse(input.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
            assertFalse(progress(input, -20f))
            key(KeyEvent.KEYCODE_MOVE_END, 8)
            assertFalse(input.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            assertFalse(progress(input, 20f))
            val levels = listOf(3, 4, 3, 2, 1, 2, 3, 2, 3, 0, 8)
            assertEquals(levels.map { id to it.toString() }, actions)
            assertEquals(revision + levels.size, settingsOwner.state.editRevision)
            assertSame(input, slider(id).input())
        }
    }

    private fun touch(target: View, down: Long, action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        return try { target.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun NativeDropdownDeviceFixture.hostTouch(input: View, down: Long, action: Int, x: Float): Boolean {
        val child = IntArray(2).also(input::getLocationOnScreen)
        val host = IntArray(2).also(surface::getLocationOnScreen)
        return touch(surface, down, action, child[0] - host[0] + x, child[1] - host[1] + input.height / 2f)
    }

    private fun NativeDropdownDeviceFixture.hostPointer(input: View, down: Long, action: Int,
                                                         x: Float, y: Float, tool: Int, throughHost: Boolean = true): Boolean {
        val child = IntArray(2).also(input::getLocationOnScreen)
        val target = if (throughHost) surface else input
        val host = IntArray(2).also(target::getLocationOnScreen)
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = child[0] - host[0] + x
            this.y = child[1] - host[1] + y
            pressure = 1f; size = 1f
        })
        val source = if (tool == MotionEvent.TOOL_TYPE_MOUSE) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, properties, coords,
            0, if (tool == MotionEvent.TOOL_TYPE_MOUSE) MotionEvent.BUTTON_PRIMARY else 0,
            1f, 1f, 0, 0, source, 0)
        return try { target.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun rtlTapAndDragKeepTheSameOwnerUntilCancel() = withNativeDropdownDevice {
        val id = openSlider(View.LAYOUT_DIRECTION_RTL)
        runOnDeviceMain {
            val input = slider(id).input()
            renderer.setDark(false)
            val width = input.width.toFloat()
            val halfThumb = (4f * input.resources.displayMetrics.density).roundToInt() / 2f
            // Raw pointer stops span the thumb center endpoints, independently of raster tick placement.
            val marginY = -(48f * input.resources.displayMetrics.density - input.height) / 4f
            assertTrue(marginY < 0f)
            val seven = width - (halfThumb + (width - 2f * halfThumb) * 7f / 8f)
            val near = SystemClock.uptimeMillis()
            val beforeNear = settingsOwner.state.editRevision
            assertFalse(hostPointer(input, near, MotionEvent.ACTION_DOWN, seven, marginY,
                MotionEvent.TOOL_TYPE_FINGER, throughHost = false))
            assertTrue(actions.isEmpty())
            assertEquals(beforeNear, settingsOwner.state.editRevision)
            assertTrue(hostPointer(input, near, MotionEvent.ACTION_DOWN, seven, marginY, MotionEvent.TOOL_TYPE_FINGER))
            assertTrue(actions.isEmpty())
            assertTrue(hostPointer(input, near, MotionEvent.ACTION_UP, seven, marginY, MotionEvent.TOOL_TYPE_FINGER))
            assertEquals(listOf(id to "7"), actions)
            assertEquals(beforeNear + 1, settingsOwner.state.editRevision)
            assertRange(input, 7)
            val mouse = SystemClock.uptimeMillis()
            hostPointer(input, mouse, MotionEvent.ACTION_DOWN, width - seven, marginY, MotionEvent.TOOL_TYPE_MOUSE)
            hostPointer(input, mouse, MotionEvent.ACTION_UP, width - seven, marginY, MotionEvent.TOOL_TYPE_MOUSE)
            assertEquals(listOf(id to "7"), actions)
            assertEquals(beforeNear + 1, settingsOwner.state.editRevision)
            assertRange(input, 7)
            assertTrue(progress(input, 2f))
            actions.clear()
            val logicalTie = halfThumb + (width - 2f * halfThumb) * (4.5f / 8f)
            val tap = SystemClock.uptimeMillis()
            assertTrue(hostTouch(input, tap, MotionEvent.ACTION_DOWN, width - logicalTie))
            assertTrue(actions.isEmpty())
            assertTrue(hostTouch(input, tap, MotionEvent.ACTION_UP, width - logicalTie))
            assertRange(input, 4) // A pointer half-tie goes to the lower tick.
            val down = SystemClock.uptimeMillis()
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_DOWN, width / 2))
            val slop = ViewConfiguration.get(input.context).scaledTouchSlop.toFloat()
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_MOVE, width / 2 - slop - 1f))
            assertRaster(input, 4, dark = false, grabbed = true)
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_MOVE, -slop))
            assertSame(input, slider(id).input())
            assertRange(input, 8)
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_MOVE, width + slop))
            assertRange(input, 0)
            // The initial movement spent one slop distance before the slider began dragging.
            val center = width / 2 - slop
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_MOVE, center))
            assertRange(input, 4)
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_CANCEL, center))
            assertRaster(input, 4, dark = false)
            touch(input, down, MotionEvent.ACTION_MOVE, 1f, input.height / 2f)
            touch(input, down, MotionEvent.ACTION_UP, 1f, input.height / 2f)
            assertEquals(listOf("4", "8", "0", "4").map { id to it }, actions)
            assertEquals(4, settingsOwner.snapshot.flacCompression)
        }
    }

    @Test fun persistenceAndFlacRemovalRetireHeldInputAcrossReopening() = withNativeDropdownDevice {
        val id = openSlider()
        runOnDeviceMain {
            val old = slider(id).input()
            val revision = settingsOwner.state.editRevision
            val coveredDown = SystemClock.uptimeMillis()
            assertTrue(hostTouch(old, coveredDown, MotionEvent.ACTION_DOWN, old.width - 1f))
            renderer.setFeedbackSuppressed(true)
            assertRange(old, 2, enabled = false)
            assertFalse(progress(old, 8f))
            renderer.setFeedbackSuppressed(false)
            assertSame(old, slider(id).input())
            assertRange(old, 2)
            hostTouch(old, coveredDown, MotionEvent.ACTION_UP, old.width - 1f)
            assertTrue(actions.isEmpty())
            val down = SystemClock.uptimeMillis()
            assertTrue(hostTouch(old, down, MotionEvent.ACTION_DOWN, old.width - 1f))
            val saving = requireNotNull(settingsOwner.draft.beginPersistence())
            try {
                val disabledItem = sliderItem()
                assertFalse(disabledItem.enabled)
                assertNotEquals(id, disabledItem.id)
                val disabled = slider(disabledItem.id).input()
                assertRange(disabled, 2, enabled = false)
                assertFalse(progress(disabled, 7f))
                disabled.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_END))
                touch(old, down, MotionEvent.ACTION_UP, old.width - 1f, old.height / 2f)
                assertFalse(progress(old, 5f))
                assertTrue(actions.isEmpty())
                assertEquals(revision, settingsOwner.state.editRevision)
            } finally { settingsOwner.draft.finishPersistence(saving) }
        }
        lateinit var resumedId: String
        runOnDeviceMain { resumedId = sliderItem().id }
        revealInput(resumedId, View.LAYOUT_DIRECTION_LTR)
        lateinit var fresh: String
        lateinit var resumed: View
        var down = 0L
        fun clickFlac() = assertTrue(requireNotNull(surface.findViewWithTag<View>("flac")).performClick())
        runOnDeviceMain {
            resumed = slider(resumedId).input()
            assertTrue(progress(resumed, 5f))
            down = SystemClock.uptimeMillis()
            assertTrue(touch(resumed, down, MotionEvent.ACTION_DOWN, 1f, resumed.height / 2f))
            clickFlac()
            assertCollapsedInput()
            assertFalse(progress(resumed, 0f))
            clickFlac()
            fresh = sliderItem().id
            assertNotEquals(resumedId, fresh)
        }
        revealInput(fresh, View.LAYOUT_DIRECTION_LTR)
        runOnDeviceMain {
            val reopened = slider(fresh).input()
            val before = actions.toList()
            val revision = settingsOwner.state.editRevision
            val draft = settingsOwner.snapshot
            // A reversal may rebind the same View. Neither a held pointer nor the outgoing
            // publication's action may reach the new owner once it is interactive.
            touch(resumed, down, MotionEvent.ACTION_UP, 1f, resumed.height / 2f)
            if (resumed !== reopened) assertFalse(progress(resumed, 0f))
            screen.action(resumedId, "0")
            assertEquals(before, actions)
            assertEquals(revision, settingsOwner.state.editRevision)
            assertEquals(draft, settingsOwner.snapshot)
            assertRange(reopened, 5)
            assertTrue(progress(reopened, 6f))
            assertEquals(before + (fresh to "6"), actions)
            assertEquals(6, settingsOwner.snapshot.flacCompression)

            val collapseDown = SystemClock.uptimeMillis()
            assertTrue(touch(reopened, collapseDown, MotionEvent.ACTION_DOWN, 1f, reopened.height / 2f))
            clickFlac()
            val collapsed = settingsOwner.snapshot
            val collapsedRevision = settingsOwner.state.editRevision
            val collapsedActions = actions.toList()
            assertCollapsedInput()
            touch(reopened, collapseDown, MotionEvent.ACTION_UP, 1f, reopened.height / 2f)
            assertEquals(collapsed, settingsOwner.snapshot)
            assertEquals(collapsedRevision, settingsOwner.state.editRevision)
            assertEquals(collapsedActions, actions)
        }
        await("FLAC exit finishes and releases its slider") { surface.findViewWithTag<View>(INPUT) == null }
    }

    private fun NativeDropdownDeviceFixture.bindMidpoint(id: String): View {
        val input = slider(id).input()
        assertTrue(progress(input, 4f))
        assertEquals(listOf(id to "4"), actions)
        assertEquals(4, settingsOwner.snapshot.flacCompression)
        assertSame(input, slider(id).input())
        assertRange(input, 4)
        actions.clear()
        return input
    }

    @Test fun diagonalDragScrollsSettingsWhileShallowDragEditsTheSlider() = withNativeDropdownDevice {
        val id = openSlider()
        fun gesture(scroll: Boolean) {
            runOnDeviceMain {
                val input = slider(id).input()
                val viewport = generateSequence(input.parent) { it.parent }.filterIsInstance<ScrollView>().first()
                val before = viewport.scrollY
                assertTrue("Settings must have room to scroll toward the top", viewport.canScrollVertically(-1))
                val slop = ViewConfiguration.get(input.context).scaledTouchSlop.toFloat()
                val bounds = Rect(0, 0, input.width, input.height)
                surface.offsetDescendantRectToMyCoords(input, bounds)
                val x = bounds.left + input.width * .25f
                val y = bounds.top + input.height * .25f
                val down = SystemClock.uptimeMillis()
                val revision = settingsOwner.state.editRevision
                fun send(action: Int, dx: Float, dy: Float) = assertTrue(touch(surface, down, action, x + dx, y + dy))
                send(MotionEvent.ACTION_DOWN, 0f, 0f)
                if (scroll) {
                    // 36.9 degrees from horizontal. Later moves give the ScrollView travel after interception.
                    for (step in 1..3) send(MotionEvent.ACTION_MOVE, 4 * slop * step, 3 * slop * step)
                    assertTrue("The interested ScrollView must consume the diagonal drag", viewport.scrollY < before)
                    send(MotionEvent.ACTION_CANCEL, 12 * slop, 9 * slop)
                    assertTrue(actions.isEmpty())
                    assertEquals(revision, settingsOwner.state.editRevision)
                    assertEquals(2, settingsOwner.snapshot.flacCompression)
                    assertRange(input, 2)
                } else {
                    send(MotionEvent.ACTION_MOVE, 4 * slop, slop / 2)
                    val end = bounds.right - x + slop
                    send(MotionEvent.ACTION_MOVE, end, slop / 2)
                    send(MotionEvent.ACTION_UP, end, slop / 2)
                    assertEquals(before, viewport.scrollY)
                    assertEquals(id to "8", actions.last())
                    assertEquals(8, settingsOwner.snapshot.flacCompression)
                    assertRange(input, 8)
                }
            }
        }
        gesture(scroll = true)
        revealInput(id, View.LAYOUT_DIRECTION_LTR)
        gesture(scroll = false)
    }

    private fun pointerEvent(input: View, down: Long, action: Int, tool: Int, buttons: Int, vararg positions: Float): Boolean {
        val properties = Array(positions.size) { index -> MotionEvent.PointerProperties().apply {
            id = index + 1
            toolType = tool
        } }
        val coords = Array(positions.size) { index -> MotionEvent.PointerCoords().apply {
            x = positions[index]
            y = input.height / 2f
            pressure = 1f
        } }
        val source = if (tool == MotionEvent.TOOL_TYPE_MOUSE) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, positions.size, properties, coords,
            0, buttons, 1f, 1f, 0, 0, source, 0)
        return try { input.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun secondaryMousePressCanTapButCannotDragFromTwoToSeven() = withNativeDropdownDevice {
        val id = openSlider()
        runOnDeviceMain {
            val input = slider(id).input()
            val revision = settingsOwner.state.editRevision
            val halfThumb = (4 * input.resources.displayMetrics.density).roundToInt() / 2f
            fun stop(level: Int) = halfThumb + (input.width - 2 * halfThumb) * level / 8f
            fun mouse(down: Long, action: Int, x: Float) = pointerEvent(input, down, action, MotionEvent.TOOL_TYPE_MOUSE,
                if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_SECONDARY, x)
            assertRange(input, 2)
            val drag = SystemClock.uptimeMillis()
            assertTrue(mouse(drag, MotionEvent.ACTION_DOWN, stop(2)))
            mouse(drag, MotionEvent.ACTION_MOVE, stop(7))
            assertTrue(actions.isEmpty())
            mouse(drag, MotionEvent.ACTION_UP, stop(7))
            assertTrue(actions.isEmpty())
            assertEquals(revision, settingsOwner.state.editRevision)
            assertEquals(2, settingsOwner.snapshot.flacCompression)
            val tap = SystemClock.uptimeMillis()
            assertTrue(mouse(tap, MotionEvent.ACTION_DOWN, stop(7)))
            assertTrue(mouse(tap, MotionEvent.ACTION_UP, stop(7)))
            assertEquals(listOf(id to "7"), actions)
            assertEquals(revision + 1, settingsOwner.state.editRevision)
            assertRange(input, 7)
        }
    }

    @Test fun secondContactOutsideCancelsFirstFingersPendingTap() = withNativeDropdownDevice {
        val id = openSlider()
        runOnDeviceMain {
            val input = slider(id).input()
            val revision = settingsOwner.state.editRevision
            val end = input.width - 1f
            val outside = input.width + 64 * input.resources.displayMetrics.density
            val down = SystemClock.uptimeMillis()
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            fun fingers(action: Int, vararg xs: Float) = pointerEvent(input, down, action, MotionEvent.TOOL_TYPE_FINGER, 0, *xs)
            assertTrue(fingers(MotionEvent.ACTION_DOWN, end))
            fingers(MotionEvent.ACTION_POINTER_DOWN or second, end, input.width / 2f)
            fingers(MotionEvent.ACTION_MOVE, end, outside)
            fingers(MotionEvent.ACTION_POINTER_UP or second, end, outside)
            fingers(MotionEvent.ACTION_UP, end)
            assertTrue(actions.isEmpty())
            assertEquals(revision, settingsOwner.state.editRevision)
            assertEquals(2, settingsOwner.snapshot.flacCompression)
            val fresh = SystemClock.uptimeMillis()
            assertTrue(touch(input, fresh, MotionEvent.ACTION_DOWN, end, input.height / 2f))
            assertTrue(touch(input, fresh, MotionEvent.ACTION_UP, end, input.height / 2f))
            assertEquals(listOf(id to "8"), actions)
            assertEquals(revision + 1, settingsOwner.state.editRevision)
            assertRange(input, 8)
        }
    }

    private fun NativeDropdownDeviceFixture.awaitCompressionTree(readOnlyVisible: Boolean, phase: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val name = activity.getString(R.string.compression_level)
        val endpoints = setOf(activity.getString(R.string.compression_faster), activity.getString(R.string.compression_smaller))
        val adjust = setOf(android.R.id.accessibilityActionSetProgress, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        val deadline = SystemClock.uptimeMillis() + 5000
        var observed: String
        do {
            observed = "no Settings activity window"
            val root = automation.rootInActiveWindow
            if (root != null) try {
                if (root.packageName == activity.packageName) {
                    val labels = mutableListOf<String>()
                    var namedRanges = 0
                    var disabledRanges = 0
                    fun visit(node: AccessibilityNodeInfo) {
                        if (node.isVisibleToUser) {
                            val label = node.text?.toString()
                            if (label != null && label in endpoints) labels.add(label)
                            if (node.contentDescription?.toString() == name) {
                                namedRanges++
                                val range = node.rangeInfo
                                if (node.className == SeekBar::class.java.name && !node.isEnabled &&
                                    range != null && range.type == AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT &&
                                    range.min == 0f && range.max == 8f && range.current == 2f &&
                                    node.actionList.none { it.id in adjust }) disabledRanges++
                            }
                        }
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i) ?: continue
                            try { visit(child) } finally { child.recycle() }
                        }
                    }
                    visit(root)
                    observed = "named ranges=$namedRanges, disabled ranges=$disabledRanges, labels=$labels"
                    if (readOnlyVisible) {
                        if (namedRanges == 1 && disabledRanges == 1 && labels.size == endpoints.size &&
                            labels.toSet() == endpoints) return
                    } else if (namedRanges == 0 && labels.isEmpty()) return
                }
            } finally { root.recycle() }
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("$phase accessibility tree: $observed")
    }

    @Test fun readOnlyRangeAndLabelsAppearOnlyInCurrentSettingsAccessibilityTree() = withNativeDropdownDevice {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val originalFlags = requireNotNull(automation.serviceInfo).flags
        lateinit var motion: NativeScreenMotion
        runOnDeviceMain {
            motion = NativeScreenMotion(
                activity, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
            ) { reverbButtonPresentation }.apply {
                admitsHome = { _, _ -> false }
                navigate = { error("Unexpected preview navigation to $it") }
                preview = { route -> renderer.motionPreview(route, NativePage("", emptyList())) }
                movementChanged = { renderer.setFeedbackSuppressed(moving) }
            }
            (surface.parent as ViewGroup).removeView(surface)
            activity.setContentView(motion)
            motion.content.addView(surface)
        }
        try {
            // Traverse the service-visible hierarchy, including the effect of hidden ancestors.
            automation.serviceInfo = requireNotNull(automation.serviceInfo).apply {
                flags = originalFlags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv()
            }
            openSlider()
            lateinit var readOnlyId: String
            runOnDeviceMain {
                val draft = settingsOwner.state.displayed
                settingsOwner.draft.edited(draft.copy(snapshot = draft.snapshot.copy(sampleFormat = PcmSampleFormat.PCM_FLOAT)))
                val item = sliderItem()
                assertFalse(item.enabled)
                readOnlyId = item.id
            }
            await("laid-out visible read-only FLAC range") {
                surface.findViewWithTag<NativeCompressionSlider>(readOnlyId)?.input()?.getGlobalVisibleRect(Rect()) == true
            }
            awaitCompressionTree(true, "settled read-only FLAC")
            runOnDeviceMain {
                val disabledPage = screen.page()
                assertFalse(disabledPage.items.single { it.id == readOnlyId }.enabled)
                // The second present takes the same-scene path after the slot retains its item.
                renderer.present("settings", disabledPage)
                renderer.present("settings", disabledPage)
                assertFalse(generateSequence(slider(readOnlyId).input()) { it.parent as? View }.any {
                    it.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                })
            }
            awaitCompressionTree(true, "identical read-only page republished")
            runOnDeviceMain {
                val input = slider(readOnlyId).input()
                assertFalse(progress(input, 7f))
                assertEquals(2, settingsOwner.snapshot.flacCompression)
                renderer.setFeedbackSuppressed(true)
            }
            awaitCompressionTree(false, "covered")
            runOnDeviceMain { renderer.setFeedbackSuppressed(false) }
            awaitCompressionTree(true, "uncovered")
            runOnDeviceMain {
                motion.startBack("settings", BackEventCompat.EDGE_LEFT)
                assertTrue(motion.moving)
                motion.progressBack(.25f)
            }
            awaitCompressionTree(false, "Back preview")
            runOnDeviceMain { motion.retire() }
            awaitCompressionTree(true, "restored after preview")
            runOnDeviceMain {
                assertTrue(requireNotNull(surface.findViewWithTag<View>("flac")).performClick())
                assertCollapsedInput()
                surface.findViewWithTag<View>(INPUT)?.let { input ->
                    assertTrue("Retained exit range must be hidden on the collapse publication",
                        generateSequence(input) { it.parent as? View }.any {
                            it.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        })
                }
            }
            awaitCompressionTree(false, "exiting FLAC")
        } finally {
            try { runOnDeviceMain { motion.retire() } } finally {
                automation.serviceInfo = requireNotNull(automation.serviceInfo).apply { flags = originalFlags }
            }
        }
    }

    @Test fun setProgressRejectsStringAndNullBeforeAcceptingFloatZero() = withNativeDropdownDevice {
        val id = openSlider()
        runOnDeviceMain {
            val input = bindMidpoint(id)
            val revision = settingsOwner.state.editRevision
            val key = AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
            val invalid = listOf(null, Bundle(), Bundle().apply { putInt(key, 0) },
                Bundle().apply { putString(key, "bad") }, Bundle().apply { putString(key, null) })
            assertTrue(invalid.last()!!.containsKey(key))
            for (arguments in invalid) {
                assertFalse(input.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, arguments))
                assertTrue(actions.isEmpty())
                assertEquals(revision, settingsOwner.state.editRevision)
                assertEquals(4, settingsOwner.snapshot.flacCompression)
                assertRange(input, 4)
            }
            assertTrue(progress(input, 0f))
            assertEquals(listOf(id to "0"), actions)
            assertEquals(revision + 1, settingsOwner.state.editRevision)
            assertEquals(0, settingsOwner.snapshot.flacCompression)
            assertRange(input, 0)
        }
    }

    @Test fun cancelPendingInputEventsRejectsHeldUpAndAllowsFreshTap() = withNativeDropdownDevice {
        val id = openSlider()
        lateinit var input: View
        var revision = -1L
        var x = 0f
        runOnDeviceMain {
            input = bindMidpoint(id)
            revision = settingsOwner.state.editRevision
            x = input.width - 1f // Logical maximum in this LTR mount.
        }
        for (target in listOf(input, surface)) {
            var down = 0L
            runOnDeviceMain {
                down = SystemClock.uptimeMillis()
                assertTrue(hostTouch(input, down, MotionEvent.ACTION_DOWN, x))
                assertTrue(actions.isEmpty())
                target.cancelPendingInputEvents()
            }
            // Deliver the original contact's UP on a later main-loop turn.
            runOnDeviceMain {
                assertSame(input, slider(id).input())
                assertTrue(input.hasWindowFocus() && input.isShown && input.getGlobalVisibleRect(Rect()))
                assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, activity.lifecycle.currentState)
                assertRange(input, 4)
                hostTouch(input, down, MotionEvent.ACTION_UP, x)
                assertTrue(actions.isEmpty())
                assertEquals(revision, settingsOwner.state.editRevision)
                assertEquals(4, settingsOwner.snapshot.flacCompression)
                assertRange(input, 4)
            }
        }
        runOnDeviceMain {
            val fresh = SystemClock.uptimeMillis()
            assertTrue(hostTouch(input, fresh, MotionEvent.ACTION_DOWN, x))
            assertTrue(actions.isEmpty())
            assertTrue(hostTouch(input, fresh, MotionEvent.ACTION_UP, x))
            assertEquals(listOf(id to "8"), actions)
            assertEquals(revision + 1, settingsOwner.state.editRevision)
            assertEquals(8, settingsOwner.snapshot.flacCompression)
            assertRange(input, 8)
        }
    }

    private companion object {
        const val INPUT = "compression.slider.input"

        // Reverb's release noise v1. The 1024x1024 ARGB stream is pinned by
        // ProceduralNoiseTest.grainHasStableFullTileAndReleasedPalette (62117751).
        val releaseTile: Bitmap by lazy {
            val side = 1024
            var state = 0x52455642
            val pixels = IntArray(side * side) {
                state = state xor (state shl 13)
                state = state xor (state ushr 17)
                state = state xor (state shl 5)
                val sample = (state ushr 1) % 26
                val alpha = 5 + sample % 13
                (alpha shl 24) or (if (sample < 13) 0 else 0xffffff)
            }
            Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
        }
    }

    @Test fun renderingAnInertCompressionFaceDoesNotStealTheLivePendingTap() = withNativeDropdownDevice {
        val id = openSlider()
        runOnDeviceMain {
            val input = bindMidpoint(id)
            val live = slider(id)
            val clip = live.parent
            val revision = settingsOwner.state.editRevision
            val down = SystemClock.uptimeMillis()
            val x = input.width - 1f
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_DOWN, x))
            assertTrue(actions.isEmpty())

            // This is picture preparation, not a covering Back gesture. Request a different
            // scene so the renderer cannot satisfy it by drawing the mounted Settings viewport.
            val page = screen.page()
            // Use the real heading and neighbors but keep this section in the unscrolled
            // preview's viewport. Identical pages except for the slider's published level.
            val section = page.items.filter { it.id in setOf("audio.title", "flac", id, "silence") }
            assertEquals(listOf("audio.title", "flac", id, "silence"), section.map { it.id })
            val previewId = "compression.level.inert"
            fun strips(level: Int): List<IntArray> {
                val items = section.map { if (it.id == id) it.copy(id = previewId, value = level.toString()) else it }
                val picture = requireNotNull(renderer.motionPreview("settings", page.copy(items = items)))
                // Sample two full-height physical columns without allocating a screen bitmap.
                return listOf(picture.width / 3, 2 * picture.width / 3).map { x ->
                    val image = Bitmap.createBitmap(1, picture.height, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(image)
                        canvas.translate(-x.toFloat(), 0f)
                        canvas.drawPicture(picture)
                        IntArray(image.height).also { image.getPixels(it, 0, 1, 0, 0, 1, image.height) }
                    } finally { image.recycle() }
                }
            }
            val low = strips(1)
            val high = strips(7)
            val repeatLow = strips(1)
            for (i in low.indices) assertArrayEquals(low[i], repeatLow[i])
            assertTrue("Both sides of the inert track must repaint for the different level",
                low[0].indices.count { y -> low.indices.all { low[it][y] != high[it][y] } } >= 2)
            assertNull(surface.findViewWithTag<View>(previewId))
            assertSame(live, slider(id))
            assertSame(clip, live.parent)
            assertSame(input, live.input())
            assertRange(input, 4)
            assertEquals(revision, settingsOwner.state.editRevision)
            assertTrue(actions.isEmpty())

            // A fresh click here would miss a cancellation of the original DOWN. Finish that
            // exact stream, through the same host, and require the current Settings owner to edit.
            assertTrue(hostTouch(input, down, MotionEvent.ACTION_UP, x))
            assertEquals(listOf(id to "8"), actions)
            assertEquals(revision + 1, settingsOwner.state.editRevision)
            assertEquals(8, settingsOwner.snapshot.flacCompression)
            assertRange(input, 8)
        }
    }
}
