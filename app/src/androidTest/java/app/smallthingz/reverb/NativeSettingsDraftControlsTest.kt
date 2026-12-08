package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationWheel
import app.smallthingz.nativecomponents.reverb.PlayerTime.quickTileRepresentableSeconds
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Platform input/semantics counterpart to the Settings owner and persistence host tests. */
@RunWith(AndroidJUnit4::class)
class NativeSettingsDraftControlsTest {
    @Test fun disabledAutoStartRejectsClickAndAccessibilityUntilReenabled() = SourceFocusWindowFixture().exercise {
        val toggle = NativeItem("restart.auto", "Auto-start", kind = "toggle")
        fun row() = requireNotNull(button.rootView.findViewWithTag<CheckedTextView>(toggle.id))
        val click = AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK
        present(item = toggle)
        runOnDeviceMain {
            val row = row()
            assertTrue(row.isShown && row.isAttachedToWindow && row.width > 0 && row.height > 0)
            assertNotNull(row.checkMarkDrawable)
            val node = row.createAccessibilityNodeInfo()
            assertTrue(node.isEnabled && node.isCheckable)
            assertEquals("android.widget.Switch", node.className.toString())
            assertTrue(click in node.actionList)
        }
        present(item = toggle.copy(enabled = false))
        runOnDeviceMain {
            val row = row()
            val node = row.createAccessibilityNodeInfo()
            assertFalse(row.isEnabled)
            assertFalse(node.isEnabled)
            assertFalse(click in node.actionList)
            assertFalse(row.performAccessibilityAction(click.id, null))
            assertFalse(row.performClick())
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        runOnDeviceMain { assertTrue(actions.isEmpty()) }
        present(item = toggle)
        runOnDeviceMain {
            val row = row()
            assertTrue(row.isEnabled)
            assertTrue(click in row.createAccessibilityNodeInfo().actionList)
            assertTrue(row.performAccessibilityAction(click.id, null))
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        runOnDeviceMain { assertEquals(listOf(toggle.id), actions) }
    }

    private class SettingsWindow(val activity: MainActivity) {
        private val root get() = activity.window.decorView

        private fun descendants(view: View): Sequence<View> = sequence {
            yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
        }

        fun control(label: Int): TextView? = descendants(root).filterIsInstance<TextView>().firstOrNull {
            it.isShown && (it is android.widget.Button || it is CheckedTextView) && (it.text.toString().substringBefore('\n') == activity.getString(label) ||
                it.contentDescription?.toString() == activity.getString(label))
        }

        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            do {
                var ready = false
                runOnDeviceMain { ready = condition() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError(label)
        }

        fun open() {
            await("Home Settings toolbar action") { root.hasWindowFocus() &&
                root.findViewWithTag<View>("nav:settings")?.isEnabled == true }
            runOnDeviceMain { assertTrue(root.findViewWithTag<View>("nav:settings").performClick()) }
            await("Hydrated recording controls") { control(R.string.feature_notification_save)?.isEnabled == true }
        }

        fun mountedWheel(id: String): NativeSettingsDurationWheel = requireNotNull(root.findViewWithTag(id))

        fun reveal(id: String) {
            await("Measured, enabled $id wheel") { root.findViewWithTag<NativeSettingsDurationWheel>(id)?.let {
                it.isAttachedToWindow && it.hasWindowFocus() && it.height > 0 && it.isEnabled
            } == true }
            runOnDeviceMain {
                val wheel = mountedWheel(id)
                wheel.requestRectangleOnScreen(android.graphics.Rect(0, 0, wheel.width, wheel.height), true)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }
    }

    private fun openedSettings(body: SettingsWindow.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = getRecorderPreferences(context)
        val onboarding = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val pending = isOnboardingPending(context)
        try {
            if (pending) assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var window: SettingsWindow
                scenario.onActivity { window = SettingsWindow(it) }
                window.open()
                window.body()
            }
        } finally {
            if (pending) assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboarding).commit())
        }
    }

    private fun NativeSettingsDurationWheel.setProgress(value: Float) =
        performAccessibilityAction(android.R.id.accessibilityActionSetProgress, Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
        })

