package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.NotificationDurationBinding
import androidx.activity.ComponentActivity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.Settings
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [JournalHostIoShadow::class, SettingsPublicationEnvironmentShadow::class],
)
class NativeSettingsAutoStartDraftTest {
    @Test fun editPublishesUndoAndDoneWithoutPersistingAndBothDiscardPathsRestoreBaseline() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            f.assertDraft(enabled = false, dirty = false)
            f.choose(true)
            f.assertDraft(enabled = true, dirty = true)
            assertNull(f.rawAutoStart)
            assertNull(AutoStartAfterRestart.admission(f.context))

            assertTrue(f.press("undo"))
            f.assertDraft(enabled = false, dirty = false)
            assertEquals(0, f.navigations)
            assertNull(f.rawAutoStart)

            f.choose(true)
            f.screen.back()
            assertEquals(0, f.navigations)
            f.assertDraft(enabled = true, dirty = true)
            f.screen.back()
            assertEquals(1, f.navigations)
            f.assertDraft(enabled = false, dirty = false)
            assertNull(f.rawAutoStart)
            assertNull(AutoStartAfterRestart.admission(f.context))
        }
    }

    @Test fun currentOverlayGrantCreatesARecreatableDraftAndOnlyDoneEnablesBoot() = runBlocking {
        Fixture(this, overlayGranted = false).use { f ->
            f.open()
            f.requestPermission()
            f.returnFromPermission(granted = true, focusedOnResume = false)
            assertFalse(f.owner.featureInputReady())
            f.assertDraft(enabled = true, dirty = true)
            assertNull(f.rawAutoStart)
            assertNull(AutoStartAfterRestart.admission(f.context))
            f.windowFocused = true

            val saved = f.owner.saveDraft()
            assertTrue(saved.isNotEmpty())
            f.open(saved)
            f.assertDraft(enabled = true, dirty = true)
            assertNull(f.rawAutoStart)
            f.clickDoneAndAwaitSuccess("restored Auto-start permission draft")
            f.assertDraft(enabled = true, dirty = false)
            assertEquals(true, f.rawAutoStart)
            assertNotNull(AutoStartAfterRestart.admission(f.context))
            assertEquals(1, f.navigations)
        }
    }

    @Test fun pendingOverlayEnableCanBeTurnedOffAndLateGrantCannotEnableBoot() = runBlocking {
        Fixture(this, overlayGranted = false).use { f ->
            f.open()
            f.requestPermission()
            val requests = f.context.overlayLaunches
            f.owner.autoStartChanged(f.owner.state.activation, true)
            assertEquals(requests, f.context.overlayLaunches)
            val pending = f.item("restart.auto")
            assertTrue(pending.checked)
            assertTrue(pending.enabled)
            assertEquals(f.context.getString(R.string.auto_start_permission_pending), pending.value)
            f.choose(false)
            assertFalse(f.owner.autoStartChoice.permissionPending)
            assertFalse(f.item("restart.auto").checked)
            f.returnFromPermission(granted = true)
            f.assertDraft(enabled = false, dirty = false)
            assertFalse(f.item("restart.auto").checked)
            assertEquals(requests, f.context.overlayLaunches)
            assertNull(f.rawAutoStart)
            assertNull(AutoStartAfterRestart.admission(f.context))
        }
    }

    @Test fun undoOfAnotherDirtyFieldAlsoRetiresPendingOverlayEnable() = runBlocking {
        Fixture(this, overlayGranted = false).use { f ->
            f.open()
            f.theme(AppThemeMode.DARK)
            f.requestPermission()
            assertTrue(f.owner.state.hasUnsavedChanges)
            assertFalse(f.item("save").enabled)
            assertTrue(f.press("undo"))
            f.assertDraft(enabled = false, dirty = false)
            assertFalse(f.owner.autoStartChoice.permissionPending)
            f.returnFromPermission(granted = true)
            f.assertDraft(enabled = false, dirty = false)
            assertNull(f.rawAutoStart)
            assertNull(AutoStartAfterRestart.admission(f.context))
        }
    }

    @Test fun overlayReturnCannotStageAfterHideOrRecreation() = runBlocking {
        for (recreate in listOf(false, true)) {
            Fixture(this, overlayGranted = false).use { f ->
                f.open()
                val retiredActivation = f.owner.state.activation
                f.requestPermission()
                if (recreate) {
                    f.open(f.owner.saveDraft())
                } else {
                    f.setActive(false)
                    f.setActive(true)
                    f.await { f.owner.state.interactionReady }
                }
                assertNotSame(retiredActivation, f.owner.state.activation)

                f.returnFromPermission(granted = true)
                f.owner.autoStartChanged(retiredActivation, true)
                f.assertDraft(enabled = false, dirty = false)
                assertFalse(f.owner.autoStartChoice.permissionPending)
                assertNull(f.rawAutoStart)
                assertNull(AutoStartAfterRestart.admission(f.context))
            }
        }
    }

    @Test fun failedDisablePreservesIssuedTokenAndFreshBootReadsWaitForRollback() = runBlocking {
        Fixture(this).use { f ->
            assertTrue(f.preferences.edit().putBoolean(AUTO_START_KEY, true).commit())
            f.open()
            val issued = requireNotNull(AutoStartAfterRestart.admission(f.context))
            f.choose(false)
            f.assertDraft(enabled = false, dirty = true)
            assertEquals(true, f.rawAutoStart)
            assertTrue(AutoStartAfterRestart.policy.currentAdmission(issued))

            f.holdSettingsCommit(succeeds = false).use { write ->
                f.clickDone()
                assertEquals(false, f.awaitAttemptedValue(write))
                assertFalse(f.item("save").enabled)
                assertTrue(AutoStartAfterRestart.policy.currentAdmission(issued))

                // The boot worker may wait for stable storage or return the committed token.
                val bootThread = CompletableDeferred<Thread>()
                val freshAdmission = async(Dispatchers.IO) {
                    bootThread.complete(Thread.currentThread())
                    AutoStartAfterRestart.admission(f.context)
                }
                try {
                    val thread = withTimeout(5_000) { bootThread.await() }
                    f.await { freshAdmission.isCompleted || thread.state == Thread.State.BLOCKED }
                    if (freshAdmission.isCompleted) assertEquals(issued, freshAdmission.await())
                } finally {
                    write.close()
                }
                assertEquals(issued, withTimeout(5_000) { freshAdmission.await() })
                f.awaitSave()
            }
            assertEquals(true, f.rawAutoStart)
            assertTrue(AutoStartAfterRestart.policy.currentAdmission(issued))
            assertEquals(0, f.navigations)
            f.assertDraft(enabled = false, dirty = true)

            f.clickDoneAndAwaitSuccess("Auto-start disable retry")
            assertEquals(false, f.rawAutoStart)
            assertFalse(AutoStartAfterRestart.policy.currentAdmission(issued))
            assertNull(AutoStartAfterRestart.admission(f.context))
            assertEquals(1, f.navigations)
        }
    }

    @Test fun failedEnableRestoresWrongTypedRawPreferenceAndKeepsDraftRetryable() = runBlocking {
        Fixture(this).use { f ->
            val original = "invalid legacy opt-in"
            assertTrue(f.preferences.edit().putString(AUTO_START_KEY, original).commit())
            f.open()
            assertNull(AutoStartAfterRestart.admission(f.context))
            f.choose(true)
            f.holdSettingsCommit(succeeds = false).use { write ->
                f.clickDone()
                assertEquals(true, f.awaitAttemptedValue(write))
                assertNull(AutoStartAfterRestart.policy.admission())
                write.close()
                f.awaitSave()
            }
            assertEquals(original, f.rawAutoStart)
            assertEquals(0, f.navigations)
            assertNull(AutoStartAfterRestart.admission(f.context))
            f.assertDraft(enabled = true, dirty = true)

            f.clickDoneAndAwaitSuccess("Auto-start enable retry")
            assertEquals(true, f.rawAutoStart)
            assertNotNull(AutoStartAfterRestart.admission(f.context))
        }
    }

    @Test fun restoringLegacyAndCurrentUnrelatedDraftsAdoptsNewDurableAutoStart() = runBlocking {
        for (version in 1..3) {
            Fixture(this).use { f ->
                assertTrue(f.preferences.edit().putBoolean(AUTO_START_KEY, false).commit())
                f.open()
                f.theme(AppThemeMode.DARK)
                assertFalse(f.owner.autoStartChoice.enabled)
                val currentDraft = f.owner.saveDraft()
                val restored = when (version) {
                    1 -> currentDraft.take(24).toMutableList().apply { this[0] = 1 }
                    2 -> currentDraft.take(25).toMutableList().apply { this[0] = 2 }
                    else -> currentDraft
                }
                assertTrue(f.preferences.edit().putBoolean(AUTO_START_KEY, true).commit())

                f.open(restored)
                assertEquals("Theme was lost restoring draft version $version", AppThemeMode.DARK, f.owner.snapshot.themeMode)
                f.assertDraft(enabled = true, dirty = true)
                f.clickDoneAndAwaitSuccess("restored draft version $version")
                f.assertDraft(enabled = true, dirty = false)
                assertEquals("Unrelated Done overwrote Auto-start for version $version", true, f.rawAutoStart)
                assertEquals("Done did not save the theme for version $version", AppThemeMode.DARK, getConfiguredThemeMode(f.context))
            }
        }
    }

    @Test fun failedRollbackRetiresBootAdmissionEvenWhenRawValueAppearsRestored() = runBlocking {
        Fixture(this).use { f ->
            assertTrue(f.preferences.edit().putBoolean(AUTO_START_KEY, true).commit())
            f.open()
            val issued = requireNotNull(AutoStartAfterRestart.admission(f.context))
            f.choose(false)
            f.holdSettingsCommit(succeeds = false).use { write ->
                f.clickDone()
                assertEquals(false, f.awaitAttemptedValue(write))
                f.holdSettingsCommit(succeeds = false).use { rollback ->
                    write.close()
                    assertEquals(true, f.awaitAttemptedValue(rollback))
                    assertTrue(AutoStartAfterRestart.policy.currentAdmission(issued))
                    rollback.close()
                    f.awaitSave()
                }
            }
            assertEquals(true, f.rawAutoStart)
            assertFalse(AutoStartAfterRestart.policy.currentAdmission(issued))
            assertNull(AutoStartAfterRestart.admission(f.context))
            assertEquals(0, f.navigations)
            f.assertDraft(enabled = false, dirty = true)

            f.clickDoneAndAwaitSuccess("Auto-start recovery after failed rollback")
            assertEquals(false, f.rawAutoStart)
            assertFalse(AutoStartAfterRestart.policy.state.value.unavailable)
            assertNull(AutoStartAfterRestart.admission(f.context))
            assertEquals(1, f.navigations)
        }
    }

    @Test fun defaultFolderDuringSavePreservesTheSubmittedDirectoryAndTheNewerReset() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            val custom = "content://reverb.settings.fixture/tree/submitted"
            val key = PrefKey.EXPORT_DIRECTORY_URI.name
            val picker = f.owner.draft.directoryPicker
            assertNull(f.owner.state.baseline.exportDirectoryUri)
            // Seed the draft at the canonical result boundary without launching a provider.
            assertTrue(picker.beginRequest())
            f.owner.draft.receiveDirectoryResult(custom)
            assertEquals(custom, f.owner.snapshot.exportDirectoryUri)
            assertTrue(picker.beginRequest()) // A later picker response is still outstanding.

            f.holdSettingsCommit(succeeds = true).use { write ->
                f.clickDone()
                f.awaitAttemptedValue(write)
                assertEquals(custom, f.preferences.getString(key, null))
                assertFalse(f.item("directory.choose").enabled)
                assertFalse(f.item("directory.move").enabled)
                val revision = f.owner.state.editRevision
                assertTrue(f.item("directory.default").enabled)
                f.screen.action("directory.default", "")
                assertNull(f.owner.snapshot.exportDirectoryUri)
                assertEquals(revision + 1, f.owner.state.editRevision)
                // The same published button can dispatch again before the next frame removes it.
                f.screen.action("directory.default", "")
                assertEquals(revision + 1, f.owner.state.editRevision)
                assertTrue(f.owner.state.persisting)
                assertFalse(picker.acceptsResult)
                f.owner.receiveDirectoryResult(android.net.Uri.parse("content://reverb.settings.fixture/tree/late"))
                assertFalse(f.screen.page().items.any { it.id == "directory.default" })
                f.screen.action("directory.default", "")
                assertEquals(revision + 1, f.owner.state.editRevision)
            }
            f.awaitSave()
            assertEquals(0, f.navigations)
            assertEquals(custom, f.owner.state.baseline.exportDirectoryUri)
            assertEquals(custom, f.preferences.getString(key, null))
            assertNull(f.owner.snapshot.exportDirectoryUri)
            assertTrue(f.owner.state.hasUnsavedChanges)

            f.clickDoneAndAwaitSuccess("the newer default directory")
            assertNull(f.owner.state.baseline.exportDirectoryUri)
            assertFalse(f.preferences.contains(key))
            assertFalse(f.owner.state.hasUnsavedChanges)
        }
    }

    @Test fun unrelatedEditDuringSaveKeepsThatEditAndAdoptsCommittedAutoStart() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            f.theme(AppThemeMode.DARK)
            assertTrue(f.preferences.edit().putBoolean(AUTO_START_KEY, true).commit())
            f.holdSettingsCommit(succeeds = true).use { write ->
                f.clickDone()
                assertEquals(true, f.awaitAttemptedValue(write))
                f.theme(AppThemeMode.LIGHT)
                write.close()
                f.awaitSave()
            }
            assertEquals(0, f.navigations)
            assertEquals(AppThemeMode.DARK, getConfiguredThemeMode(f.context))
            assertEquals(AppThemeMode.LIGHT, f.owner.snapshot.themeMode)
            f.assertDraft(enabled = true, dirty = true)
            f.clickDoneAndAwaitSuccess("newer theme draft")
            assertEquals(true, f.rawAutoStart)
            assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(f.context))
            assertEquals(1, f.navigations)
        }
    }

    @Test fun autoStartRowDisablesDuringSaveAndReenablesAfterFailure() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            f.theme(AppThemeMode.DARK)
            assertTrue(f.item("restart.auto").enabled)
            val revision = f.owner.state.editRevision
            f.holdSettingsCommit(succeeds = false).use { write ->
                f.clickDone()
                f.awaitAttemptedValue(write)
                assertFalse(f.item("restart.auto").enabled)
                f.screen.action("restart.auto", "")
                assertEquals(revision, f.owner.state.editRevision)
                assertFalse(f.owner.autoStartChoice.enabled)
            }
            f.awaitSave()
            assertTrue(f.press("restart.auto"))
            assertTrue(f.owner.autoStartChoice.enabled)
            assertEquals(revision + 1, f.owner.state.editRevision)
            assertNull(f.rawAutoStart)
        }
    }

    @Test fun invalidRawDurationSurvivesRestartAndUndoClearsBothEditorMaps() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            if (!f.owner.snapshot.quickSaveEnabled) assertTrue(f.press("quick.save"))
            val original = f.owner.snapshot.quickSaveSeconds
            f.screen.page()
            f.screen.action("quick.duration", "invalid")
            val state = f.screen.saveState()
            assertEquals("invalid", state.getBundle("rawEditors")?.getString("quick.duration"))
            assertEquals(original.toString(), state.getBundle("editorModels")?.getString("quick.duration"))
            f.recreate(state)
            assertEquals("invalid", f.item("quick.duration").value)
            assertNotNull(f.item("quick.duration").validationError)
            assertFalse(f.item("save").enabled)
            assertTrue(f.press("undo"))
            val cleared = f.screen.saveState()
            for (key in listOf("rawEditors", "editorModels")) {
                assertFalse(requireNotNull(cleared.getBundle(key)).containsKey("quick.duration"))
            }
            assertEquals(original, f.owner.snapshot.quickSaveSeconds)
        }
    }

    @Test fun donePersistsCanonicalSecondsAndFreshSettingsDropsEditorSpelling() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            if (!f.owner.snapshot.quickSaveEnabled) assertTrue(f.press("quick.save"))
            val next = if (f.owner.snapshot.quickSaveSeconds == 31) 32 else 31
            f.screen.page()
            f.screen.action("quick.duration", "00$next")
            val saved = f.screen.saveState()
            assertEquals("00$next", saved.getBundle("rawEditors")?.getString("quick.duration"))
            assertEquals(next.toString(), saved.getBundle("editorModels")?.getString("quick.duration"))
            f.recreate(saved)
            assertEquals("00$next", f.item("quick.duration").value)
            f.holdSettingsCommit(succeeds = false).use { write ->
                f.clickDone()
                f.awaitAttemptedValue(write)
                assertFalse(f.item("save").enabled)
                assertFalse(f.item("quick.duration").enabled)
            }
            f.awaitSave()
            assertEquals(0, f.navigations)
            assertEquals("00$next", f.item("quick.duration").value)
            assertTrue(f.item("save").enabled)
            f.clickDoneAndAwaitSuccess("restored duration")
            f.open()
            assertEquals(next.toString(), f.item("quick.duration").value)
            assertEquals(next, f.owner.snapshot.quickSaveSeconds)
            assertFalse(f.owner.state.hasUnsavedChanges)
        }
    }

    @Test fun recreationDropsStaleRawDurationWhenDurableBaselineHasChanged() = runBlocking {
        Fixture(this).use { f ->
            assertTrue(f.preferences.edit().putBoolean(PrefKey.QUICK_SAVE_ENABLED.name, true)
                .putInt(PrefKey.QUICK_SAVE_SECONDS.name, 30).commit())
            f.open()
            f.screen.page()
            f.screen.action("quick.duration", "bad")
            val saved = f.screen.saveState()
            assertEquals("30", saved.getBundle("editorModels")?.getString("quick.duration"))
            assertTrue(f.preferences.edit().putInt(PrefKey.QUICK_SAVE_SECONDS.name, 45).commit())
            f.recreate(saved)
            assertEquals("45", f.item("quick.duration").value)
            assertNull(f.item("quick.duration").validationError)
            assertFalse(f.owner.state.hasUnsavedChanges)
            assertFalse(f.item("save").enabled)
            val resaved = f.screen.saveState()
            for (key in listOf("rawEditors", "editorModels")) {
                assertFalse(requireNotNull(resaved.getBundle(key)).containsKey("quick.duration"))
            }
        }
    }

    @Test fun invalidEditBeforeRedrawRetainsTheLastAcceptedDurationOnRestart() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            if (!f.owner.snapshot.quickSaveEnabled) assertTrue(f.press("quick.save"))
            val next = if (f.owner.snapshot.quickSaveSeconds == 31) 32 else 31
            f.screen.page()
            f.screen.action("quick.duration", next.toString())
            f.screen.action("quick.duration", "")
            assertEquals(next, f.owner.snapshot.quickSaveSeconds)
            val state = f.screen.saveState()
            assertEquals("", state.getBundle("rawEditors")?.getString("quick.duration"))
            assertEquals(next.toString(), state.getBundle("editorModels")?.getString("quick.duration"))
            f.recreate(state)
            assertEquals("", f.item("quick.duration").value)
            assertNotNull(f.item("quick.duration").validationError)
            assertFalse(f.item("save").enabled)
            // A pre-wheel installation saved the rejected spelling and its accepted owner.
            // The restored wheel displays that canonical duration; a real binding receipt repairs the draft.
            val row = f.item("quick.duration")
            assertEquals("settings-duration", row.kind)
            val wheel = requireNotNull(row.settingsDuration)
            assertEquals(next, wheel.seconds)
            val binding = NotificationDurationBinding(wheel.interaction)
            binding.update(wheel.seconds, wheel.maximum, row.enabled, wheel.revision)
            val corrected = next + 1
            assertEquals(corrected, binding.commitInput(corrected, wheel.readOwner(), wheel.change))
            wheel.interactionChanged()
            assertNull(f.item("quick.duration").validationError)
            assertEquals(corrected, f.owner.snapshot.quickSaveSeconds)
            val repaired = f.screen.saveState()
            for (key in listOf("rawEditors", "editorModels"))
                assertFalse(requireNotNull(repaired.getBundle(key)).containsKey("quick.duration"))
            assertTrue(f.item("save").enabled)
        }
    }

    @Test fun invalidEditRevokesPreviouslyEnabledDoneBeforeRedraw() = runBlocking {
        Fixture(this).use { f ->
            f.open()
            val baseline = f.owner.snapshot.themeMode
            val changed = if (baseline == AppThemeMode.DARK) AppThemeMode.LIGHT else AppThemeMode.DARK
            f.theme(changed)
            if (!f.owner.snapshot.quickSaveEnabled) assertTrue(f.press("quick.save"))
            assertTrue(f.item("save").enabled)
            f.screen.action("quick.duration", "")
            // Dispatch to the same published form, just as MainActivity can before the next frame.
            f.screen.action("save", "")
            f.awaitSave()
            assertEquals(0, f.navigations)
            assertEquals(baseline, getConfiguredThemeMode(f.context))
            assertEquals(changed, f.owner.snapshot.themeMode)
            assertEquals("", f.item("quick.duration").value)
            assertNotNull(f.item("quick.duration").validationError)
            assertFalse(f.item("save").enabled)
        }
    }

    private class Fixture(
        private val scope: CoroutineScope,
        overlayGranted: Boolean = true,
    ) : LifecycleOwner, AutoCloseable {
        private val previousFeedback = AppFeedbackCenter.events.value.toList()
        private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        private val root = Files.createTempDirectory("settings-auto-start-draft-").toFile()
        val context = FixtureContext(activity.get(), root)
        val preferences get() = context.preferences
        val rawAutoStart get() = preferences.all[AUTO_START_KEY]
        var windowFocused = true
        private val window = object : FrameLayout(context) {
            override fun hasWindowFocus() = windowFocused
        }.also { activity.get().setContentView(it) }
        private var panelActive = true
        private val settingsJobs = mutableListOf<Job>()
        private val databaseSingleton = RecordingDatabase::class.java.getDeclaredField("instance").apply {
            isAccessible = true
        }
        lateinit var screen: NativeSettingsScreen
            private set
        lateinit var owner: NativeSettingsOwner
            private set
        var navigations = 0
            private set

        init {
            check(databaseSingleton.get(null) == null) { "RecordingDatabase already owned before Settings fixture" }
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root.toPath()
            ShadowSettings.setCanDrawOverlays(overlayGranted)
            assertTrue(window.isAttachedToWindow)
        }

        suspend fun open(savedDraft: List<Any> = emptyList(), savedPage: Bundle? = null) {
            if (::screen.isInitialized) screen.close()
            panelActive = true
            owner = NativeSettingsOwner(context, window, lifecycle, scope, true, savedDraft = savedDraft,
                isPanelActive = { panelActive }, onThemePreview = {}, releaseInputFocus = {},
                launchDirectory = { error("Unexpected directory launch") }, onBack = { navigations++ })
            settingsJobs += checkNotNull(owner.scope.coroutineContext[Job])
            screen = settingsTestScreen(activity.get(), owner, savedPage)
            owner.start {}
            await { owner.state.interactionReady }
        }

        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        suspend fun recreate(saved: Bundle) {
            open(requireNotNull(saved.getSerializable("draft") as? List<Any>), saved)
        }

        fun setActive(active: Boolean) {
            panelActive = active
            if (!active) screen.stop()
            owner.setActive(active)
            if (active) screen.start()
        }

        fun item(id: String) = screen.page().items.single { it.id == id }

        fun press(id: String): Boolean {
            if (!item(id).enabled) return false
            screen.action(id, "")
            return true
        }

        fun choose(enabled: Boolean) {
            assertNotEquals(enabled, item("restart.auto").checked)
            assertTrue(press("restart.auto"))
        }

        fun requestPermission() {
            val previous = context.overlayLaunches
            choose(true)
            assertEquals(previous + 1, context.overlayLaunches)
            assertTrue(owner.autoStartChoice.permissionPending)
            assertFalse(owner.autoStartChoice.enabled)
            assertNull(rawAutoStart)
        }

        fun returnFromPermission(granted: Boolean, focusedOnResume: Boolean = true) {
            lifecycle.currentState = Lifecycle.State.STARTED
            ShadowSettings.setCanDrawOverlays(granted)
            windowFocused = focusedOnResume
            lifecycle.currentState = Lifecycle.State.RESUMED
        }

        fun theme(mode: AppThemeMode) = assertTrue(owner.themeChanged(owner.state.activation, mode))

        fun assertDraft(enabled: Boolean, dirty: Boolean) {
            assertEquals(enabled, owner.autoStartChoice.enabled)
            assertEquals(dirty, owner.state.hasUnsavedChanges)
            val navigation = item(if (dirty) "undo" else "nav:back")
            assertEquals(context.getString(if (dirty) R.string.undo else R.string.back), navigation.label)
            assertEquals(dirty, item("save").enabled)
        }

        fun clickDone() {
            assertTrue(press("save"))
        }

        suspend fun clickDoneAndAwaitSuccess(label: String) {
            val previousNavigations = navigations
            clickDone()
            val completedNavigations = withTimeoutOrNull(5_000) {
                while (navigations == previousNavigations) delay(1)
                navigations
            }
            assertEquals("Done did not finish saving $label", previousNavigations + 1, completedNavigations)
            assertFalse("Settings still reports saving after Done navigated for $label", owner.state.persisting)
        }

        suspend fun awaitSave() = await { !owner.state.persisting }
        suspend fun awaitAttemptedValue(write: CommitGate): Any? = withTimeout(5_000) {
            val attempted = write.attempted.await()
            assertTrue("The held Settings commit must still be in progress", owner.state.persisting)
            attempted
        }

        suspend fun await(predicate: () -> Boolean) = withTimeout(5_000) {
            while (!predicate()) delay(1)
        }

        fun holdSettingsCommit(succeeds: Boolean): CommitGate = CommitGate(succeeds).also {
            assertTrue(preferences.nextSettingsCommit.compareAndSet(null, it))
        }

        override fun close() {
            var failure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                failure = closePreservingPrimaryFailure(failure, action)
            }
            cleanup { preferences.nextSettingsCommit.getAndSet(null)?.close() }
            cleanup { if (::screen.isInitialized) screen.close() }
            cleanup {
                settingsJobs.forEach { it.cancel() }
                // A cancelled owner can still be completing a non-cancellable catalog scan.
                // Include owners retired by open() before touching process or filesystem state.
                runBlocking { withTimeout(10_000) { settingsJobs.joinAll() } }
            }
            val settingsSettled = settingsJobs.all { it.isCompleted }
            if (settingsSettled) {
                cleanup(::resetFixtureDatabase)
                cleanup {
                    // Quarantine is process-wide and a queued preference refresh may still read this fixture.
                    withRetentionPersistenceLock {
                        assertTrue(preferences.edit().remove(AUTO_START_KEY).commit())
                        AutoStartAfterRestart.policy.publishCommitted(false)
                    }
                }
            }
            cleanup { activity.pause().stop().destroy() }
            cleanup { ShadowSettings.setCanDrawOverlays(false) }
            if (settingsSettled) {
                cleanup(::acknowledgeOwnedFeedback)
                cleanup { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                cleanup { assertTrue(root.deleteRecursively()) }
            }
            failure?.let { throw it }
        }

        private fun acknowledgeOwnedFeedback() {
            val previousIds = previousFeedback.map { it.id }.toSet()
            val ownedIds = AppFeedbackCenter.events.value.map { it.id }.filterNot { it in previousIds }.toSet()
            // Failed commits publish through the real persistence path, but this fixture has no
            // feedback host. Retire only its new events after every Settings owner has completed.
            for (ignored in ownedIds) {
                val head = AppFeedbackCenter.events.value.firstOrNull() ?: break
                if (head.id !in ownedIds) break
                AppFeedbackCenter.acknowledge(head.id)
            }
            check(AppFeedbackCenter.events.value.none { it.id in ownedIds }) {
                "Auto-start Settings feedback remains behind a foreign queue head; unrelated feedback was preserved; " +
                    "previousFeedback=$previousFeedback; ownedIds=$ownedIds; " +
                    "currentFeedback=${AppFeedbackCenter.events.value}; settingsJobs=$settingsJobs"
            }
            assertEquals("Auto-start Settings cleanup must preserve the exact pre-fixture feedback queue",
                previousFeedback, AppFeedbackCenter.events.value)
        }

        private fun resetFixtureDatabase() = synchronized(RecordingDatabase) {
            val database = databaseSingleton.get(null) as RecordingDatabase? ?: return@synchronized
            val expected = context.getDatabasePath(checkNotNull(database.databaseName)).canonicalFile
            val actual = File(database.readableDatabase.path).canonicalFile
            check(actual == expected) { "Settings fixture cannot reset RecordingDatabase owned by $actual" }
            RecordingDatabase.resetAfterCorruption()
            check(databaseSingleton.get(null) == null) { "Settings fixture database remained owned after close" }
        }
    }

    private class FixtureContext(base: Context, private val root: File) : ContextWrapper(base) {
        val preferences = ControlledPreferences(base.getSharedPreferences(root.name, Context.MODE_PRIVATE))
        var overlayLaunches = 0
            private set

        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = root
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == packageName) preferences else super.getSharedPreferences(name, mode)
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean = false
        override fun startService(service: Intent): ComponentName = requireNotNull(service.component)
        override fun startActivity(intent: Intent) {
            assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, intent.action)
            overlayLaunches++
        }
    }

    private class CommitGate(val succeeds: Boolean) : AutoCloseable {
        val attempted = CompletableDeferred<Any?>()
        val release = CountDownLatch(1)
        override fun close() = release.countDown()
    }

    private class ControlledPreferences(private val actual: SharedPreferences) : SharedPreferences by actual {
        val nextSettingsCommit = AtomicReference<CommitGate?>()
        override fun edit(): SharedPreferences.Editor {
            val actualEditor = actual.edit()
            return object : SharedPreferences.Editor by actualEditor {
                private var submittedTheme = false
                override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply {
                    if (key == PrefKey.THEME_MODE.name) submittedTheme = true
                    actualEditor.putInt(key, value)
                }
                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
                    apply { actualEditor.putBoolean(key, value) }
                override fun putLong(key: String, value: Long): SharedPreferences.Editor =
                    apply { actualEditor.putLong(key, value) }
                override fun putString(key: String, value: String?): SharedPreferences.Editor =
                    apply { actualEditor.putString(key, value) }
                override fun remove(key: String): SharedPreferences.Editor = apply {
                    if (key == PrefKey.THEME_MODE.name) submittedTheme = true
                    actualEditor.remove(key)
                }

                override fun commit(): Boolean {
                    val write = if (submittedTheme) nextSettingsCommit.getAndSet(null) else null
                    val committed = actualEditor.commit()
                    if (write == null) return committed
                    // SharedPreferences may expose the attempted map before returning false.
                    write.attempted.complete(actual.all[AUTO_START_KEY])
                    check(write.release.await(10, TimeUnit.SECONDS)) { "Settings commit gate was not released" }
                    return committed && write.succeeds
                }
            }
        }
    }

    private companion object {
        val AUTO_START_KEY = PrefKey.AUTO_START_AFTER_RESTART.name
    }
}
