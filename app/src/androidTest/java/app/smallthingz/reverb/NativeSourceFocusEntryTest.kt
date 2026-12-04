package app.smallthingz.reverb

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSourceFocusEntryTest {
    @Test fun restoreWaitsForTheReadyRouteAndEnabledField() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(item = field.copy(enabled = false), ready = false)
        runOnDeviceMain {
            assertFalse(editor.isEnabled)
            assertFalse(editor.isFocused)
            assertTrue(button.requestFocus())
        }
        present(item = field.copy(enabled = false))
        runOnDeviceMain {
            assertTrue(button.isFocused)
            assertFalse(editor.isEnabled)
            assertFalse(editor.isFocused)
        }
        present()
        runOnDeviceMain {
            assertTrue(editor.isFocused)
            assertEquals(1, editor.selectionStart)
            assertEquals(4, editor.selectionEnd)
            assertTrue(actions.isEmpty())
        }
    }

    @Test fun loadingPageCannotConsumeSelectionBeforeTheDefinitiveDraftArrives() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(item = field.copy(value = "loading"), ready = false)
        runOnDeviceMain { assertTrue(button.requestFocus()) }
        present()
        runOnDeviceMain {
            assertTrue(editor.isFocused)
            assertEquals(1, editor.selectionStart)
            assertEquals(4, editor.selectionEnd)
        }
    }

    @Test fun newRouteCannotInheritSelectionEvenWithIdenticalFieldKeyAndDraft() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(route = "onboarding")
        runOnDeviceMain {
            assertEquals(editor.selectionStart, editor.selectionEnd)
            assertTrue(button.requestFocus())
            assertTrue(editor.requestFocus())
            assertTrue(actions.isEmpty())
        }
    }
}
