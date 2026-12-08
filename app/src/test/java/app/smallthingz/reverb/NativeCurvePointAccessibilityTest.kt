package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.nativeOnboardingCalibrationSlot
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve
import app.smallthingz.nativecomponents.reverb.NativeSettingsCalibrationSlots
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel
import app.smallthingz.nativecomponents.reverb.SilenceCurvePlot
import app.smallthingz.nativecomponents.reverb.SilencePoint

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class, qualifiers = "en-mdpi")
class NativeCurvePointAccessibilityTest {
    @Test fun settingsGraphReportsOnlyAcceptedPointChanges() = exercise(onboarding = false)
    @Test fun onboardingGraphReportsOnlyAcceptedPointChanges() = exercise(onboarding = true)

    private fun exercise(onboarding: Boolean) {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = owner.get()
        val layer = FrameLayout(activity)
        val label = activity.getString(R.string.silence_graph_description)
        val points = listOf(SilencePoint(20, -96), SilencePoint(200, -40), SilencePoint(20_000, 0))
        val model = NativeSettingsCurveModel(points, 0, null, 20_000, 7L)
        val item = NativeItem("curve.graph", label, kind = "settings-curve", curve = model)
        val observed = mutableListOf<String>()
        val settings = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources) { id, payload ->
            assertEquals(item.id, id)
            observed += payload
        }
        val slot = if (onboarding) requireNotNull(nativeOnboardingCalibrationSlot<NativeItem>(
            activity, item.kind, ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press,
        )) else null
        try {
            activity.setContentView(layer)
            if (slot == null) settings.bind(layer, item, false, intArrayOf(0, 0, 0, 360, 245), 0)
            else {
                layer.addView(slot.view, FrameLayout.LayoutParams(360, 245))
                slot.bind(item, false) { observed += it }
            }
            val graph = layer.getChildAt(0) as NativeSettingsCurve
            graph.layout(0, 0, 360, 245)
            assertTrue(graph.isAttachedToWindow)
            graph.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun sendAccessibilityEvent(host: View, eventType: Int) {
                    if (eventType == AccessibilityEvent.TYPE_VIEW_SELECTED) observed += "selected"
                    super.sendAccessibilityEvent(host, eventType)
                }
            }
            fun assertPoint(index: Int, hz: Int, db: Int) {
                val node = graph.createAccessibilityNodeInfo()
                try {
                    assertEquals("android.widget.SeekBar", node.className.toString())
                    assertEquals(label, node.contentDescription.toString())
                    assertEquals(activity.getString(R.string.silence_curve_accessibility_value,
                        index + 1, points.size, hz, db), node.text?.toString())
                    assertEquals(db.toFloat(), node.rangeInfo.current, 0f)
                    if (Build.VERSION.SDK_INT >= 30) assertNull(node.stateDescription)
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
            fun key(code: Int, modifiers: Int = 0) {
                assertTrue(graph.dispatchKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, code, 0, modifiers)))
            }
            fun progress(db: Int) = graph.performAccessibilityAction(android.R.id.accessibilityActionSetProgress,
                Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, db.toFloat()) })
            fun accepted(index: Int, hz: Int, db: Int) {
                assertEquals(listOf("7:$index:$hz:$db", "selected"), observed)
                observed.clear()
                assertPoint(index, hz, db)
            }

            assertPoint(0, 20, -96)
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            key(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.META_SHIFT_ON)
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            assertFalse(graph.performAccessibilityAction(R.id.silence_curve_previous_point_action, null))
            assertFalse(progress(-96))
            assertTrue(observed.isEmpty())
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            accepted(1, 200, -40)
            key(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.META_SHIFT_ON)
            accepted(1, 214, -40)
            key(KeyEvent.KEYCODE_DPAD_UP)
            accepted(1, 214, -39)
            assertTrue(progress(-36))
            accepted(1, 214, -36)
            assertFalse(progress(-36))

            val plot = ReflectionHelpers.getField<SilenceCurvePlot>(graph, "plot")
            fun touch(action: Int, time: Long, db: Int) {
                val event = MotionEvent.obtain(0L, time, action, plot.right, plot.y(db), 0)
                try { assertTrue(graph.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, 0, 0)
            touch(MotionEvent.ACTION_MOVE, 10, -24)
            assertPoint(2, 20_000, -24)
            assertTrue(observed.isEmpty())
            touch(MotionEvent.ACTION_UP, 20, -24)
            accepted(2, 20_000, -24)
        } finally {
            slot?.close()
            settings.clear()
            owner.close()
        }
    }
}
