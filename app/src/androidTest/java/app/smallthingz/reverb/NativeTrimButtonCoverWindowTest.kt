package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow

import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeTrimButtonCoverWindowTest {
    @Test fun aboutRevokesHeldTrimKeyAndCoveredClicksUntilLibraryReturns() {
        val cancelId = "row.7.cancel"
        val saveId = "row.7.save"
        val controls = listOf(
            NativeItem("row.name", "Recording", kind = "heading"),
            NativeItem("row.trim-heading", "Trim", kind = "heading"),
            NativeItem("row.4.range", "Range", kind = "library-range"),
            NativeItem(cancelId, "Cancel", kind = "library-trim-button"),
            NativeItem(saveId, "Save", kind = "library-trim-button"),
        )
        val catalog = NativeLibraryWindow(1, listOf(NativeLibrarySlot("row.open", "library-recording")),
            0, 1, controls.associate { it.id to 0 }, { _, _, _ -> })
        val page = NativePage("Library", controls, libraryWindow = catalog)
        val calls = mutableListOf<String>()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var root: FrameLayout
            lateinit var window: NativeReverbWindow
            scenario.onActivity { activity ->
                root = FrameLayout(activity)
                activity.setContentView(root)
                window = NativeReverbWindow(activity, root, NativeBlobBinding(activity)) { id, _ -> calls.add(id) }
                window.setStarted(true)
                window.present("library", page)
            }
            try {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val save = requireNotNull(root.findViewWithTag<Button>(saveId))
                    val cancel = requireNotNull(root.findViewWithTag<Button>(cancelId))
                    val now = SystemClock.uptimeMillis()
                    val held = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)
                    assertTrue(save.dispatchKeyEvent(held))
                    window.present("about", NativePage("About", emptyList()))
                    for (button in listOf(cancel, save)) {
                        assertTrue(button.isAttachedToWindow)
                        assertFalse(button.performClick())
                        assertFalse(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    }
                    window.present("library", page)
                    assertSame(save, root.findViewWithTag<Button>(saveId))
                    assertSame(cancel, root.findViewWithTag<Button>(cancelId))
                    save.dispatchKeyEvent(KeyEvent.changeAction(held, KeyEvent.ACTION_UP))
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    assertTrue(calls.isEmpty())
                    val save = requireNotNull(root.findViewWithTag<Button>(saveId))
                    val cancel = requireNotNull(root.findViewWithTag<Button>(cancelId))
                    assertTrue(save.performClick())
                    assertTrue(cancel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(listOf(saveId, cancelId), calls)
                }
            } finally { scenario.onActivity { window.close() } }
        }
    }
}