    private fun NativeSettingsDurationWheel.key(code: Int) = dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))

    private fun NativeSettingsDurationWheel.seconds() = createAccessibilityNodeInfo().rangeInfo.current.toInt()

    private fun touch(column: View, action: Int, down: Long, offset: Long, y: Float): Boolean {
        val event = MotionEvent.obtain(down, down + offset, action, column.width * .5f, y, 0)
        return try { column.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun scroll(column: View, delta: Float): Boolean {
        val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply {
            x = column.width * .5f; y = column.height * .5f
            setAxisValue(MotionEvent.AXIS_VSCROLL, delta)
        }
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pointer),
            arrayOf(coords), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
        return try { column.dispatchGenericMotionEvent(event) } finally { event.recycle() }
    }

    @Test fun notificationWheelExposesRangeAndKeysAndHoldsDoneAndBackUntilRelease() = openedSettings {
        runOnDeviceMain {
            val toggle = requireNotNull(control(R.string.feature_notification_save)) as CheckedTextView
            if (!toggle.isChecked) assertTrue(toggle.performClick())
        }
        reveal("quick.duration")
        lateinit var wheel: NativeSettingsDurationWheel
        var down = 0L
        var small = 9
        runOnDeviceMain {
            wheel = mountedWheel("quick.duration")
            val node = wheel.createAccessibilityNodeInfo()
            if (wheel.seconds() == small) small--
            assertEquals("android.widget.SeekBar", node.className.toString())
            assertFalse(node.isEditable)
            assertTrue(node.isFocusable)
            assertFalse(node.isClickable)
            assertFalse(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in node.actionList)
            assertFalse(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, node.rangeInfo.type)
            assertEquals(1f, node.rangeInfo.min, 0f)
            assertTrue(node.rangeInfo.max >= 1001f)
            assertTrue(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS in node.actionList)
            assertTrue(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD in node.actionList)
            assertTrue(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD in node.actionList)
            assertTrue(wheel.setProgress(node.rangeInfo.max + 100f))
            assertEquals(node.rangeInfo.max.toInt(), wheel.seconds())
            assertTrue(wheel.setProgress(999f))
            assertTrue(wheel.key(KeyEvent.KEYCODE_DPAD_RIGHT))
            assertEquals(1000, wheel.seconds())
            assertTrue(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            assertEquals(1001, wheel.seconds())
            assertTrue(wheel.key(KeyEvent.KEYCODE_DPAD_DOWN))
            assertEquals(1000, wheel.seconds())
            assertTrue(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
            assertEquals(999, wheel.seconds())
            assertFalse(wheel.setProgress(Float.NaN))
            assertTrue(wheel.setProgress(small.toFloat()))
            val column = wheel.getChildAt(2)
            assertTrue(scroll(column, -1f))
            assertEquals(small + 1, wheel.seconds())
            assertTrue(scroll(column, 1f))
            assertEquals(small, wheel.seconds())
        }
        await("Enabled Done for the wheel draft") { control(R.string.done)?.isEnabled == true }
        runOnDeviceMain {
            assertSame(wheel, mountedWheel("quick.duration"))
            val column = wheel.getChildAt(2)
            down = SystemClock.uptimeMillis()
            assertTrue(touch(column, MotionEvent.ACTION_DOWN, down, 0, column.height * .5f))
            // The already-enabled toolbar publication is still installed in this event turn.
            activity.dispatchNativeAction("save", "")
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse(wheel.setProgress(80f))
            assertTrue(scroll(column, -1f))
            assertEquals(small, wheel.seconds())
        }
        await("Done disabled while the actual wheel holds the draft") { control(R.string.done)?.isEnabled == false }
        runOnDeviceMain {
            val column = wheel.getChildAt(2)
            assertSame(wheel, mountedWheel("quick.duration"))
            assertEquals(small, wheel.seconds())
            // A short tap in the bottom third advances one slot without an intervening MOVE.
            assertTrue(touch(column, MotionEvent.ACTION_UP, down, 20, column.height * .88f))
        }
        await("One settlement and Done available again") { wheel.seconds() == small + 1 && control(R.string.done)?.isEnabled == true }
        runOnDeviceMain {
            val column = wheel.getChildAt(2)
            val center = column.height * .5f
            val next = SystemClock.uptimeMillis()
            assertTrue(touch(column, MotionEvent.ACTION_DOWN, next, 0, center))
            assertTrue(touch(column, MotionEvent.ACTION_MOVE, next, 8, center - column.height / 4f))
            assertTrue(touch(column, MotionEvent.ACTION_CANCEL, next, 10, center))
            assertEquals(small + 1, wheel.seconds())
            val third = next + 25
            assertTrue(touch(column, MotionEvent.ACTION_DOWN, third, 0, center))
            val moved = center - 56f * column.resources.displayMetrics.density
            assertTrue(touch(column, MotionEvent.ACTION_MOVE, third, 4, moved))
            assertTrue(touch(column, MotionEvent.ACTION_UP, third, 10, moved))
            assertEquals(small + 2, wheel.seconds())
            assertTrue((control(R.string.feature_notification_save) as CheckedTextView).performClick())
        }
        await("Disabled notification save retires its wheel") { !wheel.isAttachedToWindow }
        runOnDeviceMain {
            assertFalse(wheel.setProgress(12f))
            assertFalse(wheel.key(KeyEvent.KEYCODE_DPAD_UP))
        }
    }

    @Test fun notificationWheelSettlesLastMoveEvenWhenUpReturnsToDownPosition() = openedSettings {
        runOnDeviceMain {
            val toggle = requireNotNull(control(R.string.feature_notification_save)) as CheckedTextView
            if (!toggle.isChecked) assertTrue(toggle.performClick())
        }
        reveal("quick.duration")
        runOnDeviceMain {
            val wheel = mountedWheel("quick.duration")
            if (wheel.seconds() != 10) assertTrue(wheel.setProgress(10f))
            assertEquals(10, wheel.seconds())
            val column = wheel.getChildAt(2)
            val y = column.height * .85f
            val moved = y - 56f * column.resources.displayMetrics.density
            assertTrue(moved >= 0f)
            val down = SystemClock.uptimeMillis()
            assertTrue(touch(column, MotionEvent.ACTION_DOWN, down, 0, y))
            assertTrue(touch(column, MotionEvent.ACTION_MOVE, down, 8, moved))
            // Settings settles the last MOVE. Home resamples UP and would return to 10.
            assertTrue(touch(column, MotionEvent.ACTION_UP, down, 16, y))
        }
        await("Last moved seconds value admitted on release") { mountedWheel("quick.duration").seconds() == 11 }
    }

    @Test fun tileWheelUsesRepresentableStepsAndRetiresOldBufferAndOpening() = openedSettings {
        await("Create tile with available capacity") { control(R.string.tiles_ui_create)?.isEnabled == true }
        runOnDeviceMain { assertTrue(requireNotNull(control(R.string.tiles_ui_create)).performClick()) }
        reveal("tile.seconds")
        lateinit var wheel: NativeSettingsDurationWheel
        lateinit var column: View
        var down = 0L
        runOnDeviceMain {
            wheel = mountedWheel("tile.seconds")
            val max = wheel.createAccessibilityNodeInfo().rangeInfo.max
            assertTrue(max >= 1020f)
            assertTrue(wheel.setProgress(max + 100f))
            assertEquals(max.toInt(), wheel.seconds())
            assertTrue(wheel.key(KeyEvent.KEYCODE_DPAD_DOWN))
            assertEquals(quickTileRepresentableSeconds(max.toInt() - 1), wheel.seconds())
            assertTrue(wheel.setProgress(999f))
            assertTrue(wheel.key(KeyEvent.KEYCODE_DPAD_UP))
            assertEquals(1020, wheel.seconds())
            assertTrue(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
            assertEquals(999, wheel.seconds())
            assertTrue(wheel.setProgress(1001f))
            assertEquals(999, wheel.seconds())
            assertTrue(wheel.setProgress(2f))
            assertTrue(wheel.key(KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals(1, wheel.seconds())
            column = wheel.getChildAt(2)
            down = SystemClock.uptimeMillis()
            assertTrue(touch(column, MotionEvent.ACTION_DOWN, down, 0, column.height * .5f))
        }
        await("Tile Save disabled for held input") { control(R.string.tiles_ui_save)?.isEnabled == false }
        runOnDeviceMain {
            val one = control(R.string.buffer_one_shot) as CheckedTextView
            val loop = control(R.string.buffer_loop) as CheckedTextView
            assertTrue((if (one.isChecked) loop else one).performClick())
            // A different buffer owns the same retained view before the old UP.
            touch(column, MotionEvent.ACTION_UP, down, 24, column.height * .88f)
        }
        await("Buffer switch retained wheel and discarded stale release") {
            wheel === mountedWheel("tile.seconds") && wheel.seconds() == 1 && control(R.string.tiles_ui_save)?.isEnabled == true
        }
        runOnDeviceMain { activity.onBackPressedDispatcher.onBackPressed() }
        await("Tile editor closed") { !wheel.isAttachedToWindow && control(R.string.tiles_ui_create)?.isEnabled == true }
        runOnDeviceMain {
            assertTrue(requireNotNull(control(R.string.tiles_ui_create)).performClick())
        }
        reveal("tile.seconds")
        runOnDeviceMain {
            val reopened = mountedWheel("tile.seconds")
            assertNotSame(wheel, reopened)
            val original = reopened.seconds()
            assertFalse(wheel.setProgress(90f))
            assertFalse(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            assertEquals(original, reopened.seconds())
        }
    }
}
