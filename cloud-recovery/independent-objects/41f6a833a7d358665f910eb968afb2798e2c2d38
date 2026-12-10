package app.smallthingz.reverb

import android.app.Application
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import kotlin.coroutines.CoroutineContext

/** Published Settings rows and their actual action closures. Surface pixels run in the companion device suite. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SettingsPublicationEnvironmentShadow::class])
class NativeSettingsForegroundCoverageTest {
    internal class Fixture : AutoCloseable {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        private val context = activity.get()
        private val root = object : FrameLayout(context) {
            override fun hasWindowFocus() = true
        }.also { context.setContentView(it) }
        // Only the durable reads are replaced. No background permission or storage work is started.
        private val parked = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        })
        val owner = NativeSettingsOwner(context, root, context.lifecycle, parked, true,
            isPanelActive = { true }, onThemePreview = {}, releaseInputFocus = {},
            launchDirectory = { error("Unexpected picker") }, onBack = {})
        val screen = settingsTestScreen(context, owner)
        fun hydrate() = runBlocking {
            val values = resolveNativeSettingsRestoredDraft(SettingsUiDraft.normalized(SettingsSnapshot(
                quickSaveEnabled = true, quickSaveSeconds = 30, autoStartAfterRestart = false
            )), listOf(InputRouteMode.AUTO))
            assertEquals(SettingsDraftHydrationResult.APPLIED, owner.draft.hydrate(
                readDurable = { SettingsDraftBaseline(values, null) }, restoreFields = { it }))
        }
        fun rows() = screen.page().items
        fun row(id: String) = rows().single { it.id == id }
        override fun close() {
            try { screen.close() } finally { parked.cancel(); activity.pause().stop().destroy() }
        }
    }

    @Test fun recordingEndsWithNotificationAndSingleAutoStartBeforeTiles() = Fixture().use { f ->
        f.hydrate()
        val ids = f.rows().map { it.id }
        val start = ids.indexOf("quick.save")
        assertTrue(start >= 0)
        assertEquals(listOf("quick.save", "quick.duration", "restart.auto", "tiles.title"), ids.subList(start, start + 4))
        assertEquals(1, ids.count { it == "restart.auto" })
        assertEquals("toggle", f.row("restart.auto").kind)
        assertEquals(listOf("theme", "choice.mode", "audio.title", "tiles.title", "storage.title"),
            f.rows().filter { it.kind == "heading" }.map { it.id }.filterNot { it.startsWith("restart.") })
    }

    @Test fun notificationRebindRemovesOnlyDurationAndKeepsSingleRecordingOwner() = Fixture().use { f ->
        f.hydrate()
        val before = f.rows()
        f.screen.action("quick.save", "")
        val after = f.rows()
        assertFalse(f.owner.snapshot.quickSaveEnabled)
        val recordingIds = before.dropWhile { it.id != "audio.title" }.takeWhile { it.id != "tiles.title" }.map { it.id }
        assertEquals(recordingIds - "quick.duration",
            after.dropWhile { it.id != "audio.title" }.takeWhile { it.id != "tiles.title" }.map { it.id })
        assertEquals(before.single { it.id == "restart.auto" }, after.single { it.id == "restart.auto" })
        assertEquals(before.filter { it.id.startsWith("tile.") }, after.filter { it.id.startsWith("tile.") })
    }

    @Test fun movedAutoStartRejectsLoadingAndPreviousActivation() = Fixture().use { f ->
        f.hydrate()
        val old = f.owner.state.activation
        f.rows() // Retain the published form while the owner reacquires its activation.
        f.owner.setActive(false)
        f.owner.setActive(true)
        f.screen.action("restart.auto", "")
        assertFalse(f.owner.autoStartPermissionPending)
        f.hydrate()
        assertNotSame(old, f.owner.state.activation)
        assertFalse(f.owner.acceptsInput(old))
        val before = f.owner.autoStartChoice
        val revision = AutoStartAfterRestart.policy.revision()
        f.screen.action("restart.auto", "")
        assertEquals(before, f.owner.autoStartChoice)
        assertEquals(revision, AutoStartAfterRestart.policy.revision())
    }

    @Test fun pendingPermissionPublishesCheckedCopyAndAllowsCancellationWithoutSaving() = Fixture().use { f ->
        ShadowSettings.setCanDrawOverlays(false)
        f.hydrate()
        f.owner.start {}
        val revision = AutoStartAfterRestart.policy.revision()
        assertTrue(f.row("restart.auto").enabled)
        f.screen.action("restart.auto", "")
        val pending = f.row("restart.auto")
        assertTrue(f.owner.autoStartPermissionPending)
        assertTrue(pending.checked)
        assertTrue("A pending enable must still accept OFF", pending.enabled)
        assertEquals(f.activity.get().getString(R.string.auto_start_permission_pending), pending.value)
        f.screen.action("restart.auto", "")
        assertFalse(f.owner.autoStartPermissionPending)
        assertFalse(f.owner.autoStartChoice.saving)
        f.activity.pause()
        ShadowSettings.setCanDrawOverlays(true)
        f.activity.resume()
        assertFalse("Late permission grant must not re-enable the opted-out draft", f.owner.snapshot.autoStartAfterRestart)
        assertFalse(f.owner.state.hasUnsavedChanges)
        assertEquals(revision, AutoStartAfterRestart.policy.revision())
    }
}
