package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeWindowActionFocus
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.widget.Button
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeClickKeyboardCancellationTest {
    @Test fun canceledAndReboundPressesCannotClickOrLongClick() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val button = Button(controller.get())
        val focus = NativeWindowActionFocus()
        var clicks = 0
        var holds = 0
        fun bind(id: String) {
            focus.begin(button.findFocus())
            focus.bind(button, "settings", id)
            focus.end()
        }
        val loop = shadowOf(Looper.getMainLooper())
        try {
            controller.get().setContentView(button)
            button.isFocusableInTouchMode = true
            assertTrue(button.requestFocus())
            button.setOnClickListener { clicks++ }
            button.setOnLongClickListener { holds++; true }
            bind("first")
            for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE)) {
                fun down(): KeyEvent {
                    val now = SystemClock.uptimeMillis()
                    return KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0).also {
                        assertTrue(button.dispatchKeyEvent(it))
                        assertTrue(button.isPressed)
                    }
                }
                fun up(event: KeyEvent) = KeyEvent.changeAction(event, KeyEvent.ACTION_UP)
                val before = clicks
                button.dispatchKeyEvent(up(down()))
                loop.idle()
                assertEquals(before + 1, clicks)
                val held = down()
                button.dispatchKeyEvent(KeyEvent.changeTimeRepeat(held, held.eventTime, 1))
                button.dispatchKeyEvent(KeyEvent.changeFlags(up(held), KeyEvent.FLAG_CANCELED))
                assertFalse(button.isPressed)
                button.dispatchKeyEvent(up(held))
                loop.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 1L))
                assertEquals(before + 1, clicks)
                assertEquals(0, holds)

                val stale = down()
                bind("replacement.$key")
                button.dispatchKeyEvent(up(stale))
                loop.idle()
                assertFalse(button.isPressed)
                assertEquals(before + 1, clicks)

                val fresh = down()
                bind("replacement.$key")
                button.dispatchKeyEvent(up(fresh))
                loop.idle()
                assertEquals(before + 2, clicks)
            }
        } finally {
            focus.clear()
            controller.pause().stop().destroy()
        }
    }
}
