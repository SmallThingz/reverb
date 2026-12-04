package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_DENIED
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.lifecycle.Lifecycle
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Reproduce the four field registrations of the released Activity, including the two
 * optional permission slots. AndroidX allocates and saves its own request codes. */
class ReleasedHomePermissionActivity : ComponentActivity() {
    var deliveries = 0
    private val launchers = List(4) { registerForActivityResult(RequestPermission()) { deliveries++ } }

    fun launchRequired(permission: String) {
        launchers[if (permission == RECORD_AUDIO) 0 else 1].launch(permission)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeActivityReleasedPermissionReplayTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val permission get() = if (Build.VERSION.SDK_INT == 28) WRITE_EXTERNAL_STORAGE else RECORD_AUDIO
    private val historicalFlag get() = if (permission == RECORD_AUDIO) "microphone_permission_requested" else "storage_permission_requested"
    private lateinit var onboardingShown: DurablePreferenceValueSnapshot
    private val originalGrants = mutableMapOf<String, Boolean>()

    @Before fun completeOnboarding() {
        val prefs = getRecorderPreferences(app)
        onboardingShown = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
        for (name in setOf(RECORD_AUDIO, permission)) {
            originalGrants[name] = app.checkSelfPermission(name) == PERMISSION_GRANTED
            if (name == permission) shadowOf(app).denyPermissions(name) else shadowOf(app).grantPermissions(name)
        }
    }

    @After fun restoreConfiguration() {
        for ((name, granted) in originalGrants) {
            if (granted) shadowOf(app).grantPermissions(name) else shadowOf(app).denyPermissions(name)
        }
        assertTrue(getRecorderPreferences(app).edit()
            .restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboardingShown).commit())
    }

