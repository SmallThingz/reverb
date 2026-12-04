package app.smallthingz.reverb

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.EditText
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

    @Test fun durationExposesTextAdjustmentAndRebindKeepsCurrentEditor() = SourceFocusWindowFixture().exercise {
        val duration = NativeItem("quick.duration", "Duration", "30", "edit")
        val setText = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT
        present(item = duration)
        lateinit var mounted: EditText
        runOnDeviceMain {
            mounted = requireNotNull(button.rootView.findViewWithTag(duration.id))
            val node = mounted.createAccessibilityNodeInfo()
            assertTrue(node.isEditable && node.isFocusable)
            assertTrue(setText in node.actionList)
            assertTrue(mounted.requestFocus())
            assertEquals("30", mounted.text.toString())
            assertTrue(actions.isEmpty())
            assertTrue(mounted.performAccessibilityAction(setText.id, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "031")
            }))
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        runOnDeviceMain {
            assertEquals(listOf(duration.id), actions)
            assertEquals("031", mounted.text.toString())
        }
        present(item = duration.copy(value = "031"))
        runOnDeviceMain {
            assertSame(mounted, button.rootView.findViewWithTag<EditText>(duration.id))
            assertEquals("031", mounted.text.toString())
            assertEquals(listOf(duration.id), actions)
        }
    }
}
