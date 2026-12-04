package app.smallthingz.reverb.nativeui

import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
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
    private var width = 360

    private fun layout() {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, 1400)
    }

    private fun render() {
        frame()
        layout()
        window.present("library", library.page())
        layout()
        // Consume the viewport's size/direction pass on this paused frame clock.
        ReflectionHelpers.callInstanceMethod<Unit>(window, "render",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
        layout()
    }

    private fun startRenderer() {
        // The shared fixture shadows the range raster loader. Mount the real host JNI
        // renderer and let it reparent the waveform into the actual Library window.
        System.loadLibrary("reverb_ui")
        window.setStarted(true)
        render()
    }

    private fun enterTrim() {
        action("trim")
        InlineRecordingPreviewShadow.preparations.last().ready(2000)
        render()
    }

    private fun button(id: String): Button =
        requireNotNull(root.findViewWithTag<Button>(actionId(id))) { "No mounted $id button" }

    private fun bounds(view: View): Rect = Rect(0, 0, view.width, view.height).also {
        root.offsetDescendantRectToMyCoords(view, it)
    }

    @Test fun appearanceSuppliesExpandedPlayerWaveformAndHeadingGeometry() {
        val range = open(a)
        startRenderer()
        enterTrim()
        val alternate = NativeLibraryTrimAppearance(21f, 96f, 6f, 22f, 10f)
        for (appearance in listOf(NativeLibraryTrimAppearance(), alternate)) {
            window.trimAppearance = appearance
            render()
            val outer = bounds(requireNotNull(root.findViewWithTag<View>(actionId("name"))))
            val wave = bounds(range.view)
            val inset = if (appearance === alternate) 21 else 14
            assertEquals(inset, wave.left - outer.left)
            assertEquals(inset, outer.right - wave.right)
            assertEquals(inset, range.view.trimCardInsetPx)
            assertEquals(if (appearance === alternate) 96 else 128, wave.height())
            val following = library.page().items.mapNotNull { root.findViewWithTag<View>(it.id) }
                .map(::bounds).filter { it.top >= wave.bottom }.minOf { it.top }
            assertEquals(if (appearance === alternate) 6 else 2, following - wave.bottom)
            val heading = requireNotNull(root.findViewWithTag<TextView>(actionId("trim-heading")))
            assertEquals(activity.getString(R.string.trim_recording), heading.text.toString())
            val glyph = requireNotNull(heading.compoundDrawablesRelative.first())
            assertEquals(if (appearance === alternate) 22 else 17, glyph.bounds.width())
            assertEquals(if (appearance === alternate) 10 else 7, heading.compoundDrawablePadding)
        }
        assertTrue(button("cancel").performClick())
        render()
        assertNull(range.view.trimCardInsetPx)
    }

    @Suppress("DEPRECATION")
    @Test fun narrowLargeTextKeepsBothActionsReadableAndMirrorsTheirPlacement() {
        val resources = activity.resources
        val original = Configuration(resources.configuration)
        try {
            resources.updateConfiguration(Configuration(original).apply { fontScale = 2f }, resources.displayMetrics)
            assertEquals(2f, resources.configuration.fontScale, 0f)
            width = 200
            open(a)
            startRenderer()
            enterTrim()
            fun place(direction: Int): List<Rect> {
                root.layoutDirection = direction
                render()
                return listOf(button("cancel"), button("save")).map { view ->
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
        open(a)
        expectStart(a)
        startRenderer()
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
        assertTrue(save.requestFocus())
        val held = down(save)
        repeat(20) {
            publish(retained(a, it))
            render()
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
        val current = detail ?: open(replacement)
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
        val end = requireNotNull(root.findViewWithTag<EditText>(actionId("end")))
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
}