    private fun denied(name: String = permission) = Intent()
        .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(name))
        .putExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(PERMISSION_DENIED))

    private fun parcel(state: Bundle): Bundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(state)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(javaClass.classLoader))
        } finally { parcel.recycle() }
    }

    private data class Released(val state: Bundle, val code: Int)

    private fun released(parkDenied: Boolean = false, historicalOnly: Boolean = false): Released {
        val c = Robolectric.buildActivity(ReleasedHomePermissionActivity::class.java).create().start().resume()
        val old = c.get()
        try {
            old.launchRequired(permission)
            val request = requireNotNull(shadowOf(old).lastRequestedPermission)
            assertArrayEquals(arrayOf(permission), request.requestedPermissions)
            if (historicalOnly) {
                assertTrue(old.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, denied()))
                assertEquals(1, old.deliveries)
            }
            c.pause().stop()
            if (parkDenied) {
                assertTrue(old.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, denied()))
                assertEquals(0, old.deliveries)
            }
            val state = Bundle().apply {
                putBoolean(historicalFlag, true)
                putBundle("native_main_saveable", Bundle())
                c.saveInstanceState(this)
            }
            return Released(parcel(state), request.requestCode)
        } finally { c.destroy() }
    }

    private fun restored(state: Bundle, check: (MainActivity) -> Unit): Bundle {
        val c = Robolectric.buildActivity(MainActivity::class.java).create(state).start().restoreInstanceState(state).resume()
        val activity = c.get()
        try {
            check(activity)
            return parcel(Bundle().also { c.pause().saveInstanceState(it) })
        } finally {
            if (activity.lifecycle.currentState == Lifecycle.State.RESUMED) c.pause()
            c.stop().destroy()
        }
    }

    private fun page(activity: MainActivity): NativePage {
        ReflectionHelpers.getField<Runnable>(activity, "renderFrame").run()
        assertEquals("home", activity.nativeScreenRoute())
        return requireNotNull(activity.nativeScreenPage())
    }

    private fun state(activity: MainActivity): Bundle {
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen>>(activity, "owners")
        return requireNotNull(owners.getValue("home").saveState())
    }

    private fun outstanding(activity: MainActivity) = state(activity).getStringArrayList("releasedOutstanding").orEmpty()

    private fun assertDeniedOnce(activity: MainActivity, oldCode: Int) {
        val sheet = requireNotNull(page(activity).sheet) { "No denial sheet for the released Home request" }
        val message = if (permission == RECORD_AUDIO) R.string.permission_required_message else R.string.storage_permission_required_message
        assertEquals(activity.getString(message), sheet.message)
        assertEquals("permission.close", sheet.dismissId)
        assertTrue(outstanding(activity).isEmpty())
        activity.onBackPressedDispatcher.onBackPressed()
        assertNull(page(activity).sheet)
        activity.activityResultRegistry.dispatchResult(oldCode, Activity.RESULT_OK, denied())
        assertNull(page(activity).sheet)
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun microphoneDenialParkedBeforeRegistrationReplaysOnceOnHome() {
        val old = released(parkDenied = true)
        val saved = restored(old.state) { assertDeniedOnce(it, old.code) }
        restored(saved) { assertNull(page(it).sheet); assertTrue(outstanding(it).isEmpty()) }
    }

    @Test @Config(sdk = [28]) fun storageDenialArrivingAfterSecondRecreationUsesOriginalRequestCode() {
        val old = released()
        val saved = restored(old.state) {
            assertNull(page(it).sheet)
            assertEquals(listOf(WRITE_EXTERNAL_STORAGE), outstanding(it))
            assertNull(shadowOf(it).lastRequestedPermission)
        }
        restored(saved) {
            assertEquals(listOf(WRITE_EXTERNAL_STORAGE), outstanding(it))
            assertTrue(it.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied()))
            assertDeniedOnce(it, old.code)
        }
    }

    @Test fun cancellationAndEmptyResultRetireOnlyOldRequestAndPermitANewNativeRequest() {
        for ((code, data) in listOf(Activity.RESULT_CANCELED to denied(), Activity.RESULT_OK to Intent(),
                Activity.RESULT_OK to denied(WRITE_EXTERNAL_STORAGE))) {
            val old = released()
            restored(old.state) { activity ->
                assertEquals(listOf(permission), outstanding(activity))
                assertTrue(activity.activityResultRegistry.dispatchResult(old.code, code, data))
                assertTrue(outstanding(activity).isEmpty())
                assertNull(page(activity).sheet)
                assertTrue(activity.dispatchNativeAction("permission.allow", ""))
                val fresh = requireNotNull(shadowOf(activity).lastRequestedPermission)
                assertNotEquals(old.code, fresh.requestCode)
                assertArrayEquals(arrayOf(permission), fresh.requestedPermissions)
                activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied())
                assertNull(page(activity).sheet)
                assertEquals(permission, state(activity).getString("pendingPermission"))
                assertTrue(activity.activityResultRegistry.dispatchResult(fresh.requestCode, Activity.RESULT_OK, denied()))
                assertNotNull(page(activity).sheet)
                assertNull(state(activity).getString("pendingPermission"))
            }
        }
    }

    @Test fun effectiveGrantOverridesLateDenial() {
        val old = released()
        restored(old.state) { activity ->
            assertEquals(listOf(permission), outstanding(activity))
            shadowOf(app).grantPermissions(permission)
            assertTrue(activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied()))
            assertNull(page(activity).sheet)
            assertTrue(outstanding(activity).isEmpty())
        }
    }

    @Test fun staleSavedLegacyOwnershipCannotBlockRetryOrConsumeRestoredNativeRequest() {
        val old = released()
        val native = restored(old.state) { activity ->
            assertTrue(activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_CANCELED, null))
            assertTrue(outstanding(activity).isEmpty())
        }
        // Simulate only the stale Home field. The actual registry finished the old launch
        // and the remainder of this saved Activity state is its real native serialization.
        requireNotNull(native.getBundle(NATIVE_SCREEN_STATES)?.getBundle("home"))
            .putStringArrayList("releasedOutstanding", arrayListOf(permission))
        var freshCode = -1
        val retry = restored(parcel(native)) { activity ->
            assertTrue(outstanding(activity).isEmpty())
            assertTrue(page(activity).items.single { it.id == "permission.allow" }.enabled)
            assertTrue(activity.dispatchNativeAction("permission.allow", ""))
            freshCode = requireNotNull(shadowOf(activity).lastRequestedPermission).requestCode
            assertNotEquals(old.code, freshCode)
        }
        val request = requireNotNull(retry.getStringArrayList("android_native_pending_requests")).single()
        assertTrue(request.startsWith("native-request-v1/home/PERMISSION/1/"))
        requireNotNull(retry.getBundle(NATIVE_SCREEN_STATES)?.getBundle("home"))
            .putStringArrayList("releasedOutstanding", arrayListOf(permission))
        restored(parcel(retry)) { activity ->
            assertTrue(outstanding(activity).isEmpty())
            assertEquals(permission, state(activity).getString("pendingPermission"))
            activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied())
            assertNull(page(activity).sheet)
            assertEquals(permission, state(activity).getString("pendingPermission"))
            assertTrue(activity.activityResultRegistry.dispatchResult(freshCode, Activity.RESULT_OK, denied()))
            assertNotNull(page(activity).sheet)
            assertNull(state(activity).getString("pendingPermission"))
            assertNull(shadowOf(activity).lastRequestedPermission)
        }
    }

    @Test @Config(sdk = [28, 35]) fun completedHistoricalRequestAndRegisteredKeysDoNotRearmHome() {
        val old = released(historicalOnly = true)
        restored(old.state) { activity ->
            assertTrue(outstanding(activity).isEmpty())
            activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied())
            assertNull(page(activity).sheet)
            assertTrue(page(activity).items.single { it.id == "permission.allow" }.enabled)
            assertNull(shadowOf(activity).lastRequestedPermission)
        }
    }
}
