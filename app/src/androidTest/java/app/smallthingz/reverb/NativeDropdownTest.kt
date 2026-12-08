package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownSlots
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeDropdownTest {
    @Test fun selectedTextAndPopupHandoffTrackCurrentTypedBindingAcrossAvailabilityChanges() = withNativeDropdownDevice {
        val id = "choice.rate"
        reveal(id)
        lateinit var row: ViewGroup
        lateinit var popupBeforeCommit: FrameLayout
        lateinit var expectedKey: String
        lateinit var expectedLabel: String
        lateinit var localizedCaption: String
        fun assertFace(face: ViewGroup, title: String, value: String) {
            val lines = face.getChildAt(0) as ViewGroup
            assertEquals(title, (lines.getChildAt(0) as TextView).text.toString())
            assertEquals(value, (lines.getChildAt(1) as TextView).text.toString())
            assertEquals("$title, $value", face.contentDescription.toString())
            assertTrue(face.isAttachedToWindow)
            assertFalse("Only the whole face opens the wheel", face.getChildAt(1).performClick())
        }
        runOnDeviceMain {
            row = anchor(id)
            row.layoutDirection = View.LAYOUT_DIRECTION_LTR
            val binding = item(id)
            val model = requireNotNull(binding.dropdown)
            assertEquals(binding.value, model.labels[model.selected])
            assertFace(row, binding.label, binding.value)
        }
        await("LTR field placement") { row.getChildAt(0).right <= row.getChildAt(1).left }
        val ltr = IntArray(4)
        runOnDeviceMain {
            val lines = row.getChildAt(0) as ViewGroup
            val arrow = row.getChildAt(1)
            ltr[0] = lines.left
            ltr[1] = lines.right
            ltr[2] = arrow.left
            ltr[3] = arrow.right
            assertTrue(lines.getChildAt(0).measuredHeight > 0 && lines.getChildAt(1).measuredHeight > 0)
            assertTrue(lines.top + lines.getChildAt(1).bottom <= row.height)
            row.layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        await("mirrored RTL field placement") {
            val lines = row.getChildAt(0)
            val arrow = row.getChildAt(1)
            lines.left == row.width - ltr[1] && lines.right == row.width - ltr[0] &&
                arrow.left == row.width - ltr[3] && arrow.right == row.width - ltr[2] && arrow.right <= lines.left
        }
        runOnDeviceMain {
            val binding = item(id)
            val model = requireNotNull(binding.dropdown)
            val next = if (model.selected == model.keys.lastIndex) model.selected - 1 else model.selected + 1
            expectedKey = model.keys[next]
            expectedLabel = model.labels[next]
            assertTrue(row.performClick())
            popupBeforeCommit = requireNotNull(popup())
            assertEquals(binding.label, popupBeforeCommit.accessibilityPaneTitle)
            assertEquals(View.LAYOUT_DIRECTION_RTL, popupBeforeCommit.layoutDirection)
            val code = if (next > model.selected) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
            for (edge in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertTrue(popupBeforeCommit.dispatchKeyEvent(KeyEvent(edge, code)))
            }
            popupBeforeCommit.getChildAt(0).performClick()
            assertEquals(listOf(id to expectedKey), actions)
            assertEquals(expectedLabel, item(id).value)
            assertSame(row, anchor(id))
            assertFace(row, binding.label, expectedLabel)
        }
        await("accepted sample rate and collapsed popup") { !popupBeforeCommit.isAttachedToWindow }
        lateinit var open: FrameLayout
        lateinit var oldOption: View
        runOnDeviceMain {
            assertTrue(row.performClick())
            open = requireNotNull(popup())
        }
        await("fully revealed alternative rate") {
            val panel = open.getChildAt(1) as ViewGroup
            val labels = requireNotNull(item(id).dropdown).labels
            val alternative = (0 until panel.childCount).map(panel::getChildAt).firstOrNull {
                it.isFocusable && !it.isSelected && it.contentDescription?.toString() in labels
            }
            if (alternative != null) oldOption = alternative
            alternative != null
        }
        runOnDeviceMain {
            presentation = { page -> page.copy(items = page.items.map {
                if (it.id == id) it.copy(enabled = false) else it
            }) }
            invalidate()
            assertFalse(row.isEnabled)
            assertFalse(open.isAttachedToWindow)
            oldOption.performClick()
            row.performClick()
            assertNull(popup())
            assertEquals(listOf(id to expectedKey), actions)

            // Replay a capability change at the same boundary that hydration updates. The
            // production Settings publisher decides whether a one-choice field exists.
            val owner = settingsOwner
            val available = owner.audioOptions
            val optionsField = NativeSettingsOwner::class.java.getDeclaredField("audioOptions").apply { isAccessible = true }
            try {
                presentation = { it }
                optionsField.set(owner, available.copy(rates = listOf(expectedKey.toInt())))
                invalidate()
                assertFalse(screen.page().items.any { it.id == id })
                assertNull(surface.findViewWithTag<View>(id))
                assertNull(row.parent)
                row.performClick()
                assertNull(popup())
            } finally {
                optionsField.set(owner, available)
            }

            val french = Configuration(activity.resources.configuration).apply { setLocale(Locale.FRENCH) }
            localizedCaption = activity.createConfigurationContext(french).getString(R.string.sample_rate_label) + " (Hz)"
            presentation = { page -> page.copy(items = page.items.map {
                if (it.id == id) it.copy(label = localizedCaption) else it
            }) }
            invalidate()
            val rebound = anchor(id)
            assertNotSame(row, rebound)
            assertTrue(rebound.isEnabled)
            assertFace(rebound, localizedCaption, expectedLabel)
            row.performClick()
            assertNull(popup())
        }
        reveal(id)
        runOnDeviceMain {
            assertTrue(anchor(id).performClick())
            assertEquals(localizedCaption, requireNotNull(popup()).accessibilityPaneTitle)
            val lastAnchor = anchor(id)
            assertRetainedTypography(this, item(id).copy(label = localizedCaption))
            close()
            assertFalse(lastAnchor.isAttachedToWindow)
            lastAnchor.performClick()
            assertNull(popup())
            assertEquals(listOf(id to expectedKey), actions)
        }
    }

    /** Exercise the pinned Android row's configuration dispatch with private Resources.
     * Updating this font scale cannot change the Activity, process or device configuration. */
    @Suppress("DEPRECATION")
    private fun assertRetainedTypography(fixture: NativeDropdownDeviceFixture, item: NativeItem) {
        val activity = fixture.activity
        val fontOverride = Configuration().apply {
            fontScale = if (activity.resources.configuration.fontScale != .95f) .95f else 1f
        }
        val context = activity.createConfigurationContext(fontOverride)
        val local = context.resources
        val baseline = Configuration(local.configuration)
        val layer = FrameLayout(context)
        val freshLayer = FrameLayout(context)
        val changes = mutableListOf<String>()
        val retained = NativeSettingsDropdownSlots(R.string.open_options, R.string.native_dropdown_previous_option, R.string.native_dropdown_next_option) { _, key -> changes += key }
        val fresh = NativeSettingsDropdownSlots(R.string.open_options, R.string.native_dropdown_previous_option, R.string.native_dropdown_next_option) { _, key -> changes += key }
        val width = fixture.anchor(item.id).width
        val bounds = intArrayOf(0, 0, 0, width, fixture.anchor(item.id).height)
        fun texts(group: FrameLayout): List<TextView> {
            val face = requireNotNull(group.findViewWithTag<ViewGroup>(item.id))
            face.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            face.layout(0, 0, face.measuredWidth, face.measuredHeight)
            val lines = face.getChildAt(0) as ViewGroup
            return (0 until lines.childCount).map { lines.getChildAt(it) as TextView }
        }
        try {
            retained.bind(layer, item, bounds, 0)
            val original = texts(layer)
            val heights = original.map { it.measuredHeight }
            assertTrue(heights.all { it > 0 })
            val enlarged = Configuration(baseline).apply { fontScale = 1.8f }
            local.updateConfiguration(enlarged, null)
            layer.dispatchConfigurationChanged(enlarged)
            retained.bind(layer, item, bounds, 0)
            fresh.bind(freshLayer, item, bounds, 0)
            val updated = texts(layer)
            val reference = texts(freshLayer)
            for (i in original.indices) {
                assertSame(original[i], updated[i])
                assertTrue(updated[i].measuredHeight > heights[i])
                assertEquals(reference[i].measuredHeight, updated[i].measuredHeight)
                assertEquals(reference[i].textSize, updated[i].textSize, 0f)
            }
            assertEquals(listOf(item.label, item.value), updated.map { it.text.toString() })
            assertTrue(changes.isEmpty())
        } finally {
            fresh.clear()
            retained.clear()
            local.updateConfiguration(baseline, null)
        }
    }
}
