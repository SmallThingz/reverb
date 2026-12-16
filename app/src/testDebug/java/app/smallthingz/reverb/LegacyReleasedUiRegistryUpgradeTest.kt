@file:Suppress("DEPRECATION", "UNCHECKED_CAST")

package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import app.smallthingz.reverb.nativeui.NativeLibrarySavedScrollPosition
import app.smallthingz.reverb.nativeui.SettingsListSavedPosition
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LegacyReleasedUiRegistryUpgradeTest {
    @Test fun competingPickerAndMalformedNestedScrollSurviveImportAndNativeResave() {
        val keys = Released012SavedUiKeys
        val oldPicker = listOf(true, false, false, "content://synthetic/tree/pending")
        val competingKey = "released-launcher"
        val linked = UUID.fromString("f3cb8ed6-7dd1-47d8-ab62-3f0bd8ee4a82")
        val aboutKey = "SaveableStateRegistry:Dialog:$linked"
        val otherDialog = "SaveableStateRegistry:Dialog:9de5ad8f-db61-476d-902e-277703bebc20"
        val legacy = Bundle().apply {
            window(keys.SETTINGS, listOf(-3, 17), oldPicker, null, null, competingKey)
            window(keys.LIBRARY_LIST, listOf(7L, 19)) // Invalid Int slot, independent of Empty.
            window(keys.LIBRARY_EMPTY, 0)
            window(keys.ABOUT_ID, linked)
            window("unrecognized-provider", "remain", null, 27)
        }
        val about = Bundle().apply { window(keys.ABOUT_SCROLL, "not an Int") }
        val oldState = Registry(null).use { source ->
            source.savedStateRegistry.registerSavedStateProvider(keys.ROOT_REGISTRY) { legacy }
            source.savedStateRegistry.registerSavedStateProvider(aboutKey) { about }
            source.savedStateRegistry.registerSavedStateProvider(otherDialog) {
                Bundle().apply { window(keys.ABOUT_SCROLL, 31) }
            }
            // Seed the exact public registry nesting and Parcelable transport, never a mock Map.
            parcel(source.save())
        }
        val imported = Registry(oldState).use { target ->
            val restored = restoreReleased012SavedUi(target.savedStateRegistry,
                null, false, "already-native-launcher", true, true, null, true)
            val main = checkNotNull(restored.main)
            assertEquals(SettingsListSavedPosition(-3, 17), main.settingsPosition)
            assertEquals(NativeLibrarySavedScrollPosition(emptyScrollPosition = 0), main.libraryPosition)
            assertNull(main.directoryPicker)
            assertNull(main.aboutScrollPosition)
            assertEquals("already-native-launcher", restored.directoryResultKey)
            assertEquals(listOf(keys.LIBRARY_LIST to 0, keys.ABOUT_SCROLL to 0),
                restored.rejections.map { it.key to it.slot })
            assertEquals(listOf(null, oldPicker, null, null, competingKey), restored.remainingGroups[keys.SETTINGS])
            assertTrue(restored.remainingAboutGroups.isEmpty())
            // Simulate the first native save after reader admission, including actual Bundle encoding.
            NativeMainScreenSavedState.fromBundle(parcel(main.toBundle())) to parcel(target.save())
        }
        Registry(imported.second).use { inspection ->
            val registry = inspection.savedStateRegistry
            val restored = restoreReleased012SavedUi(registry,
                imported.first, true, "already-native-launcher", true, true, null, true)
            assertSame(imported.first, restored.main)
            assertTrue(restored.rejections.isEmpty())
            assertTrue(restored.remainingGroups.isEmpty())
            val savedAgain = parcel(inspection.save())
            Registry(savedAgain).use { final ->
                val root = checkNotNull(final.savedStateRegistry.consumeRestoredStateForKey(keys.ROOT_REGISTRY))
                assertEquals(listOf(null, oldPicker, null, null, competingKey), root.get(keys.SETTINGS))
                assertEquals(listOf(listOf(7L, 19)), root.get(keys.LIBRARY_LIST))
                assertFalse(root.containsKey(keys.LIBRARY_EMPTY))
                assertEquals(listOf(linked), root.get(keys.ABOUT_ID))
                assertEquals(listOf("remain", null, 27), root.get("unrecognized-provider"))
                val linkedAbout = final.savedStateRegistry.consumeRestoredStateForKey(aboutKey)
                val untouched = final.savedStateRegistry.consumeRestoredStateForKey(otherDialog)
                assertEquals(listOf("not an Int"), linkedAbout?.get(keys.ABOUT_SCROLL))
                assertEquals(listOf(31), untouched?.get(keys.ABOUT_SCROLL))
            }
        }
    }

    private class Registry(restored: Bundle?) : SavedStateRegistryOwner, AutoCloseable {
        private val events = LifecycleRegistry(this)
        private val controller = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = events
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

        init {
            controller.performAttach()
            controller.performRestore(restored)
            events.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }

        fun save(): Bundle = Bundle().also(controller::performSave)
        override fun close() { events.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY) }
    }

    private fun Bundle.window(key: String, vararg values: Any?) {
        putParcelableArrayList(key, ArrayList(values.toList()) as ArrayList<Parcelable?>)
    }

    private fun parcel(bundle: Bundle): Bundle {
        val written = Parcel.obtain()
        val read = Parcel.obtain()
        try {
            written.writeBundle(bundle)
            val bytes = written.marshall()
            read.unmarshall(bytes, 0, bytes.size)
            read.setDataPosition(0)
            return checkNotNull(read.readBundle(javaClass.classLoader))
        } finally {
            read.recycle()
            written.recycle()
        }
    }
}
