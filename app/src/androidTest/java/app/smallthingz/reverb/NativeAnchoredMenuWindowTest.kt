package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
import android.content.Intent
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeAnchoredMenuWindowTest {
    @Test fun pressedOriginScrollableActionsAndRetiredKeyLifetime() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var root: FrameLayout
        lateinit var anchor: Button
        lateinit var old: Button
        var heldAt = 0L
        val menu = NativeAnchoredMenu(activity)
        val calls = mutableListOf<String>()
        val short = NativeAnchoredMenuModel("row", listOf(NativeItem("edit", "Edit")), "cancel")
        val long = short.copy(actions = List(80) { NativeItem("item-$it", "Item $it", enabled = it != 78) })
        fun open(model: NativeAnchoredMenuModel<NativeItem>, origin: PointF?) =
            assertTrue(menu.show(anchor, origin, model, false, { true }, { calls.add(it) }))
        fun waitForFocus() {
            val until = SystemClock.uptimeMillis() + 5000
            do {
                var ready = false
                runOnDeviceMain { ready = menu.panel?.hasWindowFocus() == true && menu.panel?.isLaidOut == true }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < until)
            fail("The anchored menu did not acquire window focus")
        }
        fun key(view: View, down: Long, action: Int, code: Int) {
            view.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0))
        }
        try {
            runOnDeviceMain {
                root = FrameLayout(activity).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
                anchor = Button(activity).apply { text = "Recording" }
                root.addView(anchor, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
                activity.setContentView(root)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain { open(short, PointF(anchor.width / 4f, anchor.height / 2f)) }
            waitForFocus()
            runOnDeviceMain {
                val panel = requireNotNull(menu.panel)
                val safe = Rect().also(anchor::getWindowVisibleDisplayFrame)
                val anchorXY = IntArray(2).also(anchor::getLocationOnScreen)
                val menuXY = IntArray(2).also(panel::getLocationOnScreen)
                val x = anchorXY[0] + (anchor.width / 4f).roundToInt()
                val y = anchorXY[1] + (anchor.height / 2f).roundToInt()
                if (x + panel.width <= safe.right) assertEquals(x, menuXY[0])
                if (y + panel.height <= safe.bottom - (48 * root.resources.displayMetrics.density).roundToInt())
                    assertEquals(y, menuXY[1])
                old = requireNotNull(panel.findViewWithTag("edit"))
                assertTrue(old.requestFocusFromTouch())
                heldAt = SystemClock.uptimeMillis()
                key(old, heldAt, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
                open(long, null)
            }
            waitForFocus()
            runOnDeviceMain {
                val panel = requireNotNull(menu.panel)
                assertTrue(panel.canScrollVertically(1))
                assertFalse(old.isAttachedToWindow)
                key(old, heldAt, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)
                old.performClick()
                val penultimate = requireNotNull(panel.findViewWithTag<Button>("item-77"))
                assertTrue(penultimate.requestFocusFromTouch())
                key(penultimate, heldAt, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)
                assertTrue(calls.isEmpty())
                val step = SystemClock.uptimeMillis()
                key(panel, step, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                key(panel, step, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("item-79", panel.findFocus().tag)
                val select = SystemClock.uptimeMillis()
                key(panel, select, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE)
                key(panel, select, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertEquals(listOf("item-79"), calls)
                assertNull(menu.panel)
                open(short, null)
            }
            waitForFocus()
            runOnDeviceMain {
                val panel = requireNotNull(menu.panel)
                val escape = SystemClock.uptimeMillis()
                key(panel, escape, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)
                key(panel, escape, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE)
                assertEquals(listOf("item-79", "cancel"), calls)
                open(short, null)
            }
            waitForFocus()
            runOnDeviceMain {
                root.removeView(anchor)
                assertNull(menu.panel)
                assertEquals(listOf("item-79", "cancel", "cancel"), calls)
            }
        } finally {
            runOnDeviceMain { menu.close(); activity.finish() }
        }
    }
}
