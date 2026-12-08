package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ClearanceDial
import app.smallthingz.nativecomponents.reverb.bind
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import androidx.activity.ComponentActivity
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "en")
class NativeClearanceDialStateDescriptionCompatTest {
    @Test @Config(sdk = [28])
    fun api28KeepsTheDialNameWhileCompatStateTracksProgress() = checkDial(28)

    @Test @Config(sdk = [29])
    fun api29KeepsTheDialNameWhileCompatStateTracksProgress() = checkDial(29)

    @Test @Config(sdk = [29])
    fun sameTagAndValueReboundDuringLabelChangeCannotReceiveOldProgress() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        try {
            ClearanceDial(activity, clearanceDialResources).use { dial ->
                activity.setContentView(dial)
                controller.windowFocusChanged(true)
                val first = mutableListOf<Float>()
                val second = mutableListOf<Float>()
                val original = NativeItem("clearance.fit", "Fit", "6", "settings-clearance", clearanceSession = Any())
                dial.bind(original, false) { first.add(it) }
                val label = dial.getChildAt(0) as TextView
                var armed = true
                label.doAfterTextChanged {
                    if (armed) {
                        armed = false
                        dial.bind(original.copy(value = "7.5", clearanceSession = Any()), false) { second.add(it) }
                    }
                }
                fun set(value: Float) = dial.performAccessibilityAction(android.R.id.accessibilityActionSetProgress,
                    Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) })
                assertTrue(set(7.5f))
                assertTrue(!armed && first.isEmpty() && second.isEmpty())
                assertTrue(set(8.25f))
                assertEquals(listOf(8.25f), second)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(sdk = [29])
    fun newerProgressDuringLabelChangeWinsOnceWithinSameSession() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        try {
            ClearanceDial(activity, clearanceDialResources).use { dial ->
                activity.setContentView(dial)
                controller.windowFocusChanged(true)
                val published = mutableListOf<Float>()
                dial.bind(NativeItem("clearance.fit", "Fit", "6", "settings-clearance", clearanceSession = Any()),
                    false) { published.add(it) }
                fun set(value: Float) = dial.performAccessibilityAction(android.R.id.accessibilityActionSetProgress,
                    Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) })
                val label = dial.getChildAt(0) as TextView
                var nested = false
                label.doAfterTextChanged {
                    if (!nested) {
                        nested = true
                        assertTrue(set(9.25f))
                    }
                }
                assertTrue(set(7.5f))
                assertEquals(listOf(9.25f), published)
                assertEquals(activity.getString(R.string.silence_fit_short, 9), label.text.toString())
                val node = dial.createAccessibilityNodeInfo()
                try {
                    assertEquals(9.25f, node.rangeInfo.current, 0f)
                    assertEquals(activity.getString(R.string.silence_fit_value, 9),
                        AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString())
                } finally { node.recycle() }
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun checkDial(sdk: Int) {
        assertEquals(sdk, Build.VERSION.SDK_INT)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val name = activity.getString(R.string.silence_fit_description)
        try {
            ClearanceDial(activity, clearanceDialResources).use { dial ->
                activity.setContentView(dial)
                controller.windowFocusChanged(true)
                dial.layoutDirection = View.LAYOUT_DIRECTION_RTL
                val published = mutableListOf<Float>()
                dial.bind(NativeItem("clearance.fit", name, "6.0", "settings-clearance"), dark = false) {
                    published.add(it)
                }
                assertTrue(dial.isAttachedToWindow)
                assertTrue(dial.hasWindowFocus())
                fun checkNode(progress: Float, rounded: Int) {
                    val node = dial.createAccessibilityNodeInfo()
                    try {
                        assertEquals(SeekBar::class.java.name, node.className.toString())
                        assertEquals(name, node.contentDescription?.toString())
                        assertEquals(activity.getString(R.string.silence_fit_value, rounded),
                            AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString())
                        assertEquals(progress, node.rangeInfo.current, 0f)
                        val label = dial.getChildAt(0) as TextView
                        assertTrue(label.isShown)
                        assertEquals(activity.getString(R.string.silence_fit_short, rounded), label.text.toString())
                    } finally { node.recycle() }
                }

                checkNode(6f, 6)
                val arguments = Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, -.5f)
                }
                assertTrue(dial.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, arguments))
                assertEquals(listOf(-.5f), published)
                checkNode(-.5f, 0)
            }
        } finally { controller.pause().stop().destroy() }
    }
}
