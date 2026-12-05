package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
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
import org.robolectric.util.ReflectionHelpers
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

    private fun completeOnboarding() {
        assertTrue(getRecorderPreferences(host.activity).edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
        assertFalse(isOnboardingPending(host.activity))
    }

    private fun denialSheet(message: Int): NativeConfirmationSheet {
        val sheet = requireNotNull(screen.page().sheet) { "Denied permission must present its Home sheet" }
        assertEquals(host.activity.getString(R.string.permission_required), sheet.title)
        assertEquals(host.activity.getString(message), sheet.message)
        assertEquals(listOf(R.string.close, R.string.allow).map(host.activity::getString),
            sheet.actions.map { it.label })
        assertEquals(listOf("permission.close", "permission.settings"), sheet.actions.map { it.id })
        assertTrue(sheet.actions.all { it.enabled })
        assertEquals(sheet.actions.first().id, sheet.dismissId)
        return sheet
    }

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
        completeOnboarding()
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        screen.action("permission.allow", "")
        screen.action("permission.allow", "")
        val (code, names) = host.requests.single()
        assertEquals(listOf(RECORD_AUDIO), names)
        assertFalse(item("permission.allow").enabled)
        assertTrue(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        val close = denialSheet(R.string.permission_required_message).dismissId
        screen.action(close, "")
        assertNull(screen.page().sheet)
        assertTrue(host.settings.isEmpty())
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

    @Test fun pendingPermissionSurvivesRecreationAndEmptyCallbackDoesNotInventDenial() {
        completeOnboarding()
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        screen.action("permission.allow", "")
        val (code, names) = host.requests.single()
        val saved = screen.saveState()
        screen.close()
        screen = home().apply { restoreState(saved); start() }
        assertFalse(item("permission.allow").enabled)
        screen.action("permission.allow", "")
        assertEquals(1, host.requests.size)
        assertFalse(screen.permissionsResult(code, arrayOf(WRITE_EXTERNAL_STORAGE), intArrayOf(PERMISSION_DENIED)))
        assertNull(screen.page().sheet)
        assertFalse(item("permission.allow").enabled)
        assertTrue(screen.permissionsResult(code, emptyArray(), intArrayOf()))
        assertNull(screen.page().sheet)
        assertTrue(item("permission.allow").enabled)
        screen.action("permission.allow", "")
        assertEquals(2, host.requests.size)
        assertTrue(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        val sheet = denialSheet(R.string.permission_required_message)
        screen.action(sheet.dismissId, "")
        assertNull(screen.page().sheet)
        assertEquals(listOf("home"), host.routes.snapshot())
        assertFalse(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        assertNull(screen.page().sheet)
    }

    @Test fun backClosesDenialAndRestoredDenialYieldsToAnActualGrant() {
        completeOnboarding()
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        screen.action("permission.allow", "")
        val (code, names) = host.requests.single()
        assertTrue(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        denialSheet(R.string.permission_required_message)
        val beforeGrant = screen.saveState()
        assertTrue(screen.back())
        assertNull(screen.page().sheet)
        assertEquals(listOf("home"), host.routes.snapshot())
        assertTrue(host.settings.isEmpty())
        screen.close()
        app.grantPermissions(RECORD_AUDIO)
        screen = home().apply { restoreState(beforeGrant); start() }
        assertNull(screen.page().sheet)
        assertTrue(item("home.select.one").checked)
        assertRecorderUnavailableAfterGrant()
    }

    @Test
    @Config(application = ReverbApplication::class)
    fun deniedSheetBlocksActivityNavigationAndDirectDispatchWithoutWindowAuthority() {
        completeOnboarding()
        app.denyPermissions(RECORD_AUDIO)
        screen.start()
        screen.action("permission.allow", "")
        val (code, names) = host.requests.single()
        assertTrue(screen.permissionsResult(code, names.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        val sheet = denialSheet(R.string.permission_required_message)
        val main = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = main.get()
            val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
            assertEquals(listOf("home"), routes.snapshot())
            // Supply the real denied page at the renderer publication boundary on the host JVM.
            val denied = screen.page()
            ReflectionHelpers.setField(activity, "presented", denied)
            for (id in listOf("nav:incidents", "nav:settings", "nav:library", "nav:back") +
                sheet.actions.map { it.id }) {
                assertFalse(id, activity.dispatchNativeAction(id, ""))
                assertSame(denied, ReflectionHelpers.getField<NativePage>(activity, "presented"))
                assertEquals(listOf("home"), routes.snapshot())
            }
        } finally {
            main.pause().stop().destroy()
        }
    }

    @Test @Config(sdk = [28]) fun storageDenialAfterMicrophoneGrantSurvivesRecreationAndAllowsOneReview() {
        completeOnboarding()
        app.denyPermissions(RECORD_AUDIO, WRITE_EXTERNAL_STORAGE)
        screen.start()
        screen.action("permission.allow", "")
        val (micCode, mic) = host.requests.single()
        assertEquals(listOf(RECORD_AUDIO), mic)
        app.grantPermissions(RECORD_AUDIO)
        assertTrue(screen.permissionsResult(micCode, mic.toTypedArray(), intArrayOf(PERMISSION_GRANTED)))
        assertNull(screen.page().sheet)
        screen.action("permission.allow", "")
        val (code, storage) = host.requests.last()
        assertEquals(listOf(WRITE_EXTERNAL_STORAGE), storage)
        assertTrue(screen.permissionsResult(code, storage.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        assertFalse(screen.permissionsResult(code, storage.toTypedArray(), intArrayOf(PERMISSION_DENIED)))
        denialSheet(R.string.storage_permission_required_message)
        val saved = screen.saveState()
        screen.close()
        screen = home().apply { restoreState(saved); start() }
        val sheet = denialSheet(R.string.storage_permission_required_message)
        val allow = sheet.actions.last().id
        screen.action(allow, "")
        screen.action(allow, "")
        val (review, intent) = host.settings.single()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:" + host.activity.packageName, intent.dataString)
        assertNull(screen.page().sheet)
        assertEquals(2, host.requests.size)
        assertEquals(0, controller.get().recorderBindAttempts)
        app.grantPermissions(WRITE_EXTERNAL_STORAGE)
        assertTrue(screen.activityResult(review, Activity.RESULT_CANCELED, null))
        assertFalse(screen.activityResult(review, Activity.RESULT_CANCELED, null))
        assertNull(screen.page().sheet)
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
