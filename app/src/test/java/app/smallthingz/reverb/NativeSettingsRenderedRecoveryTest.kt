package app.smallthingz.reverb

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.smallthingz.reverb.nativeui.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import smallthingz.ui.MotionDurationScale
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeCircularProgress
import smallthingz.ui.components.NativeDeterminateLinearProgress
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.components.NativeThemeMode
import smallthingz.ui.components.NativeThemeSelector
import smallthingz.ui.geometry.Offset
import smallthingz.ui.input.phase.NativeViewPointerHitLayout
import smallthingz.ui.input.phase.NativeWindowPointerCoordinates
import smallthingz.ui.input.phase.PhasePointerRoot
import smallthingz.ui.reverb.settings.ReverbSettingsActionView
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.scroll.NativeVerticalNestedHost
import smallthingz.ui.scroll.NativeVerticalScrollSource
import smallthingz.ui.scroll.NativeWindowScrollAccessibilityEvents
import smallthingz.ui.text.font.createFontFamilyResolver
import smallthingz.ui.text.view.NativeActionDescriptionView
import smallthingz.ui.text.view.NativeSourceAccessibilityNode
import smallthingz.ui.text.view.NativeTextSemanticsClip
import smallthingz.ui.text.view.NativeTextSemanticsClipPolicy
import smallthingz.ui.text.view.ParagraphView
import smallthingz.ui.unit.Density

