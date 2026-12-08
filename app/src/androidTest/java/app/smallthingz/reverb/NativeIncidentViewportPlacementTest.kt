package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeIncidentViewportState
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeIncidentViewportPlacementTest {
    @Test fun physicalPlacementBackfillsShrunkenHistoryAndReopenStartsAtTop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val hostActivity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var window: NativeReverbWindow
        var current = true
        val host = object : NativeScreenHost {
            override val activity = hostActivity
            override val isCurrentRoute get() = current
            override fun viewportPosition(rows: List<String>) = window.viewportPosition("incidents", rows)
            override fun restoreViewport(rows: List<String>, index: Int, offset: Int) =
                window.restoreViewport("incidents", rows, index, offset) { current }
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun navigate(route: String) = error("Unexpected navigation")
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
        }
        val state = NativeIncidentViewportState()
        fun present(rows: List<String>) {
            state.bind(rows, host)
            window.present("incidents", NativePage("Incidents", rows.map { NativeItem(it, it) }))
        }
        fun placed(rows: List<String>, check: (IntArray) -> Unit) {
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var ready = false
                runOnDeviceMain {
                    val position = host.viewportPosition(rows)
                    if (position != null) {
                        check(position)
                        ready = true
                    }
                }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("No confirmed placement for ${rows.size} incident rows")
        }
        fun savedPosition() = Bundle().also(state::save).getIntArray("incidents_position")
        val long = List(64) { "row.$it" }
        val short = long.take(4)
        var opened: NativeReverbWindow? = null
        try {
            runOnDeviceMain {
                // Enough height to backfill the requested last row, even on a large display.
                val frame = FrameLayout(hostActivity)
                val outer = FrameLayout(hostActivity)
                val height = (220 * hostActivity.resources.displayMetrics.density).toInt()
                outer.addView(frame, FrameLayout.LayoutParams(-1, height))
                hostActivity.setContentView(outer)
                window = NativeReverbWindow(hostActivity, frame, NativeBlobBinding(hostActivity)) { _, _ -> false }
                opened = window
                window.setStarted(true)
                state.restore(Bundle().apply { putIntArray("incidents_position", intArrayOf(37, 13)) })
                present(long)
                assertNull(host.viewportPosition(long))
                state.capture(host)
                assertArrayEquals(intArrayOf(37, 13), savedPosition())
            }
            placed(long) {
                assertArrayEquals(intArrayOf(37, 13), it)
                assertTrue(requireNotNull(window.incidentsViewport).scrollY > 0)
                state.capture(host)
                present(short)
                assertNull(host.viewportPosition(short))
                assertArrayEquals(intArrayOf(37, 13), savedPosition())
            }
            placed(short) { actual ->
                val viewport = requireNotNull(window.incidentsViewport)
                val maxScroll = (viewport.getChildAt(0).height - viewport.height).coerceAtLeast(0)
                assertTrue(maxScroll > 0)
                assertEquals(maxScroll, viewport.scrollY)
                assertTrue(actual[0] < short.lastIndex)
                state.capture(host)
                assertArrayEquals(actual, savedPosition())
                current = false
                state.stop(host, host.isCurrentRoute)
                window.present("home", NativePage("Home", emptyList()))
                assertNull(savedPosition())
                current = true
                present(long)
            }
            placed(long) {
                assertArrayEquals(intArrayOf(0, 0), it)
                assertEquals(0, requireNotNull(window.incidentsViewport).scrollY)
            }
        } finally {
            runOnDeviceMain { opened?.close(); hostActivity.finish() }
        }
    }
}
