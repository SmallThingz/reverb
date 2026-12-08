package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownSlots
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.*
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsControlConfigurationTest {
    @Suppress("DEPRECATION")
    private fun NativeDropdownDeviceFixture.configure(config: Configuration) {
        activity.resources.updateConfiguration(config, null)
        surface.dispatchConfigurationChanged(config)
        invalidate()
    }

    private fun caption(face: ViewGroup) = (face.getChildAt(0) as ViewGroup).getChildAt(0) as TextView

    @Test fun audioChoiceAdapterRebindsCurrentTypographyLabelsAndArrowDescriptions() = withNativeDropdownDevice {
        reveal("choice.sample")
        val labels = mapOf("channels" to R.string.channel_mode_label, "sample" to R.string.sample_format_label,
            "rate" to R.string.sample_rate_label, "source" to R.string.audio_source_label, "route" to R.string.input_route_label)
        runOnDeviceMain {
            val original = Configuration(activity.resources.configuration)
            val owner = settingsOwner
            val hardware = owner.audioOptions
            val field = NativeSettingsOwner::class.java.getDeclaredField("audioOptions").apply { isAccessible = true }
            try {
                field.set(owner, hardware.copy(routes = InputRouteMode.entries, sources = AudioSourceMode.entries))
                configure(Configuration(original).apply { setLocale(Locale.ENGLISH); fontScale = 1f })
                val rows = labels.keys.associateWith { anchor("choice.$it") }
                val before = caption(rows.getValue("channels")).text.toString()
                val englishOpen = activity.getString(R.string.open_options)
                val sizes = rows.mapValues { caption(it.value).textSize }
                configure(Configuration(original).apply { setLocale(Locale.FRENCH); fontScale = 1.8f })
                assertNotEquals(before, caption(rows.getValue("channels")).text.toString())
                assertNotEquals(englishOpen, activity.getString(R.string.open_options))
                val reference = NativeSettingsDropdownSlots(R.string.open_options, R.string.native_dropdown_previous_option, R.string.native_dropdown_next_option) { _, _ -> fail("Unexpected reference click") }
                try {
                    val layer = FrameLayout(activity)
                    for ((name, res) in labels) {
                        val row = rows.getValue(name)
                        val id = "choice.$name"
                        val current = item(id)
                        assertSame(row, anchor(id))
                        assertEquals(activity.getString(res), caption(row).text.toString())
                        reference.bind(layer, current, intArrayOf(0, 0, 0, 400, 150), 0)
                        val fresh = requireNotNull(layer.findViewWithTag<ViewGroup>(id))
                        assertEquals(caption(fresh).lineHeight, caption(row).lineHeight)
                        assertEquals(caption(fresh).textSize, caption(row).textSize, 0f)
                        assertTrue(caption(row).textSize > sizes.getValue(name))
                        assertNull(caption(row).background)
                        assertEquals(current.label + ", " + current.value, row.contentDescription.toString())
                        val open = activity.getString(R.string.open_options)
                        val node = row.createAccessibilityNodeInfo()
                        assertTrue("Localized open-options affordance on $id",
                            row.getChildAt(1).contentDescription == open ||
                                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK && it.label == open })
                    }
                    assertTrue(actions.isEmpty())
                } finally { reference.clear() }
            } finally {
                field.set(owner, hardware)
                configure(original)
            }
        }
    }

    @Test fun retainedToggleRefreshesDomainTitleAndDescriptionWithoutChangingCheckedAuthority() = withNativeDropdownDevice {
        await("auto-start read") { settingsOwner.autoStartChoice.loaded }
        runOnDeviceMain {
            val original = Configuration(activity.resources.configuration)
            val layer = FrameLayout(activity)
            content.addView(layer)
            layer.layout(0, 0, content.width, content.height)
            val delivered = mutableListOf<Pair<String, String>>()
            val window = NativeReverbWindow(activity, layer, NativeBlobBinding(activity)) { id, value ->
                delivered += id to value
                true
            }
            try {
                window.setStarted(true)
                fun bind(locale: Locale): CheckedTextView {
                    configure(Configuration(original).apply { setLocale(locale) })
                    val published = item("restart.auto")
                    // Set only checked/enabled so this click cannot mutate a device preference.
                    window.present("settings", NativePage("Settings", listOf(published.copy(checked = true, enabled = true))))
                    return requireNotNull(layer.findViewWithTag(published.id))
                }
                val english = bind(Locale.ENGLISH)
                val before = english.text.toString()
                val french = bind(Locale.FRENCH)
                assertSame(english, french)
                assertNotEquals(before, french.text.toString())
                assertTrue(french.text.contains(activity.getString(R.string.auto_start_title)))
                assertTrue(french.isChecked)
                assertTrue(delivered.isEmpty())
                assertTrue(french.performClick())
                assertEquals(listOf("restart.auto" to "false"), delivered)
                val choice = settingsOwner.autoStartChoice
                val summary = when {
                    choice.unavailable -> R.string.auto_start_unavailable
                    choice.permissionPending -> R.string.auto_start_permission_pending
                    choice.enabled && settingsOwner.restartAccessMissing -> R.string.auto_start_permission_missing
                    else -> R.string.auto_start_summary
                }
                assertTrue(french.text.contains(activity.getString(summary)))
            } finally {
                window.close()
                content.removeView(layer)
                configure(original)
            }
        }
    }

    @Test fun audioDropdownAcceptsSelectionEchoAndRetiresOnExternalBindings() = withNativeDropdownDevice {
        val id = "choice.rate"
        reveal(id)
        lateinit var opening: FrameLayout
        lateinit var oldRow: View
        lateinit var key: String
        runOnDeviceMain {
            assertTrue(anchor(id).performClick())
            opening = requireNotNull(popup())
            val panel = opening.getChildAt(1) as ViewGroup
            val model = requireNotNull(item(id).dropdown)
            val forward = model.selected < model.keys.lastIndex
            key = model.keys[model.selected + if (forward) 1 else -1]
            oldRow = (0 until panel.childCount).map(panel::getChildAt).single { it.isSelected }
            invalidate()
            assertSame(opening, popup())
            assertTrue(panel.performAccessibilityAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
        }
        await("owner selection echo") { actions == listOf(id to key) && item(id).dropdown?.let { it.keys[it.selected] } == key }
        runOnDeviceMain { assertSame(opening, popup()) }

        fun change(transform: (NativeItem) -> NativeItem) {
            runOnDeviceMain {
                presentation = { page -> page.copy(items = page.items.map { if (it.id == id) transform(it) else it }) }
                invalidate()
            }
            await("retirement after external binding") { !opening.isAttachedToWindow && popup() == null }
            runOnDeviceMain {
                if (!anchor(id).isEnabled) {
                    anchor(id).performClick()
                    assertNull(popup())
                }
                oldRow.performClick()
                assertEquals(listOf(id to key), actions)
                presentation = { it }
                invalidate()
            }
        }
        fun reopen() {
            reveal(id)
            runOnDeviceMain {
                assertTrue(anchor(id).performClick())
                opening = requireNotNull(popup())
                val panel = opening.getChildAt(1) as ViewGroup
                oldRow = (0 until panel.childCount).map(panel::getChildAt).single { it.isSelected }
            }
        }
        change { item ->
            val model = requireNotNull(item.dropdown)
            val other = (model.selected + 1) % model.keys.size
            item.copy(value = model.labels[other], dropdown = model.copy(selected = other))
        }
        reopen()
        change { item ->
            val model = requireNotNull(item.dropdown)
            item.copy(dropdown = model.copy(keys = model.keys.reversed(), labels = model.labels.reversed(),
                selected = model.keys.lastIndex - model.selected))
        }
        reopen()
        change { item ->
            val model = requireNotNull(item.dropdown)
            item.copy(dropdown = model.copy(labels = model.labels.map { "Fréquence $it" }))
        }
        reopen()
        runOnDeviceMain { anchor(id).layoutDirection = if (opening.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL }
        await("direction change retires popup") { !opening.isAttachedToWindow }
        reopen()
        val original = Configuration(activity.resources.configuration)
        try {
            runOnDeviceMain { configure(Configuration(original).apply { fontScale = original.fontScale + .5f }) }
            await("font scale retires popup") { !opening.isAttachedToWindow }
            reopen()
            change { it.copy(enabled = false) }
            runOnDeviceMain { assertEquals(listOf(id to key), actions) }
        } finally { runOnDeviceMain { configure(original) } }
    }
}
