package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import app.smallthingz.nativecomponents.reverb.SettingsDirectoryPickerState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsDirectoryPickerHandoffTest {
    private val oldKey = "prior-launcher"
    private val freshKey = "fresh-launcher"
    private val parked = "content://synthetic/tree/parked"
    private val current = "content://synthetic/tree/current"

    private fun plan(saved: ArrayList<Any>, key: String? = oldKey) =
        restoredSettingsDirectoryPicker(Bundle().apply {
            putSerializable("picker", saved)
            putString("native_settings_directory_result_key", key)
        }, freshKey)

    @Test fun corruptAndOrphanedRequestsCannotShareNewSelectionWithParkedResult() {
        for (restored in listOf(
            plan(arrayListOf(true, true, "wrong-type", "")),
            plan(arrayListOf(true, true, false, ""), key = null),
        )) {
            assertNull(restored.savedPicker)
            assertEquals(freshKey, restored.launcherKey)
            val state = SettingsDirectoryPickerState(panelActive = true)
            // Synthetic keyed callbacks only. No registry registration, launch, URI access or grant.
            val callbacks = mapOf(restored.launcherKey to state::receiveResult)
            assertTrue(state.beginRequest())
            callbacks[oldKey]?.invoke(parked)
            assertTrue(state.acceptsResult)
            assertNull(state.takePendingResult(hydrated = true))
            callbacks.getValue(freshKey)(current)
            assertEquals(current, state.takePendingResult(hydrated = true))
            assertNull(state.takePendingResult(hydrated = true))
        }
    }

    @Test fun originalKeyBelongsOnlyToOutstandingIncludingRetiredDrain() {
        for (retired in listOf(false, true)) {
            val restored = plan(arrayListOf(!retired, true, retired, ""))
            assertEquals(oldKey, restored.launcherKey)
            val state = SettingsDirectoryPickerState.restore(requireNotNull(restored.savedPicker))
            state.setPanelActive(true)
            assertFalse(state.beginRequest())
            assertEquals(!retired, state.acceptsResult)
            state.receiveResult(parked)
            assertNull(state.takePendingResult(hydrated = false))
            assertEquals(if (retired) null else parked, state.takePendingResult(hydrated = true))
            assertNull(state.takePendingResult(hydrated = true))
            assertTrue(state.beginRequest())
        }
    }

    @Test fun alreadyDeliveredUriSurvivesUnderNewKeyWithoutAnotherAdmission() {
        for (retiredBit in listOf(false, true)) {
            val restored = plan(arrayListOf(true, false, retiredBit, parked))
            assertEquals(freshKey, restored.launcherKey)
            val state = SettingsDirectoryPickerState.restore(requireNotNull(restored.savedPicker))
            assertFalse(state.acceptsResult)
            assertFalse(state.beginRequest())
            state.receiveResult(current)
            assertNull(state.takePendingResult(hydrated = false))
            assertEquals(parked, state.takePendingResult(hydrated = true))
            assertNull(state.takePendingResult(hydrated = true))
        }
    }
}
