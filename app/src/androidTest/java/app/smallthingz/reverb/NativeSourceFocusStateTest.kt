package app.smallthingz.reverb

import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSourceFocusStateTest {
    private fun enterDown(): KeyEvent {
        val time = SystemClock.uptimeMillis()
        return KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)
    }

    @Test fun routeReplacementRetiresHeldKeyEvenWhenActionIdIsReused() = SourceFocusWindowFixture().exercise {
        val held = enterDown()
        runOnDeviceMain {
            assertTrue(button.requestFocus())
            assertTrue(button.dispatchKeyEvent(held))
            assertTrue(button.isPressed)
        }
        present(route = "onboarding")
        runOnDeviceMain {
            assertTrue(button.requestFocus())
            assertFalse(button.isPressed)
            assertTrue(button.dispatchKeyEvent(KeyEvent.changeAction(held, KeyEvent.ACTION_UP)))
            assertTrue(actions.isEmpty())
            val fresh = enterDown()
            assertTrue(button.dispatchKeyEvent(fresh))
            assertTrue(button.dispatchKeyEvent(KeyEvent.changeAction(fresh, KeyEvent.ACTION_UP)))
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        runOnDeviceMain { assertEquals(listOf("continue"), actions) }
    }

    @Test fun freshKeyboardActionCancelsDeferredEditorFocusAndSelection() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(item = field.copy(enabled = false))
        runOnDeviceMain {
            assertTrue(button.requestFocus())
            val fresh = enterDown()
            button.dispatchKeyEvent(fresh)
            button.dispatchKeyEvent(KeyEvent.changeAction(fresh, KeyEvent.ACTION_UP))
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        present()
        runOnDeviceMain {
            assertEquals(listOf("continue"), actions)
            assertTrue(button.isFocused)
            assertEquals(editor.selectionStart, editor.selectionEnd)
        }
    }
}
