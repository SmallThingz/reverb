package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ClearanceDial
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsClearanceDialTest {
    private fun NativeDropdownDeviceFixture.openFit() {
        await("editable silence settings with window focus") {
            screen.page().items.any { it.id == "silence" && it.enabled } && surface.hasWindowFocus()
        }
        runOnDeviceMain {
            if (!item("silence").checked) screen.action("silence", "")
            screen.action("clearance.fit", "6.0")
        }
        reveal("clearance.fit")
    }

    private fun touch(face: View, down: Long, action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        return try { face.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun progress(view: View, value: Float) = view.performAccessibilityAction(
        android.R.id.accessibilityActionSetProgress,
        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) })

    @Test fun tangentDragRetainsFractionAcrossPublicationAndRevokesOnCancelOrRemoval() = withNativeDropdownDevice {
        openFit()
        runOnDeviceMain {
            val face = anchor("clearance.fit") as ClearanceDial
            assertNull(surface.findViewWithTag<View>("clearance"))
            assertEquals(6f, face.createAccessibilityNodeInfo().rangeInfo.current, 0f)
            val density = face.resources.displayMetrics.density
            val x = face.width * .25f
            val y = face.height * .5f
            val down = SystemClock.uptimeMillis()
            val origin = IntArray(2).also(face::getLocationOnScreen)
            val hostOrigin = IntArray(2).also(surface::getLocationOnScreen)
            val viewport = generateSequence(face.parent) { it.parent }.filterIsInstance<ScrollView>().first()
            val scrollBefore = viewport.scrollY
            fun sendThroughHost(action: Int, dx: Float) = touch(surface, down, action,
                x + origin[0] - hostOrigin[0] + dx, y + origin[1] - hostOrigin[1])
            actions.clear()
            assertTrue(sendThroughHost(MotionEvent.ACTION_DOWN, 0f))
            assertTrue(actions.isEmpty())
            assertTrue(sendThroughHost(MotionEvent.ACTION_MOVE, 15 * density))
            assertSame(face, anchor("clearance.fit"))
            assertEquals(7.5f, decodeSilenceGate(settingsOwner.snapshot.silenceGate).clearanceDb, .0001f)
            assertEquals(activity.getString(R.string.silence_fit_short, 8), (face.getChildAt(0) as TextView).text.toString())
            assertTrue(sendThroughHost(MotionEvent.ACTION_MOVE, 20 * density))
            assertTrue(decodeSilenceGate(settingsOwner.snapshot.silenceGate).clearanceDb > 7.5f)
            assertEquals(listOf("clearance.fit", "clearance.fit"), actions.map { it.first })
            assertTrue(sendThroughHost(MotionEvent.ACTION_CANCEL, 20 * density))
            assertEquals(scrollBefore, viewport.scrollY)
            assertFalse(touch(face, down, MotionEvent.ACTION_MOVE, x, y))
            assertFalse(touch(face, down, MotionEvent.ACTION_UP, x, y))
            assertEquals(2, actions.size)

            assertTrue(touch(face, down, MotionEvent.ACTION_DOWN, x, y))
            renderer.setFeedbackSuppressed(true)
            assertFalse(progress(face, 15f))
            renderer.setFeedbackSuppressed(false)
            assertFalse(touch(face, down, MotionEvent.ACTION_MOVE, x + 12 * density, y))
            assertTrue(touch(face, down, MotionEvent.ACTION_DOWN, x, y))
            screen.action("silence", "")
            assertNull(surface.findViewWithTag<View>("clearance.fit"))
            assertFalse(touch(face, down, MotionEvent.ACTION_UP, x, y))
            assertFalse(progress(face, 14f))
            assertEquals(2, actions.size)
            assertFalse(settingsOwner.calibration.running)
        }
    }

    @Test fun replacedDraftAtSameClearanceRevokesHeldPointerButOwnEditsRetainIt() = withNativeDropdownDevice {
        openFit()
        runOnDeviceMain {
            val dial = anchor("clearance.fit") as ClearanceDial
            val x = dial.width / 3f
            val y = dial.height / 2f
            val down = SystemClock.uptimeMillis()
            val session = requireNotNull(item("clearance.fit").clearanceSession)
            assertTrue(touch(dial, down, MotionEvent.ACTION_DOWN, x, y))
            val owner = settingsOwner
            val config = decodeSilenceGate(owner.snapshot.silenceGate)
            val points = config.points.toMutableList().apply {
                val p = this[1]
                this[1] = p.copy(db = if (p.db == -40) -41 else -40)
            }
            val revision = owner.state.editRevision
            val next = config.copy(points = points)
            owner.silenceChanged(owner.state.activation, config, revision, next)
            invalidate()
            assertEquals(revision + 1, owner.state.editRevision)
            assertNotSame(session, item("clearance.fit").clearanceSession)
            assertSame(dial, anchor("clearance.fit"))
            actions.clear()
            assertFalse(touch(dial, down, MotionEvent.ACTION_MOVE, x + 16, y))
            assertFalse(touch(dial, down, MotionEvent.ACTION_UP, x + 16, y))
            assertTrue(actions.isEmpty())
            assertEquals(next, decodeSilenceGate(owner.snapshot.silenceGate))

            val fresh = item("clearance.fit").clearanceSession
            assertTrue(touch(dial, down, MotionEvent.ACTION_DOWN, x, y))
            assertTrue(touch(dial, down, MotionEvent.ACTION_MOVE, x + 12, y))
            assertSame(fresh, item("clearance.fit").clearanceSession)
            assertTrue(touch(dial, down, MotionEvent.ACTION_MOVE, x + 18, y))
            assertSame(fresh, item("clearance.fit").clearanceSession)
            assertTrue(touch(dial, down, MotionEvent.ACTION_UP, x + 18, y))
            assertEquals(listOf("clearance.fit", "clearance.fit"), actions.map { it.first })
        }
    }

    @Test fun rangeReportsExactProgressAndSupportsLimitsPhysicalKeysAndResetInRtl() = withNativeDropdownDevice {
        openFit()
        runOnDeviceMain {
            surface.layoutDirection = View.LAYOUT_DIRECTION_RTL
            val face = anchor("clearance.fit") as ClearanceDial
            val info = face.createAccessibilityNodeInfo()
            assertEquals(SeekBar::class.java.name, info.className)
            assertEquals(SILENCE_MIN_CLEARANCE_DB, info.rangeInfo.min, 0f)
            assertEquals(SILENCE_MAX_CLEARANCE_DB, info.rangeInfo.max, 0f)
            assertTrue(info.actionList.any { it.id == R.id.silence_fit_reset &&
                it.label == activity.getString(R.string.silence_fit_reset) })

            assertFalse(face.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, Bundle()))
            assertFalse(progress(face, Float.NaN))
            assertTrue(progress(face, -.5f))
            val half = face.createAccessibilityNodeInfo()
            assertEquals(-.5f, half.rangeInfo.current, 0f)
            val spoken = activity.getString(R.string.silence_fit_value, 0)
            assertEquals(activity.getString(R.string.silence_fit_description), half.contentDescription)
            assertEquals(spoken, AccessibilityNodeInfoCompat.wrap(half).stateDescription)

            assertTrue(progress(face, 100f))
            assertFalse(face.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            assertTrue(face.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
            fun key(code: Int) {
                assertTrue(face.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                assertTrue(face.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
            }
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals(18f, face.createAccessibilityNodeInfo().rangeInfo.current, 0f)
            key(KeyEvent.KEYCODE_MOVE_HOME)
            assertEquals(-6f, face.createAccessibilityNodeInfo().rangeInfo.current, 0f)
            assertFalse(progress(face, -100f))
            key(KeyEvent.KEYCODE_MOVE_END)
            assertTrue(face.performAccessibilityAction(R.id.silence_fit_reset, null))
            assertEquals(6f, decodeSilenceGate(settingsOwner.snapshot.silenceGate).clearanceDb, 0f)
            assertFalse(face.performAccessibilityAction(R.id.silence_fit_reset, null))

            val readOnly = item("clearance.fit").copy(enabled = false)
            renderer.present("settings", NativePage("", listOf(readOnly)))
            assertSame(face, anchor("clearance.fit"))
            assertFalse(face.isEnabled)
            assertFalse(face.createAccessibilityNodeInfo().actionList.any { it.id == R.id.silence_fit_reset })
            assertFalse(progress(face, 8f))
            renderer.setStarted(false)
            assertFalse(progress(face, 12f))
            assertFalse(settingsOwner.calibration.running)
        }
    }
}
