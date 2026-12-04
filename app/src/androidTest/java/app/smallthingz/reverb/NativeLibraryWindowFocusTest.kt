package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryWindowFocusTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    @Test fun scrollingAwayAndBackRetainsFocusedEditorAndBoundsMountCount() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val slots = List(10_000) { NativeLibrarySlot("recording.$it", "library-recording") }
        lateinit var renderer: NativeReverbWindow
        lateinit var editor: EditText
        val clicks = mutableListOf<String>()
        var enabled = true
        var mounted = 0 until 32
        fun present(first: Int, end: Int) {
            mounted = first until end
            val items = mounted.filter { it != 1 }.map { NativeItem(slots[it].id, "Recording $it", kind = "library-recording",
                enabled = it != 12 || enabled) } +
                NativeItem("focused-editor", "Name", "draft value", "edit")
            val itemRows = mounted.associateBy { slots[it].id } + ("focused-editor" to 1)
            renderer.present("library", NativePage("Library", items, libraryWindow =
                NativeLibraryWindow(1, slots, first, end, itemRows) { _, a, b -> present(a, b) }))
        }
        fun awaitInterval(index: Int) {
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var visible = false
                runOnDeviceMain { visible = index in mounted }
                if (visible) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("Viewport did not hydrate recording $index")
        }
        var opened: NativeReverbWindow? = null
        try {
            runOnDeviceMain {
                val frame = FrameLayout(activity)
                activity.setContentView(frame)
                renderer = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, _ -> clicks.add(id) }
                opened = renderer
                renderer.setStarted(true)
                present(0, 32)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                editor = descendants(checkNotNull(renderer.libraryViewport)).filterIsInstance<EditText>().single()
                editor.isFocusableInTouchMode = true
                assertTrue(editor.requestFocus())
                editor.setSelection(2, 6)
                val viewport = checkNotNull(renderer.libraryViewport)
                fun row() = descendants(viewport).filterIsInstance<Button>().single { it.text.toString() == "Recording 12" }
                val overlapping = row()
                val ripple = overlapping.background
                assertTrue(ripple is android.graphics.drawable.RippleDrawable)
                overlapping.isPressed = true
                present(8, 40)
                assertSame(overlapping, row())
                assertSame(ripple, row().background)
                assertTrue(row().isPressed)
                overlapping.isPressed = false
                enabled = false
                present(8, 40)
                assertFalse(row().isEnabled)
                assertSame(ripple, row().background)
                row().performClick()
                assertTrue(clicks.isEmpty())
                enabled = true
                present(8, 40)
                assertTrue(row().isEnabled)
                assertSame(ripple, row().background)
                row().performClick()
                assertEquals(listOf("recording.12"), clicks)
                present(40, 72)
                overlapping.performClick()
                assertEquals(listOf("recording.12"), clicks)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain { checkNotNull(renderer.libraryViewport).scrollTo(0, Int.MAX_VALUE / 2) }
            awaitInterval(9_999)
            runOnDeviceMain {
                val viewport = checkNotNull(renderer.libraryViewport)
                assertTrue(descendants(viewport).filterIsInstance<Button>().count() < 150)
                assertSame(editor, descendants(viewport).filterIsInstance<EditText>().single())
                viewport.scrollTo(0, 0)
            }
            awaitInterval(0)
            runOnDeviceMain {
                assertSame(editor, checkNotNull(renderer.libraryViewport).findFocus())
                assertEquals("draft value", editor.text.toString())
                assertEquals(2, editor.selectionStart)
                assertEquals(6, editor.selectionEnd)
                assertTrue(checkNotNull(renderer.libraryViewport)
                    .performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            }
        } finally {
            runOnDeviceMain { opened?.close(); activity.finish() }
        }
    }
}
