package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeReleasedScreenOwnerStateTest {
    private fun withHost(block: (NativeScreenHost) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            block(object : NativeScreenHost {
                override val activity = controller.get()
                override fun navigate(route: String) = error("Unexpected navigation")
                override fun invalidate() {}
                override fun previewTheme(mode: AppThemeMode?) {}
                override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
            })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun homeRestoresBothViewedBuffersAndRejectsUnknownSavedCodeBeforeServiceDelivery() = withHost { host ->
        val blob = NativeBlobBinding(host.activity)
        for (code in ReverbService.BufferSlot.entries.map { it.storageCode.toInt() } + listOf(-1, 256)) {
            val saved = Bundle().apply {
                putBundle("native_main_saveable", Bundle().apply { putInt("capture_buffer", code) })
            }
            val states = migratedNativeScreenStates(host.activity.savedStateRegistry, saved)
            NativeHomeScreen(host, blob).use { home ->
                states?.getBundle("home")?.let(home::restoreState)
                val restored = home.saveState()
                val slot = ReverbService.BufferSlot.fromStorageCode(code)
                if (slot == null) assertFalse(restored.containsKey("buffer"))
                else assertEquals(slot.storageCode, restored.get("buffer"))
            }
        }
    }

    @Test fun incidentIndexAndOffsetSurviveAnotherOwnerSaveBeforeFirstPlacement() = withHost { host ->
        val position = intArrayOf(7, 31)
        val saved = Bundle().apply {
            putBundle("native_main_saveable", Bundle().apply {
                putBoolean("incidents", true)
                putIntArray("incidents_position", position)
            })
        }
        val states = requireNotNull(migratedNativeScreenStates(host.activity.savedStateRegistry, saved))
        val resaved = NativeIncidentsScreen(host).use { first ->
            first.restoreState(requireNotNull(states.getBundle("incidents")))
            first.saveState()
        }
        NativeIncidentsScreen(host).use { next ->
            next.restoreState(resaved)
            assertArrayEquals(position, next.saveState().getIntArray("incidents_position"))
        }
    }
}
