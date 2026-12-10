package app.smallthingz.reverb

import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.TextView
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

    private fun checkDial(sdk: Int) {
        assertEquals(sdk, Build.VERSION.SDK_INT)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val name = activity.getString(R.string.silence_fit_description)
        try {
            NativeSettingsClearanceDial(activity).use { dial ->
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
