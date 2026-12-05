package app.smallthingz.reverb

import android.Manifest
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import app.smallthingz.nativecomponents.reverb.hasAllFilesAccess
import app.smallthingz.nativecomponents.reverb.hasRecordingAudioReadPermission
import app.smallthingz.nativecomponents.reverb.isIgnoringBatteryOptimizations
import app.smallthingz.nativecomponents.reverb.openAllFilesAccessReview
import app.smallthingz.nativecomponents.reverb.openBatteryOptimizationReview
import app.smallthingz.nativecomponents.reverb.openRecordingAudioAccessReview
import app.smallthingz.nativecomponents.reverb.recordingAudioReadPermission
import app.smallthingz.nativecomponents.reverb.supportsAllFilesAccess
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment

@Implements(Environment::class)
class AccessContractEnvironment : ShadowEnvironment() {
    companion object {
        var answer: () -> Boolean = { error("unexpected all-files query") }
        @JvmStatic @Implementation(minSdk = 30) fun isExternalStorageManager() = answer()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [AccessContractEnvironment::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class AccessSettingsDispatchContractTest {
    private class Marker : RuntimeException()
    private class Recording(val app: Application = RuntimeEnvironment.getApplication()) : ContextWrapper(app) {
        val sent = mutableListOf<Intent>()
        val permissions = mutableListOf<String>()
        var permission = PackageManager.PERMISSION_DENIED
        var power: Any? = null
        var powerQueries = 0
        var attempt: (Int) -> Unit = {}
        override fun getPackageName() = "test.relocated.privateapp"
        override fun getApplicationContext(): Context = error("must use the supplied context")
        override fun checkSelfPermission(permission: String): Int {
            permissions += permission
            return this.permission
        }
        override fun getSystemService(name: String): Any? {
            check(name == Context.POWER_SERVICE)
            powerQueries++
            return power
        }
        override fun startActivity(intent: Intent) {
            sent += intent
            attempt(sent.size)
        }
        fun checkPlan(vararg actions: String) {
            assertEquals(actions.toList(), sent.map { it.action })
            for (i in sent) {
                val detail = i.action == "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL"
                val scoped = detail || i.action in listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                assertEquals(if (scoped) "package:$packageName" else null, i.dataString)
                assertNull(i.component)
                assertNull(i.`package`)
                assertEquals(0, i.flags)
                assertEquals(if (detail) setOf("package_name", "packageName") else emptySet<String>(),
                    i.extras?.keySet().orEmpty())
                if (detail) for (key in listOf("package_name", "packageName")) assertEquals(packageName, i.getStringExtra(key))
            }
        }
    }

    @Test fun requestsOnlyTheCurrentGrantAndDoesNotProbeGrantsToLaunchSettings() {
        val c = Recording()
        var calls = 0
        AccessContractEnvironment.answer = { ++calls == 2 }
        try {
            assertTrue(supportsAllFilesAccess())
            assertFalse(hasAllFilesAccess())
            assertTrue(hasAllFilesAccess())
            AccessContractEnvironment.answer = { calls++; throw ArrayIndexOutOfBoundsException() }
            assertFalse(hasAllFilesAccess())
            val marker = Marker()
            AccessContractEnvironment.answer = { calls++; throw marker }
            assertSame(marker, assertThrows(Marker::class.java) { hasAllFilesAccess() })
            assertEquals(Manifest.permission.READ_MEDIA_AUDIO, recordingAudioReadPermission())
            assertFalse(hasRecordingAudioReadPermission(c))
            c.permission = PackageManager.PERMISSION_GRANTED
            assertTrue(hasRecordingAudioReadPermission(c))
            assertTrue(openAllFilesAccessReview(c))
            c.checkPlan(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            assertEquals(4, calls)
            assertEquals(List(2) { Manifest.permission.READ_MEDIA_AUDIO }, c.permissions)
            assertEquals(0, c.powerQueries)
        } finally { AccessContractEnvironment.answer = { error("unexpected all-files query") } }
    }

    @Test @Config(sdk = [28]) fun unsupportedStorageDoesNotQueryOrLaunch() {
        val c = Recording()
        assertFalse(supportsAllFilesAccess())
        assertFalse(hasAllFilesAccess())
        assertFalse(openAllFilesAccessReview(c))
        assertNull(recordingAudioReadPermission())
        assertTrue(hasRecordingAudioReadPermission(c))
        assertTrue(c.permissions.isEmpty())
        c.checkPlan()
    }

    @Test @Config(sdk = [30]) fun preTiramisuChecksExternalStoragePermission() {
        val c = Recording()
        assertEquals(Manifest.permission.READ_EXTERNAL_STORAGE, recordingAudioReadPermission())
        assertFalse(hasRecordingAudioReadPermission(c))
        assertEquals(listOf(Manifest.permission.READ_EXTERNAL_STORAGE), c.permissions)
    }

    @Test fun storageOnlyCatchesUnavailableOrDeniedAndStopsAtFirstSuccess() {
        val a = Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
        val b = Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
        for (first in listOf(ActivityNotFoundException(), SecurityException())) {
            val c = Recording()
            c.attempt = { if (it == 1) throw first }
            assertTrue(openAllFilesAccessReview(c))
            c.checkPlan(a, b)
            c.sent.clear()
            c.attempt = { throw first }
            assertFalse(openAllFilesAccessReview(c))
            c.checkPlan(a, b)
            c.sent.clear()
            assertFalse(openRecordingAudioAccessReview(c))
            c.checkPlan(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        }
        val c = Recording()
        assertTrue(openRecordingAudioAccessReview(c))
        c.checkPlan(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        val marker = Marker()
        c.attempt = { throw marker }
        c.sent.clear()
        assertSame(marker, assertThrows(Marker::class.java) { openAllFilesAccessReview(c) })
        c.checkPlan(a)
        c.sent.clear()
        assertSame(marker, assertThrows(Marker::class.java) { openRecordingAudioAccessReview(c) })
        c.checkPlan(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }

    @Test fun batteryUsesSuppliedPackageAndStopsExactlyAtAcceptedPage() {
        val c = Recording()
        val pm = checkNotNull(c.app.getSystemService(PowerManager::class.java))
        c.power = pm
        val shadow = shadowOf(pm)
        val previous = pm.isIgnoringBatteryOptimizations(c.packageName)
        try {
            for (exempt in listOf(false, true)) {
                shadow.setIgnoringBatteryOptimizations(c.packageName, exempt)
                assertEquals(exempt, isIgnoringBatteryOptimizations(c))
                val plan = listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_BATTERY_SAVER_SETTINGS
                ).drop(if (exempt) 1 else 0)
                for (stop in 1..plan.size + 1) {
                    c.sent.clear()
                    val before = c.powerQueries
                    c.attempt = { if (it < stop) throw Marker() }
                    assertEquals(stop <= plan.size, openBatteryOptimizationReview(c))
                    c.checkPlan(*plan.take(stop).toTypedArray())
                    assertEquals(before + 1, c.powerQueries)
                }
            }
        } finally { shadow.setIgnoringBatteryOptimizations(c.packageName, previous) }
        c.power = null
        assertFalse(isIgnoringBatteryOptimizations(c))
        c.power = Any()
        assertFalse(isIgnoringBatteryOptimizations(c))
        assertTrue(c.permissions.isEmpty())
    }
}
