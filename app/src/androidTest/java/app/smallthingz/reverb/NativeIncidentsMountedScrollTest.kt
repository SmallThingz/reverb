package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeIncidentsMountedScrollTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private class Store : IncidentHistoryAccess {
        override val revisions = MutableStateFlow(0L)
        val day = List(32) { RecordingIncident(10_000L + it * 1_000L) }
        val hidden = RecordingIncident(90_000_000L)
        var records = day + hidden
        val deletions = mutableListOf<List<RecordingIncident>>()

        override suspend fun readHistory(zone: ZoneId) = prepareIncidentHistory(records, zone = zone)
        override fun toggleAcknowledgedInBackground(incident: RecordingIncident) = error("Unexpected acknowledgement")
        override fun deleteInBackground(incidents: List<RecordingIncident>) { deletions.add(incidents.toList()) }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var ready = false
            runOnDeviceMain { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(description)
    }

    private fun texts(root: View): Sequence<TextView> = sequence {
        if (root is TextView) yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(texts(root.getChildAt(index)))
    }

    @Test fun physicalRightThumbPreservesDaySelectionAcrossHistoryMutation() {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) exercise(direction)
    }

    private fun exercise(direction: Int) {
        val hostActivity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val store = Store()
        val selected = store.day.last()
        val selectedId = "row." + recordingIncidentPresentationKey(selected)
        val inserted = RecordingIncident(selected.occurredAtMillis + 1_000L)
        val insertedId = "row." + recordingIncidentPresentationKey(inserted)
        lateinit var surface: FrameLayout
        lateinit var window: NativeReverbWindow
        lateinit var screen: NativeIncidentsScreen
        var page = NativePage("", emptyList())
        val actions = mutableListOf<String>()
        var active = true
        val render = Runnable {
            if (active) {
                page = screen.page()
                window.present("incidents", page)
            }
        }
        fun rows() = page.items.map { it.id }.filter {
            it.startsWith("day.") || it.startsWith("group.") || it.startsWith("row.")
        }
        fun position() = window.viewportPosition("incidents", rows())
        fun control(id: String): TextView {
            val item = page.items.single { it.id == id }
            val caption = if (item.value.isEmpty()) item.label else "${item.label}\n${item.value}"
            return texts(surface).single { it.isClickable && it.text.toString() == caption }
        }
        fun tap(id: String) {
            await("Mounted enabled item $id") {
                page.items.any { it.id == id && it.enabled } && surface.isLaidOut && !surface.isLayoutRequested
            }
            runOnDeviceMain {
                val count = actions.size
                assertTrue(id, control(id).performClick())
                assertEquals(listOf(id), actions.drop(count))
            }
        }
        var mounted: NativeReverbWindow? = null
        var owner: NativeIncidentsScreen? = null
        try {
            runOnDeviceMain {
                val outer = FrameLayout(hostActivity)
                surface = FrameLayout(hostActivity).apply { layoutDirection = direction }
                val height = (280 * hostActivity.resources.displayMetrics.density).toInt()
                outer.addView(surface, FrameLayout.LayoutParams(-1, height))
                hostActivity.setContentView(outer)
                val host = object : NativeScreenHost {
                    override val activity = hostActivity
                    override fun viewportPosition(rows: List<String>) = window.viewportPosition("incidents", rows)
                    override fun restoreViewport(rows: List<String>, index: Int, offset: Int) =
                        window.restoreViewport("incidents", rows, index, offset) { active }
                    override fun invalidate() {
                        surface.removeCallbacks(render)
                        if (active) surface.postOnAnimation(render)
                    }
                    override fun navigate(route: String) = error("Unexpected navigation")
                    override fun previewTheme(mode: AppThemeMode?) {}
                    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
                }
                val history = NativeIncidentHistory(IncidentHistoryController(store, displayTimeZone = { ZoneOffset.UTC }),
                    hostActivity.lifecycleScope)
                window = NativeReverbWindow(hostActivity, surface, NativeBlobBinding(hostActivity)) { id, value ->
                    actions.add(id)
                    screen.action(id, value)
                    true
                }
                mounted = window
                screen = NativeIncidentsScreen(host, history)
                owner = screen
                window.setStarted(true)
                screen.start()
                render.run()
            }

            tap("filter.day")
            tap("filter.day.0")
            tap("selection.start")
            await("Mounted selection controls") { page.items.any { it.id == "selection.all" } }
            tap(selectedId)
            await("Selected occurrence and measured day") {
                page.items.any { it.id == selectedId && it.checked } && position() != null
            }

            lateinit var anchor: String
            var offset = -1
            runOnDeviceMain {
                assertEquals(listOf("day.0"), rows().filter { it.startsWith("day.") })
                assertTrue((control(selectedId) as CheckedTextView).isChecked)
                val viewport = requireNotNull(window.incidentsViewport)
                assertEquals(direction, viewport.layoutDirection)
                val extent = viewport.height - viewport.paddingTop - viewport.paddingBottom
                val maximum = viewport.getChildAt(0).height - extent
                assertTrue(maximum > 2 * extent)
                assertEquals(0, viewport.scrollY)
                val actionCount = actions.size
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int, y: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, viewport.width - 1f, y, 0)
                    try { assertTrue(surface.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                val top = viewport.paddingTop + 1f
                touch(MotionEvent.ACTION_DOWN, top)
                touch(MotionEvent.ACTION_MOVE, viewport.height - viewport.paddingBottom - 1f)
                assertEquals(maximum, viewport.scrollY)
                touch(MotionEvent.ACTION_MOVE, top)
                assertEquals(0, viewport.scrollY)
                touch(MotionEvent.ACTION_MOVE, viewport.height / 2f)
                touch(MotionEvent.ACTION_UP, viewport.height / 2f)
                assertTrue(viewport.scrollY in 1 until maximum)
                assertEquals(actionCount, actions.size)
                val before = requireNotNull(position())
                anchor = rows()[before[0]]
                assertTrue(anchor.startsWith("row."))
                offset = before[1]
                store.records = store.records + inserted + RecordingIncident(store.hidden.occurredAtMillis + 1_000L)
                store.revisions.value++
            }
            await("Repositioned the same occurrence after inserting above it") {
                insertedId in rows() && position()?.let { rows()[it[0]] == anchor && it[1] == offset } == true
            }
            runOnDeviceMain {
                assertEquals(listOf("day.0"), rows().filter { it.startsWith("day.") })
                assertEquals(listOf(selectedId), page.items.filter { it.checked }.map { it.id })
                assertTrue((control(selectedId) as CheckedTextView).isChecked)
            }
            tap("selection.delete")
            runOnDeviceMain { assertEquals(listOf(listOf(selected)), store.deletions) }
        } finally {
            runOnDeviceMain {
                active = false
                owner?.close()
                mounted?.close()
                hostActivity.finish()
            }
            instrumentation.waitForIdleSync()
        }
    }
}
