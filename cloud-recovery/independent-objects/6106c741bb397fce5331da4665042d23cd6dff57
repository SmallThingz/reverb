package app.smallthingz.reverb.nativeui

import android.content.Intent
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.NativeAnchoredMenu
import app.smallthingz.reverb.NativeAnchoredMenuModel
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativeLibraryRecordingRows
import app.smallthingz.reverb.NativeWindowActionFocus
import app.smallthingz.reverb.runOnDeviceMain
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryMenuPointerOriginTest {
    @Test fun bodyPointerKeepsItsOriginButLeadingAndSubsequentKeyOrSemanticLongClicksDoNot() {
        Fixture().use { f ->
            val x = f.dp(64).toFloat()
            val y = f.dp(16).toFloat()
            f.touch(MotionEvent.ACTION_DOWN, x, y)
            f.waitForLongPress()
            f.touch(MotionEvent.ACTION_UP, x, y)
            f.checkMenu("recording", PointF(x, y))

            val down = SystemClock.uptimeMillis()
            f.key(KeyEvent.ACTION_DOWN, down)
            f.waitForLongPress()
            f.key(KeyEvent.ACTION_UP, down)
            f.checkMenu("recording", null)

            runOnDeviceMain {
                assertTrue(f.row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
            }
            f.checkMenu("recording", null)
            f.touch(MotionEvent.ACTION_DOWN, f.dp(12).toFloat(), y)
            f.waitForLongPress()
            f.touch(MotionEvent.ACTION_UP, f.dp(12).toFloat(), y)
            runOnDeviceMain {
                assertEquals(listOf("long-press", "long-press", "long-press", "select"),
                    f.actions.map { it.second })
                assertTrue(f.actions.all { it.first == "recording" })
                assertEquals(3, f.anchors.size)
                assertEquals(0, f.activations)
            }
        }
    }

    @Test fun canceledOrRecycledPointerCannotPublishAnOriginForTheNextRecording() {
        Fixture().use { f ->
            val x = f.dp(70).toFloat()
            val y = f.dp(18).toFloat()
            f.touch(MotionEvent.ACTION_DOWN, x, y)
            f.touch(MotionEvent.ACTION_CANCEL, x, y)
            f.waitForLongPress()
            runOnDeviceMain { assertTrue(f.anchors.isEmpty()); assertTrue(f.actions.isEmpty()) }

            f.touch(MotionEvent.ACTION_DOWN, x, y)
            runOnDeviceMain { f.bind("replacement") }
            f.waitForLongPress()
            runOnDeviceMain { assertTrue(f.anchors.isEmpty()); assertTrue(f.actions.isEmpty()) }

            val freshX = x + f.dp(12)
            f.touch(MotionEvent.ACTION_DOWN, freshX, y)
            f.waitForLongPress()
            f.touch(MotionEvent.ACTION_UP, freshX, y)
            f.checkMenu("replacement", PointF(freshX, y))
            runOnDeviceMain {
                assertEquals(listOf("replacement" to "long-press"), f.actions)
                assertEquals(1, f.anchors.size)
                assertEquals(0, f.activations)
            }
        }
    }

    private class Fixture : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, ComponentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var row: Button
        private lateinit var menu: NativeAnchoredMenu
        val anchors = mutableListOf<Pair<String, PointF?>>()
        val actions = mutableListOf<Pair<String, String>>()
        var activations = 0
        private val rows = NativeLibraryRecordingRows { view, id, origin ->
            assertSame(row, view)
            anchors.add(id to origin)
        }
        private val keys = NativeWindowActionFocus()
        private var checkedAnchors = 0
        private var downTime = 0L

        init {
            runOnDeviceMain {
                menu = NativeAnchoredMenu(activity)
                val root = FrameLayout(activity).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
                row = Button(activity).apply {
                    text = "Recording"
                    pivotX = 0f
                    pivotY = 0f
                    scaleX = 1.25f
                    translationX = 9f
                    translationY = 7f
                    setOnClickListener { activations++ }
                }
                root.addView(row, FrameLayout.LayoutParams(dp(160), dp(56), Gravity.LEFT or Gravity.CENTER_VERTICAL))
                activity.setContentView(root)
                bind("recording")
            }
            instrumentation.waitForIdleSync()
        }

        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()

        fun bind(id: String) {
            keys.bind(row, "library", id)
            rows.bind(row, id, false, "Select", 0x33000000) { target, action ->
                actions.add(target to action)
            }
        }

        fun touch(action: Int, x: Float, y: Float) = runOnDeviceMain {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) downTime = now
            val event = MotionEvent.obtain(downTime, now, action, x, y, 0)
            try { assertTrue(row.dispatchTouchEvent(event)) } finally { event.recycle() }
        }

        fun key(action: Int, down: Long) = runOnDeviceMain {
            if (action == KeyEvent.ACTION_DOWN) assertTrue(row.requestFocusFromTouch())
            assertTrue(row.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), action,
                KeyEvent.KEYCODE_DPAD_CENTER, 0)))
        }

        fun waitForLongPress() {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
            instrumentation.waitForIdleSync()
        }

        fun checkMenu(id: String, expected: PointF?) {
            runOnDeviceMain {
                assertEquals("Each opening gesture must publish exactly one fresh anchor",
                    checkedAnchors + 1, anchors.size)
                val (actualId, origin) = anchors[checkedAnchors++]
                assertEquals(id, actualId)
                assertEquals(expected, origin)
                val model = NativeAnchoredMenuModel(id, listOf(NativeItem("edit", "Edit")))
                assertTrue(menu.show(row, origin, model, false, { rows.owns(row, id) }, {}))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val panel = requireNotNull(menu.panel)
                assertTrue(panel.isLaidOut)
                val xy = IntArray(2).also(row::getLocationOnScreen)
                val x = xy[0] + ((expected?.x ?: 0f) * row.scaleX).roundToInt()
                val y = xy[1] + (expected?.y?.roundToInt() ?: row.height)
                val safe = Rect().also(row::getWindowVisibleDisplayFrame)
                assertTrue("Fixture must fit popup below the anchor", y + panel.height <= safe.bottom - dp(48))
                val maxX = safe.right - panel.width
                val end = if (expected == null) xy[0] + row.width - panel.width else x - panel.width
                val placedX = when {
                    x in safe.left..maxX -> x
                    end in safe.left..maxX -> end
                    x < safe.centerX() -> safe.left
                    else -> maxX
                }
                val actual = IntArray(2).also(panel::getLocationOnScreen)
                assertArrayEquals(intArrayOf(placedX, y), actual)
                menu.close()
            }
            instrumentation.waitForIdleSync()
        }

        override fun close() = runOnDeviceMain {
            menu.close()
            rows.clear()
            keys.clear()
            activity.finish()
        }
    }
}
