package app.smallthingz.reverb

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
        val routes = NativeRouteStack(false, migratedNativeRoutes(saved, states))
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
        val routes = NativeRouteStack(false, migratedNativeRoutes(saved, states))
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
        registerMigratedDirectoryResult(registry, settings) { received.add(it) }?.unregister()
        registerMigratedDirectoryResult(registry, settings) { received.add(it) }?.unregister()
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
            assertEquals(listOf("home", "settings"), migratedNativeRoutes(saved, states))
        }
    }

    @Test fun brokenModernRoutesDoNotReopenStaleLegacyPanels() {
        val saved = Bundle().apply { putSerializable(NATIVE_ROUTES, arrayListOf("home", 42)) }
        val states = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "about")) }
        assertNull(migratedNativeRoutes(saved, states))
    }

    @Test fun modernEmptyStateSuppressesPreviousGeneration() {
        val saved = Bundle().apply {
            putBundle(NATIVE_SCREEN_STATES, Bundle())
            putStringArrayList(NATIVE_ROUTES, arrayListOf("home"))
            putBundle("native_main_saveable", Bundle().apply { putBoolean("settings", true) })
        }
        val states = migratedNativeScreenStates(Owner().savedStateRegistry, saved)
        assertTrue(requireNotNull(states).isEmpty)
        assertEquals(listOf("home"), migratedNativeRoutes(saved, states))
    }
}
