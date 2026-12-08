package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeScreenResultHost
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeScreenResultHostTest {
    private class Registry : ActivityResultRegistry() {
        var lastCode = -1
        var failNextLaunch = false
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                     input: I, options: ActivityOptionsCompat?) {
            lastCode = requestCode
            if (input is IntentSenderRequest) assertTrue(contract is StartIntentSenderForResult)
            if (failNextLaunch) {
                failNextLaunch = false
                throw ActivityNotFoundException("Synthetic consent launch failure")
            }
        }
    }

    private fun Registry.state() = Bundle().also(this::onSaveInstanceState)

    private fun Bundle.mappings(): Map<String, Int> =
        getStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS").orEmpty()
            .zip(getIntegerArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_RCS").orEmpty()).toMap()

    private fun deletionHost(registry: Registry) =
        NativeScreenResultHost(registry, NativeRouteStack(false, null), null) { error("Consent reached a screen") }

    private fun syntheticConsentRequest(): IntentSenderRequest {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent("test.reverb.SYNTHETIC_CONSENT").setPackage(app.packageName)
        val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return IntentSenderRequest.Builder(pending.intentSender).build()
    }

    private fun assertConsentState(saved: Bundle, active: Map<String, Int>, parked: Set<String> = emptySet()) {
        assertEquals(active, saved.mappings())
        assertEquals(active.keys.toList(), saved.getStringArrayList("KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS"))
        assertEquals(parked, requireNotNull(saved.getBundle("KEY_COMPONENT_ACTIVITY_PENDING_RESULT")).keySet())
    }

    @Test fun repeatedRawDeletionConsentResultsReturnToBaselineAtSaveAndIdle() {
        val registry = Registry()
        val peer = registry.register("unrelated", RequestMultiplePermissions()) {}
        peer.launch(arrayOf("unrelated-permission"))
        val baseline = mapOf("unrelated" to registry.lastCode)
        val sender = syntheticConsentRequest()
        var deliveries = 0
        try {
            deletionHost(registry).use { host ->
                repeat(32) { index ->
                    val token = "token-$index"
                    val outcome = if (index % 2 == 0) Activity.RESULT_CANCELED else Activity.RESULT_OK
                    host.registerDeletionConsent(token) { result ->
                        assertEquals(outcome, result.resultCode)
                        assertEquals(token, result.data?.getStringExtra("marker"))
                        deliveries++
                        if (index == 16) {
                            host.snapshot()
                            assertConsentState(registry.state(), baseline)
                        }
                    }.launch(sender)
                    val code = registry.lastCode
                    assertTrue(registry.dispatchResult(code, outcome, Intent().putExtra("marker", token)))
                    assertEquals(index + 1, deliveries)
                    if (index == 2) {
                        // A duplicate raw result can arrive before the posted unregister runs.
                        registry.dispatchResult(code, Activity.RESULT_OK, Intent("stale-duplicate"))
                        assertEquals(index + 1, deliveries)
                    }
                    if (index % 2 == 0) host.snapshot() else shadowOf(Looper.getMainLooper()).idle()
                    val saved = registry.state()
                    assertConsentState(saved, baseline)
                    assertFalse(registry.dispatchResult(code, outcome, null))
                    if (index == 0) {
                        assertConsentState(Registry().apply { onRestoreInstanceState(saved) }.state(), baseline)
                    }
                }
            }
        } finally {
            peer.unregister()
        }
    }

    @Test fun parkedDeletionConsentReplaysOnceAndCannotConsumeItsSuccessorAfterRecreation() {
        val sender = syntheticConsentRequest()
        val first = Registry()
        val saved = deletionHost(first).use { host ->
            host.registerDeletionConsent("first") { fail("Retired owner received consent") }.launch(sender)
            host.snapshot()
            first.state()
        }
        val oldCode = first.lastCode
        val oldKey = "recording_delete_first"
        assertConsentState(saved, mapOf(oldKey to oldCode))
        assertFalse(first.dispatchResult(oldCode, Activity.RESULT_OK, Intent("retired")))

        val restored = Registry().apply { onRestoreInstanceState(saved) }
        assertTrue(restored.dispatchResult(oldCode, Activity.RESULT_OK, Intent("first-result")))
        assertConsentState(restored.state(), mapOf(oldKey to oldCode), setOf(oldKey))
        val received = mutableListOf<String>()
        val nextKey = "recording_delete_second"
        val secondSave = deletionHost(restored).use { host ->
            host.registerDeletionConsent("first") { result ->
                assertEquals(Activity.RESULT_OK, result.resultCode)
                assertEquals("first-result", result.data?.action)
                received += "first"
                host.registerDeletionConsent("second") { fail("Successor completed before second restore") }.launch(sender)
            }
            assertEquals(listOf("first"), received)
            host.snapshot()
            assertFalse(restored.dispatchResult(oldCode, Activity.RESULT_CANCELED, null))
            restored.state().also { assertConsentState(it, mapOf(nextKey to restored.lastCode)) }
        }

        val nextCode = restored.lastCode
        val again = Registry().apply { onRestoreInstanceState(secondSave) }
        deletionHost(again).use { host ->
            host.registerDeletionConsent("second") { result ->
                assertEquals(Activity.RESULT_CANCELED, result.resultCode)
                assertEquals("second-result", result.data?.action)
                received += "second"
            }
            assertFalse(again.dispatchResult(oldCode, Activity.RESULT_OK, Intent("stale-first")))
            assertTrue(again.dispatchResult(nextCode, Activity.RESULT_CANCELED, Intent("second-result")))
            host.snapshot()
            assertFalse(again.dispatchResult(nextCode, Activity.RESULT_OK, null))
            assertEquals(listOf("first", "second"), received)
            assertConsentState(again.state(), emptyMap())
        }
    }

    @Test fun abandoningFailedDeletionConsentLeavesAnotherTokenRoutable() {
        val registry = Registry()
        val sender = syntheticConsentRequest()
        deletionHost(registry).use { host ->
            val failed = host.registerDeletionConsent("failed") { fail("Failed launch delivered consent") }
            registry.failNextLaunch = true
            assertThrows(ActivityNotFoundException::class.java) { failed.launch(sender) }
            val failedCode = registry.lastCode
            host.abandonDeletionConsent("failed")
            assertConsentState(registry.state(), emptyMap())

            var deliveries = 0
            host.registerDeletionConsent("live") { result ->
                assertEquals(Activity.RESULT_OK, result.resultCode)
                deliveries++
            }.launch(sender)
            val liveCode = registry.lastCode
            host.abandonDeletionConsent("failed")
            assertFalse(registry.dispatchResult(failedCode, Activity.RESULT_OK, null))
            assertConsentState(registry.state(), mapOf("recording_delete_live" to liveCode))
            assertTrue(registry.dispatchResult(liveCode, Activity.RESULT_OK, null))
            assertEquals(1, deliveries)
            host.snapshot()
            assertConsentState(registry.state(), emptyMap())
        }
    }

    @Test fun completedRawPermissionAndPickerRequestsReleaseTheirRegistryMappings() {
        val registry = Registry()
        val peer = registry.register("unrelated", RequestMultiplePermissions()) {}
        peer.launch(arrayOf("unrelated-permission"))
        val baseline = registry.state()
        val received = mutableListOf<Int>()
        val screen = object : NativeScreen<NativePage> {
            override fun page(): NativePage = error("Unexpected render")
            override fun action(id: String, value: String) = error("Unexpected action")
            override fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean =
                received.add(requestCode)
            override fun permissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean =
                received.add(requestCode)
        }
        val host = NativeScreenResultHost(registry, NativeRouteStack(false, null), null) { screen }
        try {
            val caller = host.caller("home")
            repeat(32) { i ->
                if (i % 2 == 0) host.requestPermissions(caller, i, arrayOf("microphone"))
                else host.launchPicker(caller, i, Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
                assertTrue(registry.dispatchResult(registry.lastCode, Activity.RESULT_CANCELED, null))
                assertEquals((0..i).toList(), received)
                if (i == 15) {
                    // MainActivity snapshots requests immediately before ComponentActivity saves its registry.
                    assertTrue(host.snapshot().isEmpty())
                    val saved = registry.state()
                    assertEquals(baseline.mappings(), saved.mappings())
                    assertEquals(baseline.mappings(), Registry().apply { onRestoreInstanceState(saved) }.state().mappings())
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(baseline.mappings(), registry.state().mappings())
            assertEquals(listOf("unrelated"), registry.state().getStringArrayList("KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS"))
            assertTrue(host.snapshot().isEmpty())
            host.requestPermissions(caller, 32, arrayOf("microphone"))
            host.close()
            assertFalse(registry.dispatchResult(registry.lastCode, Activity.RESULT_OK, Intent()))
            assertTrue(requireNotNull(registry.state().getBundle("KEY_COMPONENT_ACTIVITY_PENDING_RESULT")).isEmpty)
            assertEquals(baseline.mappings(), registry.state().mappings())
            assertEquals(32, received.size)
        } finally {
            host.close()
            peer.unregister()
        }
    }

    @Test fun reentrantSaveKeepsOnlyTheReplacementAndCloseDropsItsLateResult() {
        val registry = Registry()
        val delivered = mutableListOf<Int>()
        lateinit var host: NativeScreenResultHost
        val screen = object : NativeScreen<NativePage> {
            override fun page(): NativePage = error("Unexpected render")
            override fun action(id: String, value: String) = error("Unexpected action")
            override fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
                delivered += requestCode
                val oldCode = registry.lastCode
                host.launchPicker(host.caller("home"), 2, Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
                val survivor = host.snapshot().single()
                val saved = registry.state()
                assertEquals(mapOf(survivor to registry.lastCode), saved.mappings())
                assertEquals(listOf(survivor), saved.getStringArrayList("KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS"))
                assertFalse(registry.dispatchResult(oldCode, Activity.RESULT_OK, Intent()))
                return true
            }
        }
        host = NativeScreenResultHost(registry, NativeRouteStack(false, null), null) { screen }
        try {
            host.launchPicker(host.caller("home"), 1, Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
            assertTrue(registry.dispatchResult(registry.lastCode, Activity.RESULT_OK, Intent()))
            assertEquals(listOf(1), delivered)
            host.close()
            assertFalse(registry.dispatchResult(registry.lastCode, Activity.RESULT_OK, Intent()))
            assertTrue(registry.state().mappings().isEmpty())
        } finally {
            host.close()
        }
    }

    @Test
    fun latePickerAfterLibraryReopensCannotConsumeItsReplacementRequest() {
        val routes = NativeRouteStack(false, listOf("home", "library"))
        val registry = Registry()
        val received = mutableListOf<String?>()
        val screen = object : NativeScreen<NativePage> {
            override fun page(): NativePage = error("Result delivery rendered Library")
            override fun action(id: String, value: String) = error("Unexpected action")
            override fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
                assertEquals(9, requestCode)
                received += data?.dataString
                return true
            }
        }
        val host = NativeScreenResultHost(registry, routes, null) { route ->
            assertEquals("library", route)
            screen
        }
        try {
            val old = host.caller("library")
            host.launchPicker(old, 9, Intent(Intent.ACTION_OPEN_DOCUMENT))
            val firstCode = registry.lastCode
            var oldResultArrived = false
            Handler(Looper.getMainLooper()).postDelayed({
                oldResultArrived = true
                assertFalse(registry.dispatchResult(firstCode, Activity.RESULT_OK,
                    Intent().setData(Uri.parse("content://docs/old"))))
            }, 100)
            assertTrue(routes.navigate("settings"))
            host.retireRemoved()
            assertTrue(routes.openSavedRecordingLibrary())
            host.retireRemoved()
            val fresh = host.caller("library")
            assertNotSame(old, fresh)
            host.launchPicker(fresh, 9, Intent(Intent.ACTION_OPEN_DOCUMENT))
            val freshCode = registry.lastCode
            assertNotEquals(firstCode, freshCode)
            val expected = host.snapshot()
            assertEquals(1, expected.size)
            assertFalse(oldResultArrived)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertTrue(oldResultArrived)
            assertTrue(received.isEmpty())
            assertEquals(expected, host.snapshot())
            assertTrue(registry.dispatchResult(freshCode, Activity.RESULT_OK, Intent().setData(Uri.parse("content://docs/new"))))
            assertEquals(listOf("content://docs/new"), received)
            assertTrue(host.snapshot().isEmpty())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(registry.state().mappings().isEmpty())
            assertTrue(requireNotNull(registry.state().getBundle("KEY_COMPONENT_ACTIVITY_PENDING_RESULT")).isEmpty)
        } finally {
            host.close()
        }
    }

    @Test fun overlappingCodesReplayToOriginalScreensAfterRegistryRecreation() {
        val routes = NativeRouteStack(false, listOf("home", "settings"))
        val registry = Registry()
        val before = NativeScreenResultHost(registry, routes, null) { error("Retired owner received a result") }
        before.launchPicker(before.caller("settings"), 7, Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        val picker = registry.lastCode
        routes.navigate("library")
        before.requestPermissions(before.caller("library"), 7, arrayOf("microphone"))
        val permission = registry.lastCode
        assertNotEquals(picker, permission)
        routes.navigate("about")
        val requests = before.snapshot()
        val saved = Bundle().also(registry::onSaveInstanceState)
        before.close()

        val restored = Registry().apply { onRestoreInstanceState(saved) }
        val directory = Uri.parse("content://documents/tree/recordings")
        assertTrue(restored.dispatchResult(picker, Activity.RESULT_OK, Intent().setData(directory)))
        val received = mutableListOf<String>()
        val after = NativeScreenResultHost(restored, NativeRouteStack(false, routes.snapshot()), requests) { route ->
            object : NativeScreen<NativePage> {
                override fun page(): NativePage = error("Hidden screen rendered")
                override fun action(id: String, value: String) = error("Unexpected action")
                override fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
                    assertEquals(Activity.RESULT_OK, resultCode)
                    assertEquals(directory, data?.data)
                    received += "$route:picker:$requestCode"
                    return true
                }
                override fun permissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean {
                    assertEquals(listOf("microphone"), permissions.toList())
                    assertArrayEquals(intArrayOf(PackageManager.PERMISSION_GRANTED), results)
                    received += "$route:permission:$requestCode"
                    return true
                }
            }
        }
        after.restoreRegistrations()
        assertEquals(listOf("settings:picker:7"), received)
        assertEquals(listOf(permission), restored.state().mappings().values.toList())
        val granted = Intent().putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf("microphone"))
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertTrue(restored.dispatchResult(permission, Activity.RESULT_OK, granted))
        after.restoreRegistrations()
        restored.dispatchResult(permission, Activity.RESULT_OK, granted)
        assertEquals(listOf("settings:picker:7", "library:permission:7"), received)
        assertTrue(after.snapshot().isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(restored.state().mappings().isEmpty())
        assertTrue(requireNotNull(restored.state().getBundle("KEY_COMPONENT_ACTIVITY_PENDING_RESULT")).isEmpty)
        after.close()
    }

    @Test fun nestedRestoreOfParkedSameCodePermissionsKeepsTheHiddenCallersSuccessor() {
        val routes = NativeRouteStack(false, listOf("home", "settings"))
        val first = Registry()
        val code = -7
        val keys: List<String>
        val settingsCode: Int
        val libraryCode: Int
        val saved: Bundle
        NativeScreenResultHost(first, routes, null) { error("Retired caller") }.use { host ->
            host.requestPermissions(host.caller("settings"), code, arrayOf("first"))
            settingsCode = first.lastCode
            assertTrue(routes.navigate("library"))
            host.requestPermissions(host.caller("library"), code, arrayOf("second"))
            libraryCode = first.lastCode
            assertTrue(routes.navigate("about"))
            keys = host.snapshot()
            saved = first.state()
        }

        val registry = Registry().apply { onRestoreInstanceState(saved) }
        fun raw(name: String, grant: Int) = Intent()
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(name))
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(grant))
        val yes = PackageManager.PERMISSION_GRANTED
        val no = PackageManager.PERMISSION_DENIED
        // Reverse parking order; registration order, not arrival order, drives replay.
        assertTrue(registry.dispatchResult(libraryCode, Activity.RESULT_OK, raw("second", yes)))
        assertTrue(registry.dispatchResult(settingsCode, Activity.RESULT_OK, raw("first", no)))
        val calls = mutableListOf<String>()
        lateinit var after: NativeScreenResultHost
        after = NativeScreenResultHost(registry, NativeRouteStack(false, routes.snapshot()), keys) { route ->
            object : NativeScreen<NativePage> {
                override fun page(): NativePage = error("Unexpected render")
                override fun action(id: String, value: String) = error("Unexpected action")
                override fun permissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean {
                    assertEquals(code, requestCode)
                    val name = permissions.single()
                    calls += "$route:$name:${results.single()}"
                    if (name == "first") {
                        after.requestPermissions(after.caller("settings"), code, arrayOf("fresh"))
                        after.restoreRegistrations()
                        assertEquals(listOf("settings:first:$no", "library:second:$yes"), calls)
                    }
                    return true
                }
            }
        }
        after.use { host ->
            host.restoreRegistrations()
            val survivor = host.snapshot().single()
            val freshCode = registry.lastCode
            assertFalse(survivor in keys)
            assertEquals(mapOf(survivor to freshCode), registry.state().mappings())
            assertFalse(registry.dispatchResult(settingsCode, Activity.RESULT_OK, raw("late-first", yes)))
            assertFalse(registry.dispatchResult(libraryCode, Activity.RESULT_OK, raw("late-second", no)))
            assertTrue(registry.dispatchResult(freshCode, Activity.RESULT_OK, raw("fresh", yes)))
            assertEquals(listOf("settings:first:$no", "library:second:$yes", "settings:fresh:$yes"), calls)
            assertTrue(host.snapshot().isEmpty())
            assertConsentState(registry.state(), emptyMap())
        }
    }
}
