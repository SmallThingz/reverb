package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsDropdownWindowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var ready = false
            runOnDeviceMain { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Timed out waiting for Settings dropdown layout or motion")
    }

    @Test fun mountedWheelOwnsOverflowPressOutsideCommitAndDisabledRebind() {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var host: FrameLayout
        lateinit var content: FrameLayout
        lateinit var renderer: NativeReverbWindow
        lateinit var anchor: View
        lateinit var popup: FrameLayout
        lateinit var panel: FrameLayout
        val keys = (0 until 100).map { "rate-$it" }
        // Identical translated text cannot serve as the value identity.
        val label = activity.getString(R.string.sample_rate_label)
        val labels = keys.map { "48 kHz" }
        var index = 50
        var enabled = true
        var mounted: NativeReverbWindow? = null
        val accepted = mutableListOf<String>()
        fun page() = NativeFormEntries("Settings", NativePage).apply {
            interactive(NativeItem("choice.rate", label, labels[index], kind = "settings-dropdown",
                enabled = enabled, dropdown = NativeSettingsDropdownModel(keys, labels, index))) { key ->
                index = keys.indexOf(key)
                assertTrue(index >= 0)
                accepted += key
            }
        }
        var form = page()
        fun bind() {
            form = page()
            renderer.present("settings", form.page())
        }
        fun children(group: ViewGroup): List<View> = (0 until group.childCount).map(group::getChildAt)
        val prevLabel = activity.getString(R.string.native_dropdown_previous_option)
        val nextLabel = activity.getString(R.string.native_dropdown_next_option)
        fun cue(name: String) = children(panel).single { it.contentDescription == name }
        fun touch(action: Int, x: Float, y: Float, start: Long = SystemClock.uptimeMillis()) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            try { assertTrue(panel.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        fun key(code: Int) {
            assertTrue(popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            assertTrue(popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
        }
        fun open() {
            assertTrue(anchor.performClick())
            popup = children(content).filterIsInstance<FrameLayout>().single { it.accessibilityPaneTitle == label }
            panel = popup.getChildAt(1) as FrameLayout
            assertTrue(popup.isAttachedToWindow)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, host.importantForAccessibility)
        }

        try {
            runOnDeviceMain {
                host = FrameLayout(activity).apply { layoutDirection = View.LAYOUT_DIRECTION_RTL }
                activity.setContentView(host)
                content = activity.findViewById(android.R.id.content)
                renderer = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, key ->
                    form.action(id, key)
                    bind()
                    true
                }
                mounted = renderer
                renderer.setStarted(true)
                bind()
            }
            awaitUi { host.hasWindowFocus() && (host.findViewWithTag<View>("choice.rate")?.height ?: 0) > 0 }
            runOnDeviceMain {
                anchor = requireNotNull(host.findViewWithTag("choice.rate"))
                open()
                assertEquals(anchor.layoutDirection, popup.layoutDirection)
            }
            awaitUi { cue(nextLabel).isShown && cue(prevLabel).isShown && cue(nextLabel).height > 0 }
            runOnDeviceMain {
                val arrow = cue(nextLabel)
                val x = arrow.x + arrow.width / 2f
                val y = arrow.y + arrow.height / 2f
                touch(MotionEvent.ACTION_DOWN, x, y)
                assertTrue("Held overflow arrow must own the press", arrow.isPressed)
                touch(MotionEvent.ACTION_UP, x, y)
                assertFalse(arrow.isPressed)
                // Outside dismissal commits the stepped destination, even before its settle animator ends.
                popup.getChildAt(0).performClick()
                assertEquals(listOf(keys[51]), accepted)
            }
            awaitUi { !popup.isAttachedToWindow }
            runOnDeviceMain { open() }
            awaitUi { cue(prevLabel).isShown && cue(prevLabel).height > 0 }
            runOnDeviceMain {
                key(KeyEvent.KEYCODE_DPAD_UP)
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(listOf(keys[51], keys[50]), accepted)
            }
            awaitUi { !popup.isAttachedToWindow }
            runOnDeviceMain { open() }
            awaitUi { panel.isLaidOut && children(panel).any { it.contentDescription == labels[index] && it.isSelected } }
            lateinit var held: View
            runOnDeviceMain {
                held = children(panel).single { it.contentDescription == labels[index] && it.isSelected }
                val dark = org.smallthingz.ui.NativeSurfaceMaterial.isDark(anchor.context)
                val field = if (dark) 0xff0e0e0e.toInt() else 0xfffcfcfc.toInt()
                val expected = releasedMaterialStrip(field, if (dark) 128 else 51)
                assertArrayEquals("Mounted Settings anchor", expected, materialStrip(anchor.background))
                assertArrayEquals("Mounted selected wheel option", expected, materialStrip(held.background))
                touch(MotionEvent.ACTION_DOWN, held.width / 4f, held.y + held.height / 2f)
                assertTrue(held.isPressed)
                assertNotNull(held.foreground)
            }
            awaitUi { held.isPressed && popup.getChildAt(0).alpha >= .99f }
            runOnDeviceMain {
                touch(MotionEvent.ACTION_CANCEL, held.width / 4f, held.y + held.height / 2f)
                assertFalse(held.isPressed)
                // Drive the real VelocityTracker and component spline. Rebinding the accepted
                // model on every crossing must leave the same modal and anchor attached.
                val x = panel.width / 4f
                val startY = panel.height * .75f
                val start = SystemClock.uptimeMillis() - 36
                for ((action, elapsed, travel) in listOf(
                    Triple(MotionEvent.ACTION_DOWN, 0, 0f),
                    Triple(MotionEvent.ACTION_MOVE, 16, 1.1f),
                    Triple(MotionEvent.ACTION_UP, 36, 2.6f),
                )) {
                    val event = MotionEvent.obtain(start, start + elapsed, action, x, startY - travel * held.height, 0)
                    try { assertTrue(panel.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                assertTrue(popup.isAttachedToWindow)
            }
            var centeredAt = 0L
            var centeredIndex = -1
            awaitUi {
                val onScreen = IntArray(2)
                anchor.getLocationOnScreen(onScreen)
                val anchorY = onScreen[1]
                val selected = children(panel).singleOrNull { it.isSelected }
                selected?.getLocationOnScreen(onScreen)
                val now = SystemClock.uptimeMillis()
                if (centeredIndex != index || selected == null || onScreen[1] != anchorY) centeredAt = now
                centeredIndex = index
                index >= 53 && now - centeredAt >= 150
            }
            var beforeStep = -1
            lateinit var previousSelection: View
            runOnDeviceMain {
                beforeStep = index
                previousSelection = children(panel).single { it.isSelected }
                assertTrue(panel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
            }
            awaitUi { index == beforeStep - 1 }
            runOnDeviceMain {
                assertFalse(previousSelection.isSelected)
                val selected = children(panel).single { it.isSelected }
                assertTrue(selected.createAccessibilityNodeInfo().isSelected)
                val anchorOrigin = IntArray(2).also(anchor::getLocationOnScreen)
                val selectedOrigin = IntArray(2).also(selected::getLocationOnScreen)
                assertArrayEquals("The selected row must occupy the field slot after a step", anchorOrigin, selectedOrigin)
                // Press the settled center while the owner disables its field.
                held = selected
                touch(MotionEvent.ACTION_DOWN, held.width / 4f, held.y + held.height / 2f)
                val count = accepted.size
                enabled = false
                bind()
                assertFalse(popup.isAttachedToWindow)
                assertFalse(held.isPressed)
                held.performClick()
                assertEquals(count, accepted.size)
                assertFalse(anchor.isEnabled)
                assertNotEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, host.importantForAccessibility)
            }
        } finally {
            runOnDeviceMain {
                mounted?.close()
                activity.finish()
            }
        }
    }
}
