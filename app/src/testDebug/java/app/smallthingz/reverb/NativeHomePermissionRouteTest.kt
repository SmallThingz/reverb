package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager.PERMISSION_DENIED
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.provider.Settings
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.ZoneId
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Permission grants can open Home before a recorder is available. */
class HomePermissionActivity : ComponentActivity() {
    var recorderBindAttempts = 0
        private set

    override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
        if (service.component?.className != ReverbService::class.java.name) {
            return super.bindService(service, connection, flags)
        }
        recorderBindAttempts++
        return false
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeHomePermissionRouteTest {
    private class Host(override val activity: ComponentActivity) : NativeScreenHost {
        val routes = NativeRouteStack(false, null)
        val requests = mutableListOf<Pair<Int, List<String>>>()
        val settings = mutableListOf<Pair<Int, Intent>>()
        override fun requestPermissions(code: Int, names: Array<String>) { requests.add(code to names.toList()) }
        override fun launchPicker(code: Int, intent: Intent) { settings.add(code to intent) }
        override fun navigate(route: String) { check(routes.navigate(route)) }
        override fun invalidate() {}
        override fun previewTheme(mode: AppThemeMode?) {}
    }

    private val controller = Robolectric.buildActivity(HomePermissionActivity::class.java).setup().visible().windowFocusChanged(true)
    private val host = Host(controller.get())
    private val app = shadowOf(host.activity.application)
    private fun home() = NativeHomeScreen(host, NativeBlobBinding(host.activity))
    private var screen = home()
    private fun item(id: String) = screen.page().items.single { it.id == id }

    private fun assertRecorderUnavailableAfterGrant() {
        shadowOf(Looper.getMainLooper()).idleFor(300, MILLISECONDS)
        assertTrue(controller.get().recorderBindAttempts > 0)
        assertEquals(host.activity.getString(R.string.loading_audio_history), item("home.capture.one").label)
    }

    @After fun close() {
        screen.close()
        controller.pause().stop().destroy()
    }

    @Test fun incidentsIsARealTopActionAndBackReturnsToTheSameHomeWithOrWithoutPermission() {
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        fun visit() {
            assertEquals(host.activity.getString(R.string.open_incidents), item("nav:incidents").label)
            assertEquals(listOf("nav:incidents", "nav:about", "nav:settings"), screen.page().items.take(3).map { it.id })
            screen.action("nav:incidents", "")
            assertEquals(listOf("home", "incidents"), host.routes.snapshot())
            assertTrue(host.routes.back())
            assertFalse(screen.back())
        }
        visit()
        assertTrue(item("permission.allow").enabled)
        assertEquals(0, controller.get().recorderBindAttempts)
        screen.stop()
        app.grantPermissions(RECORD_AUDIO)
        screen.start()
        visit()
        assertTrue(item("home.select.one").checked)
        assertRecorderUnavailableAfterGrant()
    }

    @Test fun permissionAndCaptureToolbarsShareUnacknowledgedHistoryAcrossRouteStops() {
        val revisionSignal = MutableStateFlow(0L)
        var incident = RecordingIncident(occurredAtMillis = 1000, resumedAtMillis = 2000)
        var reads = 0
        val access = object : IncidentHistoryAccess {
            override val revisions = revisionSignal
            override suspend fun readHistory(zone: ZoneId): IncidentHistoryPresentation {
                reads++
                return prepareIncidentHistory(listOf(incident), zone = zone)
            }
            override fun toggleAcknowledgedInBackground(incident: RecordingIncident) = error("Unexpected mutation")
            override fun deleteInBackground(incidents: List<RecordingIncident>) = error("Unexpected deletion")
        }
        screen.close()
        val history = NativeIncidentHistory(IncidentHistoryController(access), host.activity.lifecycleScope)
        screen = NativeHomeScreen(host, NativeBlobBinding(host.activity), history)
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(item("permission.allow").enabled && item("nav:library").enabled)
        assertEquals(0, controller.get().recorderBindAttempts)
        assertTrue(item("nav:incidents").checked)
        assertEquals("button", item("nav:incidents").kind)
        screen.stop()
        app.grantPermissions(RECORD_AUDIO)
        screen.start()
        shadowOf(Looper.getMainLooper()).idle()
        assertRecorderUnavailableAfterGrant()
        assertTrue(item("nav:incidents").checked)
        assertEquals(1, reads)
        incident = incident.copy(acknowledgedAtMillis = 3000)
        revisionSignal.value++
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(item("nav:incidents").checked)
        assertTrue(item("nav:incidents").enabled)
        assertEquals(2, reads)
    }

    @Test fun denialThenSettingsReturnRechecksActualGrantAfterOwnerRecreation() {
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        screen.action("permission.allow", "")
        screen.action("permission.allow", "")
        val (code, names) = host.requests.single()
        assertEquals(listOf(RECORD_AUDIO), names)
        assertFalse(item("permission.allow").enabled)
        assertTrue(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        assertEquals(host.activity.getString(R.string.open_settings), item("permission.allow").label)
        screen.action("permission.allow", "")
        val (review, intent) = host.settings.single()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:" + host.activity.packageName, intent.dataString)
        val saved = screen.saveState()
        screen.close()
        screen = home().apply { restoreState(saved); start() }
        assertFalse(item("permission.allow").enabled)
        assertTrue(screen.activityResult(review, Activity.RESULT_CANCELED, null))
        assertTrue(item("permission.allow").enabled)
        screen.action("permission.allow", "")
        app.grantPermissions(RECORD_AUDIO)
        assertTrue(screen.activityResult(host.settings.last().first, Activity.RESULT_CANCELED, null))
        assertTrue(item("home.select.one").checked)
        assertEquals(listOf("home"), host.routes.snapshot())
        assertRecorderUnavailableAfterGrant()
    }

    @Test @Config(sdk = [28]) fun grantRequestsLegacyStorageOnlyAfterTheMicrophone() {
        app.denyPermissions(RECORD_AUDIO, WRITE_EXTERNAL_STORAGE)
        screen.start()
        for (permission in listOf(RECORD_AUDIO, WRITE_EXTERNAL_STORAGE)) {
            assertTrue(item("permission.allow").enabled)
            screen.action("permission.allow", "")
            val (code, names) = host.requests.last()
            assertEquals(listOf(permission), names)
            app.grantPermissions(permission)
            assertTrue(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_GRANTED)))
        }
        assertEquals(2, host.requests.size)
        assertTrue(item("home.select.one").checked)
        assertTrue(host.settings.isEmpty())
        assertEquals(listOf("home"), host.routes.snapshot())
        assertRecorderUnavailableAfterGrant()
    }
}
