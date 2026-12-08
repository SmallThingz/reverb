package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SettingsDirectoryPickerState
import app.smallthingz.nativecomponents.reverb.Released012SavedUiKeys
import app.smallthingz.nativecomponents.reverb.EntryPolicy.restoreRoutes
import android.app.Application
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import java.util.UUID
import androidx.compose.runtime.ParcelableSnapshotMutableIntState
import androidx.compose.runtime.ParcelableSnapshotMutableState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@org.robolectric.annotation.Config(sdk = [35], application = Application::class)
@RunWith(RobolectricTestRunner::class)
class NativeSavedStateMigrationTest {
    private class Owner(saved: Bundle? = null) : SavedStateRegistryOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
        private val controller = SavedStateRegistryController.create(this)
        override val savedStateRegistry get() = controller.savedStateRegistry

        init {
            controller.performAttach()
            controller.performRestore(saved)
        }

        fun save() = Bundle().also(controller::performSave)
    }

    @Test fun releasedPanelFlagsRetainLibraryAsIncidentsCaller() {
        val old = Owner()
        old.savedStateRegistry.registerSavedStateProvider(Released012SavedUiKeys.ROOT_REGISTRY) {
            Bundle().apply {
                putParcelableArrayList(Released012SavedUiKeys.MAIN, arrayListOf(
                    ParcelableSnapshotMutableState(false, 1), null,
                    ParcelableSnapshotMutableState(false, 1), ParcelableSnapshotMutableState(true, 1),
                    ParcelableSnapshotMutableState(true, 1)))
            }
        }
        val saved = old.save()
        val next = Owner(saved)
        val states = migratedNativeScreenStates(next.savedStateRegistry, saved)
        val routes = restoreRoutes(false, saved, states)
        assertEquals("incidents", routes.current)
        assertTrue(routes.back())
        assertEquals("library", routes.current)
    }

    @Test fun keepsSettingsTransactionAndAboutWithCaller() {
        val saved = Bundle().apply {
            putString("native_settings_directory_result_key", "original-launcher")
            putBundle("native_main_saveable", Bundle().apply {
                putBoolean("library", true)
                putBoolean("settings", true)
                putBoolean("about", true)
                putSerializable("directory_picker", arrayListOf(true, false, true, "uri"))
                putInt("about_scroll", 42)
            })
        }
        val states = migratedNativeScreenStates(Owner().savedStateRegistry, saved)
        val settings = requireNotNull(states?.getBundle("settings"))
        assertEquals("original-launcher", settings.getString("native_settings_directory_result_key"))
        assertEquals(listOf(true, false, true, "uri"), settings.getSerializable("picker"))
        assertEquals(42, states?.getBundle("about")?.getInt("about_scroll"))
        val routes = restoreRoutes(false, saved, states)
        assertEquals(listOf("home", "library", "settings", "about"), routes.snapshot())
        assertTrue(routes.back())
        assertEquals("settings", routes.current)
    }

    @Test fun pendingDirectoryResultReplaysToOriginalLauncherOnce() {
        var launched = -1
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) {
                launched = requestCode
            }
        }
        val old = registry.register("original", ActivityResultContracts.OpenDocumentTree()) {
            fail("Original owner was destroyed")
        }
        old.launch(null)
        old.unregister()
        val uri = Uri.parse("content://test/tree/one")
        assertTrue(registry.dispatchResult(launched, Activity.RESULT_OK, Intent().setData(uri)))
        val settings = Bundle().apply {
            putString("native_settings_directory_result_key", "original")
            putSerializable("picker", arrayListOf(true, true, false, ""))
        }
        val received = mutableListOf<Uri?>()
        val handoff = restoredSettingsDirectoryPicker(settings, freshKey = "fresh")
        assertEquals("original", handoff.launcherKey)
        registerSettingsDirectoryResult(registry, handoff.launcherKey) { received.add(it) }.unregister()
        registerSettingsDirectoryResult(registry, handoff.launcherKey) { received.add(it) }.unregister()
        assertEquals(listOf(uri), received)
    }

    @Test fun parcelledReleasedSettingsRestoresOriginalKeyAndViewport() {
        val old = Owner()
        old.savedStateRegistry.registerSavedStateProvider("SaveableStateRegistry:-1") {
            Bundle().apply {
                putSerializable("-eyaoidljb495", arrayListOf(null, arrayListOf(true, true, false, ""),
                    "unconsumed", null, "released-key"))
                putSerializable("1gsfs1w2f79p1", arrayListOf(arrayListOf(2, .25f, 3),
                    ParcelableSnapshotMutableState(false, 1), null, null, null, null, null))
            }
        }
        val parcel = Parcel.obtain()
        val saved = try {
            parcel.writeBundle(old.save())
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(javaClass.classLoader))
        } finally {
            parcel.recycle()
        }
        val next = Owner(saved)
        val states = requireNotNull(migratedNativeScreenStates(next.savedStateRegistry, saved))
        val settings = requireNotNull(states.getBundle("settings"))
        assertEquals("storage", settings.getString("section"))
        assertEquals("released-key", settings.getString("native_settings_directory_result_key"))
        assertEquals(listOf(true, true, false, ""), settings.getSerializable("picker"))
        val onboarding = requireNotNull(states.getBundle("onboarding"))
        assertEquals(2, onboarding.getInt("step"))
        assertEquals(false, onboarding.getBundle("native_onboarding_draft")?.get("one_shot"))
        val resaved = next.save()
        val again = Owner(resaved)
        val remainder = again.savedStateRegistry.consumeRestoredStateForKey("SaveableStateRegistry:-1")
        assertEquals(listOf(null, null, "unconsumed", null, null), remainder?.get("-eyaoidljb495"))
    }

    @Test fun malformedOrOrphanedPickerDoesNotBlockRestOfRestoration() {
        for (picker in listOf(arrayListOf(true), arrayListOf(1, true, false, ""),
            arrayListOf(true, true, false, ""))) {
            val saved = Bundle().apply {
                putBundle("native_main_saveable", Bundle().apply {
                    putBoolean("settings", true)
                    putSerializable("directory_picker", picker)
                })
            }
            val states = migratedNativeScreenStates(Owner().savedStateRegistry, saved)
            assertNull(states?.getBundle("settings")?.getSerializable("picker"))
            assertEquals(listOf("home", "settings"), restoreRoutes(false, saved, states).snapshot())
        }
    }

    @Test fun brokenModernRoutesDoNotReopenStaleLegacyPanels() {
        val saved = Bundle().apply { putSerializable(NATIVE_ROUTES, arrayListOf("home", 42)) }
        val states = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "about")) }
        assertEquals(listOf("home"), restoreRoutes(false, saved, states).snapshot())
    }

    private fun throughParcel(bundle: Bundle): Bundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(javaClass.classLoader))
        } finally {
            parcel.recycle()
        }
    }

    @Test fun captureEnumAndMutableIntArriveInHomeAndSettingsWireFormats() {
        for (slot in ReverbService.BufferSlot.entries) {
            val before = Owner()
            before.savedStateRegistry.registerSavedStateProvider("SaveableStateRegistry:-1") {
                Bundle().apply {
                    putParcelableArrayList("-x054okhhwefm", arrayListOf(ParcelableSnapshotMutableState(slot, 1)))
                    putParcelableArrayList("12yje4gxvitua", arrayListOf(
                        ParcelableSnapshotMutableState(true, 1), ParcelableSnapshotMutableIntState(slot.storageCode.toInt()),
                        null, null, null))
                }
            }
            val saved = throughParcel(before.save())
            val states = requireNotNull(migratedNativeScreenStates(Owner(saved).savedStateRegistry, saved))
            assertEquals(slot.storageCode, requireNotNull(states.getBundle("home")).get("buffer"))
            val settings = requireNotNull(states.getBundle("settings"))
            assertEquals(slot.storageCode.toInt(), settings.get("buffer_target"))
            assertEquals("retention", settings.getString("section"))
        }
    }

    @Test fun aboutScrollUsesExactDialogRegistryAndKeepsOtherWindowStateAcrossNextSave() {
        val id = UUID.randomUUID()
        val foreignKey = "SaveableStateRegistry:Dialog:${UUID.randomUUID()}"
        val before = Owner()
        before.savedStateRegistry.registerSavedStateProvider("SaveableStateRegistry:-1") {
            Bundle().apply {
                putSerializable("-eyaka9qcu04x", arrayListOf(id))
                putParcelableArrayList("12yje4gxvitua", arrayListOf(null, null,
                    ParcelableSnapshotMutableState(true, 1), null, ParcelableSnapshotMutableState(true, 1)))
            }
        }
        val key = "SaveableStateRegistry:Dialog:$id"
        for ((dialog, offset) in listOf(key to 157, foreignKey to 999)) {
            before.savedStateRegistry.registerSavedStateProvider(dialog) {
                Bundle().apply {
                    putIntegerArrayList("-10hrid7x1ppih", arrayListOf(offset))
                    putString("unrelated", dialog)
                }
            }
        }
        val saved = throughParcel(before.save())
        val next = Owner(saved)
        val states = requireNotNull(migratedNativeScreenStates(next.savedStateRegistry, saved))
        assertEquals(157, requireNotNull(states.getBundle("about")).getInt("about_scroll"))
        assertEquals(listOf("home", "library", "about"), restoreRoutes(false, saved, states).snapshot())
        val again = Owner(throughParcel(next.save())).savedStateRegistry
        val linked = requireNotNull(again.consumeRestoredStateForKey(key))
        assertEquals(key, linked.getString("unrelated"))
        assertFalse(linked.containsKey("-10hrid7x1ppih"))
        assertEquals(listOf(999), again.consumeRestoredStateForKey(foreignKey)?.getIntegerArrayList("-10hrid7x1ppih"))
    }

    @Test fun retiredPickerConsumesParkedResultWithoutChangingTheNextTransaction() {
        var code = -1
        fun registry() = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) { code = requestCode }
        }
        val old = registry()
        val launcher = old.register("old-picker", ActivityResultContracts.OpenDocumentTree()) { fail() }
        launcher.launch(null)
        val platformState = throughParcel(Bundle().also(old::onSaveInstanceState))
        launcher.unregister()

        val next = registry().also { it.onRestoreInstanceState(platformState) }
        assertTrue(next.dispatchResult(code, Activity.RESULT_OK, Intent().setData(Uri.parse("content://old/tree"))))
        val saved = Bundle().apply {
            putString("native_settings_directory_result_key", "old-picker")
            putBundle("native_main_saveable", Bundle().apply {
                putSerializable("directory_picker", arrayListOf(false, true, true, ""))
            })
        }
        val settings = requireNotNull(migratedNativeScreenStates(Owner().savedStateRegistry, saved)?.getBundle("settings"))
        val handoff = restoredSettingsDirectoryPicker(settings, freshKey = "fresh")
        assertEquals("old-picker", handoff.launcherKey)
        val picker = SettingsDirectoryPickerState.restore(requireNotNull(handoff.savedPicker))
        picker.setPanelActive(true)
        var deliveries = 0
        val registration = registerSettingsDirectoryResult(next, handoff.launcherKey) { uri ->
            deliveries++
            picker.receiveResult(uri?.toString())
        }
        registration.unregister()
        assertEquals(1, deliveries)
        assertNull(picker.takePendingResult(hydrated = true))
        assertTrue(picker.beginRequest())
    }

    @Test fun modernEmptyStateSuppressesPreviousGeneration() {
        val saved = Bundle().apply {
            putBundle(NATIVE_SCREEN_STATES, Bundle())
            putStringArrayList(NATIVE_ROUTES, arrayListOf("home"))
            putBundle("native_main_saveable", Bundle().apply { putBoolean("settings", true) })
        }
        val states = migratedNativeScreenStates(Owner().savedStateRegistry, saved)
        assertTrue(requireNotNull(states).isEmpty)
        assertEquals(listOf("home"), restoreRoutes(false, saved, states).snapshot())
    }

    @Test fun parcelledNativeMainFiltersLibraryRevealSlotsIndependentlyOfScrollPresence() {
        // The released bounds count UTF-16 code units, not code points or encoded bytes.
        val id = "🎙".repeat(8192)
        val token = "🎙".repeat(64)
        for (hasEmpty in listOf(false, true)) {
            val before = Owner()
            before.savedStateRegistry.registerSavedStateProvider("sibling") {
                Bundle().apply { putString("cursor", "untouched") }
            }
            val saved = throughParcel(before.save().apply {
                putBundle("native_main_saveable", Bundle().apply {
                    putIntArray("incidents_position", intArrayOf(3, 19))
                    putBundle("library_position", Bundle().apply {
                        putIntArray("list", if (hasEmpty) intArrayOf(7) else intArrayOf(0, 27))
                        if (hasEmpty) putInt("empty", 0)
                        putString("pending_reveal", if (hasEmpty) id else id + "x")
                        putString("cancelled_reveal_token", if (hasEmpty) token + "x" else token)
                    })
                })
            })
            val restored = Owner(saved)
            val states = requireNotNull(migratedNativeScreenStates(restored.savedStateRegistry, saved))
            val position = requireNotNull(states.getBundle("library")?.getBundle("library_position"))
            if (hasEmpty) {
                assertFalse(position.containsKey("list"))
                assertEquals(0, position.getInt("empty", -1))
                assertEquals(id, position.getString("pending_reveal"))
                assertFalse(position.containsKey("cancelled_reveal_token"))
            } else {
                assertArrayEquals(intArrayOf(0, 27), position.getIntArray("list"))
                assertFalse(position.containsKey("empty"))
                assertFalse(position.containsKey("pending_reveal"))
                assertEquals(token, position.getString("cancelled_reveal_token"))
            }
            assertArrayEquals(intArrayOf(3, 19), states.getBundle("incidents")?.getIntArray("incidents_position"))
            val next = Owner(throughParcel(restored.save()))
            assertEquals("untouched", next.savedStateRegistry.consumeRestoredStateForKey("sibling")?.getString("cursor"))
        }
    }

    @Test fun secondRegistrySaveDistinguishesMissingProviderSlotFromRejectedWrappedValue() {
        val root = "SaveableStateRegistry:-1"
        val main = "12yje4gxvitua"
        val capture = "-x054okhhwefm"
        val slot = ReverbService.BufferSlot.ONE_SHOT
        val ordinalLookalike = slot.storageCode.toInt()
        for (entry in listOf(null, ParcelableSnapshotMutableState(null, 1),
            ParcelableSnapshotMutableState(ordinalLookalike, 1), ParcelableSnapshotMutableState(slot, 1))) {
            val old = Owner()
            old.savedStateRegistry.registerSavedStateProvider(root) {
                Bundle().apply {
                    putParcelableArrayList(main, arrayListOf(null, null, null, null, ParcelableSnapshotMutableState(true, 1)))
                    putParcelableArrayList(capture, arrayListOf(entry))
                    putString("foreign-provider", "keep")
                }
            }
            val saved = throughParcel(old.save())
            val restored = Owner(saved)
            val screens = requireNotNull(migratedNativeScreenStates(restored.savedStateRegistry, saved))
            assertEquals(listOf("home", "library"), restoreRoutes(false, saved, screens).snapshot())
            if (entry?.savedValue === slot) {
                assertEquals(slot.storageCode, requireNotNull(screens.getBundle("home")).get("buffer"))
            } else assertNull(screens.getBundle("home"))

            val again = Owner(throughParcel(restored.save()))
            val remainder = requireNotNull(again.savedStateRegistry.consumeRestoredStateForKey(root))
            assertEquals("keep", remainder.getString("foreign-provider"))
            assertFalse(remainder.containsKey(main))
            if (entry == null || entry.savedValue === slot) {
                assertFalse(remainder.containsKey(capture))
            } else {
                val kept = requireNotNull(remainder.getParcelableArrayList<ParcelableSnapshotMutableState>(capture))
                assertEquals(entry.savedValue, requireNotNull(kept.single()).savedValue)
            }
        }
    }
}
