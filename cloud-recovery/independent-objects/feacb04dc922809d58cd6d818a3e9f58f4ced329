package app.smallthingz.reverb.nativeui

import android.app.Application
import app.smallthingz.reverb.NativeSettingsForegroundCoverageTest.Fixture
import app.smallthingz.reverb.QuickSettingsTileEditorTarget
import app.smallthingz.reverb.R
import app.smallthingz.reverb.SettingsPublicationEnvironmentShadow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SettingsPublicationEnvironmentShadow::class])
class NativeSettingsTopBarGeometryTest {
    @Test fun doneEnabledTracksEverySourcePendingOwnerButNavigationRemainsIndependent() = Fixture().use { f ->
        f.hydrate()
        fun toolbar(dirty: Boolean, done: Boolean) {
            val page = f.screen.page()
            val navigation = page.items.first()
            assertEquals(f.activity.get().getString(R.string.settings_title), page.title)
            assertEquals(if (dirty) "undo" else "nav:back", navigation.id)
            assertEquals(f.activity.get().getString(if (dirty) R.string.undo else R.string.back), navigation.label)
            assertTrue(navigation.enabled)
            val save = page.items[1]
            assertEquals("save", save.id)
            assertEquals(f.activity.get().getString(R.string.done), save.label)
            assertEquals(done, save.enabled)
        }

        toolbar(dirty = false, done = false)
        f.screen.action("quick.duration", "31")
        toolbar(dirty = true, done = true)

        val attempt = requireNotNull(f.owner.draft.beginPersistence())
        toolbar(dirty = true, done = false)
        f.owner.draft.finishPersistence(attempt)
        toolbar(dirty = true, done = true)

        // Stand in for the microphone's active sample; exercise the real owner's gate and page.
        val calibration = f.owner.calibration
        val running = calibration.javaClass.getDeclaredField("running").apply { isAccessible = true }
        running.setBoolean(calibration, true)
        try { toolbar(dirty = true, done = false) } finally { running.setBoolean(calibration, false) }
        toolbar(dirty = true, done = true)

        f.owner.quickTileEditorState.target = QuickSettingsTileEditorTarget()
        toolbar(dirty = true, done = false)
        assertTrue(f.owner.quickTileEditorState.closeEditor())
        toolbar(dirty = true, done = true)

        val duration = f.owner.notificationDurationInteraction.begin()
        toolbar(dirty = true, done = false)
        f.owner.notificationDurationInteraction.end(duration)
        toolbar(dirty = true, done = true)
    }
}
