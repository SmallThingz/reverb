package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackEvent
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import android.app.Application
import android.content.*
import android.os.Looper
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, SettingsPublicationEnvironmentShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeSettingsRenderedRecoveryTest {
    private class ReadGate(private val failure: IOException?) {
        val entered = CompletableDeferred<Unit>()
        private val released = CountDownLatch(1)
        fun read() {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Settings storage read ran on main" }
            entered.complete(Unit)
            check(released.await(5, TimeUnit.SECONDS)) { "Fixture failed to release Settings IO" }
            failure?.let { throw it }
        }
        fun release() = released.countDown()
    }

    private class FixtureContext(base: Context, private val root: File) : ContextWrapper(base) {
        private val pending = AtomicReference<ReadGate?>()
        private val gates = mutableListOf<ReadGate>()
        val serviceActions = Collections.synchronizedList(mutableListOf<String?>())
        fun arm(failure: IOException? = null): ReadGate = ReadGate(failure).also {
            check(pending.compareAndSet(null, it)) { "Unconsumed IO gate" }
            gates += it
        }
        fun releaseAll() = gates.forEach(ReadGate::release)
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File {
            pending.getAndSet(null)?.read()
            return root
        }
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) = false
        override fun startService(service: Intent): ComponentName {
            serviceActions += service.action
            return checkNotNull(service.component)
        }
    }

    private class Fixture(val saved: List<Any>) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java)
        lateinit var root: File
        lateinit var context: FixtureContext
        lateinit var board: FrameLayout
        lateinit var owner: NativeSettingsOwner
        lateinit var screen: NativeSettingsScreen
        val preferences get() = getRecorderPreferences(context)
        val feedbackBefore = AppFeedbackCenter.events.value.map { it.id }.toSet()
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        val jobs = mutableListOf<Job>()
        var active = true
        var navigations = 0
        var startedActivity = false
        var ownsIo = false

        fun initialize(beforeFocus: (Fixture) -> Unit) {
            activity.setup().visible()
            startedActivity = true
            check(ServiceStateOsShadow.fixtureRoot == null)
            root = Files.createTempDirectory("settings-recovery-").toFile()
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root.toPath()
            ownsIo = true
            context = FixtureContext(activity.get(), root)
            check(preferences.edit().putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true)
                .putInt(PrefKey.THEME_MODE, AppThemeMode.LIGHT.storageCode.toInt()).commit())
            board = FrameLayout(context)
            activity.get().setContentView(board)
            owner = NativeSettingsOwner(context, board, activity.get().lifecycle, scope, true, saved,
                isPanelActive = { active }, onThemePreview = {}, releaseInputFocus = board::clearFocus,
                launchDirectory = { error("Unexpected directory launch") }, onBack = { navigations++ })
            jobs += requireNotNull(owner.scope.coroutineContext[Job])
            // Isolate the unrelated catalog enumeration; hydration, retry and writes use real persistence.
            val move = NativeSettingsOwner::class.java.getDeclaredField("moveAvailability").run {
                isAccessible = true; get(owner)
            }
            val scan: suspend (String, () -> Boolean) -> Boolean = { _, _ -> false }
            move.javaClass.getDeclaredField("scan").apply { isAccessible = true }.set(move, scan)
            screen = settingsTestScreen(activity.get(), owner)
            activity.get().onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { screen.back() }
            })
            beforeFocus(this)
            activity.windowFocusChanged(true)
        }

        fun start() = owner.start {}
        suspend fun open() { start(); await { owner.state.interactionReady } }
        fun hide() { screen.stop(); active = false; owner.setActive(false) }
        fun reopen() { active = true; owner.setActive(true); screen.start() }
        fun row(id: String) = screen.page().items.single { it.id == id }
        fun press(id: String) { assertTrue(row(id).enabled); screen.action(id, "") }
        fun loading() {
            val page = screen.page()
            assertFalse(page.editorsReady)
            assertTrue(page.items.any { it.id == "loading" })
            assertFalse(page.items.single { it.id == "save" }.enabled)
            assertFalse(page.items.any { it.kind == "edit" || it.kind == "choice" })
        }
        suspend fun await(predicate: () -> Boolean) = withTimeout(10_000) {
            while (!predicate()) { shadowOf(Looper.getMainLooper()).idle(); delay(1) }
        }
        suspend fun awaitFirstRetry(gate: ReadGate, failure: String) {
            await { AppFeedbackCenter.events.value.any { it.message.contains(failure) } }
            // The owner reports the failure and schedules its backoff on Dispatchers.Main.
            // idle() drains due tasks but does not advance the PAUSED Android clock.
            shadowOf(Looper.getMainLooper()).idleFor(DURABLE_UI_RETRY_INITIAL_MILLIS, TimeUnit.MILLISECONDS)
            await { gate.entered.isCompleted }
        }

        fun errorEvent(fragment: String): FeedbackEvent {
            val event = AppFeedbackCenter.events.value.single { it.message.contains(fragment) }
            assertEquals(FeedbackTone.ERROR, event.tone)
            assertFalse(event.id in feedbackBefore)
            return event
        }
        suspend fun close() {
            var failure: Throwable? = null
            fun release(f: () -> Unit) { failure = closePreservingPrimaryFailure(failure, f) }
            if (::context.isInitialized) release(context::releaseAll)
            if (::screen.isInitialized) release(screen::close)
            if (::owner.isInitialized) release(owner::close)
            scope.cancel()
            await { jobs.all { it.isCompleted } }
            if (startedActivity) release { activity.pause().stop().destroy() }
            if (ownsIo) {
                release { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                release { check(root.deleteRecursively()) }
            }
            AppFeedbackCenter.events.value.filter { it.id !in feedbackBefore &&
                it.message.contains("controlled") }.forEach { AppFeedbackCenter.acknowledge(it.id) }
            failure?.let { throw it }
        }
    }

    private fun exercise(saved: List<Any> = emptyList(), beforeFocus: (Fixture) -> Unit = {},
                         body: suspend (Fixture) -> Unit) = runBlocking {
        val f = Fixture(saved)
        var primary: Throwable? = null
        try { f.initialize(beforeFocus); body(f) }
        catch (error: Throwable) { primary = error; throw error }
        finally {
            try { withContext(NonCancellable) { f.close() } }
            catch (cleanup: Throwable) { if (primary == null) throw cleanup else primary.addSuppressed(cleanup) }
        }
    }

    @Test fun pointerBackClosesCleanLoadingAndRetiredReadCannotApplyOnReopen() = exercise { f ->
        val old = f.context.arm()
        f.start(); f.await { old.entered.isCompleted }
        f.loading()
        val activation = f.owner.state.activation
        f.press("nav:back")
        assertEquals(1, f.navigations)
        f.hide()
        val next = f.context.arm()
        f.reopen()
        f.owner.navigationAction(activation)
        old.release(); f.await { next.entered.isCompleted }
        assertEquals(1, f.navigations)
        f.loading()
        next.release(); f.await { f.owner.state.interactionReady }
        assertTrue(f.row("option.theme.LIGHT").checked)
    }

    @Test fun accessibleBackClosesCleanPanelWhileFailedHydrationIsRetrying() = exercise { f ->
        val first = f.context.arm(IOException("controlled Back hydration error"))
        f.start(); f.await { first.entered.isCompleted }
        val retry = f.context.arm()
        first.release(); f.awaitFirstRetry(retry, "controlled Back hydration error")
        f.loading(); f.errorEvent("controlled Back hydration error")
        f.press("nav:back"); f.hide(); retry.release()
        assertEquals(1, f.navigations)
        assertFalse(f.owner.state.interactionReady)
        assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(f.context))
    }

    @Test fun loadingBackLosesActionWithWindowFocusAndRegainsItBeforeHydration() = exercise { f ->
        val read = f.context.arm()
        f.start(); f.await { read.entered.isCompleted }
        val activation = f.owner.state.activation
        f.loading(); assertTrue(f.row("nav:back").enabled)
        f.activity.windowFocusChanged(false); f.await { !f.board.hasWindowFocus() }
        assertFalse(f.row("nav:back").enabled)
        f.owner.navigationAction(activation)
        assertEquals(0, f.navigations)
        assertSame(activation, f.owner.state.activation)
        f.activity.windowFocusChanged(true); f.await { f.board.hasWindowFocus() }
        f.press("nav:back")
        assertEquals(1, f.navigations)
    }

    @Test fun retainedEditorRejectsDirectSourceFocusAndRawAccessibilityUntilHydrationFinishes() = exercise { f ->
        f.open()
        val id = when (f.owner.snapshot.retentionMode) {
            RetentionMode.TIME -> "time.one"
            RetentionMode.SIZE -> "size.one"
        }
        assertEquals("edit", f.row(id).kind)
        assertTrue(f.row(id).enabled)
        val value = f.owner.snapshot
        f.hide()
        val read = f.context.arm()
        f.reopen(); f.await { read.entered.isCompleted }
        f.loading()
        f.screen.action(id, "321")
        assertEquals(value, f.owner.snapshot)
        read.release(); f.await { f.owner.state.interactionReady }
        assertTrue(f.row(id).enabled)
    }

    @Test fun backWaitsForPendingRestoredDraftThenUsesDiscardConfirmation() {
        val saved = SettingsUiDraft.normalized(SettingsSnapshot(themeMode = AppThemeMode.DARK)).save(null)
        exercise(saved) { f ->
            val read = f.context.arm()
            f.start(); f.await { read.entered.isCompleted }
            f.loading(); assertFalse(f.row("nav:back").enabled)
            assertTrue(f.screen.back())
            assertEquals(0, f.navigations)
            assertEquals(saved, f.owner.saveDraft())
            read.release(); f.await { f.owner.state.interactionReady }
            assertTrue(f.row("option.theme.DARK").checked)
            assertTrue(f.screen.back()); assertEquals(0, f.navigations)
            assertTrue(f.row("back.hint").label.isNotEmpty())
            f.screen.back(); assertEquals(1, f.navigations)
            assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(f.context))
        }
    }

    @Test fun hydrationFailureRendersLoadingAndFeedbackThenReopenRejectsStaleChoice() = exercise { f ->
        val first = f.context.arm(IOException("controlled hydration read"))
        f.start(); f.await { first.entered.isCompleted }
        f.loading()
        val revision = f.owner.state.editRevision
        f.screen.action("save", "")
        assertEquals(revision, f.owner.state.editRevision)
        val retry = f.context.arm()
        first.release(); f.awaitFirstRetry(retry, "controlled hydration read")
        f.loading(); f.errorEvent("controlled hydration read")
        retry.release(); f.await { f.owner.state.interactionReady }
        assertTrue(f.row("option.theme.LIGHT").checked)
        assertFalse(f.row("save").enabled)
        f.hide()
        assertTrue(f.preferences.edit().putInt(PrefKey.THEME_MODE, AppThemeMode.DARK.storageCode.toInt()).commit())
        val reopen = f.context.arm()
        f.reopen(); f.await { reopen.entered.isCompleted }
        f.loading()
        val before = f.owner.snapshot
        f.screen.action("option.theme.DARK", "")
        assertEquals(before, f.owner.snapshot)
        reopen.release(); f.await { f.owner.state.interactionReady }
        assertTrue(f.row("option.theme.DARK").checked)
        assertFalse(f.row("option.theme.LIGHT").checked)
        assertFalse(f.owner.state.hasUnsavedChanges)
        assertEquals(0, f.navigations)
    }

    @Test fun accessibleDoneFailureKeepsRenderedSelectionAndRetryCommitsExactlyOnce() = exercise { f ->
        f.open()
        val before = f.preferences.all.toMap()
        val revision = SilenceGatePreferences.revision.value
        f.press("option.theme.DARK")
        assertTrue(f.row("option.theme.DARK").checked)
        assertTrue(f.row("undo").enabled)
        val failure = f.context.arm(IOException("controlled save preflight read"))
        f.press("save"); f.await { failure.entered.isCompleted }
        assertTrue(f.owner.state.persisting)
        assertFalse(f.row("save").enabled)
        f.screen.action("save", "")
        failure.release(); f.await { !f.owner.state.persisting }
        f.errorEvent("controlled save preflight read")
        assertEquals(before, f.preferences.all)
        assertEquals(revision, SilenceGatePreferences.revision.value)
        assertFalse(File(f.root, "retention-config.v1").exists())
        assertTrue(f.context.serviceActions.isEmpty())
        assertEquals(0, f.navigations)
        assertTrue(f.row("option.theme.DARK").checked)
        val retry = f.context.arm()
        f.press("save"); f.await { retry.entered.isCompleted }
        assertFalse(f.row("save").enabled)
        f.screen.action("save", "")
        retry.release(); f.await { !f.owner.state.persisting && f.navigations == 1 }
        assertEquals(AppThemeMode.DARK, getConfiguredThemeMode(f.context))
        assertTrue(File(f.root, "retention-config.v1").isFile)
        assertEquals(listOf(ReverbService.ACTION_APPLY_SETTINGS), f.context.serviceActions.toList())
        assertFalse(f.owner.state.hasUnsavedChanges)
        assertFalse(f.row("save").enabled)
        assertTrue(f.row("nav:back").enabled)
        f.errorEvent("controlled save preflight read")
    }

    @Test fun setupFailureReleasesOwnersAndNextHostRendersSettings() {
        val expected = AssertionError("controlled failure before focus")
        lateinit var failedRoot: File
        lateinit var failedWindow: FrameLayout
        lateinit var failedJob: Job
        val failure = assertThrows(AssertionError::class.java) {
            exercise(beforeFocus = {
                failedRoot = it.root; failedWindow = it.board
                failedJob = requireNotNull(it.owner.scope.coroutineContext[Job]); throw expected
            }) { error("Body ran after setup failure") }
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === expected })
        assertTrue(expected.suppressed.isEmpty())
        assertFalse(failedRoot.exists()); assertFalse(failedWindow.isAttachedToWindow)
        assertTrue(failedJob.isCompleted)
        assertNull(ServiceStateOsShadow.fixtureRoot)
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
        lateinit var nextRoot: File
        exercise { f ->
            nextRoot = f.root
            f.open()
            assertTrue(f.board.isAttachedToWindow && f.board.hasWindowFocus())
            assertTrue(f.row("option.theme.LIGHT").checked)
        }
        assertFalse(nextRoot.exists())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }
}
