package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import app.smallthingz.reverb.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SettingsPublicationEnvironmentShadow::class])
class SettingsTileEditorPublicationTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val recorderIntent get() = Intent(app, ReverbService::class.java)

    @Before fun registerRecorderBinding() {
        val binder = Robolectric.buildService(ReverbService::class.java).get().BackgroundRecorderBinder()
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(
            recorderIntent, ComponentName(app, ReverbService::class.java), binder)
    }

    @After fun clearRecorderBinding() {
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(recorderIntent, null, null)
    }

    private class Fixture(savedTileEditor: List<Any>? = null) : AutoCloseable {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
        val activity = controller.get()
        private val root = FrameLayout(activity).also { activity.setContentView(it) }
        // Keep storage scans and capacity work parked. This suite exercises synchronous publication.
        private val scope = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        })
        val settingsOwner = NativeSettingsOwner(activity, root, activity.lifecycle, scope, true,
            savedTileEditor = savedTileEditor, isPanelActive = { true }, onThemePreview = {}, releaseInputFocus = {},
            launchDirectory = { error("Unexpected picker") }, onBack = { error("Unexpected parent navigation") })
        val screen = settingsTestScreen(activity, settingsOwner)
        private fun inputs() = NativeQuickTilesInputs(settingsOwner.state.active,
            settingsOwner.state.interactionReady && !settingsOwner.state.persisting,
            settingsOwner.tileCapacityDraftReady(), settingsOwner.state.editRevision)
        val tiles = NativeQuickSettingsTilesOwner(activity, activity.lifecycle, scope, settingsOwner.quickTileEditorState,
            inputs(), settingsOwner::tileActionAdmission, settingsOwner::tileActionRevision,
            settingsOwner::tileDraftAdmission, settingsOwner::tileDraftRevision)
        init {
            NativeSettingsScreen::class.java.getDeclaredField("tiles").apply { isAccessible = true }.set(screen, tiles)
            if (savedTileEditor == null) hydrate()
            tiles.start { screen.page() }
            settingsOwner.start { tiles.bind(inputs()); screen.page() }
            if (savedTileEditor == null) assertNotNull(settingsOwner.tileActionAdmission())
        }
        fun hydrate() {
            val baseline = resolveNativeSettingsRestoredDraft(SettingsUiDraft.normalized(SettingsSnapshot()),
                listOf(InputRouteMode.AUTO))
            runBlocking {
                assertEquals(SettingsDraftHydrationResult.APPLIED, settingsOwner.draft.hydrate(
                    readDurable = { SettingsDraftBaseline(baseline, null) }, restoreFields = { it }))
            }
        }
        fun invalidate() { tiles.bind(inputs()); screen.page() }
        fun item(id: String) = screen.page().items.single { it.id == id }
        override fun close() {
            try { screen.close() } finally { scope.cancel(); controller.pause().stop().destroy() }
        }
    }

    private fun exercise(block: Fixture.(NativeQuickSettingsTilesOwner) -> Unit) = Fixture().use { fixture ->
        val snapshot = fixture.settingsOwner.snapshot
        val revision = fixture.settingsOwner.state.editRevision
        fixture.block(fixture.tiles)
        assertEquals(snapshot, fixture.settingsOwner.snapshot)
        assertEquals(revision, fixture.settingsOwner.state.editRevision)
    }

    @Test fun parentBackClosesCreationWithoutParentDraftChangeOrExternalEvent() = exercise { tiles ->
        tiles.openCreation()
        val original = requireNotNull(tiles.inline)
        repeat(20) {
            invalidate()
            assertSame(original, tiles.inline)
            assertTrue(item("tile.cancel").enabled)
        }
        assertTrue(screen.back())
        assertNull(tiles.inline)
        assertFalse(tiles.editorState.editorOpen)
        assertNotNull(item("tile.create"))
        assertFalse(screen.page().items.any { it.id == "tile.cancel" })
    }

    @Test fun parentBackClosesDeleteAndPendingRestoration() {
        exercise { tiles ->
            val option = QuickSaveTileOption(2, "a".repeat(32), ReverbService.BufferSlot.LOOPING, 2, QuickSaveUnit.MINUTES)
            tiles.editorState.deleting = QuickSettingsTileDeleteTarget(option, settingsOwner.state.editRevision)
            settingsOwner.childInteractionChanged()
            assertNotNull(screen.page().sheet)
            assertTrue(screen.back())
            assertNull(tiles.editorState.deleting)
            assertNull(screen.page().sheet)
        }

        Fixture(QuickSettingsTileEditorTarget().saveDraft()).use { pending ->
            val state = pending.tiles.editorState
            assertTrue(state.editorOpen)
            assertNull(state.target)
            assertTrue(pending.screen.back())
            assertFalse("Back must cancel the pending child before hydration", state.editorOpen)
            assertTrue(pending.settingsOwner.saveTileEditor().isEmpty())
            pending.hydrate()
            assertNull(state.target)
            assertNull(pending.tiles.inline)
            assertNotNull(pending.item("tile.create"))
        }
    }

    @Test fun acceptedMutationDoesNotCloseOrRebindUnchangedEditor() = exercise { tiles ->
        tiles.openCreation()
        val inline = requireNotNull(tiles.inline)
        inline.target.busy = true
        assertTrue(screen.back())
        assertSame(inline, tiles.inline)
        assertFalse(item("tile.cancel").enabled)
        inline.target.busy = false
        assertTrue(screen.back())
        assertNull(tiles.inline)
        assertNotNull(item("tile.create"))
    }

    @Test fun childDraftEditsStayChildOwnedButReplacingEditorRebinds() = exercise { tiles ->
        tiles.openCreation()
        val original = requireNotNull(tiles.inline)
        val alternate = ReverbService.BufferSlot.entries.single { it != original.target.buffer }
        screen.action("tile.buffer.$alternate", "")
        assertEquals(alternate, original.target.buffer)
        original.target.seconds = 120
        settingsOwner.childInteractionChanged()
        assertSame(original, tiles.inline)
        assertTrue(item("tile.buffer.$alternate").checked)
        assertEquals(original.target.saveDraft(), settingsOwner.saveTileEditor())
        val replacement = QuickSettingsTileEditorTarget()
        tiles.editorState.target = replacement
        settingsOwner.childInteractionChanged()
        val current = requireNotNull(tiles.inline)
        assertNotSame(original, current)
        assertSame(replacement, current.target)
        original.dismiss()
        assertSame(current, tiles.inline)
        invalidate()
        assertSame(current, tiles.inline)
    }
}
