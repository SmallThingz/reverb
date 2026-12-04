package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryPullRefreshWindowTest {
    @Test fun bodyPullUsesPublishedRefreshAndDisabledOrCoveredPageCannotRepeat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val actions = mutableListOf<String>()
        val item = NativeItem("library.refresh", "Refresh")
        val page = NativePage("Library", listOf(item))
        var opened: NativeReverbWindow? = null
        try {
            runOnDeviceMain {
                val frame = FrameLayout(activity)
                activity.setContentView(frame)
                val window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, _ -> actions.add(id) }
                opened = window
                window.setStarted(true)
                window.present("library", page)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val window = checkNotNull(opened)
                val viewport = checkNotNull(window.libraryViewport)
                val density = viewport.resources.displayMetrics.density
                fun gesture(beforeUp: () -> Unit = {}) {
                    val time = SystemClock.uptimeMillis()
                    fun send(action: Int, y: Float, elapsed: Long) {
                        val e = MotionEvent.obtain(time, time + elapsed, action, viewport.width / 2f, y * density, 0)
                        try { viewport.dispatchTouchEvent(e) } finally { e.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN, 70f, 0)
                    send(MotionEvent.ACTION_MOVE, 280f, 32)
                    beforeUp()
                    send(MotionEvent.ACTION_UP, 280f, 48)
                }
                gesture { window.present("about", NativePage("About", emptyList())) }
                assertEquals(emptyList<String>(), actions)
                window.present("library", page)
                gesture()
                window.present("library", page.copy(items = listOf(item.copy(enabled = false))))
                gesture()
                assertEquals(listOf("library.refresh"), actions)
            }
        } finally {
            runOnDeviceMain { opened?.close(); activity.finish() }
        }
    }
}
