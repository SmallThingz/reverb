package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeActionFocusWindowTest {
    private fun buttons(view: View): Sequence<Button> = sequence {
        if (view is Button) yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(buttons(view.getChildAt(i)))
    }

    @Test fun reorderDuringKeyPressRestoresLogicalFocusAndRequiresFreshPress() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var host: FrameLayout
        val actions = mutableListOf<String>()
        var window: NativeReverbWindow? = null
        val one = NativeItem("one", "One", kind = "button")
        val two = NativeItem("two", "Two", kind = "button")
        val field = NativeItem("field", "Name", kind = "edit")
        val wasTouchMode = activity.window.decorView.isInTouchMode
        try {
            instrumentation.setInTouchMode(false)
            runOnDeviceMain {
                host = FrameLayout(activity)
                activity.setContentView(host)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, _ -> actions.add(id) }
                window!!.setStarted(true)
                window!!.present("onboarding", NativePage("Actions", listOf(one, two, field)))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                fun first() = buttons(host).single { it.text.toString() == "One" }
                fun down(): KeyEvent {
                    val time = SystemClock.uptimeMillis()
                    return KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)
                }
                assertTrue(first().requestFocus())
                val held = down()
                assertTrue(first().dispatchKeyEvent(held))
                window!!.present("onboarding", NativePage("Actions", listOf(two, one, field)))
                assertSame(first(), host.findFocus())
                assertTrue(first().dispatchKeyEvent(KeyEvent.changeAction(held, KeyEvent.ACTION_UP)))
                assertTrue(actions.isEmpty())
                val fresh = down()
                first().dispatchKeyEvent(fresh)
                first().dispatchKeyEvent(KeyEvent.changeAction(fresh, KeyEvent.ACTION_UP))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertEquals(listOf("one"), actions)
                val button = buttons(host).single { it.text.toString() == "One" }
                val editor = checkNotNull(host.findViewWithTag<EditText>("field"))
                assertSame(editor, button.focusSearch(View.FOCUS_DOWN))
                assertSame(button, editor.focusSearch(View.FOCUS_UP))
            }
        } finally {
            runOnDeviceMain { try { window?.close() } finally { activity.finish() } }
            instrumentation.setInTouchMode(wasTouchMode)
        }
    }
}