/** Real Settings owner, section factory, toolbar, accessibility leases and feedback host.
 * Native host layout/draw and exported node/action effects, not TalkBack/IME or device pixels.
 * Storage uses the same Context/JournalHostIoShadow seams as NativeSettingsPersistenceRecoveryTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w199dp-h421dp-mdpi", application = Application::class,
    shadows = [JournalHostIoShadow::class, SettingsPublicationEnvironmentShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeSettingsRenderedRecoveryTest {
    private var vsyncWasPaused = false
    private lateinit var previousFrameDelay: Duration

    @Before fun pausePlatformVsync() {
        vsyncWasPaused = ShadowChoreographer.isPaused()
        previousFrameDelay = ShadowChoreographer.getFrameDelay()
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        ShadowChoreographer.setPaused(true)
    }

    @After fun restorePlatformVsync() {
        ShadowChoreographer.setFrameDelay(previousFrameDelay)
        ShadowChoreographer.setPaused(vsyncWasPaused)
    }

    @Test fun pointerBackClosesCleanLoadingAndRetiredReadCannotApplyOnReopen() = runBlocking {
        withFixture { f ->
            f.closePanelOnBack = true
            val oldRead = f.context.arm()
            f.screen.start()
            f.await { oldRead.entered.isCompleted }
            f.render()
            f.assertLoading(retained = false)
            val retired = f.owner.state.activation

            f.tapBack()

            assertEquals(1, f.navigations)
            assertFalse(f.owner.state.active)
            assertFalse(f.navigation.isEnabled)
            val newRead = f.context.arm()
            f.screen.bind(NativeSettingsScreenInput(active = true))
            f.owner.navigationAction(retired)
            assertEquals(1, f.navigations)
            oldRead.release()
            f.await { newRead.entered.isCompleted }
            assertFalse(f.owner.state.hydrated)
            assertFalse(f.screen.inputAllowed)
            newRead.release()
            f.await { f.screen.inputAllowed }
            assertEquals(AppThemeMode.LIGHT, f.owner.snapshot.themeMode)
        }
    }

    @Test fun accessibleBackClosesCleanPanelWhileFailedHydrationIsRetrying() = runBlocking {
        withFixture { f ->
            f.closePanelOnBack = true
            val failed = f.context.arm(IOException("controlled Back hydration error"))
            f.screen.start()
            f.await { failed.entered.isCompleted }
            val retry = f.context.arm()
            failed.release()
            f.await { retry.entered.isCompleted }
            f.render()
            f.assertLoading(retained = false)
            f.assertErrorVisible("controlled Back hydration error")
            assertFalse(f.done.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))

            assertTrue(f.navigation.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))

            assertEquals(1, f.navigations)
            assertFalse(f.owner.state.active)
            retry.release()
            assertFalse(f.owner.state.hydrated)
            assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(f.context))
        }
    }

    @Test fun loadingBackLosesActionWithWindowFocusAndRegainsItBeforeHydration() = runBlocking {
        withFixture { f ->
            f.closePanelOnBack = true
            val read = f.context.arm()
            f.screen.start()
            f.await { read.entered.isCompleted }
            f.render()
            f.assertLoading(retained = false)
            val activation = f.owner.state.activation

            f.setWindowFocus(false)
            assertFalse(f.navigation.isEnabled)
            assertNull(f.navigation.createAccessibilityNodeInfo())
            assertFalse(f.navigation.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            f.owner.navigationAction(activation)
            assertEquals(0, f.navigations)
            assertSame(activation, f.owner.state.activation)

            f.setWindowFocus(true)
            f.render()
            f.assertLoading(retained = false)
            assertTrue(f.navigation.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(1, f.navigations)
        }
    }

    @Test fun calibrationKeepsSamplingAndFractionalRangeOnTheSameAction() = runBlocking {
        withFixture { f ->
            f.open()
            val state = f.owner.state
            val config = decodeSilenceGate(state.displayed.snapshot.silenceGate)
            f.owner.silenceChanged(state.activation, config, state.editRevision, config.copy(enabled = true))
            f.showSection(SettingsSectionKey.RECORDING)
            val skip = descendants(f.screen).filterIsInstance<SettingsSilenceView>().single()
            val button = checkNotNull(skip.calibrationPointerNode).view as ReverbSettingsActionView
            val action = button.getChildAt(0)
            val viewport = checkNotNull(f.screen.listViewport)
            val target = Rect(0, 0, action.width, action.height)
            viewport.offsetDescendantRectToMyCoords(action, target)
            viewport.scrollBy(0, target.top - viewport.height / 4)
            f.render()
            f.assertPlaced(action)
            val actions = f.node(action).actionList.map { it.id }
            assertTrue(AccessibilityNodeInfo.ACTION_CLICK in actions)

            // Drive only the mounted control, never the microphone.
            suspend fun verify(progress: Float?, running: Boolean, description: String?) {
                button.bindProgress(progress, running)
                f.render()
                assertFalse(descendants(f.screen).any { it is NativeDeterminateLinearProgress })
                val info = f.node(action)
                assertTrue(info.isVisibleToUser && info.isScreenReaderFocusable)
                assertEquals(actions, info.actionList.map { it.id })
                assertEquals(description, info.stateDescription?.toString())
                assertEquals(progress, info.rangeInfo?.current)
            }
            verify(null, true, f.context.getString(R.string.silence_sampling))
            verify(.375f, true, "38%")
            verify(null, false, null)
        }
    }

    @Test fun retainedEditorRejectsDirectSourceFocusAndRawAccessibilityUntilHydrationFinishes() = runBlocking {
        withFixture { f ->
            f.open()
            f.showSection(SettingsSectionKey.RETENTION)
            val list = checkNotNull(f.screen.sectionContent)
            val editor = descendants(list).filterIsInstance<SettingsRetentionInputView>().first()
            f.assertPlaced(editor)
            assertNotNull(editor.createAccessibilityNodeInfo())
            assertTrue(editor.requestFocus())
            assertSame(editor, list.findFocus())

            f.screen.bind(NativeSettingsScreenInput(active = false))
            val reopen = f.context.arm()
            f.screen.bind(NativeSettingsScreenInput(active = true))
            f.await { reopen.entered.isCompleted }
            f.render()
            f.assertLoading(retained = true)
            assertSame(list, f.screen.sectionContent)
            f.assertPlaced(editor)
            assertNull(list.findFocus())
            f.requestSourceFocusToward(editor)
            assertNull("The window focus policy must skip the retained list", list.findFocus())
            assertFalse(editor.requestFocus())
            assertNull(editor.createAccessibilityNodeInfo())
            assertFalse(editor.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null))
            val raw = editor.text.toString()
            val replacement = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "321")
            }
            assertFalse(editor.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, replacement))
            assertEquals(raw, editor.text.toString())

            reopen.release()
            f.await { f.screen.inputAllowed }
            assertNotNull(editor.createAccessibilityNodeInfo())
            assertTrue(editor.requestFocus())
        }
    }

    @Test fun backWaitsForPendingRestoredDraftThenUsesDiscardConfirmation() = runBlocking {
        val saved = SettingsUiDraft.normalized(SettingsSnapshot(themeMode = AppThemeMode.DARK)).save(null)
        withFixture(savedDraft = saved) { f ->
            f.closePanelOnBack = true
            val read = f.context.arm()
            f.screen.start()
            f.await { read.entered.isCompleted }
            f.render()
            assertFalse(f.screen.inputAllowed)
            assertFalse(f.navigation.isEnabled)
            assertFalse(f.navigation.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            f.capture("settings-recovery-restored-draft-loading")

            f.back.onBackPressed()

            assertEquals(0, f.navigations)
            assertEquals(saved, f.owner.saveDraft())
            read.release()
            f.await { f.screen.inputAllowed }
            assertEquals(AppThemeMode.DARK, f.owner.snapshot.themeMode)
            assertTrue(f.owner.state.hasUnsavedChanges)
            f.capture("settings-recovery-restored-draft")
            f.back.onBackPressed()
            assertEquals(0, f.navigations)
            f.back.onBackPressed()
            assertEquals(1, f.navigations)
            assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(f.context))
        }
    }

    @Test fun hydrationFailureRendersLoadingAndFeedbackThenReopenRejectsStaleChoice() = runBlocking {
        withFixture { f ->
            val first = f.context.arm(IOException("controlled hydration read"))
            f.screen.start()
            f.await { first.entered.isCompleted }
            f.render()
            f.assertLoading(retained = false)
            f.capture("settings-recovery-loading")
            val revision = f.owner.state.editRevision
            assertFalse(f.done.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(revision, f.owner.state.editRevision)

            // The next real read is held too: a fast retry cannot hide the failed/loading state.
            val retry = f.context.arm()
            first.release()
            f.await { AppFeedbackCenter.events.value.any { it.message.contains("controlled hydration read") } }
            f.render()
            f.assertLoading(retained = false)
            f.assertErrorVisible("controlled hydration read")
            assertEquals(0, f.navigations)
            assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(f.context))
            f.await { retry.entered.isCompleted } // Production bounded-backoff retry, no test-driven hydrate.
            f.capture("settings-recovery-retry")
            retry.release()
            f.await { f.owner.state.interactionReady }
            f.showTheme()
            assertTrue(f.choice(NativeThemeMode.LIGHT).isChecked)
            assertFalse(descendants(f.screen).any { it is NativeCircularProgress })
            assertFalse(f.node(f.done).isEnabled)
            assertEquals(1, AppFeedbackCenter.events.value.count {
                it.message.contains("controlled hydration read")
            })

            // A retained clean panel must re-read durable state, not merely expose its old pixels.
            val retained = f.screen.sectionContent
            val oldDark = f.choice(NativeThemeMode.DARK)
            f.screen.bind(NativeSettingsScreenInput(active = false))
            assertTrue(f.preferences.edit().putInt(PrefKey.THEME_MODE, AppThemeMode.DARK.storageCode.toInt()).commit())
            val reopen = f.context.arm()
            f.screen.bind(NativeSettingsScreenInput(active = true))
            f.await { reopen.entered.isCompleted }
            f.render()
            assertSame(retained, f.screen.sectionContent)
            f.assertLoading(retained = true)
            f.capture("settings-recovery-retained-loading")
            val before = f.owner.snapshot
            assertFalse(oldDark.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            f.tap(oldDark)
            assertEquals(before, f.owner.snapshot)
            reopen.release()
            f.await { f.owner.state.interactionReady }
            f.showTheme()
            assertTrue(f.node(f.choice(NativeThemeMode.DARK)).isChecked)
            assertFalse(f.choice(NativeThemeMode.LIGHT).isChecked)
            assertEquals(AppThemeMode.DARK, f.owner.snapshot.themeMode)
            assertFalse(f.owner.state.hasUnsavedChanges)
        }
    }

    @Test fun accessibleDoneFailureKeepsRenderedSelectionAndRetryCommitsExactlyOnce() = runBlocking {
        withFixture { f ->
            f.open()
            val before = f.preferences.all.toMap()
            val silenceRevision = SilenceGatePreferences.revision.value
            val dark = f.choice(NativeThemeMode.DARK)
            assertTrue(dark.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            f.render()
            assertEquals(AppThemeMode.DARK, f.owner.snapshot.themeMode)
            assertTrue(f.node(dark).isChecked)
            assertTrue(f.owner.state.hasUnsavedChanges)
            assertTrue(f.node(f.done).isEnabled)
            f.assertNavigationLabel(R.string.undo)

            val failed = f.context.arm(IOException("controlled save preflight read"))
            assertTrue(f.done.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            f.await { failed.entered.isCompleted }
            f.render()
            assertTrue(f.owner.state.persisting)
            assertFalse(f.node(f.done).isEnabled)
            assertFalse(f.done.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(0, f.navigations)
            failed.release()
            f.await { !f.owner.state.persisting }
            f.render()
            f.assertErrorVisible("controlled save preflight read")
            assertEquals(before, f.preferences.all)
            assertEquals(silenceRevision, SilenceGatePreferences.revision.value)
            assertFalse(File(f.root, "retention-config.v1").exists())
            assertTrue(f.context.serviceActions.isEmpty())
            assertEquals(0, f.navigations)
            assertTrue(f.owner.state.hasUnsavedChanges)
            assertSame(dark, f.choice(NativeThemeMode.DARK))
            assertTrue(f.node(dark).isChecked)
            assertTrue(f.node(f.done).isEnabled)
            f.assertNavigationLabel(R.string.undo)

            // Done is the actual failed-save retry affordance; no direct owner.done invocation.
            val retry = f.context.arm()
            assertTrue(f.done.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            f.await { retry.entered.isCompleted }
            f.render()
            assertFalse(f.done.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            retry.release()
            f.await { !f.owner.state.persisting && f.navigations == 1 }
            // This fixture counts Back but leaves Settings active. A clean save triggers
            // a durable reread; the Done node is intentionally absent until it finishes.
            f.await { f.owner.state.interactionReady }
            f.render()
            assertEquals(AppThemeMode.DARK, getConfiguredThemeMode(f.context))
            assertTrue(File(f.root, "retention-config.v1").isFile)
            assertEquals(listOf(ReverbService.ACTION_APPLY_SETTINGS), f.context.serviceActions.toList())
            assertFalse(f.owner.state.hasUnsavedChanges)
            assertTrue(f.node(f.choice(NativeThemeMode.DARK)).isChecked)
            assertFalse(f.node(f.done).isEnabled)
            f.assertNavigationLabel(R.string.onboarding_back)
            assertEquals(1, AppFeedbackCenter.events.value.count {
                it.message.contains("controlled save preflight read")
            })
        }
    }

    @Test fun compactSettingsTitleExportsFullNameAtNormalAndLargeFont() = runBlocking {
        for (scale in listOf(1f, 2f)) withFixture(scale) { f ->
            f.open()
            val title = f.screen.topBar.title
            f.assertPlaced(title)
            val info = f.node(title)
            assertEquals(f.context.getString(R.string.settings_title), info.text.toString())
            assertTrue(info.isVisibleToUser)
            // Ellipsis in the measured visual title must not replace its accessible text.
            assertFalse(info.text.toString().contains('\u2026'))
        }
    }

    @Test fun setupFailureReleasesOwnersAndNextHostRendersSettings() = runBlocking {
        assertNull(ServiceStateOsShadow.fixtureRoot)
        val expected = AssertionError("controlled failure before window focus")
        var failedRoot: File? = null
        var failedScreen: View? = null
        var failedJob: Job? = null
        var observed: Throwable? = null
        try {
            withFixture(beforeWindowFocus = { f ->
                failedRoot = f.root
                failedScreen = f.screen
                failedJob = f.owner.scope.coroutineContext[Job]
                throw expected
            }) { error("Failed setup must not execute the test body") }
        } catch (failure: Throwable) { observed = failure }
        // Coroutine stack-trace recovery may copy an AssertionError and retain it as the cause.
        assertEquals(expected.message, checkNotNull(observed).message)
        assertTrue(generateSequence(observed) { it.cause }.any { it === expected })
        assertTrue("Setup cleanup must not hide a second failure", expected.suppressed.isEmpty())
        assertNull("A failed setup must not contaminate the next host", ServiceStateOsShadow.fixtureRoot)
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
        assertFalse(checkNotNull(failedRoot).exists())
        assertFalse(checkNotNull(failedScreen).isAttachedToWindow)
        assertTrue(checkNotNull(failedJob).isCompleted)

        var successfulRoot: File? = null
        withFixture { f ->
            successfulRoot = f.root
            assertTrue(f.screen.isAttachedToWindow && f.screen.hasWindowFocus())
            f.open() // Real hydration, section factory, native draw and exported choice state.
            assertTrue(f.screen.inputAllowed)
            f.assertPlaced(f.screen.topBar.title)
            assertTrue(f.node(f.choice(NativeThemeMode.LIGHT)).isChecked)
        }
        assertNull(ServiceStateOsShadow.fixtureRoot)
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
        assertFalse(checkNotNull(successfulRoot).exists())
    }

    private suspend fun withFixture(
        fontScale: Float = 1f,
        savedDraft: List<Any> = emptyList(),
        beforeWindowFocus: (Fixture) -> Unit = {},
        block: suspend (Fixture) -> Unit,
    ) = coroutineScope {
        // Construction is inert; every acquired Android/global/IO resource is now inside finally.
        val fixture = Fixture(this, fontScale, savedDraft)
        var primary: Throwable? = null
        try {
            fixture.initialize(beforeWindowFocus)
            block(fixture)
        } catch (error: Throwable) { primary = error; throw error }
        finally {
            try { withContext(NonCancellable) { fixture.close() } } catch (error: Throwable) {
                val first = primary
                if (first == null) throw error else first.addSuppressed(error)
            }
        }
    }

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

    private class FrameClock : MonotonicFrameClock {
        private val waiting = mutableListOf<CancellableContinuation<Long>>()
        private var now = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            val time = suspendCancellableCoroutine<Long> { continuation ->
                waiting += continuation
                continuation.invokeOnCancellation { waiting.remove(continuation) }
            }
            return onFrame(time)
        }
        fun frame() {
            now += 16_000_000L
            val batch = waiting.toList()
            waiting.clear()
            batch.forEach { if (it.isActive) it.resume(now) }
        }
    }

    private class Fixture(private val parent: CoroutineScope, private val fontScale: Float,
                          private val savedDraft: List<Any>) : LifecycleOwner {
        private lateinit var activity: ActivityController<Activity>
        override lateinit var lifecycle: LifecycleRegistry
            private set
        lateinit var root: File
            private set
        lateinit var context: FixtureContext
            private set
        lateinit var preferences: SharedPreferences
            private set
        private lateinit var board: PhasePointerRoot
        private lateinit var pointer: NativeSettingsPointerBinding
        private lateinit var job: Job
        private val clock = FrameClock()
        private lateinit var scope: CoroutineScope
        private lateinit var environment: ReverbViewEnvironment
        private var ownsIoFixture = false
        private var retired = false
        var navigations = 0
            private set
        var closePanelOnBack = false
        val back = OnBackPressedDispatcher { leaveSettings() }
        lateinit var owner: NativeSettingsOwner
            private set
        private var accessibility: NativeSettingsAccessibilityBinding? = null
        lateinit var screen: NativeSettingsScreenContent
            private set
        private lateinit var textWindow: NativeWindowTextAccessibilityOwner
        private lateinit var scrollEvents: NativeWindowScrollAccessibilityEvents
        private lateinit var feedback: NativeAppFeedbackHostView
        val done get() = screen.topBar.done.visual
        val navigation get() = screen.topBar.navigation.visual

        private fun leaveSettings() {
            navigations++
            if (closePanelOnBack) screen.bind(NativeSettingsScreenInput(active = false))
        }

        fun initialize(beforeWindowFocus: (Fixture) -> Unit) {
            activity = Robolectric.buildActivity(Activity::class.java)
            activity.setup().visible()
            val decor = activity.get().window.decorView
            awaitWindowState("Activity decor must attach before window focus dispatch") {
                decor.isAttachedToWindow
            }
            lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            check(ServiceStateOsShadow.fixtureRoot == null) { "Another fixture retained the IO root" }
            root = Files.createTempDirectory("settings-rendered-recovery-").toFile()
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root.toPath()
            ownsIoFixture = true
            // This Robolectric host owns its process feedback bus. Remove leftovers before
            // mounting the actual queue-head renderer, rather than substituting a fake event.
            while (true) AppFeedbackCenter.events.value.firstOrNull()?.let { AppFeedbackCenter.acknowledge(it.id) } ?: break
            context = FixtureContext(activity.get(), root)
            preferences = getRecorderPreferences(context)
            check(preferences.edit().clear().putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true)
                .putInt(PrefKey.THEME_MODE, AppThemeMode.LIGHT.storageCode.toInt()).commit())
            val geometry = NativeWindowPointerCoordinates { board }
            val hitLayout = object : NativeViewPointerHitLayout {
                override val placed get() = pointer.layout.placed
                override val size get() = pointer.layout.size
                override val minimumTouchTarget get() = pointer.layout.minimumTouchTarget
                override val nodes get() = pointer.layout.nodes
                override val childrenInHitOrder get() = pointer.layout.childrenInHitOrder
                override fun screenToLocal(screen: Offset) = pointer.layout.screenToLocal(screen)
                override fun withinLayerBounds(local: Offset) = pointer.layout.withinLayerBounds(local)
            }
            board = PhasePointerRoot(context, geometry::rootToScreen, geometry::coordinates, hitLayout, geometry::begin)
            job = Job(parent.coroutineContext[Job])
            scope = CoroutineScope(parent.coroutineContext + job + clock + object : MotionDurationScale {
                override val scaleFactor = 0f // Settle decoration only; real durability/backoff still executes.
            })
            environment = ReverbViewEnvironment(Density(1f, fontScale),
                createFontFamilyResolver(context), ReverbPalette.fallback(false))
            owner = NativeSettingsOwner(context, board, lifecycle, scope, true, savedDraft,
                isPanelActive = { true }, onThemePreview = {}, releaseInputFocus = { board.clearFocus() },
                launchDirectory = { error("Unexpected picker launch") }, onBack = ::leaveSettings)
            screen = NativeSettingsScreenContent(context, owner, NativeSettingsScreenInput(active = true),
                environment, this, back, board, clock, scope, NoNestedScroll,
                parentInterested = { false }, changedNodes = { accessibility?.refresh() })
            pointer = NativeSettingsPointerBinding(screen, geometry, clock, scope, parentInterested = { false })
            textWindow = NativeWindowTextAccessibilityOwner(board,
                NativeTextSemanticsClipPolicy { NativeTextSemanticsClip.Unclipped })
            scrollEvents = textWindow.openScrollEvents(scope, { accessibility?.refresh() }, {})
            feedback = NativeAppFeedbackHostView(context, environment, board, this, scope,
                null, textWindow, NativeSourceAccessibilityNode::fromView)
            // Reuse the retained-shell fixture's isolation of the unrelated catalog scan. The
            // Settings hydration/transaction/rollback methods and callbacks are never replaced.
            val move = NativeSettingsOwner::class.java.getDeclaredField("moveAvailability")
                .apply { isAccessible = true }.get(owner)
            val scan: suspend (String, () -> Boolean) -> Boolean = { _, _ -> false }
            move.javaClass.getDeclaredField("scan").apply { isAccessible = true }.set(move, scan)
            activity.get().setContentView(board)
            board.addView(screen, FrameLayout.LayoutParams(-1, -1))
            board.addView(feedback, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            beforeWindowFocus(this)
            setWindowFocus(true)
            assertTrue("Settings must receive real window focus after attachment", screen.hasWindowFocus())
            accessibility = NativeSettingsAccessibilityBinding(screen, textWindow,
                NativeSourceAccessibilityNode::fromView, scrollEvents).also { it.refresh() }
            assertTrue(screen.isAttachedToWindow)
        }

        suspend fun open() {
            screen.start()
            await { owner.state.interactionReady }
            showTheme()
        }

        fun setWindowFocus(focused: Boolean) {
            activity.windowFocusChanged(focused)
            // API 35 can defer real ViewRoot focus changes to a later traversal.
            val decor = activity.get().window.decorView
            awaitWindowState("Settings window focus must become $focused") {
                decor.hasWindowFocus() == focused && board.hasWindowFocus() == focused &&
                    screen.hasWindowFocus() == focused
            }
        }

        suspend fun await(complete: () -> Boolean) = withTimeout(5_000) {
            while (!complete()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(1)
            }
        }

        suspend fun capture(name: String) {
            val directory = System.getProperty("reverb.settings.visual.output")?.let(::File) ?: return
            check(directory.isDirectory || directory.mkdirs()) { "Could not create $directory" }
            render(File(directory, "$name.png"))
        }

        suspend fun render(png: File? = null) {
            // Ordinary Settings has no About/Library-Undo suppression. Match Main's public
            // bind contract; true-to-true deliberately does not force admission to resample.
            feedback.bind(true, environment)
            repeat(3) {
                delay(1) // Drain owner/feedback coroutines on the test's main event loop.
                // The real feedback host posts its mount on Main. A pending ViewRoot traversal
                // can hold that post behind a sync barrier until the next PLATFORM frame.
                // The separate fixture animation clock below cannot service that traversal.
                ShadowSystemClock.advanceBy(Duration.ofMillis(16))
                drainDueTasks(shadowOf(Looper.getMainLooper()))
                val decor = activity.get().window.decorView
                decor.measure(exact(199), exact(421))
                decor.layout(0, 0, 199, 421)
                board.measure(exact(199), exact(421))
                board.layout(0, 0, 199, 421)
                accessibility?.refresh()
                clock.frame()
            }
            delay(1)
            val bitmap = Bitmap.createBitmap(board.width, board.height, Bitmap.Config.ARGB_8888)
            try {
                board.draw(Canvas(bitmap))
                png?.let { file ->
                    file.outputStream().use { stream ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) { "Could not write $file" }
                    }
                }
            } finally { bitmap.recycle() }
        }

        suspend fun showTheme() = showSection(SettingsSectionKey.THEME)

        suspend fun showSection(section: SettingsSectionKey) {
            val restricted = owner.batteryOptimizationRestricted || owner.resumeNotificationBlocked || owner.restartAccessMissing
            val index = SettingsSectionKey.visible(restricted).indexOf(section)
            val viewport = checkNotNull(screen.listViewport)
            (viewport.layoutManager as androidx.recyclerview.widget.LinearLayoutManager).scrollToPositionWithOffset(index, 0)
            render()
        }

        fun requestSourceFocusToward(view: View) {
            val justAbove = Rect(0, -2, view.width, -1)
            board.offsetDescendantRectToMyCoords(view, justAbove)
            NativeSourceFocusPolicy(board, takeOwnerFocus = { false }, clearOwnerFocus = board::clearFocus).use {
                it.requestFocus(View.FOCUS_DOWN, justAbove)
            }
        }

        fun choice(mode: NativeThemeMode): NativeChip {
            val selector = descendants(screen).filterIsInstance<NativeThemeSelector>().single()
            val row = descendants(selector).filterIsInstance<NativeSegmentedChoice>().single()
            return checkNotNull(row.choiceView(mode.name)).also(::assertPlaced)
        }

        fun node(view: View): AccessibilityNodeInfo = checkNotNull(view.createAccessibilityNodeInfo())
        fun tapBack() = tap(navigation)

        fun tap(view: View) {
            assertPlaced(view)
            val target = IntArray(2).also(view::getLocationOnScreen)
            val origin = IntArray(2).also(board::getLocationOnScreen)
            val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val position = MotionEvent.PointerCoords().apply {
                x = target[0] - origin[0] + view.width / 2f
                y = target[1] - origin[1] + view.height / 2f
                pressure = 1f
                size = 1f
            }
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, now, action, 1, arrayOf(pointer), arrayOf(position),
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { assertTrue(board.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
        }

        fun assertPlaced(view: View) {
            assertTrue(view.isAttachedToWindow && view.isShown)
            assertTrue(view.width > 0 && view.height > 0)
        }

        fun assertLoading(retained: Boolean) {
            assertFalse(screen.inputAllowed)
            val progress = descendants(screen).filterIsInstance<NativeCircularProgress>().single()
            assertPlaced(progress)
            val info = node(progress)
            assertEquals("android.widget.ProgressBar", info.className.toString())
            assertEquals(context.getString(smallthingz.ui.R.string.in_progress), info.stateDescription.toString())
            assertNull(info.rangeInfo)
            val back = node(navigation)
            assertTrue(back.isVisibleToUser)
            assertTrue(back.isEnabled)
            assertTrue(back.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
            assertNavigationLabel(R.string.onboarding_back)
            val focusable = arrayListOf<View>()
            screen.addFocusables(focusable, View.FOCUS_FORWARD, View.FOCUSABLES_ALL)
            assertEquals(listOf(navigation), focusable)
            if (retained) {
                assertEquals(.38f, checkNotNull(screen.sectionContent).alpha, 0f)
            } else {
                assertNull(screen.sectionContent)
                assertFalse(descendants(screen).any { it is NativeThemeSelector })
            }
        }

        suspend fun assertErrorVisible(fragment: String) {
            val event = AppFeedbackCenter.events.value.single { it.message.contains(fragment) }
            assertEquals(FeedbackTone.ERROR, event.tone)
            assertEquals("The injected error must be the actual delivery queue head", event.id,
                checkNotNull(AppFeedbackCenter.events.value.firstOrNull()).id)
            // Wait for the real collector -> Handler post -> layout chain, not just enqueue.
            // Bound the wait and retain state diagnostics if admission/mount never arrives.
            var matches = errorParagraphs(event.message)
            var turns = 0
            while (matches.isEmpty() && turns++ < 8) {
                render()
                matches = errorParagraphs(event.message)
            }
            assertEquals("Expected one real error paragraph; ${feedbackDiagnostic()}", 1, matches.size)
            val text = matches.single()
            assertPlaced(text)
            assertEquals(event.message, node(text).text.toString())
            assertTrue(node(text).isVisibleToUser)
            var view: View? = text
            while (view != null && view !== board) {
                assertTrue("Error card must have painted exposure", view.alpha > 0f)
                view = view.parent as? View
            }
        }

        private fun errorParagraphs(message: String) = descendants(feedback)
            .filterIsInstance<ParagraphView>().filter { it.getText() == message }.toList()

        /** Read-only application-owned state, emitted only in an assertion diagnostic. */
        private fun feedbackDiagnostic(): String {
            fun read(target: Any, name: String): Any? {
                var type: Class<*>? = target.javaClass
                while (type != null) {
                    try { return type.getDeclaredField(name).apply { isAccessible = true }.get(target) }
                    catch (_: NoSuchFieldException) { type = type.superclass }
                }
                return "<missing $name>"
            }
            val delivery = read(feedback, "owner")
            val allowed = delivery?.let { read(it, "allowed") } as? kotlinx.coroutines.flow.StateFlow<*>
            return "root(attached=${board.isAttachedToWindow},shown=${board.isShown},focus=${board.hasWindowFocus()}), " +
                "lifecycle=${lifecycle.currentState}, allowed=${allowed?.value}, " +
                "deliveryAllowed=${delivery?.let { read(it, "deliveryAllowed") }}, " +
                "visibleAllowed=${read(feedback, "visibleAllowed")}, pendingEvent=${read(feedback, "pendingEvent")}, " +
                "renderPosted=${read(feedback, "renderPosted")}, children=${feedback.childCount}, " +
                "queueHead=${AppFeedbackCenter.events.value.firstOrNull()}, " +
                "paragraphs=${descendants(feedback).filterIsInstance<ParagraphView>().map { it.getText() }.toList()}"
        }

        fun assertNavigationLabel(resource: Int) {
            // The source-compatible merged action exports its name on the Icon description
            // child; the parent owns the click and intentionally has no duplicate name.
            val children = arrayListOf<View>()
            screen.topBar.navigation.visual.addChildrenForAccessibility(children)
            val description = children.filterIsInstance<NativeActionDescriptionView>().single()
            assertEquals(context.getString(resource), node(description).contentDescription.toString())
            assertTrue(node(description).isVisibleToUser)
        }

        suspend fun close() {
            if (retired) return
            retired = true
            val failures = mutableListOf<Throwable>()
            fun retire(action: () -> Unit) { try { action() } catch (error: Throwable) { failures += error } }
            if (::context.isInitialized) retire(context::releaseAll)
            if (::feedback.isInitialized) retire(feedback::close)
            retire { accessibility?.close() }
            if (::scrollEvents.isInitialized) retire(scrollEvents::close)
            if (::board.isInitialized) retire(board::cancelPointerInput)
            if (::pointer.isInitialized) retire(pointer::close)
            if (::screen.isInitialized) retire(screen::close)
            if (::owner.isInitialized) retire(owner::close) // Also covers a failed screen constructor.
            if (::lifecycle.isInitialized) retire { lifecycle.currentState = Lifecycle.State.DESTROYED }
            if (::job.isInitialized) {
                job.cancel()
                // Pump Main cleanup too; cancellation of a partially constructed host still
                // includes all child IO before removing the fixture's backing directory.
                try {
                    withTimeout(10_000) {
                        while (!job.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(1) }
                    }
                } catch (failure: Throwable) { failures += failure }
            }
            if (::activity.isInitialized) retire { activity.pause().stop().destroy() }
            retire {
                check(!::job.isInitialized || job.isCompleted) { "Fixture IO is still active; preserving root and descriptors" }
                check(!ownsIoFixture || ServiceStateOsShadow.fixtureRoot == root.toPath()) {
                    "Fixture IO root changed owner; preserving root and descriptors"
                }
                if (ownsIoFixture) {
                    retire { JournalHostIoShadow.finishFixture()?.let { throw it } }
                    ServiceStateOsShadow.fixtureRoot = null
                    ownsIoFixture = false
                    while (true) AppFeedbackCenter.events.value.firstOrNull()?.let { AppFeedbackCenter.acknowledge(it.id) } ?: break
                }
                if (::root.isInitialized) retire { check(root.deleteRecursively()) }
            }
            failures.firstOrNull()?.let { first -> failures.drop(1).forEach(first::addSuppressed); throw first }
        }
    }

    private object NoNestedScroll : NativeVerticalNestedHost {
        override fun preScroll(availableY: Float, source: NativeVerticalScrollSource) = 0f
        override fun postScroll(consumedY: Float, availableY: Float, source: NativeVerticalScrollSource) = 0f
        override suspend fun preFling(availableY: Float) = 0f
        override suspend fun postFling(consumedY: Float, availableY: Float) = 0f
    }

    private companion object {
        fun awaitWindowState(description: String, reached: () -> Boolean) {
            val looper = shadowOf(Looper.getMainLooper())
            repeat(8) {
                if (reached()) return
                ShadowSystemClock.advanceBy(Duration.ofMillis(16))
                drainDueTasks(looper)
            }
            assertTrue("$description after eight frame steps", reached())
        }

        fun drainDueTasks(looper: ShadowLooper) {
            repeat(64) {
                if (looper.isIdle) return
                looper.runOneTask()
            }
            assertTrue("Main looper still has due work after 64 messages", looper.isIdle)
        }

        fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
        fun descendants(view: View): Sequence<View> = sequence {
            yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
        }
    }
}
