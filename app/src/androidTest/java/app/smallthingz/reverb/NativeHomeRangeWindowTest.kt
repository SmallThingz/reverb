package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationWheel
import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeHomeRangeWindowTest {
    private fun page(content: NativeHomeRangeContent, toggle: () -> Unit = {}) = NativePage("Range Export", listOf(
        NativeItem("range.heading", "Range Export", kind = "heading"),
        NativeItem("range.duration", "Duration", kind = "home-duration",
            durationWheel = NativeHomeDurationModel(7.0, 12.0) { null }),
        NativeItem(content.id, "Waveform", kind = "library-range"),
        NativeItem("range.start", "Start", "2", "edit", editorRestoreKey = content.id + ".start"),
        NativeItem("range.end", "End", "9", "edit", editorRestoreKey = content.id + ".end"),
        NativeItem(content.id + ".fine-seek", "Play", kind = "fine-seek",
            fineSeek = NativeFineSeekModel(content.id, 12f, false, true, false, { null }, toggle)),
        NativeItem("range.preview", "Play"), NativeItem("range.buffer", "One-shot", kind = "text"),
        NativeItem("draft.cancel", "Cancel"), NativeItem("range.submit", "Export")))

    @Test fun opaqueDraftRangeRetainsItsLiveViewAcrossRelayoutAndMotionPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        fun px(dp: Int) = (dp * activity.resources.displayMetrics.density).roundToInt()
        val reads = CopyOnWriteArrayList<RangeWaveformPass>()
        val samples = CountDownLatch(2)
        val changes = mutableListOf<Pair<Double, Double>>()
        val owners = mutableListOf<NativeHomeRangeContent>()
        lateinit var frame: FrameLayout
        lateinit var window: NativeReverbWindow
        var opened: NativeReverbWindow? = null
        lateinit var view: NativeLibraryRangeView
        lateinit var puck: NativeFineSeekPuck
        lateinit var start: EditText
        var toggles = 0
        var detaches = 0

        fun owner() = NativeHomeRangeContent(activity, 12.0, { pass, onBucket ->
            reads.add(pass)
            FloatArray(pass.bucketCount) { bucket ->
                val amplitude = if (bucket % 5 == 0) 0.85f else 0.25f
                onBucket(bucket, amplitude)
                amplitude
            }.also { samples.countDown() }
        }, { start, end -> changes.add(start to end) }).also { it.bind(2.0, 9.0); owners.add(it) }
        try {
            runOnDeviceMain {
                val root = FrameLayout(activity)
                frame = FrameLayout(activity)
                root.addView(frame, FrameLayout.LayoutParams(px(300), px(620)))
                activity.setContentView(root)
                window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { _, _ -> true }
                opened = window
                window.setStarted(true)
                window.present("home", page(owner()) { toggles++ })
            }
            assertTrue("Both waveform passes must run on a mounted, measured view", samples.await(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val draft = owners.single()
                view = requireNotNull(frame.findViewWithTag<NativeLibraryRangeView>(draft.id))
                assertTrue(view.isAttachedToWindow && view.width > 0 && view.height > px(96))
                assertEquals(draft.id to view, window.mountedHomeRange())
                puck = requireNotNull(frame.findViewWithTag<NativeFineSeekPuck>(draft.id + ".fine-seek"))
                start = requireNotNull(frame.findViewWithTag<EditText>("range.start"))
                val viewport = frame.getChildAt(0) as ScrollView
                viewport.scrollTo(0, 0)
                val listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) { detaches++ }
                }
                for (leaf in listOf(view, puck, start)) leaf.addOnAttachStateChangeListener(listener)
                val parent = view.parent
                val picture = requireNotNull(window.motionPreview("home", page(draft) { error("Preview owns no input") }))
                assertSame(parent, view.parent)
                assertSame(parent, puck.parent)
                assertEquals(0, detaches)
                assertTrue(puck.performClick())
                assertEquals(1, toggles)

                val live = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                val composed = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
                val preview = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(live))
                    frame.draw(Canvas(composed))
                    picture.draw(Canvas(preview))
                    fun hostBounds(child: View) = Rect(0, 0, child.width, child.height).also {
                        frame.offsetDescendantRectToMyCoords(child, it)
                    }
                    fun scanline(bitmap: Bitmap, rect: Rect) = IntArray(rect.width()).also {
                        bitmap.getPixels(it, 0, it.size, rect.left, rect.centerY(), it.size, 1)
                    }
                    val wave = hostBounds(view)
                    val middle = view.height / 2
                    val hostRow = scanline(composed, wave)
                    assertArrayEquals("Composed waveform and endpoints", hostRow, scanline(preview, wave))

                    // The selected material is fully opaque near the gradient midpoint.
                    // Check it against the bare waveform outside all four sibling bounds.
                    val center = view.width / 2
                    val x = requireNotNull((center - px(2)..center + px(2)).firstOrNull {
                        android.graphics.Color.alpha(live.getPixel(it, middle)) == 255
                    }) { "Expected opaque selected waveform material between the endpoint targets" }
                    val controls = requireNotNull(nativeHomeTimelineControls(view))
                    for (end in listOf(false, true)) {
                        val target = hostBounds(controls.endpoint(end))
                        val bubble = hostBounds(controls.bubble(end))
                        val markerX = wave.left + (wave.width() * (if (end) 9 else 2) / 12)
                        assertTrue(target.contains(markerX, wave.centerY()))
                        assertFalse(target.contains(wave.left + x, wave.centerY()))
                        assertFalse(bubble.contains(wave.left + x, wave.centerY()))
                        assertTrue(bubble.width() > 0 && bubble.height() > 0)
                        assertArrayEquals("Timestamp bubble", scanline(composed, bubble), scanline(preview, bubble))
                    }
                    assertEquals(live.getPixel(x, middle), hostRow[x])
                    val puckImage = Bitmap.createBitmap(puck.width, puck.height, Bitmap.Config.ARGB_8888)
                    try {
                        puck.draw(Canvas(puckImage))
                        val cx = puck.width / 2
                        val cy = puck.height / 2
                        val glyph = puckImage.getPixel(cx, cy)
                        val disc = puckImage.getPixel(cx - px(10), cy)
                        assertEquals(255, android.graphics.Color.alpha(glyph))
                        assertNotEquals(glyph, disc)
                        assertEquals(glyph, preview.getPixel(puck.left + cx, puck.top + cy))
                        assertEquals(disc, preview.getPixel(puck.left + cx - px(10), puck.top + cy))
                    } finally { puckImage.recycle() }
                } finally { live.recycle(); composed.recycle(); preview.recycle() }

                frame.layoutDirection = View.LAYOUT_DIRECTION_RTL
                frame.layoutParams = FrameLayout.LayoutParams(px(230), px(190))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val draft = owners.single()
                assertSame(view, frame.findViewWithTag<NativeLibraryRangeView>(draft.id))
                assertEquals(0, detaches)
                assertTrue(view.width < px(230) && view.height >= px(96))
                val viewport = frame.getChildAt(0) as ScrollView
                viewport.scrollTo(0, 0)
                assertEquals(px(42), view.top)
                assertEquals(viewport.height, view.height)
                assertTrue("Controls must remain reachable in a short viewport", viewport.canScrollVertically(1))
                val export = requireNotNull(frame.findViewWithTag<Button>("range.submit"))
                assertNull(viewport.findViewWithTag<View>("range.submit"))
                val fixed = Rect()
                assertTrue(export.getGlobalVisibleRect(fixed))
                viewport.scrollTo(0, viewport.getChildAt(0).height)
                assertTrue(viewport.scrollY > 0)
                val afterScroll = Rect()
                assertTrue(export.getGlobalVisibleRect(afterScroll))
                assertEquals(fixed, afterScroll)
                assertSame(puck, frame.findViewWithTag<NativeFineSeekPuck>(draft.id + ".fine-seek"))
                assertSame(start, frame.findViewWithTag<EditText>("range.start"))
                assertNull(frame.findViewWithTag<View>("range.duration"))
                for (id in listOf("range.start", "range.end")) {
                    val edit = requireNotNull(frame.findViewWithTag<EditText>(id))
                    assertTrue(edit.isFocusable && edit.createAccessibilityNodeInfo().isEditable)
                }
                assertTrue(view.requestFocusFromTouch())
                assertTrue(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                assertEquals(3.0 to 9.0, changes.single())
                val node = view.createAccessibilityNodeInfo()
                assertEquals("android.widget.SeekBar", node.className.toString())
                assertEquals(3f, requireNotNull(node.rangeInfo).current, 0f)
                val value = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 4f) }
                assertTrue(view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, value))
                assertEquals(4.0 to 9.0, changes.last())
                assertEquals(listOf(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL), reads.toList())

                window.present("home", NativePage("Home", emptyList()))
                assertNull(view.parent)
                assertNull(puck.parent)
                assertFalse(puck.performClick())
                assertNull(frame.findViewWithTag<View>("range.submit"))
                assertFalse(export.isEnabled)
                assertNull(window.mountedHomeRange())
                assertFalse(view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, value))
                window.present("home", page(draft))
                assertSame(view, frame.findViewWithTag<NativeLibraryRangeView>(draft.id))
                val next = owner()
                window.present("home", page(next))
                val replacement = requireNotNull(frame.findViewWithTag<NativeLibraryRangeView>(next.id))
                assertNotSame(view, replacement)
                assertNull(view.parent)
                draft.close()
                assertTrue(replacement.isAttachedToWindow)

                // A framework click listener may synchronously replace the editor session
                // before performClick returns to the physical puck's captured toggle.
                val calls = mutableListOf<String>()
                val before = page(next) { calls += "old toggle" }
                window.present("home", before)
                val tag = next.id + ".fine-seek"
                val oldPuck = requireNotNull(frame.findViewWithTag<NativeFineSeekPuck>(tag))
                assertTrue(oldPuck.hasWindowFocus())
                val after = before.copy(items = before.items.map { item ->
                    val model = item.fineSeek
                    if (model == null) item else item.copy(fineSeek = model.copy(
                        interactionKey = Any(), toggle = { calls += "new toggle" }))
                })
                oldPuck.setOnClickListener {
                    calls += "framework click"
                    window.present("home", after)
                }
                assertTrue(oldPuck.performClick())
                assertEquals(listOf("framework click"), calls)
                val livePuck = requireNotNull(frame.findViewWithTag<NativeFineSeekPuck>(tag))
                assertNotSame(oldPuck, livePuck)
                assertNull(oldPuck.parent)
                assertTrue(livePuck.isAttachedToWindow)
                assertFalse(oldPuck.performClick())
                assertTrue(livePuck.performClick())
                assertEquals(listOf("framework click", "new toggle"), calls)
                window.setStarted(false)
                assertNull(replacement.parent)
                assertNull(window.mountedHomeRange())
            }
        } finally {
            runOnDeviceMain {
                try { opened?.close() } finally {
                    owners.forEach { it.close() }
                    activity.finish()
                }
            }
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 30)
    fun measuredBodyAndFixedFooterFollowImeInsetsAcrossWheelThreshold() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val density = activity.resources.displayMetrics.density
        fun dp(n: Int) = (n * density).roundToInt()
        val threshold = kotlin.math.ceil(390.0 * density).toInt()
        lateinit var host: NativeWindowInsetsFrame
        lateinit var window: NativeReverbWindow
        lateinit var draft: NativeHomeRangeContent
        lateinit var start: EditText
        lateinit var wave: NativeLibraryRangeView
        lateinit var puck: NativeFineSeekPuck
        lateinit var fixed: Button
        var opened: NativeReverbWindow? = null
        var owner: NativeHomeRangeContent? = null
        val actions = mutableListOf<String>()

        fun resize(body: Int) {
            runOnDeviceMain {
                val ime = host.height - body - dp(70) - dp(18)
                val type = WindowInsetsCompat.Type.ime()
                ViewCompat.dispatchApplyWindowInsets(host, WindowInsetsCompat.Builder()
                    .setInsets(type, Insets.of(0, 0, 0, ime)).setVisible(type, ime > 0).build())
                assertEquals(ime, host.paddingBottom)
            }
            instrumentation.waitForIdleSync()
        }
        fun assertFooter(body: Int) {
            val viewport = host.getChildAt(0) as ScrollView
            val footer = requireNotNull(host.findViewWithTag<View>("range.footer"))
            assertEquals(body, viewport.height)
            assertEquals(viewport.bottom, footer.top)
            assertEquals(host.height - host.paddingBottom, footer.bottom)
            assertEquals(dp(70) + dp(18), footer.height)
            assertNull(viewport.findViewWithTag<View>("draft.cancel"))
            assertNull(viewport.findViewWithTag<View>("range.submit"))
            val close = requireNotNull(host.findViewWithTag<Button>("draft.cancel"))
            val export = requireNotNull(host.findViewWithTag<Button>("range.submit"))
            assertEquals(dp(50), close.height)
            assertEquals(close.top, export.top)
            assertTrue(kotlin.math.abs(dp(70) - close.height - close.top * 2) <= 1)
            assertEquals("One-shot", host.findViewWithTag<android.widget.TextView>("range.buffer").text.toString())
        }

        try {
            runOnDeviceMain {
                val root = FrameLayout(activity)
                host = NativeWindowInsetsFrame(activity)
                root.addView(host, FrameLayout.LayoutParams(dp(320), dp(720)))
                activity.setContentView(root)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, _ -> actions.add(id) }
                opened = window
                window.setStarted(true)
                window.present("home", NativePage("Range Export", listOf(
                    NativeItem("range.preparing", "Preparing", kind = "text"),
                    NativeItem("range.buffer", "One-shot", kind = "text"), NativeItem("draft.cancel", "Cancel"),
                    NativeItem("range.submit", "Export", enabled = false))))
            }
            instrumentation.waitForIdleSync()
            resize(dp(594))
            runOnDeviceMain {
                assertFooter(dp(594))
                assertTrue(host.findViewWithTag<Button>("draft.cancel").isEnabled)
                assertFalse(host.findViewWithTag<Button>("range.submit").isEnabled)
                assertNull(host.findViewWithTag<View>("range.duration"))
                draft = NativeHomeRangeContent(activity, 12.0, { pass, _ -> FloatArray(pass.bucketCount) }, { _, _ -> })
                owner = draft
                window.present("home", page(draft))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertFooter(dp(594))
                wave = requireNotNull(host.findViewWithTag<NativeLibraryRangeView>(draft.id))
                puck = requireNotNull(host.findViewWithTag<NativeFineSeekPuck>(draft.id + ".fine-seek"))
                start = requireNotNull(host.findViewWithTag<EditText>("range.start"))
                fixed = requireNotNull(host.findViewWithTag<Button>("range.submit"))
                val wheel = requireNotNull(host.findViewWithTag<NativeHomeDurationWheel>("range.duration"))
                assertEquals(dp(160), wheel.height)
                assertEquals(dp(24), wheel.left)
                assertEquals(host.width - dp(24), wheel.right)
                assertEquals(dp(146), wave.height)
                assertEquals(dp(12), wave.left)
                assertEquals(wheel.bottom + dp(4) + dp(42), wave.top)
                assertEquals(dp(132), puck.height)
                assertEquals(0, puck.left)
                assertEquals(host.width, puck.right)
                assertEquals(wheel.bottom + dp(4) + dp(250) + dp(8), puck.top)
                assertNull(host.findViewWithTag<View>("range.preview"))
                assertTrue(start.requestFocusFromTouch())
                start.setSelection(0, 1)
            }

            resize(threshold - 1)
            runOnDeviceMain {
                assertFooter(threshold - 1)
                assertSame(start, host.findViewWithTag<EditText>("range.start"))
                assertTrue(start.isFocused)
                assertEquals(0, start.selectionStart)
                assertEquals(1, start.selectionEnd)
                assertNull(host.findViewWithTag<View>("range.duration"))
                assertSame(puck, host.findViewWithTag<NativeFineSeekPuck>(draft.id + ".fine-seek"))
                assertEquals(dp(120), puck.height)
                assertEquals(wave.top - dp(42) + dp(232) + dp(2), puck.top)
                assertSame(wave, window.mountedHomeRange()?.second)
                assertSame(fixed, host.findViewWithTag<Button>("range.submit"))
            }

            resize(threshold)
            runOnDeviceMain {
                assertFooter(threshold)
                assertEquals(dp(160), host.findViewWithTag<NativeHomeDurationWheel>("range.duration").height)
                assertSame(puck, host.findViewWithTag<NativeFineSeekPuck>(draft.id + ".fine-seek"))
                assertEquals(0, puck.height)
                assertFalse(puck.isShown)
                assertTrue(host.findViewWithTag<Button>("range.preview").isShown)
                assertTrue(start.isFocused)
                assertEquals(1, start.selectionEnd)
                host.layoutDirection = View.LAYOUT_DIRECTION_RTL
            }

            resize(dp(300))
            runOnDeviceMain {
                assertFooter(dp(300))
                assertSame(puck, host.findViewWithTag<NativeFineSeekPuck>(draft.id + ".fine-seek"))
                assertTrue(puck.isShown)
                assertEquals(dp(300) - dp(232) - dp(2), puck.height)
                assertNull(host.findViewWithTag<View>("range.preview"))
                assertTrue(host.findViewWithTag<Button>("draft.cancel").left > fixed.left)
                assertTrue(fixed.performClick())
                assertEquals(listOf("range.submit"), actions)
            }
            resize(dp(594))
            runOnDeviceMain {
                assertEquals(dp(132), puck.height)
                assertSame(start, host.findViewWithTag<EditText>("range.start"))
                assertTrue(start.isFocused)
                assertEquals(0, start.selectionStart)
                assertEquals(1, start.selectionEnd)
            }
        } finally {
            runOnDeviceMain {
                try { opened?.close() } finally { owner?.close(); activity.finish() }
            }
        }
    }

    @Test fun retainedFooterPaintsDistinctBufferGlyphsAtLogicalStartAndExposesCurrentLabel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var host: FrameLayout
        lateinit var window: NativeReverbWindow
        var opened: NativeReverbWindow? = null
        var retained: View? = null
        fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()
        try {
            runOnDeviceMain {
                host = FrameLayout(activity)
                val root = FrameLayout(activity)
                root.addView(host, FrameLayout.LayoutParams(dp(280), dp(420)))
                activity.setContentView(root)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { _, _ -> true }
                opened = window
                window.setStarted(true)
            }
            val ltr = mutableListOf<IntArray>()
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                for ((index, resource) in listOf(R.string.buffer_one_shot, R.string.buffer_loop).withIndex()) {
                    val label = activity.getString(resource)
                    runOnDeviceMain {
                        host.layoutDirection = direction
                        window.present("home", NativePage("Range Export", listOf(
                            NativeItem("range.preparing", "Preparing", kind = "text"),
                            NativeItem("range.buffer", label, kind = "text"),
                            NativeItem("draft.cancel", "Cancel"), NativeItem("range.submit", "Export"))))
                    }
                    instrumentation.waitForIdleSync()
                    runOnDeviceMain {
                        val footer = requireNotNull(host.findViewWithTag<View>("range.footer"))
                        assertSame(host, footer.parent)
                        if (retained == null) retained = footer else assertSame(retained, footer)
                        val buffer = requireNotNull(footer.findViewWithTag<android.widget.TextView>("range.buffer"))
                        assertSame(footer, buffer.parent)
                        assertTrue(buffer.isAttachedToWindow && buffer.isShown)
                        val node = buffer.createAccessibilityNodeInfo()
                        try { assertEquals(label, node.text.toString()) } finally { node.recycle() }

                        // Crop the real footer, not the drawable: a physical-left glyph in RTL
                        // would leave this logical-start patch empty or containing trailing text.
                        val size = dp(16)
                        assertTrue(buffer.width >= buffer.paddingLeft + size + buffer.paddingRight)
                        val x = if (direction == View.LAYOUT_DIRECTION_LTR) buffer.left + buffer.paddingLeft
                            else buffer.right - buffer.paddingRight - size
                        val y = buffer.top + buffer.paddingTop +
                            (buffer.height - buffer.paddingTop - buffer.paddingBottom - size) / 2
                        val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                        val pixels = IntArray(size * size)
                        try {
                            val canvas = Canvas(image)
                            canvas.translate(-x.toFloat(), -y.toFloat())
                            footer.draw(canvas)
                            image.getPixels(pixels, 0, size, 0, 0, size, size)
                        } finally { image.recycle() }
                        // Compare ink, not background colors from the underlying window edge.
                        // Both vectors leave their top-left corner clear. Text colors may
                        // be translucent: compare composited contrast, not raw tint equality.
                        val clear = pixels.first()
                        val ink = pixels.map { color ->
                            val contrast = maxOf(kotlin.math.abs(android.graphics.Color.red(color) - android.graphics.Color.red(clear)),
                                kotlin.math.abs(android.graphics.Color.green(color) - android.graphics.Color.green(clear)),
                                kotlin.math.abs(android.graphics.Color.blue(color) - android.graphics.Color.blue(clear)))
                            if (contrast > 40) 1 else 0
                        }.toIntArray()
                        assertTrue("Expected glyph ink and clear space", ink.any { it == 1 } && ink.any { it == 0 })
                        if (direction == View.LAYOUT_DIRECTION_LTR) ltr.add(ink)
                        else assertArrayEquals(ltr[index], ink)
                    }
                }
            }
            assertFalse("Rebinding the mode must change the painted glyph", ltr[0].contentEquals(ltr[1]))
        } finally {
            runOnDeviceMain { try { opened?.close() } finally { activity.finish() } }
        }
    }
}
