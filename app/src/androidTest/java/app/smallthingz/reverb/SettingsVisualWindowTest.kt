package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel

import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationWheel
import app.smallthingz.nativecomponents.reverb.NotificationDurationInteractionState
import app.smallthingz.nativecomponents.reverb.ClearanceDial
import app.smallthingz.nativecomponents.reverb.PlayerTime
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsVisualWindowTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun withWindow(items: List<NativeItem>, width: Int, rtl: Boolean = false,
                           recipe: NativeSettingsGeometry = NativeSettingsGeometry(), height: Int = 80,
                           fontScale: Float? = null, onAction: (String) -> Boolean = { error("Measuring Settings dispatched $it") },
                           verify: (FrameLayout, NativeReverbWindow) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var host: FrameLayout
        var window: NativeReverbWindow? = null
        val original = Configuration(activity.resources.configuration)
        @Suppress("DEPRECATION")
        fun configure(config: Configuration) = activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
        try {
            runOnDeviceMain {
                if (fontScale != null) configure(Configuration(original).apply { this.fontScale = fontScale })
                host = FrameLayout(activity).apply {
                    layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                }
                activity.setContentView(FrameLayout(activity).apply { addView(host, host.dp(width), host.dp(height)) })
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity), recipe) { id, _ ->
                    onAction(id)
                }.also {
                    it.setStarted(true)
                    it.present("settings", NativePage("", items))
                }
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var ready = false
            while (!ready && SystemClock.uptimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                runOnDeviceMain { ready = descendants(host).filterIsInstance<TextView>().any { it.height > 0 } }
                if (!ready) SystemClock.sleep(16)
            }
            assertTrue("The native Settings rows must mount", ready)
            runOnDeviceMain { verify(host, checkNotNull(window)) }
        } finally {
            runOnDeviceMain {
                try { window?.close() } finally {
                    if (fontScale != null) configure(original)
                    activity.finish()
                }
            }
        }
    }

    private fun View.dp(dp: Int) = (resources.displayMetrics.density * dp).roundToInt()

    private fun FrameLayout.bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
        offsetDescendantRectToMyCoords(view, this)
    }

    private fun FrameLayout.label(value: String) =
        descendants(this).filterIsInstance<TextView>().single { it.text.toString() == value }

    @Test fun tileEditorPlacesTheSharedCapsuleAboveTheWheelAndBothActionsAtTheBottom() {
        val items = listOf(
            NativeItem("tile.buffer.ONE_SHOT", "One-shot", kind = "choice"),
            NativeItem("tile.buffer.LOOPING", "Looping", kind = "choice", checked = true),
            NativeItem("tile.seconds", "Duration", "30", kind = "settings-duration",
                settingsDuration = NativeSettingsDurationModel(NotificationDurationInteractionState(), 30, 3600, 1,
                    { error("Measurement requested an owner") }, { error("Measurement changed duration") },
                    { error("Measurement started an interaction") }, PlayerTime::quickTileStepSeconds)),
            NativeItem("tile.message", "Duration warning", kind = "text"),
            NativeItem("tile.save", "Save"), NativeItem("tile.cancel", "Cancel"),
        )
        for (height in listOf(80, 640)) withWindow(items, 360, height = height, fontScale = 1f) { host, renderer ->
            val capsule = requireNotNull(host.findViewWithTag<FrameLayout>("tile.buffer.capsule"))
            val oneShot = host.label("One-shot") as CheckedTextView
            val loop = host.label("Looping") as CheckedTextView
            assertSame(capsule, oneShot.parent)
            assertSame(capsule, loop.parent)
            assertEquals(2, capsule.childCount)
            assertFalse(oneShot.isChecked)
            assertTrue(loop.isChecked)
            val band = host.bounds(capsule)
            val one = host.bounds(oneShot)
            val looping = host.bounds(loop)
            assertEquals(host.dp(42), band.height())
            assertEquals(host.dp(34), looping.height())
            assertEquals(host.dp(4), one.left - band.left)
            assertEquals(host.dp(4), band.right - looping.right)
            assertEquals(one.right, looping.left)
            val fill = (capsule.background as LayerDrawable).getDrawable(0) as GradientDrawable
            val selected = (loop.background as RippleDrawable).getDrawable(0) as GradientDrawable
            assertEquals(host.dp(30).toFloat(), fill.cornerRadius, 0f)
            assertEquals(host.dp(22).toFloat(), selected.cornerRadius, 0f)
            assertNotEquals(requireNotNull(fill.color).defaultColor, requireNotNull(selected.color).defaultColor)
            val wheel = requireNotNull(host.findViewWithTag<NativeSettingsDurationWheel>("tile.seconds"))
            val duration = host.bounds(wheel)
            val cancel = host.bounds(host.label("Cancel"))
            val save = host.bounds(host.label("Save"))
            val content = descendants(host).filterIsInstance<ScrollView>().single().getChildAt(0)
            val page = host.bounds(content)
            val origin = page.top + host.dp(8) // Native scene's outer page inset.
            val shell = descendants(content)
                .filterIsInstance<app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection>().single { it.isShown }
            assertTrue(descendants(shell.fieldPane).any { it === capsule })
            assertTrue(descendants(shell.fieldPane).any { it === wheel })
            assertTrue(descendants(shell.nativePane).any { it === host.label("Save") })
            assertTrue(descendants(shell.nativePane).any { it === host.label("Cancel") })
            val editorBackground = host.bounds(shell)
            assertTrue(editorBackground.contains(band) && editorBackground.bottom >= save.bottom)
            assertEquals(origin, editorBackground.top)
            assertEquals(host.dp(8), band.top - editorBackground.top)
            assertEquals(host.dp(8), band.left - editorBackground.left)
            assertEquals(host.dp(8), editorBackground.right - band.right)
            assertEquals(host.dp(4), one.top - band.top)
            assertEquals(host.dp(4), duration.top - band.bottom)
            assertEquals(one.top, looping.top)
            assertTrue(maxOf(one.bottom, looping.bottom) < duration.top)
            assertTrue(duration.bottom < minOf(cancel.top, save.top))
            assertEquals(cancel.top, save.top)
            assertTrue(cancel.right <= save.left)
            val intrinsic = requireNotNull(renderer.settingsIntrinsicBottom)
            assertEquals(intrinsic, maxOf(cancel.bottom, save.bottom) - page.top + host.dp(6))
            assertEquals(page.top + intrinsic, editorBackground.bottom)
            assertEquals(maxOf(host.height, intrinsic), content.height)
        }
    }

    @Test fun compactTileBufferWrapsInLogicalOrderAndPlacesTheFollowingStatus() {
        val items = listOf(
            NativeItem("tile.buffer.ONE_SHOT", "One-shot", kind = "choice"),
            NativeItem("tile.buffer.LOOPING", "Looping", kind = "choice", checked = true),
            NativeItem("tile.capacity.status", "Loading", kind = "text"),
            NativeItem("tile.save", "Save", enabled = false), NativeItem("tile.cancel", "Cancel"),
        )
        withWindow(items, 150, rtl = true, height = 480, fontScale = 1.8f) { host, _ ->
            val capsule = requireNotNull(host.findViewWithTag<FrameLayout>("tile.buffer.capsule"))
            val one = host.label("One-shot")
            val loop = host.label("Looping")
            val first = host.bounds(one)
            val second = host.bounds(loop)
            val group = requireNotNull(capsule.createAccessibilityNodeInfo().collectionInfo)
            assertEquals(2, group.rowCount)
            assertEquals(1, group.columnCount)
            assertEquals(first.left, second.left)
            assertEquals(first.right, second.right)
            assertEquals(first.bottom, second.top)
            assertTrue(first.height() >= host.dp(48))
            assertTrue(second.height() >= host.dp(48))
            assertEquals(host.bounds(capsule).bottom + host.dp(4), host.bounds(host.label("Loading")).top)
            assertEquals(0, requireNotNull(one.createAccessibilityNodeInfo().collectionItemInfo).rowIndex)
            assertEquals(1, requireNotNull(loop.createAccessibilityNodeInfo().collectionItemInfo).rowIndex)
        }
    }

    @Test fun tileBufferPreviewPaintsTheMountedCapsuleAndItsOwnSelectionInBothDirections() {
        val items = listOf(
            NativeItem("tile.buffer.ONE_SHOT", "One-shot", kind = "choice", checked = true),
            NativeItem("tile.buffer.LOOPING", "Looping", kind = "choice"),
            NativeItem("tile.capacity.status", "Loading", kind = "text"),
            NativeItem("tile.save", "Save", enabled = false), NativeItem("tile.cancel", "Cancel"),
        )
        val page = NativePage("", items)
        for (rtl in listOf(false, true)) withWindow(items, 360, rtl, height = 160, fontScale = 1f) { host, renderer ->
            val capsule = requireNotNull(host.findViewWithTag<FrameLayout>("tile.buffer.capsule"))
            val one = host.label("One-shot") as CheckedTextView
            val loop = host.label("Looping") as CheckedTextView
            val bounds = host.bounds(capsule)
            assertEquals(rtl, host.bounds(one).left > host.bounds(loop).left)
            host.isFocusableInTouchMode = true
            host.requestFocus()
            one.jumpDrawablesToCurrentState()
            loop.jumpDrawablesToCurrentState()
            fun pixels(picture: Picture): IntArray {
                val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
                return try {
                    val canvas = Canvas(bitmap)
                    canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                    canvas.drawPicture(picture)
                    IntArray(bitmap.width * bitmap.height).also {
                        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    }
                } finally { bitmap.recycle() }
            }
            val live = pixels(Picture().apply {
                val canvas = beginRecording(host.width, host.height)
                try { host.draw(canvas) } finally { endRecording() }
            })
            assertArrayEquals(live, pixels(requireNotNull(renderer.motionPreview("settings", page))))
            val reversed = page.copy(items = items.map { if (it.kind == "choice") it.copy(checked = !it.checked) else it })
            val other = pixels(requireNotNull(renderer.motionPreview("settings", reversed)))
            assertSame(one, host.findViewWithTag<View>("tile.buffer.ONE_SHOT"))
            assertTrue(one.isChecked && !loop.isChecked)
            renderer.present("home", NativePage("", emptyList()))
            assertFalse(one.isAttachedToWindow)
            assertFalse(one.performClick())
            val detached = pixels(requireNotNull(renderer.motionPreview("settings", page)))
            assertArrayEquals(live, detached)
            assertArrayEquals(other, pixels(requireNotNull(renderer.motionPreview("settings", reversed))))
            val x1 = host.dp(14)
            val x2 = bounds.width() - 1 - x1
            val y = bounds.height() / 2
            fun at(data: IntArray, x: Int) = data[y * bounds.width() + x]
            val accent = requireNotNull(((one.background as RippleDrawable).getDrawable(0) as GradientDrawable).color).defaultColor
            assertEquals(accent, at(detached, if (rtl) x2 else x1))
            assertNotEquals(accent, at(detached, if (rtl) x1 else x2))
            assertEquals(accent, at(other, if (rtl) x1 else x2))
            assertNotEquals(accent, at(other, if (rtl) x2 else x1))
            assertNull(host.findViewWithTag<View>("tile.buffer.capsule"))
        }
    }

    @Test fun sectionGuttersAndStorageInnerPaddingMirrorIndependently() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storage = NativeFormEntries("", NativePage).apply {
            storageDirectory(context, "Music/Reverb", custom = false, editable = true, canMove = false,
                onDefault = { fail("Hidden Default dispatched") }, onChoose = {}, onMove = { fail("Disabled Move dispatched") })
        }.page()
        assertFalse(storage.items.any { it.id == "directory.default" })
        val items = listOf(
            NativeItem("restart.warning", "Warning", kind = "text"),
            NativeItem("tiles.title", "Tiles", kind = "heading"),
            NativeItem("tile.create", "Create"),
            NativeItem("storage.title", "Storage", kind = "heading"),
        ) + storage.items
        for (recipe in listOf(NativeSettingsGeometry(), NativeSettingsGeometry(78, 24)))
            for (rtl in listOf(false, true)) withWindow(items, 360, rtl, recipe) { host, _ ->
            for (label in listOf("Warning", "Tiles", "Create", "Storage")) {
                val row = host.bounds(host.label(label))
                val inset = host.dp(if (label == "Tiles" || label == "Create") recipe.tileGutterDp else 16)
                if (label == "Tiles") {
                    assertEquals(inset, if (rtl) host.width - row.right else row.left)
                    assertTrue(row.width() in 1 until host.width - 2 * inset)
                } else {
                    assertEquals(inset, row.left)
                    assertEquals(host.width - inset, row.right)
                    assertEquals(host.width - 2 * inset, row.width())
                }
            }
            val path = host.bounds(host.label("Music/Reverb"))
            val choose = host.label(context.getString(R.string.choose_folder)) as android.widget.Button
            val icon = host.bounds(choose)
            val start = if (rtl) host.width - path.right else path.left
            val end = if (rtl) icon.left else host.width - icon.right
            assertEquals(2 * host.dp(16), start)
            assertEquals(start, end)
            assertEquals(host.dp(8), if (rtl) path.left - icon.right else icon.left - path.right)
            assertEquals(host.dp(48), icon.width())
            assertEquals(icon.width(), icon.height())
            assertNotNull(choose.foreground)
            assertTrue(kotlin.math.abs(icon.centerY() - path.centerY()) <= 1)
            val move = host.label(context.getString(R.string.move_recordings))
            assertFalse(move.isEnabled)
            assertEquals(maxOf(icon.bottom, path.bottom), host.bounds(move).top)
            assertTrue(descendants(host).filterIsInstance<TextView>().none { it.text.toString() == context.getString(R.string.default_folder) })
        }
    }

    private fun assertStorageIcon(button: android.widget.Button, resource: Int) {
        val layer = button.foreground as android.graphics.drawable.LayerDrawable
        val size = button.dp(24)
        assertEquals(size, layer.getLayerWidth(0))
        assertEquals(size, layer.getLayerHeight(0))
        fun pixels(drawable: android.graphics.drawable.Drawable): IntArray {
            val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                val art = requireNotNull(drawable.constantState).newDrawable(button.resources).mutate()
                art.setBounds(0, 0, size, size)
                art.setTint(android.graphics.Color.BLACK)
                art.draw(android.graphics.Canvas(bitmap))
                return IntArray(size * size).also { bitmap.getPixels(it, 0, size, 0, 0, size, size) }
            } finally { bitmap.recycle() }
        }
        assertArrayEquals(pixels(requireNotNull(button.context.getDrawable(resource))), pixels(layer.getDrawable(0)))
    }

    @Test fun storageCustomPathWrapsBetweenLogicalInsetsAndRoutesBothIconButtonsAtLargeFont() {
        val path = "Music/Reverb/Live recordings/Conference sessions/Wednesday afternoon"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (rtl in listOf(false, true)) {
            val clicks = mutableListOf<String>()
            val form = NativeFormEntries("", NativePage).apply {
                text("storage.title", "Storage", heading = true)
                storageDirectory(context, path, custom = true, editable = true, canMove = true,
                    onDefault = { clicks += "default" }, onChoose = { clicks += "choose" }, onMove = { clicks += "move" })
                button("access.files", "Review") {}
            }
            withWindow(form.page().items, 300, rtl, height = 640, fontScale = 1.8f,
                onAction = { id ->
                    form.action(id, "")
                    true
                }) { host, _ ->
                val text = host.label(path)
                val reset = host.label(context.getString(R.string.default_folder)) as android.widget.Button
                val choose = host.label(context.getString(R.string.choose_folder)) as android.widget.Button
                val move = host.label(context.getString(R.string.move_recordings)) as android.widget.Button
                fun logical(view: View) = host.bounds(view).let {
                    if (rtl) Rect(host.width - it.right, it.top, host.width - it.left, it.bottom) else it
                }
                val p = logical(text)
                val d = logical(reset)
                val c = logical(choose)
                val m = logical(move)
                assertTrue(text.resources.configuration.fontScale >= 1.8f)
                assertTrue(text.lineCount > 1 && text.height > choose.height)
                assertEquals(path.length, text.layout.getLineEnd(text.lineCount - 1))
                assertTrue(text.layout.height <= text.height)
                assertEquals(2 * host.dp(16), p.left)
                assertEquals(p.right + host.dp(8), d.left)
                assertEquals(d.right + host.dp(8), c.left)
                assertEquals(host.width - p.left, c.right)
                for (r in listOf(c, d)) {
                    assertEquals(host.dp(48), r.width())
                    assertEquals(host.dp(48), r.height())
                    assertTrue(kotlin.math.abs(p.centerY() - r.centerY()) <= 1)
                }
                assertStorageIcon(reset, R.drawable.reverb_icon_restart_alt)
                assertStorageIcon(choose, R.drawable.reverb_icon_folder)
                assertEquals(android.graphics.Color.TRANSPARENT, choose.currentTextColor)
                assertEquals(android.graphics.Color.TRANSPARENT, reset.currentTextColor)
                assertEquals(p.left, m.left)
                assertEquals(p.bottom, m.top)
                assertTrue(m.width() >= host.dp(58) && m.right <= host.width - p.left)
                assertTrue(logical(host.label("Review")).top >= m.bottom + host.dp(10))
                assertTrue(reset.performClick())
                assertTrue(choose.performClick())
                assertTrue(move.performClick())
                assertEquals(listOf("default", "choose", "move"), clicks)
            }
        }
    }

    @Test fun motionPreviewUsesTheSameWindowTileGutterAsItsMountedPage() {
        // Same item IDs/kinds and resource strings as the options-null/no-failure branch.
        // Present the snapshot directly: this test does not start or stall a catalog request.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val text = context.getString(R.string.tiles_ui_loading)
        val items = listOf(NativeItem("tiles.title", context.getString(R.string.tiles_ui_title), kind = "heading"),
            NativeItem("tile.loading", text, kind = "text"))
        fun scan(recipe: NativeSettingsGeometry, rtl: Boolean = false): Pair<Int, IntArray> {
            var sample = -1 to intArrayOf()
            withWindow(items, 360, rtl = rtl, recipe = recipe, height = 260) { host, renderer ->
                val group = descendants(host).filterIsInstance<app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection>()
                    .single { it.isShown }
                val row = descendants(group.nativePane).filterIsInstance<TextView>().single { it.text.toString() == text }
                val outer = host.bounds(group)
                val inner = host.bounds(row)
                val inset = host.dp(16)
                val gutter = host.dp(recipe.tileGutterDp)
                assertEquals(gutter, outer.left)
                assertEquals(host.width - gutter, outer.right)
                assertEquals(outer.top + inset, inner.top)
                if (rtl) assertEquals(outer.right - inset, inner.right) else assertEquals(outer.left + inset, inner.left)

                val limit = (outer.width() - 2 * inset).coerceAtLeast(0)
                val reference = TextView(row.context).apply {
                    this.text = text
                    layoutDirection = group.layoutDirection
                    breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                    hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                    reverbTypography.bindRole(this,
                        app.smallthingz.nativecomponents.reverb.TextViewTypography.BODY_SMALL)
                    measure(View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                }
                assertTrue(reference.measuredWidth in 1 until limit)
                assertEquals(reference.measuredWidth, inner.width())
                assertEquals(reference.measuredHeight, inner.height())
                assertEquals(inner.height() + 2 * inset, outer.height())
                assertEquals(reference.textSize, row.textSize, 0f)
                assertEquals(400, row.typeface.weight)
                assertEquals(0f, row.letterSpacing, 0f)
                assertFalse(row.includeFontPadding)
                assertEquals(android.text.Layout.BREAK_STRATEGY_SIMPLE, row.breakStrategy)
                assertEquals(android.text.Layout.HYPHENATION_FREQUENCY_NONE, row.hyphenationFrequency)
                val night = host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                assertEquals(org.smallthingz.ui.NativeSurfaceMaterial.color(row.context, night,
                    org.smallthingz.ui.NativeSurfaceMaterial.MUTED_INK), row.currentTextColor)
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, row.accessibilityLiveRegion)
                assertFalse(row.isClickable)

                // A trailing ordinary item prevents the same-page mounted-picture shortcut.
                // It has no placement before the end of the loading group.
                val previewItems = items + NativeItem("after.loading", "After", kind = "text")
                val picture = requireNotNull(renderer.motionPreview("settings", NativePage("", previewItems)))
                val bitmap = android.graphics.Bitmap.createBitmap(picture.width, picture.height,
                    android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    picture.draw(android.graphics.Canvas(bitmap))
                    val pixels = IntArray(host.dp(39))
                    // Inside the rounded side but above the text: the entire strip is free of ink.
                    val y = outer.top + inset - host.dp(2)
                    assertTrue(y in outer.top until inner.top && y in 0 until bitmap.height && pixels.size <= bitmap.width)
                    bitmap.getPixels(pixels, 0, pixels.size, 0, y, pixels.size, 1)
                    sample = y to pixels
                } finally { bitmap.recycle() }
            }
            return sample
        }
        val (y, default) = scan(NativeSettingsGeometry())
        val (otherY, alternate) = scan(NativeSettingsGeometry(78, 24))
        assertEquals(y, otherY)
        assertEquals(default.size, alternate.size)
        scan(NativeSettingsGeometry(), rtl = true)
        // Compare corresponding pixels: the page and group share the same window grain phase.
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).roundToInt()
        assertTrue((0 until px(14)).all { default[it] == alternate[it] })
        assertTrue((px(16) until px(24)).any { default[it] != alternate[it] })
    }

    @Test fun clearanceHasMeasuredWidthAndButtonsCarryTheNativeTextRecipe() {
        val items = listOf(
            NativeItem("curve.graph", "Cutoff", kind = "settings-curve",
                curve = NativeSettingsCurveModel(SilenceGateConfig().points, 0, null, 20000, 1)),
            NativeItem("calibration.press", "Calibrate", "idle", "settings-calibration"),
            NativeItem("clearance.fit", "Curve fit", "8.0", "settings-clearance"),
            NativeItem("test.button", "Two\nlines"),
        )
        for (recipe in listOf(NativeSettingsGeometry(), NativeSettingsGeometry(78, 24))) withWindow(items, 480, recipe = recipe) { host, _ ->
            val graph = descendants(host).filterIsInstance<NativeSettingsCurve>().single()
            val content = descendants(host).filterIsInstance<ScrollView>().single().getChildAt(0)
            assertEquals(host.bounds(content).top + host.dp(8), host.bounds(graph).top)
            val field = host.findViewWithTag<ClearanceDial>("clearance.fit")
            assertTrue(host.bounds(graph).bottom < host.bounds(field).top)
            assertEquals(host.dp(recipe.clearanceWidthDp), field.width)
            assertEquals(field.width, field.measuredWidth)
            val button = host.label("Two\nlines")
            assertEquals(600, button.typeface.weight)
            assertFalse(button.includeFontPadding)
            assertTrue(button.letterSpacing > 0f)
            val styled = button.text as android.text.Spanned
            val spans = styled.getSpans(0, styled.length, android.text.style.LineHeightSpan::class.java)
            assertEquals(1, spans.size)
            assertEquals(0, styled.getSpanStart(spans.single()))
            assertEquals(styled.length, styled.getSpanEnd(spans.single()))
        }
    }

    @Test fun compactTileSkipsDisabledPeerUntilTheSameRadioIsEnabled() {
        val current = NativeItem("tile.buffer.ONE_SHOT", "One-shot", kind = "choice", checked = true)
        val peer = NativeItem("tile.buffer.LOOPING", "Looping", kind = "choice", enabled = false)
        fun inlineItems(second: NativeItem) = listOf(current, second,
            NativeItem("tile.capacity.status", "Loading", kind = "text"),
            NativeItem("tile.save", "Save", enabled = false), NativeItem("tile.cancel", "Cancel"))
        val actions = mutableListOf<String>()
        var originalTouchMode: Boolean? = null
        try {
            withWindow(inlineItems(peer), 150, height = 480, fontScale = 1.8f,
                onAction = { actions.add(it) }) { host, window ->
                val capsule = requireNotNull(host.findViewWithTag<FrameLayout>("tile.buffer.capsule"))
                val one = host.label(current.label) as CheckedTextView
                val loop = host.label(peer.label) as CheckedTextView
                assertSame(capsule, one.parent)
                assertSame(capsule, loop.parent)
                assertEquals(2, capsule.childCount)
                assertEquals(1, requireNotNull(capsule.createAccessibilityNodeInfo().collectionInfo).columnCount)
                assertTrue(one.isShown && loop.isShown && host.hasWindowFocus())
                originalTouchMode = host.isInTouchMode
                assertTrue(one.requestFocusFromTouch())
                fun key(target: View, code: Int, consumed: Boolean) {
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                        val event = android.view.KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0)
                        assertEquals("code=$code action=$action", consumed, target.dispatchKeyEvent(event))
                    }
                }
                val right = android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                val down = android.view.KeyEvent.KEYCODE_DPAD_DOWN
                key(host, right, true) // horizontal wrap among eligible options: only the current one
                assertSame(one, host.findFocus())
                // Observe the capsule's own unhandled vertical edge before a ScrollView can take it.
                key(capsule, down, false)
                assertFalse(loop.isEnabled)
                assertFalse(loop.requestFocus())
                assertFalse(loop.performClick())
                assertFalse(loop.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                assertSame(one, host.findFocus())
                assertTrue(one.isChecked && !loop.isChecked && actions.isEmpty())

                window.present("settings", NativePage("", inlineItems(peer.copy(enabled = true))))
                assertSame(capsule, host.findViewWithTag<FrameLayout>("tile.buffer.capsule"))
                assertSame(one, host.label(current.label))
                assertSame(loop, host.label(peer.label))
                assertTrue(loop.isEnabled)
                key(host, right, true)
                assertSame(loop, host.findFocus())
                key(host, android.view.KeyEvent.KEYCODE_DPAD_UP, true)
                assertSame(one, host.findFocus())
                key(host, down, true)
                assertSame(loop, host.findFocus())
                assertTrue(one.isChecked && !loop.isChecked && actions.isEmpty())
                assertTrue(loop.performClick())
                assertEquals(listOf(peer.id), actions)
            }
        } finally {
            originalTouchMode?.let { InstrumentationRegistry.getInstrumentation().setInTouchMode(it) }
        }
    }

    @Test fun loadingStatusReleasesItsLiveRegionBeforeTheReadyActionReplacesIt() {
        val strings = InstrumentationRegistry.getInstrumentation().targetContext
        val heading = NativeItem("tiles.title", strings.getString(R.string.tiles_ui_title), kind = "heading")
        val pending = strings.getString(R.string.tiles_ui_loading)
        val create = strings.getString(R.string.tiles_ui_create)
        withWindow(listOf(heading, NativeItem("tile.loading", pending, kind = "text")), 320, height = 260) { host, renderer ->
            val status = host.label(pending)
            assertTrue(status.isAttachedToWindow)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, status.accessibilityLiveRegion)
            var regionAtDetach = -1
            val observe = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { regionAtDetach = v.accessibilityLiveRegion }
            }
            status.addOnAttachStateChangeListener(observe)
            try {
                renderer.present("settings", NativePage("", listOf(heading, NativeItem("tile.create", create, kind = "button"))))
                assertFalse(status.isAttachedToWindow)
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, regionAtDetach)
                val ready = host.label(create)
                assertTrue(ready is android.widget.Button && ready.isAttachedToWindow && ready.isEnabled)
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, ready.accessibilityLiveRegion)
            } finally {
                status.removeOnAttachStateChangeListener(observe)
            }
        }
    }

    @Test fun tileNotesAndRetryStayOnTheMainPlaneAndFollowOnlyPresentGroup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val title = context.getString(R.string.tiles_ui_title)
        val apply = context.getString(R.string.tiles_ui_apply_first)
        val retry = context.getString(R.string.tiles_ui_retry)
        val create = context.getString(R.string.tiles_ui_create)
        for (hasGroup in listOf(true, false)) {
            // Loaded definitions + observation failure vs definitions unavailable + load failure.
            // Publish these snapshots directly; no tile service, disk request or retry runs.
            val failure = if (hasGroup) "Offline" else "Could not read the saved quick tile definitions. Please try again."
            val items = buildList {
                add(NativeItem("tiles.title", title, kind = "heading"))
                if (hasGroup) {
                    add(NativeItem("tile.create", create, enabled = false))
                    add(NativeItem("tile.apply", apply, kind = "text"))
                }
                add(NativeItem("tile.failure", failure, kind = "text"))
                add(NativeItem("tile.retry", retry, enabled = hasGroup))
            }
            val events = mutableListOf<String>()
            withWindow(items, if (hasGroup) 360 else 158, rtl = !hasGroup, height = 640,
                fontScale = if (hasGroup) 1f else 1.5f, onAction = { events.add(it) }) { host, _ ->
                val heading = host.label(title)
                val failed = host.label(failure)
                val button = host.label(retry) as android.widget.Button
                val shells = descendants(host).filterIsInstance<app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection>()
                    .filter { it.isShown }.toList()
                assertEquals(if (hasGroup) 1 else 0, shells.size)
                val gutter = host.dp(16)
                val gap = host.dp(8)
                val max = host.width - 2 * gutter
                fun checkStart(view: View) {
                    assertSame(heading.parent, view.parent)
                    val box = host.bounds(view)
                    assertEquals(gutter, if (hasGroup) box.left else host.width - box.right)
                }
                val dark = host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                fun checkNote(view: TextView) {
                    checkStart(view)
                    val ref = TextView(view.context).apply {
                        text = view.text.toString()
                        layoutDirection = host.layoutDirection
                        breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                        reverbTypography.bindRole(this,
                            app.smallthingz.nativecomponents.reverb.TextViewTypography.BODY_SMALL)
                        measure(View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    }
                    assertEquals(ref.measuredWidth, view.width)
                    assertEquals(ref.measuredHeight, view.height)
                    assertEquals(ref.textSize, view.textSize, 0f)
                    assertEquals(ref.layout.lineCount, view.layout.lineCount)
                    assertEquals(400, view.typeface.weight)
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, view.accessibilityLiveRegion)
                    assertFalse(view.isClickable)
                    assertEquals(org.smallthingz.ui.NativeSurfaceMaterial.color(view.context, dark,
                        org.smallthingz.ui.NativeSurfaceMaterial.MUTED_INK), view.currentTextColor)
                }
                if (hasGroup) {
                    val shell = shells.single()
                    assertTrue(descendants(shell).any { it is TextView && it.text.toString() == create })
                    val hint = host.label(apply)
                    checkNote(hint)
                    assertEquals(host.bounds(shell).bottom + gap, host.bounds(hint).top)
                    assertEquals(host.bounds(hint).bottom + gap, host.bounds(failed).top)
                    assertTrue(failed.width in 1 until max)
                } else {
                    assertEquals(host.bounds(heading).bottom + 2 * gap, host.bounds(failed).top)
                    assertTrue(failed.layout.lineCount > 1)
                }
                checkNote(failed)
                checkStart(button)
                assertEquals(host.bounds(failed).bottom + gap, host.bounds(button).top)
                assertTrue(button.compoundDrawablesRelative.all { it == null })
                // Isolate wrapper geometry from font shaping with a separate unpadded paragraph.
                val paragraph = TextView(button.context).apply {
                    text = retry
                    layoutDirection = host.layoutDirection
                    breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                    hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                    // Existing supplier wire token 11: centered, untrimmed Material action label.
                    reverbTypography.bindRole(this, 11)
                    measure(View.MeasureSpec.makeMeasureSpec((max - 2 * host.dp(12)).coerceAtLeast(0),
                        View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                }
                val visualH = maxOf(host.dp(40), paragraph.measuredHeight + 2 * host.dp(8))
                val outerH = maxOf(host.dp(48), visualH)
                val outerW = minOf(max, maxOf(host.dp(58), paragraph.measuredWidth + 2 * host.dp(12)))
                assertEquals(outerW, button.width)
                assertEquals(outerH, button.height)
                assertEquals(((outerW - paragraph.measuredWidth) * .5f).roundToInt(), button.compoundPaddingLeft)
                val expectedY = ((outerH - visualH) * .5f).roundToInt() +
                    ((visualH - paragraph.measuredHeight) * .5f).roundToInt()
                assertEquals(expectedY, button.baseline - button.layout.getLineBaseline(0))
                assertEquals(hasGroup, button.isEnabled)
                assertTrue(events.isEmpty())
                if (hasGroup) {
                    assertTrue(button.performClick())
                    assertEquals(listOf("tile.retry"), events)
                } else {
                    button.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null)
                    assertTrue(events.isEmpty())
                }
            }
        }
    }
}
