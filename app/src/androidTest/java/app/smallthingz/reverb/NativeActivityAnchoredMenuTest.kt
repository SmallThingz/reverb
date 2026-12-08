package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
import app.smallthingz.nativecomponents.reverb.NativeWindowAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ScrollView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeActivityAnchoredMenuTest {
    @Test fun onlyTheMountedMenuCanDispatchAndReboundOrHeldRowsCanDismiss() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        lateinit var renderer: NativeReverbWindow
        val calls = mutableListOf<String>()
        val option = NativeItem("recording.choose", "Choose", "opaque result")
        var rowId = "first-recording.open"
        var enabled = true
        var model: NativeAnchoredMenuModel<NativeItem>? = null
        val screen = object : NativeScreen<NativePage> {
            override fun page() = NativePage("Library", listOf(
                NativeItem(rowId, "Test recording", kind = "library-recording", enabled = enabled)),
                anchoredMenu = model)
            override fun action(id: String, value: String) {
                if (id == rowId && value == "long-press") {
                    model = NativeAnchoredMenuModel(rowId, listOf(option), "menu.dismiss")
                } else {
                    assertTrue(id == option.id || id == "menu.dismiss")
                    if (id == option.id) assertEquals(option.value, value)
                    calls.add(id)
                    // Re-enter the actual Activity before returning to the popup.
                    assertFalse(activity.dispatchNativeAction(id, value))
                    model = null
                }
            }
        }
        fun publish() {
            val page = screen.page()
            renderer.present("library", page)
            field("presented").set(activity, page)
        }
        fun row(): Button = ArrayList<View>().also {
            activity.window.decorView.findViewsWithText(it, "Test recording", View.FIND_VIEWS_WITH_TEXT)
        }.filterIsInstance<Button>().single()
        fun panel(): ScrollView {
            // Locate the actual popup independently of whether it uses a sibling or a popup window.
            val controller = NativeReverbWindow::class.java.getDeclaredField("anchoredMenu").run {
                isAccessible = true; get(renderer)
            }
            val popup = NativeWindowAnchoredMenu::class.java.getDeclaredField("menu").run {
                isAccessible = true; get(controller) as NativeAnchoredMenu
            }
            return requireNotNull(popup.panel)
        }
        fun openAndAwaitFocus() {
            lateinit var opened: ScrollView
            runOnDeviceMain {
                assertTrue(row().performLongClick())
                assertNotNull(model)
                publish()
                opened = panel()
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var ready = false
                runOnDeviceMain { ready = opened.isAttachedToWindow && opened.hasWindowFocus() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("The mounted menu panel did not attach and acquire window focus")
        }
        try {
            runOnDeviceMain {
                renderer = field("renderer").get(activity) as NativeReverbWindow
                @Suppress("UNCHECKED_CAST")
                val owners = field("owners").get(activity) as MutableMap<String, NativeScreen<NativePage>>
                val previous = field("routes").get(activity) as NativeRouteStack
                owners[previous.current]?.stop()
                owners.put("library", screen)?.close()
                field("routes").set(activity, NativeRouteStack(false, listOf("home", "library")))
                publish()
            }
            instrumentation.waitForIdleSync()
            openAndAwaitFocus()
            runOnDeviceMain {
                assertFalse(activity.dispatchNativeAction(option.id, option.value))
                assertFalse(activity.dispatchNativeAction("menu.dismiss", ""))
                assertFalse(activity.dispatchNativeAction(rowId, ""))
                val originalPanel = panel()
                val originalRow = row()
                val button = requireNotNull(originalPanel.findViewWithTag<View>(option.id))
                renderer.setDark(true)
                renderer.setDark(false)
                assertSame(originalPanel, panel())
                assertSame(originalRow, row())
                assertSame(button, panel().findViewWithTag<View>(option.id))
                assertTrue(button.performClick())
                assertEquals(listOf(option.id), calls)
                button.performClick()
                assertEquals(1, calls.size)
                publish()
            }
            instrumentation.waitForIdleSync()
            openAndAwaitFocus()
            runOnDeviceMain {
                val stale = requireNotNull(panel().findViewWithTag<View>(option.id))
                // Catalog replacement keeps the old menu publication until its dismissal is delivered.
                rowId = "replacement-recording.open"
                publish()
                stale.performClick()
                assertFalse(activity.dispatchNativeAction(option.id, option.value))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertEquals(listOf(option.id, "menu.dismiss"), calls)
                publish()
            }
            openAndAwaitFocus()
            runOnDeviceMain {
                enabled = false
                publish()
                assertFalse(row().isEnabled)
                assertFalse(activity.dispatchNativeAction("menu.dismiss", ""))
                assertTrue(panel().performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
                assertEquals(listOf(option.id, "menu.dismiss", "menu.dismiss"), calls)
            }
        } finally {
            runOnDeviceMain { activity.finish() }
        }
    }
}
