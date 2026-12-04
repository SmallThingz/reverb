package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeIncidentFilteredDeletionTest {
    @Test fun selectAllAndPreviouslySelectedHiddenRowsCannotDeleteAcrossDayFilter() {
        val firstDay = listOf(RecordingIncident(10_000L), RecordingIncident(20_000L))
        val secondDay = RecordingIncident(90_000_000L)
        val deletes = mutableListOf<List<RecordingIncident>>()
        val store = object : IncidentHistoryAccess {
            override val revisions = MutableStateFlow(0L)
            override suspend fun readHistory(zone: ZoneId) =
                prepareIncidentHistory(firstDay + secondDay, Locale.US, zone)
            override fun toggleAcknowledgedInBackground(incident: RecordingIncident) = error("Unexpected acknowledgement")
            override fun deleteInBackground(incidents: List<RecordingIncident>) { deletes += incidents }
        }
        val lifecycle = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = object : NativeScreenHost {
            override val activity = lifecycle.get()
            override fun invalidate() {}
            override fun navigate(route: String) = error("Unexpected navigation")
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val history = NativeIncidentHistory(IncidentHistoryController(store, displayTimeZone = { ZoneOffset.UTC }),
            host.activity.lifecycleScope)
        try {
            NativeIncidentsScreen(host, history).use { screen ->
                screen.start()
                shadowOf(Looper.getMainLooper()).idle()
                fun tap(id: String) {
                    assertTrue(id, screen.page().items.any { it.id == id && it.enabled })
                    screen.action(id, "")
                }
                tap("filter.day")
                tap("filter.day.0")
                tap("selection.start")
                tap("selection.all")
                assertEquals(2, screen.page().items.count { it.id.startsWith("row.") && it.checked })
                tap("selection.delete")
                assertEquals(firstDay.toSet(), deletes.single().toSet())

                tap("filter.day")
                tap("filter.all")
                tap("selection.start")
                tap("selection.all")
                tap("filter.day")
                tap("filter.day.1")
                tap("selection.delete")
                assertEquals(listOf(secondDay), deletes.last())
                assertEquals(2, deletes.size)
            }
        } finally {
            lifecycle.pause().stop().destroy()
        }
    }
}
