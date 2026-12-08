package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreen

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
import org.robolectric.util.ReflectionHelpers.ClassParameter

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

    /** Android clears its in-flight flag here, before ComponentActivity forwards the result to AndroidX. */
    private fun finishPermission(activity: Activity, code: Int, deniedName: String? = permission) {
        assertTrue(ReflectionHelpers.getField<Boolean>(activity, "mHasCurrentPermissionsRequest"))
        val frameworkData = deniedName?.let {
            Intent().putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", arrayOf(it))
                .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", intArrayOf(PERMISSION_DENIED))
        }
        ReflectionHelpers.callInstanceMethod<Void?>(activity, "dispatchRequestPermissionsResult",
            ClassParameter.from(Int::class.javaPrimitiveType!!, code),
            ClassParameter.from(Intent::class.java, frameworkData))
        assertFalse(ReflectionHelpers.getField<Boolean>(activity, "mHasCurrentPermissionsRequest"))
    }

    private fun nativePermissionKey(activity: MainActivity, code: Int): String {
        val registry = Bundle().also(activity.activityResultRegistry::onSaveInstanceState)
        val keys = requireNotNull(registry.getStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS"))
        val codes = requireNotNull(registry.getIntegerArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_RCS"))
        val key = keys.zip(codes).single { (_, registeredCode) -> registeredCode == code }.first
        assertTrue(key.startsWith("native-request-v1/home/PERMISSION/1/"))
        assertTrue(key in registry.getStringArrayList("KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS").orEmpty())
        return key
    }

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
                finishPermission(old, request.requestCode)
                assertEquals(1, old.deliveries)
            }
            c.pause().stop()
            if (parkDenied) {
                finishPermission(old, request.requestCode)
                assertEquals(0, old.deliveries)
            }
            val state = Bundle().apply {
                putBoolean(historicalFlag, true)
                putBundle("native_main_saveable", Bundle())
                c.saveInstanceState(this)
            }
            assertEquals(!historicalOnly && !parkDenied, state.getBoolean("android:hasCurrentPermissionsRequest"))
            return Released(parcel(state), request.requestCode)
        } finally { c.destroy() }
    }

    private fun restored(state: Bundle, beforeStart: (MainActivity) -> Unit = {}, check: (MainActivity) -> Unit): Bundle {
        val c = Robolectric.buildActivity(MainActivity::class.java).create(state)
        val activity = c.get()
        var started = false
        try {
            beforeStart(activity)
            c.start()
            started = true
            c.restoreInstanceState(state).resume()
            check(activity)
            return parcel(Bundle().also { c.pause().saveInstanceState(it) })
        } finally {
            if (activity.lifecycle.currentState == Lifecycle.State.RESUMED) c.pause()
            if (started) c.stop()
            c.destroy()
        }
    }

    private fun page(activity: MainActivity): NativePage {
        ReflectionHelpers.getField<Runnable>(activity, "renderFrame").run()
        assertEquals("home", activity.nativeScreenRoute())
        return requireNotNull(activity.nativeScreenPage())
    }

    private fun state(activity: MainActivity): Bundle {
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen<NativePage>>>(activity, "owners")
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
            finishPermission(it, old.code)
            assertDeniedOnce(it, old.code)
        }
    }

    @Test fun cancellationAndEmptyResultRetireOnlyOldRequestAndPermitANewNativeRequest() {
        for ((code, data) in listOf(Activity.RESULT_CANCELED to denied(), Activity.RESULT_OK to Intent(),
                Activity.RESULT_OK to denied(WRITE_EXTERNAL_STORAGE))) {
            val old = released()
            restored(old.state, beforeStart = { activity ->
                assertEquals(listOf(permission), outstanding(activity))
                finishPermission(activity, old.code, deniedName = null)
                // ComponentActivity normalizes platform cancellation to RESULT_OK with empty arrays.
                // Exercise each exact raw legacy envelope in that parked slot before START replays it.
                val registry = Bundle().also(activity.activityResultRegistry::onSaveInstanceState)
                assertTrue(requireNotNull(registry.getBundle("KEY_COMPONENT_ACTIVITY_PENDING_RESULT")).containsKey("activity_rq#0"))
                assertTrue(activity.activityResultRegistry.dispatchResult(old.code, code, data))
                assertEquals(listOf(permission), outstanding(activity))
            }) { activity ->
                assertTrue(outstanding(activity).isEmpty())
                assertNull(page(activity).sheet)
                assertTrue(page(activity).items.single { it.id == "permission.allow" }.enabled)
                assertTrue(activity.dispatchNativeAction("permission.allow", ""))
                val fresh = requireNotNull(shadowOf(activity).lastRequestedPermission)
                assertNotEquals(old.code, fresh.requestCode)
                assertArrayEquals(arrayOf(permission), fresh.requestedPermissions)
                nativePermissionKey(activity, fresh.requestCode)
                activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied())
                assertNull(page(activity).sheet)
                assertEquals(permission, state(activity).getString("pendingPermission"))
                finishPermission(activity, fresh.requestCode)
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
            finishPermission(activity, old.code)
            assertNull(page(activity).sheet)
            assertTrue(outstanding(activity).isEmpty())
        }
    }

    @Test fun staleSavedLegacyOwnershipCannotBlockRetryOrConsumeRestoredNativeRequest() {
        val old = released()
        val native = restored(old.state) { activity ->
            finishPermission(activity, old.code, deniedName = null)
            assertTrue(outstanding(activity).isEmpty())
        }
        assertFalse(native.getBoolean("android:hasCurrentPermissionsRequest"))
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
            assertEquals(permission, state(activity).getString("pendingPermission"))
        }
        val request = requireNotNull(retry.getStringArrayList("android_native_pending_requests")).single()
        assertTrue(request.startsWith("native-request-v1/home/PERMISSION/1/"))
        assertTrue(retry.getBoolean("android:hasCurrentPermissionsRequest"))
        requireNotNull(retry.getBundle(NATIVE_SCREEN_STATES)?.getBundle("home"))
            .putStringArrayList("releasedOutstanding", arrayListOf(permission))
        restored(parcel(retry)) { activity ->
            assertTrue(outstanding(activity).isEmpty())
            assertEquals(request, nativePermissionKey(activity, freshCode))
            assertEquals(permission, state(activity).getString("pendingPermission"))
            activity.activityResultRegistry.dispatchResult(old.code, Activity.RESULT_OK, denied())
            assertNull(page(activity).sheet)
            assertEquals(permission, state(activity).getString("pendingPermission"))
            finishPermission(activity, freshCode)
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
