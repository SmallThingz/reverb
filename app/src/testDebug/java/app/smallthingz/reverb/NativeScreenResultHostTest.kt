package app.smallthingz.reverb

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeScreenResultHostTest {
    private class Registry : ActivityResultRegistry() {
        var lastCode = -1
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                     input: I, options: ActivityOptionsCompat?) {
            lastCode = requestCode
        }
    }

    private fun Registry.state() = Bundle().also(this::onSaveInstanceState)

    private fun Bundle.mappings(): Map<String, Int> =
        getStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS").orEmpty()
            .zip(getIntegerArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_RCS").orEmpty()).toMap()

    @Test fun completedRawPermissionAndPickerRequestsReleaseTheirRegistryMappings() {
        val registry = Registry()
        val peer = registry.register("unrelated", RequestMultiplePermissions()) {}
        peer.launch(arrayOf("unrelated-permission"))
        val baseline = registry.state()
        val received = mutableListOf<Int>()
        val screen = object : NativeScreen {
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
        val screen = object : NativeScreen {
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
        val screen = object : NativeScreen {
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
            object : NativeScreen {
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
}
