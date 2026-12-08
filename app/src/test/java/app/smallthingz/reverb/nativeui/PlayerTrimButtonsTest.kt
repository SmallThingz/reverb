package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost

import app.smallthingz.nativecomponents.reverb.NativeLibraryTrimAppearance
import app.smallthingz.nativecomponents.reverb.NativeWindowActionFocus
import app.smallthingz.nativecomponents.reverb.NativeConfirmationDialog
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.reverb.*
import java.io.IOException
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@Config(qualifiers = "en-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerTrimButtonsTest : InlineLibraryPlaybackFixture() {
    private val root: FrameLayout get() = ReflectionHelpers.getField(activity, "root")
    private val window: NativeReverbWindow get() = ReflectionHelpers.getField(activity, "renderer")
    private val fields: FrameLayout get() = ReflectionHelpers.getField(window, "fieldsHost")
    private val content: FrameLayout get() = ReflectionHelpers.getField(window, "contentHost")

    private fun render() {
        frame()
        window.present("library", library.page())
        // The first traversal can size the viewport and mount its children during layout.
        val decor = activity.window.decorView
        var traversed = false
        val listener = ViewTreeObserver.OnGlobalLayoutListener { traversed = true }
        decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
        try {
            decor.requestLayout()
            val main = shadowOf(Looper.getMainLooper())
            repeat(4) {
                main.idleFor(Duration.ofMillis(17))
                if (traversed && !decor.isLayoutRequested) return
            }
            fail("Library decor traversal did not settle (globalLayout=$traversed, requested=${decor.isLayoutRequested})")
        } finally {
            decor.viewTreeObserver.removeOnGlobalLayoutListener(listener)
        }
    }

    private fun startRenderer() {
        // The shared playback fixture shadows the range raster loader.
        System.loadLibrary("reverb_ui")
        window.setStarted(true)
        render()
    }

    private fun openMounted(row: RecordingEntity): NativeLibraryRange {
        val id = rowId(row)
        val host = fields
        val focus = ReflectionHelpers.getField<NativeWindowActionFocus>(window, "actionFocus")
        val buttons = (0 until host.childCount).map(host::getChildAt).filterIsInstance<Button>()
        val matches = buttons.filter { focus.owns(it, "library", id) }
        assertEquals("Mounted recording $id in ${host.width}x${host.height} fields with buttons ${buttons.map { it.text }}",
            1, matches.size)
        val recording = matches.single()
        assertTrue("Recording $id must accept a click on screen",
            recording.isAttachedToWindow && recording.isShown && recording.isEnabled && recording.isClickable)
        assertTrue(id, recording.performClick())
        render()
        return requireNotNull(detail).also { assertEquals(row, it.row) }
    }

    private fun enterTrim() {
        render()
        val trim = requireNotNull(content.findViewWithTag<Button>(actionId("trim")))
        assertTrue("Mounted Trim action", trim.isEnabled && trim.performClick())
        InlineRecordingPreviewShadow.preparations.last().ready(2000)
        render()
    }

    private fun button(id: String): Button =
        requireNotNull(fields.findViewWithTag<Button>(actionId(id))) { "No mounted $id button on the active fields plane" }

    private fun bounds(view: View): Rect = Rect(0, 0, view.width, view.height).also {
        root.offsetDescendantRectToMyCoords(view, it)
    }

    private fun requestedBounds(view: View): Rect {
        val p = view.layoutParams as FrameLayout.LayoutParams
        return Rect(p.leftMargin, p.topMargin, p.leftMargin + p.width, p.topMargin + p.height)
    }

    @Test fun appearanceSuppliesExpandedPlayerWaveformAndHeadingGeometry() {
        startRenderer()
        val range = openMounted(a)
        enterTrim()
        val alternate = NativeLibraryTrimAppearance(21f, 96f, 6f, 22f, 10f)
        for (appearance in listOf(NativeLibraryTrimAppearance(), alternate)) {
            window.trimAppearance = appearance
            render()
            val page = requireNotNull(activity.nativeScreenPage())
            val id = page.items.single { it.kind == "library-range" }.id
            val view = requireNotNull(fields.findViewWithTag<NativeLibraryRangeView>(id)) { "No mounted waveform $id" }
            assertSame("current trim detail", range, detail)
            assertTrue(range.trimming)
            assertEquals(range.id, id)
            assertSame("published waveform $id", range.view, RangeViewSlots.published(id))
            assertSame("mounted waveform $id", range.view, view)
            assertSame(fields, view.parent)
            assertSame(fields.parent, content.parent)
            val name = requireNotNull(content.findViewWithTag<TextView>(actionId("name")))
            assertEquals(a.displayName, name.text.toString())
            val outer = bounds(name)
            val wave = bounds(view)
            val cardRequest = requestedBounds(name)
            val waveRequest = requestedBounds(view)
            val placement = "$id packetInset=${view.trimCardInsetPx}, requested name=$cardRequest wave=$waveRequest, " +
                "root name=$outer wave=$wave, laidOut=${name.isLaidOut}/${view.isLaidOut}"
            val inset = if (appearance === alternate) 21 else 14
            assertEquals(placement, inset, view.trimCardInsetPx)
            assertEquals(placement, inset, waveRequest.left - cardRequest.left)
            assertEquals(placement, inset, cardRequest.right - waveRequest.right)
            assertTrue(placement, name.isLaidOut && view.isLaidOut && outer.width() > 0 && wave.width() > 0)
            assertEquals(placement, waveRequest, Rect(view.left, view.top, view.right, view.bottom))
            assertEquals(placement, cardRequest, Rect(name.left, name.top, name.right, name.bottom))
            assertEquals(placement, inset, wave.left - outer.left)
            assertEquals(placement, inset, outer.right - wave.right)
            assertEquals(placement, if (appearance === alternate) 96 else 128, wave.height())
            val time = requireNotNull(content.findViewWithTag<TextView>("$id.position"))
            assertEquals(if (appearance === alternate) 6 else 2, bounds(time).top - wave.bottom)
            val heading = requireNotNull(content.findViewWithTag<TextView>(actionId("trim-heading")))
            assertEquals(activity.getString(R.string.trim_recording), heading.text.toString())
            val stamp = requireNotNull(content.findViewWithTag<TextView>(actionId("trim-heading") + ".interval"))
            assertEquals(5, wave.top - maxOf(bounds(heading).bottom, bounds(stamp).bottom))
            val glyph = requireNotNull(heading.compoundDrawablesRelative.first())
            assertEquals(if (appearance === alternate) 22 else 17, glyph.bounds.width())
            assertEquals(if (appearance === alternate) 10 else 7, heading.compoundDrawablePadding)
        }
        assertTrue(button("cancel").performClick())
        render()
        assertSame(range, detail)
        assertFalse(range.trimming)
        assertSame(range.view, fields.findViewWithTag<NativeLibraryRangeView>(range.id))
        assertNull(range.view.trimCardInsetPx)
    }

    private fun assertTrimHeadingRoles(dark: Boolean) {
        val heading = requireNotNull(content.findViewWithTag<TextView>(actionId("trim-heading")))
        val ink = activity.getColor(if (dark) android.R.color.system_on_surface_dark else android.R.color.system_on_surface_light)
        val primary = activity.getColor(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light)
        assertNotEquals("The SDK35 fixture must distinguish the two inks", ink, primary)
        assertEquals(ink, heading.currentTextColor)
        assertEquals(14f, heading.textSize, .001f) // mdpi, font scale 1
        assertEquals(600, heading.typeface.weight)
        assertEquals(.1f / 14f, heading.letterSpacing, .0001f)
        assertTrue(heading.isAccessibilityHeading)
        assertFalse(heading.isClickable)

        val mark = requireNotNull(heading.compoundDrawablesRelative[0])
        val physicalStart = if (heading.layoutDirection == View.LAYOUT_DIRECTION_RTL) 2 else 0
        assertSame(mark, heading.compoundDrawables[physicalStart])
        val width = mark.bounds.width()
        val height = mark.bounds.height()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            mark.draw(Canvas(bitmap))
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val opaque = pixels.filter { Color.alpha(it) == 255 }
            assertTrue("The mounted mark must actually paint", opaque.isNotEmpty())
            assertTrue("The scissors use primary even when nearby buttons are disabled", opaque.all { it == primary })
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun trimHeadingRetainsDistinctMarkAndLabelRolesAcrossPaletteAndDirection() {
        startRenderer()
        openMounted(a)
        enterTrim()
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            root.layoutDirection = direction
            render()
            for (dark in listOf(false, true, false)) {
                window.setDark(dark)
                val heading = requireNotNull(content.findViewWithTag<TextView>(actionId("trim-heading")))
                assertEquals(direction, heading.layoutDirection)
                assertTrimHeadingRoles(dark)
            }
        }
    }

    @Suppress("DEPRECATION")
    @Config(qualifiers = "en-w200dp-h800dp-mdpi")
    @Test fun measuredTrimHeadingReflowsWaveAndNextRecordingWithOnePhysicalGap() {
        val res = activity.resources
        val original = Configuration(res.configuration)
        try {
            res.updateConfiguration(Configuration(original).apply { fontScale = 2f }, res.displayMetrics)
            startRenderer()
            val first = library.page().items.first { it.kind == "library-recording" }
            val range = openMounted(listOf(a, b).single { it.displayName == first.label })
            enterTrim()
            val titleId = actionId("trim-heading")
            val title = requireNotNull(content.findViewWithTag<TextView>(titleId))
            val stamp = requireNotNull(content.findViewWithTag<TextView>("$titleId.interval"))
            val parent = range.view.parent
            val catalog = ReflectionHelpers.getField<NativeLibraryWindowHost>(window, "catalog")
            val model = requireNotNull(library.page().libraryWindow)
            val nextId = model.slots[model.itemRows.getValue(range.id) + 1].id
            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            for (dir in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                root.layoutDirection = dir
                var previousExtent = 0
                var previousWave = 0
                var previousNext = 0
                for (style in listOf(NativeLibraryTrimAppearance(),
                    NativeLibraryTrimAppearance(headingGlyphDp = 76f, headingBottomGapDp = 11f),
                    NativeLibraryTrimAppearance(headingGlyphDp = 220f, headingBottomGapDp = 17f),
                    NativeLibraryTrimAppearance())) {
                    window.trimAppearance = style
                    render()
                    assertSame(title, content.findViewWithTag<TextView>(titleId))
                    assertSame(stamp, content.findViewWithTag<TextView>("$titleId.interval"))
                    assertSame(parent, range.view.parent)
                    assertSame(range.view, fields.findViewWithTag<NativeLibraryRangeView>(range.id))
                    val width = range.view.width
                    fun paragraph(sourceLabel: TextView, kind: String, available: Int): TextView =
                        TextView(activity).apply {
                            layoutDirection = dir
                            text = sourceLabel.text.toString()
                            reverbTypography.bindKind(this, kind)
                            measure(View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST), unspecified)
                        }
                    // The released three-child row measures the icon, plain title, then timestamp.
                    val glyph = style.headingGlyphDp.toInt() // mdpi, independent of the enlarged font
                    val available = (width - minOf(width, glyph) - style.headingGlyphGapDp.toInt()).coerceAtLeast(0)
                    val mark = requireNotNull(title.compoundDrawablesRelative[0]).bounds
                    assertEquals(minOf(width, glyph), mark.width())
                    assertEquals(glyph, mark.height())
                    val bareTitle = paragraph(title, "library-trim-heading", available)
                    val bareStamp = paragraph(stamp, "library-trim-interval", available - bareTitle.measuredWidth)
                    if (glyph == 76) assertTrue("Narrow enlarged title must wrap", bareTitle.lineCount > 1)
                    val natural = maxOf(glyph, bareTitle.measuredHeight, bareStamp.measuredHeight)
                    val gap = style.headingBottomGapDp.toInt()
                    val t = bounds(title)
                    val s = bounds(stamp)
                    val wave = bounds(range.view)
                    assertEquals(maxOf(glyph, bareTitle.measuredHeight), t.height())
                    assertEquals(bareStamp.measuredHeight, s.height())
                    assertEquals(bareStamp.measuredWidth, s.width())
                    assertEquals(if (dir == View.LAYOUT_DIRECTION_RTL) wave.left else wave.right,
                        if (dir == View.LAYOUT_DIRECTION_RTL) s.left else s.right)
                    assertEquals(natural + gap, wave.top - minOf(t.top, s.top))
                    val next = requireNotNull(catalog.revealY(nextId))
                    if (previousExtent != 0) {
                        val delta = natural + gap - previousExtent
                        assertNotEquals(0, delta)
                        assertEquals(delta, range.view.top - previousWave)
                        assertEquals(delta, next - previousNext)
                    }
                    previousExtent = natural + gap
                    previousWave = range.view.top
                    previousNext = next
                }
            }
        } finally { res.updateConfiguration(original, res.displayMetrics) }
    }

    @Test fun unrelatedTextReusingTrimEndLeafDoesNotInheritItsAccessibilityMetadata() {
        startRenderer()
        val range = openMounted(a)
        enterTrim()
        val id = range.id + ".duration"
        val leaf = requireNotNull(content.findViewWithTag<TextView>(id))
        fun node() = AccessibilityNodeInfoCompat.wrap(leaf.createAccessibilityNodeInfo())
        assertEquals(activity.getString(R.string.trim_end_accessibility), node().contentDescription)
        assertEquals("0:02.0", node().stateDescription?.toString())
        // No detach, manual unbind, clearing or retagging: submit another Content::Text
        // in the same native slot. The old physical View still has the annotation above.
        val otherId = "unrelated.timestamp"
        val page = library.page()
        val model = requireNotNull(page.libraryWindow)
        val next = page.copy(items = page.items.map {
            if (it.id == id) it.copy(id = otherId, label = "Other text", value = "") else it
        }, libraryWindow = model.copy(itemRows = (model.itemRows - id) + (otherId to model.itemRows.getValue(id))))
        window.present("library", next)
        assertSame(leaf, content.findViewWithTag<TextView>(otherId))
        assertEquals("Other text", node().text.toString())
        assertNull(node().contentDescription)
        assertNull(node().stateDescription)
        assertNull(node().rangeInfo)
        assertFalse(node().actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id })

        leaf.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.hintText = "Successor delegate"
            }
        }
        leaf.contentDescription = "New owner"
        ViewCompat.setStateDescription(leaf, "New state")
        range.view.timeReadout?.update(range)
        range.view.timeReadout?.unbind()
        assertEquals("Other text", node().text.toString())
        assertEquals("New owner", node().contentDescription?.toString())
        assertEquals("New state", node().stateDescription?.toString())
        assertEquals("Successor delegate", node().hintText?.toString())
    }

    @Test fun selectedIntervalFollowsAcceptedBoundsAtTheTrailingEdgeUntilTrimCloses() {
        startRenderer()
        val range = openMounted(a)
        enterTrim()
        val headingId = actionId("trim-heading")
        val intervalId = "$headingId.interval"
        fun label(): TextView = requireNotNull(content.findViewWithTag<TextView>(intervalId))
        fun edit(suffix: String, seconds: Float): Boolean {
            val field = requireNotNull(fields.findViewWithTag<EditText>(actionId(suffix)))
            val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, seconds) }
            return field.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
        }
        fun checkLabel(expected: String) {
            val page = library.page()
            val item = page.items.single { it.id == intervalId }
            assertEquals("text", item.kind)
            assertEquals(expected, item.label)
            val rows = requireNotNull(page.libraryWindow).itemRows
            assertEquals(rows.getValue(range.id), rows.getValue(intervalId))
            val label = label()
            val node = label.createAccessibilityNodeInfo()
            assertEquals(expected, node.text.toString())
            assertEquals(TextView::class.java.name, node.className.toString())
            assertNull(node.contentDescription)
            assertNull(node.rangeInfo)
            assertFalse(node.isClickable || node.isEditable || node.isHeading)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, label.accessibilityLiveRegion)
            assertFalse(label.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(12f, label.textSize, .001f)
            assertEquals(400, label.typeface.weight)
            assertEquals(label.paint.measureText("000"), label.paint.measureText("iii"), .001f)
        }
        checkLabel("0:02.0")
        assertTrue(edit("start", .301f))
        render()
        checkLabel("0:01.6")
        assertTrue(edit("end", 1.598f))
        render()
        checkLabel("0:01.2") // 1297 ms, independent of cursor and 2000 ms recording duration.
        val announced = ArrayList<View>()
        root.findViewsWithText(announced, "0:01.2", View.FIND_VIEWS_WITH_TEXT or View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        assertEquals(listOf(label()), announced)
        val time = requireNotNull(content.findViewWithTag<TextView>(range.id + ".duration"))
        assertEquals("0:01.5", time.text.toString())
        for (dir in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            root.layoutDirection = dir
            render()
            val title = requireNotNull(content.findViewWithTag<TextView>(headingId))
            val text = bounds(label())
            val start = bounds(title)
            val wave = bounds(range.view)
            assertTrue(text.width() > 0 && start.width() > 0 && !Rect.intersects(text, start))
            assertTrue(kotlin.math.abs(text.exactCenterY() - start.exactCenterY()) <= .5f)
            if (dir == View.LAYOUT_DIRECTION_RTL) {
                assertEquals(wave.left, text.left)
                assertEquals(wave.right, start.right)
            } else {
                assertEquals(wave.right, text.right)
                assertEquals(wave.left, start.left)
            }
            for (dark in listOf(true, false)) {
                window.setDark(dark)
                val muted = if (dark) android.R.color.system_on_surface_variant_dark else android.R.color.system_on_surface_variant_light
                assertEquals(activity.getColor(muted), label().currentTextColor)
            }
        }
        val target = requireNotNull(library.currentDetailBack())
        val title = requireNotNull(content.findViewWithTag<TextView>(headingId))
        window.libraryDetailBackFrame(target, true, .4f, 0)
        assertEquals(.6f, label().alpha, .0001f)
        assertEquals(title.alpha, label().alpha, 0f)
        assertEquals(title.translationX, label().translationX, 0f)
        window.libraryDetailBackFrame(target, false, 0f, 0)
        library.cancelDetailBack(target)
        assertEquals(1f, label().alpha, 0f)
        assertTrue(button("save").performClick())
        idle()
        render()
        val saving = requireNotNull(InlineTrimWriterShadow.held)
        assertFalse(button("save").isEnabled || button("cancel").isEnabled)
        assertFalse(edit("start", .9f))
        checkLabel("0:01.2")
        saving.succeed()
        idle()
        render()
        assertNull(content.findViewWithTag<View>(intervalId))
        assertTrue(library.page().items.none { it.id == intervalId })
        enterTrim()
        checkLabel("0:02.0")
        assertTrue(button("cancel").performClick())
        render()
        assertNull(content.findViewWithTag<View>(intervalId))
    }

    @Suppress("DEPRECATION")
    @Config(qualifiers = "en-w200dp-h800dp-mdpi")
    @Test fun narrowLargeTextKeepsBothActionsReadableAndMirrorsTheirPlacement() {
        val resources = activity.resources
        val original = Configuration(resources.configuration)
        try {
            resources.updateConfiguration(Configuration(original).apply { fontScale = 2f }, resources.displayMetrics)
            assertEquals(2f, resources.configuration.fontScale, 0f)
            val width = 200
            startRenderer()
            openMounted(a)
            enterTrim()
            val originalCancel = button("cancel")
            val originalSave = button("save")
            fun place(direction: Int): List<Rect> {
                root.layoutDirection = direction
                render()
                assertEquals(width, root.width)
                assertSame(originalCancel, button("cancel"))
                assertSame(originalSave, button("save"))
                return listOf(button("cancel"), button("save")).map { view ->
                    assertSame(fields, view.parent)
                    val params = view.layoutParams as FrameLayout.LayoutParams
                    assertEquals(android.view.Gravity.LEFT or android.view.Gravity.TOP, params.gravity)
                    assertEquals(requestedBounds(view), Rect(view.left, view.top, view.right, view.bottom))
                    assertTrue(view.width >= 48 && view.height >= 48)
                    val label = requireNotNull(view.layout)
                    assertTrue(label.width > 0 && label.lineCount > 0)
                    val last = label.lineCount - 1
                    assertEquals(view.text.length, label.getLineEnd(last))
                    for (line in 0..last) assertEquals(0, label.getEllipsisCount(line))
                    assertTrue(label.height <= view.height - view.compoundPaddingTop - view.compoundPaddingBottom + 1)
                    bounds(view).also { assertTrue(it.left >= 0 && it.right <= width) }
                }
            }
            val ltr = place(View.LAYOUT_DIRECTION_LTR)
            assertFalse(Rect.intersects(ltr[0], ltr[1]))
            val rtl = place(View.LAYOUT_DIRECTION_RTL)
            assertFalse(Rect.intersects(rtl[0], rtl[1]))
            ltr.zip(rtl).forEach { (before, after) ->
                assertEquals(Rect(width - before.right, before.top, width - before.left, before.bottom), after)
            }
        } finally { resources.updateConfiguration(original, resources.displayMetrics) }
    }

    @Test fun livePositionBindingsKeepInputButRecordingRevisionAndBusyStateRevokeIt() {
        startRenderer()
        openMounted(a)
        expectStart(a)
        enterTrim()
        fun down(view: Button): KeyEvent {
            val now = SystemClock.uptimeMillis()
            return KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0).also {
                assertTrue(view.dispatchKeyEvent(it))
            }
        }
        fun up(view: Button, event: KeyEvent) {
            view.dispatchKeyEvent(KeyEvent.changeAction(event, KeyEvent.ACTION_UP))
            idle()
            render()
        }
        val save = button("save")
        val cancel = button("cancel")
        assertEquals(activity.getString(R.string.trim_save_copy), save.createAccessibilityNodeInfo().text.toString())
        assertEquals(activity.getString(R.string.common_cancel), cancel.createAccessibilityNodeInfo().text.toString())
        val saveModel = requireNotNull(activity.nativeScreenPage()).items.single { it.id == save.tag }
        val ancestors = generateSequence(save.parent as? ViewGroup) { it.parent as? ViewGroup }
            .joinToString(" > ") { "${it.javaClass.simpleName}(${it.descendantFocusability})" }
        fun focusState() = "${save.tag} modelEnabled=${saveModel.enabled} enabled=${save.isEnabled} " +
            "clickable=${save.isClickable} focusable=${save.isFocusable} touchMode=${save.isInTouchMode} " +
            "focusableInTouchMode=${save.isFocusableInTouchMode} attached=${save.isAttachedToWindow} " +
            "shown=${save.isShown} windowVisibility=${save.windowVisibility} laidOut=${save.isLaidOut} " +
            "size=${save.width}x${save.height} requested=${requestedBounds(save)} parents=$ancestors"
        assertEquals("library-trim-button", saveModel.kind)
        assertSame(focusState(), fields, save.parent)
        assertTrue(focusState(), saveModel.enabled && save.isEnabled && save.isClickable && save.isFocusable)
        assertTrue(focusState(), save.isAttachedToWindow && save.isShown && save.windowVisibility == View.VISIBLE)
        assertTrue(focusState(), save.isLaidOut && save.width > 0 && save.height > 0)
        val beforeKeyboard = focusState()
        activity.window.decorView.requestFocusFromTouch()
        assertFalse("Before keyboard [$beforeKeyboard], after [${focusState()}]", save.isInTouchMode)
        assertTrue(focusState(), save.requestFocus())
        val held = down(save)
        val saveParams = save.layoutParams
        val cancelParams = cancel.layoutParams
        val saveRect = requestedBounds(save)
        val cancelRect = requestedBounds(cancel)
        repeat(20) {
            publish(retained(a, it))
            render()
            assertSame(saveParams, save.layoutParams)
            assertSame(cancelParams, cancel.layoutParams)
            assertEquals(saveRect, requestedBounds(save))
            assertEquals(cancelRect, requestedBounds(cancel))
            assertEquals(saveRect, Rect(save.left, save.top, save.right, save.bottom))
            assertEquals(cancelRect, Rect(cancel.left, cancel.top, cancel.right, cancel.bottom))
        }
        assertSame(save, button("save"))
        assertSame(cancel, button("cancel"))
        assertTrue(save.isFocused)
        up(save, held)
        val first = requireNotNull(InlineTrimWriterShadow.held)
        assertEquals(a, first.row)
        for (disabled in listOf(button("save"), button("cancel"))) {
            assertFalse(disabled.isEnabled)
            assertFalse(disabled.performClick())
            assertFalse(disabled.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        assertEquals(activity.getString(R.string.trim_saving), button("save").text.toString())
        assertSame(first, InlineTrimWriterShadow.held)
        assertTrimHeadingRoles(dark = ReflectionHelpers.getField(window, "dark"))

        // A real provider failure keeps the trim editable and presents the live Close footer.
        first.fail(IOException("provider could not publish the copy"))
        idle()
        render()
        val sheet = requireNotNull(library.page().sheet)
        val dialog = requireNotNull(ShadowDialog.getLatestDialog()) as NativeConfirmationDialog
        val decor = requireNotNull(dialog.window).decorView
        val viewRoot = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
        Shadow.extract<ShadowViewRootImpl>(viewRoot).callWindowFocusChanged(true)
        idle()
        val close = requireNotNull(dialog.findViewById<ViewGroup>(R.id.confirm_actions)).getChildAt(0) as Button
        assertEquals(sheet.actions.single().label, close.text.toString())
        assertTrue(close.performClick())
        assertNull(library.page().sheet)
        controller.windowFocusChanged(true)
        render()

        val oldSave = button("save")
        val stale = down(oldSave)
        val replacement = a.copy(fileIdentity = "replacement", sizeBytes = a.sizeBytes + 2)
        refreshCatalog(replacement)
        val current = detail ?: openMounted(replacement)
        if (!current.trimming) enterTrim() else if (!current.prepared) {
            InlineRecordingPreviewShadow.preparations.last().ready(2000)
            render()
        }
        up(oldSave, stale)
        assertNull(InlineTrimWriterShadow.held)
        val fresh = button("save")
        up(fresh, down(fresh))
        val second = requireNotNull(InlineTrimWriterShadow.held)
        assertEquals(replacement, second.row)
        second.succeed()
        idle()
        enterTrim()
        val end = requireNotNull(fields.findViewWithTag<EditText>(actionId("end")))
        end.setText("")
        render()
        assertFalse(button("save").isEnabled)
        assertFalse(button("save").performClick())
        assertTrue(button("cancel").performClick())
        render()
        assertFalse(current.trimming)

        enterTrim()
        assertTrue(button("save").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        val accessible = requireNotNull(InlineTrimWriterShadow.held)
        assertEquals(replacement, accessible.row)
        accessible.succeed()
        idle()
        enterTrim()
        val target = button("save")
        // Root-dispatched MotionEvents bypass ViewRootImpl's transition on touchscreen DOWN.
        val activityRoot = ReflectionHelpers.callInstanceMethod<Any>(activity.window.decorView, "getViewRootImpl")
        ReflectionHelpers.callInstanceMethod<Boolean>(activityRoot, "ensureTouchMode",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true))
        assertTrue("First tap in touch mode", target.isInTouchMode)
        target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
        val area = bounds(target)
        val now = SystemClock.uptimeMillis()
        for (eventType in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now + eventType, eventType, area.exactCenterX(), area.exactCenterY(), 0)
            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        idle()
        val touched = requireNotNull(InlineTrimWriterShadow.held)
        assertEquals(replacement, touched.row)
        val retiredCancel = button("cancel")
        library.close()
        window.setStarted(false)
        assertFalse(target.performClick())
        assertFalse(retiredCancel.performClick())
        assertFalse(target.isAttachedToWindow)
        assertSame(touched, InlineTrimWriterShadow.held)
    }

    @Test fun detachedTrimPreviewCannotLendItsHeadingHeightToTheLiveCatalog() {
        startRenderer()
        val first = library.page().items.first { it.kind == "library-recording" }
        val range = openMounted(listOf(a, b).single { it.displayName == first.label })
        enterTrim()
        val live = library.page()
        val model = requireNotNull(live.libraryWindow)
        val nextId = model.slots[model.itemRows.getValue(range.id) + 1].id
        val catalog = ReflectionHelpers.getField<NativeLibraryWindowHost>(window, "catalog")
        val metrics = ReflectionHelpers.getField<app.smallthingz.nativecomponents.reverb.LibraryWindowBridge.TrimMetrics>(
            window, "trimHeading")
        val id = actionId("trim-heading")
        val title = requireNotNull(content.findViewWithTag<TextView>(id))
        val stamp = requireNotNull(content.findViewWithTag<TextView>("$id.interval"))
        val mark = requireNotNull(title.compoundDrawablesRelative[0])
        val titleText = title.text.toString()
        val stampText = stamp.text.toString()
        val height = metrics.metrics()[3]
        assertEquals(maxOf(title.measuredHeight, stamp.measuredHeight, mark.bounds.height()), height)
        val next = requireNotNull(catalog.revealY(nextId))
        val waveTop = range.view.top
        val shortStamp = requestedBounds(stamp)
        val alternate = live.copy(items = live.items.map { item ->
            if (item.id == id) item.copy(label = "First line\nSecond line\nThird line") else item
        })

        val picture = requireNotNull(window.motionPreview("library", alternate))
        // Check before presenting anything live again: a later bind can repair a stolen glyph.
        assertSame(title, content.findViewWithTag<TextView>(id))
        assertSame(stamp, content.findViewWithTag<TextView>("$id.interval"))
        assertSame(mark, title.compoundDrawablesRelative[0])
        assertEquals(titleText, title.text.toString())
        assertEquals(stampText, stamp.text.toString())
        assertEquals(height, metrics.metrics()[3])
        assertEquals(next, requireNotNull(catalog.revealY(nextId)))

        // Positive control: this exact preview payload really needs a taller heading. The
        // catalog must move the following recording by that one delta, not accrue it twice.
        window.present("library", alternate)
        val taller = metrics.metrics()[3]
        assertTrue("Alternate title must change physical height", taller > height)
        assertEquals(next + taller - height, requireNotNull(catalog.revealY(nextId)))
        // Sample only the unchanged interval's opaque ink, not the waveform (the fixture
        // shadows its raster). Both packets place this leaf in content-local picture pixels.
        val tallStamp = requestedBounds(stamp)
        assertEquals(shortStamp.left, tallStamp.left)
        assertEquals(stamp.width, tallStamp.width())
        assertEquals(stamp.height, tallStamp.height())
        assertTrue(tallStamp.top > shortStamp.top)
        val raster = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
        val ink = Bitmap.createBitmap(stamp.width, stamp.height, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(Rect(0, 0, raster.width, raster.height).contains(tallStamp))
            assertTrue(Rect(0, 0, raster.width, raster.height).contains(shortStamp))
            Canvas(raster).drawPicture(picture)
            stamp.draw(Canvas(ink))
            val color = stamp.currentTextColor
            assertEquals(255, Color.alpha(color))
            var samples = 0
            var shortMisses = 0
            for (y in 0 until ink.height) for (x in 0 until ink.width) {
                if (ink.getPixel(x, y) != color) continue
                ++samples
                assertEquals("Preview misplaced interval ink at $x,$y", color,
                    raster.getPixel(tallStamp.left + x, tallStamp.top + y))
                if (raster.getPixel(shortStamp.left + x, shortStamp.top + y) != color) ++shortMisses
            }
            assertTrue("Mounted interval must actually paint opaque text", samples > 0)
            assertTrue("Short live placement must not match the preview", shortMisses > 0)
        } finally {
            ink.recycle()
            raster.recycle()
        }
        render()
        assertSame(range.view, fields.findViewWithTag<NativeLibraryRangeView>(range.id))
        assertSame(title, content.findViewWithTag<TextView>(id))
        assertEquals(height, metrics.metrics()[3])
        assertEquals(waveTop, range.view.top)
        assertEquals(next, requireNotNull(catalog.revealY(nextId)))
    }
}
