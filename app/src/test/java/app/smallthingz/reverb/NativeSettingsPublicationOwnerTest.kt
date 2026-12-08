package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationSlots
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationWheel
import androidx.activity.ComponentActivity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Rect
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment
import kotlin.coroutines.CoroutineContext

/** The wheel and the legacy raw-draft action share one Settings snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SettingsPublicationEnvironmentShadow::class])
class NativeSettingsPublicationOwnerTest {
    @Before fun providePlatformStoragePermissionBoundary() {
        SettingsPublicationEnvironmentShadow.queries = 0
        assertFalse(Environment.isExternalStorageManager())
        assertEquals(1, SettingsPublicationEnvironmentShadow.queries)
    }

    @Test fun successiveEditsPublishOnceAndKeepTheRawSpellingForTheAcknowledgedModel() = Fixture().use { f ->
        repeat(6) { step ->
            val seconds = 31 + step
            f.published.clear()
            f.edit("00$seconds")
            assertEquals(seconds, f.owner.snapshot.quickSaveSeconds)
            assertEquals(listOf(seconds), f.published)
            val field = f.field()
            assertEquals("00$seconds", field.value)
            assertNull(field.validationError)
        }
        val interaction = f.owner.notificationDurationInteraction
        val token = interaction.begin()
        assertTrue(interaction.pending)
        assertFalse(f.screen.page().items.single { it.id == "save" }.enabled)
        interaction.end(token)
        assertFalse(interaction.pending)
        f.edit("45")
        assertEquals(45, f.published.last())
        f.edit("46")
        assertEquals(46, f.owner.snapshot.quickSaveSeconds)
    }

    @Test fun durationEditorOwnsTextInputAndInvalidTextNeverPublishesOrEnablesDone() = Fixture().use { f ->
        val field = f.field()
        assertEquals("settings-duration", field.kind)
        val wheel = requireNotNull(field.settingsDuration)
        assertSame(f.owner.notificationDurationInteraction, wheel.interaction)
        assertEquals(f.owner.snapshot.quickSaveSeconds, wheel.seconds)
        assertTrue(field.enabled)
        assertEquals("30", field.value)
        f.edit("")
        assertEquals(30, f.owner.snapshot.quickSaveSeconds)
        assertTrue(f.published.isEmpty())
        assertEquals("", f.field().value)
        assertNotNull(f.field().validationError)
        assertFalse(f.screen.page().items.single { it.id == "save" }.enabled)
        f.edit("31")
        assertEquals(31, f.owner.snapshot.quickSaveSeconds)
        assertEquals(listOf(31), f.published)
        assertNull(f.field().validationError)
    }

    @Test fun retainedPanelReentryRehydratesButSameRouteStopPreservesItsDraft() = Fixture().use { f ->
        f.edit("0031")
        val screen = f.screen
        val oldActivation = f.owner.state.activation
        val oldModel = requireNotNull(f.field().settingsDuration)
        screen.stop() // Activity suspension, not navigation: the host still owns Settings.
        assertSame(oldActivation, f.owner.state.activation)
        assertTrue(f.owner.state.hasUnsavedChanges)
        screen.start()
        assertSame(oldActivation, f.owner.state.activation)
        assertEquals("0031", f.field().value) // No explicit hydration on this path.
        f.edit("30") // Keep the invalid overlay canonical-equal to the reopening baseline.
        f.edit("invalid")
        f.hide()
        assertFalse(f.owner.state.active)
        assertFalse(f.owner.state.interactionReady)
        assertFalse(f.owner.acceptsInput(oldActivation))
        f.resumeRetained()
        assertSame(screen, f.screen)
        assertNotSame(oldActivation, f.owner.state.activation)
        assertFalse(f.owner.state.interactionReady)
        val locked = f.screen.page()
        assertFalse(locked.editorsReady)
        assertFalse(locked.items.any { it.id == "loading" })
        assertTrue(locked.items.any { it.id == "audio.title" })
        assertTrue(locked.items.any { it.id == "storage.title" })
        val lockedDuration = locked.items.single { it.id == "quick.duration" }
        assertEquals("30", lockedDuration.value)
        val lockedModel = requireNotNull(lockedDuration.settingsDuration)
        assertNull(lockedModel.readOwner())
        val bodyActions = locked.items.filter { it.kind !in listOf("text", "heading") &&
            it.id !in listOf("nav:back", "undo", "save") }
        assertTrue(bodyActions.isNotEmpty())
        assertTrue(bodyActions.all { !it.enabled })
        val revision = f.owner.state.editRevision
        f.screen.action("quick.duration", "32")
        f.screen.action("quick.save", "")
        assertEquals(revision, f.owner.state.editRevision)
        assertEquals(30, f.owner.snapshot.quickSaveSeconds)
        assertNull(oldModel.readOwner())
        f.hydrate()
        assertNull(oldModel.readOwner())
        assertNull(lockedModel.readOwner())
        assertNotNull(requireNotNull(f.field().settingsDuration).readOwner())
        assertEquals("30", f.field().value)
        assertNull(f.field().validationError)
        f.edit("32")
        assertEquals(32, f.owner.snapshot.quickSaveSeconds)
    }

    @Test fun hiddenAttemptOverridesStayLiveButNeverEnterANewPanelsSavedState() {
        for (reenterBeforeFinish in listOf(false, true)) Fixture().use { f ->
            f.edit("0031")
            // A real UI attempt, not a disk commit or a mocked persistence authority.
            val attempt = requireNotNull(f.owner.draft.beginPersistence())
            f.hide()
            assertTrue(f.owner.state.persisting)
            val hidden = f.screen.saveState()
            assertFalse(hidden.containsKey("rawEditors"))
            assertFalse(hidden.containsKey("editorModels"))
            if (reenterBeforeFinish) f.resumeRetained()
            f.owner.draft.finishPersistence(attempt)
            if (reenterBeforeFinish) {
                assertEquals("0031", f.field().value)
                assertEquals(31, f.owner.snapshot.quickSaveSeconds)
            } else {
                assertFalse(f.screen.saveState().containsKey("rawEditors"))
                f.resumeRetained()
                assertFalse(f.owner.state.interactionReady)
                f.hydrate()
                assertEquals("30", f.field().value)
            }
        }
    }

    @Test fun hideReopenRevokesInputAndRetiresServiceAndPageOwners() = Fixture().use { f ->
        repeat(5) {
            f.edit("invalid")
            val old = f.screen
            val token = f.owner.notificationDurationInteraction.begin()
            f.hide()
            assertEquals(0, f.context.connections.size)
            old.action("quick.duration", "80")
            assertEquals(30, f.owner.snapshot.quickSaveSeconds)
            f.reopen()
            assertEquals(1, f.context.connections.size)
            val replacement = f.owner.notificationDurationInteraction.begin()
            f.owner.notificationDurationInteraction.end(token)
            assertTrue(f.owner.notificationDurationInteraction.pending)
            f.owner.notificationDurationInteraction.end(replacement)
            assertFalse(f.owner.notificationDurationInteraction.pending)
            old.action("quick.duration", "90")
            assertEquals(30, f.owner.snapshot.quickSaveSeconds)
            assertEquals("30", f.field().value)
            f.edit("31")
            assertEquals(31, f.owner.snapshot.quickSaveSeconds)
        }
        f.retire()
        val value = f.owner.snapshot.quickSaveSeconds
        val publications = f.published.size
        f.screen.action("quick.duration", "99")
        f.owner.childInteractionChanged()
        assertEquals(value, f.owner.snapshot.quickSaveSeconds)
        assertEquals(publications, f.published.size)
        assertEquals(0, f.lifecycle.observerCount)
        assertEquals(0, f.context.connections.size)
        assertEquals(f.context.binds, f.context.unbinds)
    }

    @Test fun flacSliderKeepsOwnEchoAndRejectsReplacedOwnersBeforeRedraw() = Fixture().use { f ->
        fun replace(format: ExportFormat, pcm: PcmSampleFormat, level: Int) {
            val draft = f.owner.state.displayed
            f.owner.draft.edited(draft.copy(snapshot = draft.snapshot.copy(
                format = format, sampleFormat = pcm, flacCompression = level)))
        }
        fun slider() = f.screen.page().items.single { it.kind == "compression-slider" }

        replace(ExportFormat.WAV, PcmSampleFormat.PCM_16, 5)
        val collapsed = f.screen.page().items
        assertFalse(collapsed.single { it.id == "flac" }.checked)
        assertFalse(collapsed.any { it.kind == "compression-slider" })
        f.screen.action("flac", "")
        val first = slider()
        assertEquals(f.context.getString(R.string.compression_level), first.label)
        assertEquals("5", first.value)
        assertTrue(first.enabled)
        assertNotNull(first.editorRestoreKey)
        assertFalse(f.screen.page().items.any { it.id == "choice.level" })

        for (value in listOf("0", "8", "3")) {
            f.screen.action(first.id, value) // The owner synchronously republishes each accepted edit.
            val echo = slider()
            assertEquals(first.id, echo.id)
            assertEquals(first.editorRestoreKey, echo.editorRestoreKey)
            assertEquals(value, echo.value)
            assertEquals(value.toInt(), f.owner.snapshot.flacCompression)
        }
        val revision = f.owner.state.editRevision
        for (invalid in listOf("", "-1", "9", "3.5", "08", "+3"))
            f.screen.action(first.id, invalid)
        assertEquals(revision, f.owner.state.editRevision)

        f.publishPage = false
        replace(ExportFormat.FLAC, PcmSampleFormat.PCM_16, 3) // Same displayed number, new draft revision.
        f.screen.action(first.id, "7")
        assertEquals(3, f.owner.snapshot.flacCompression)
        val replacement = slider()
        assertNotEquals(first.id, replacement.id)
        assertNotEquals(first.editorRestoreKey, replacement.editorRestoreKey)
        f.screen.action(first.id, "6")
        assertEquals(3, f.owner.snapshot.flacCompression)
        f.screen.action(replacement.id, "6")
        f.screen.action(replacement.id, "7")
        assertEquals(7, f.owner.snapshot.flacCompression)

        val saving = requireNotNull(f.owner.draft.beginPersistence())
        try {
            f.screen.action(replacement.id, "0")
            assertEquals(7, f.owner.snapshot.flacCompression)
            assertFalse(slider().enabled)
        } finally { f.owner.draft.finishPersistence(saving) }
        val resumed = slider()
        assertTrue(resumed.enabled)
        assertNotEquals(replacement.id, resumed.id)
        replace(ExportFormat.FLAC, PcmSampleFormat.PCM_FLOAT, 7)
        f.screen.action(resumed.id, "1")
        assertEquals(7, f.owner.snapshot.flacCompression)
        assertFalse(slider().enabled)
        assertTrue(f.screen.page().items.single { it.id == "flac" }.enabled)
        f.screen.action("flac", "")
        assertEquals(ExportFormat.WAV, f.owner.snapshot.format)
        assertFalse(f.screen.page().items.any { it.kind == "compression-slider" })
    }

    @Test fun discreteActionsAcknowledgeBeforeTheActualOwnerRebindsTheirWheel() = Fixture().use { f ->
        val wheel = f.wheel()
        repeat(6) { index ->
            val seconds = 31 + index
            f.published.clear()
            f.acceptProgress(wheel, seconds)
            assertEquals(seconds, f.owner.snapshot.quickSaveSeconds)
            assertEquals(listOf(seconds), f.published)
            assertSame(wheel, f.mountedWheel())
        }
    }

    @Test fun hideReopenRevokesHeldGestureAndRetiresServiceAndSectionOwners() = Fixture().use { f ->
        repeat(5) {
            val old = f.wheel()
            val column = old.getChildAt(2)
            val start = SystemClock.uptimeMillis()
            fun touch(action: Int, y: Float): Boolean {
                val event = MotionEvent.obtain(start, start + 8L, action, column.width * .5f, y, 0)
                return try { column.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            f.assertInputReady(old, column)
            val downHandled = touch(MotionEvent.ACTION_DOWN, column.height * .5f)
            assertTrue("Seconds column rejected DOWN. ${f.publicationState()}", downHandled)
            assertTrue(f.owner.notificationDurationInteraction.pending)
            f.hide()
            assertFalse(f.owner.notificationDurationInteraction.pending)
            assertEquals(0, f.context.connections.size)
            assertFalse(f.setProgress(old, 80))
            f.reopen()
            val next = f.wheel()
            assertNotSame(old, next)
            assertEquals(1, f.context.connections.size)
            touch(MotionEvent.ACTION_UP, column.height * .9f)
            assertEquals(30, f.owner.snapshot.quickSaveSeconds)
            assertFalse(f.setProgress(old, 90))
            f.acceptProgress(next, 31)
        }
        val last = f.wheel()
        f.retire()
        val count = f.published.size
        assertFalse(f.setProgress(last, 99))
        assertEquals(count, f.published.size)
        assertEquals(0, f.lifecycle.observerCount)
        assertEquals(f.context.binds, f.context.unbinds)
    }

    @Test fun rendererFailureAfterCommitDoesNotLeaveOwnerPublicationGateHeld() = Fixture().use { f ->
        val wheel = f.wheel()
        val expected = IllegalStateException("fixture renderer failure")
        f.published.clear()
        f.renderFailure = expected
        assertSame(expected, assertThrows(IllegalStateException::class.java) { f.acceptProgress(wheel, 31) })
        assertEquals(31, f.owner.snapshot.quickSaveSeconds)
        assertEquals(listOf(31), f.published)
        f.acceptProgress(wheel, 32)
        assertEquals(32, f.published.last())
        assertEquals(0, NativeSettingsOwner::class.java.getDeclaredField("draftReconciliationDepth")
            .apply { isAccessible = true }.getInt(f.owner))
    }

    private class CountingContext(base: Context) : ContextWrapper(base) {
        val connections = mutableSetOf<ServiceConnection>()
        var binds = 0
        var unbinds = 0
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            assertEquals(0, flags) // Settings must never auto-create the recording Service.
            assertTrue(connections.add(connection))
            binds++
            return true
        }
        override fun unbindService(connection: ServiceConnection) {
            assertTrue(connections.remove(connection))
            unbinds++
        }
    }

    @Test fun pauseWithoutStopRevokesInvalidRawDraftBackConfirmation() = Fixture().use { f ->
        f.edit("invalid")
        assertFalse(f.owner.state.hasUnsavedChanges)
        assertNotNull(f.field().validationError)
        val revision = f.owner.state.editRevision
        val armedAt = SystemClock.uptimeMillis()
        f.screen.back()
        assertEquals(0, f.navigations)
        assertTrue(f.screen.page().items.any { it.id == "back.hint" })

        f.pauseAndResumeWithoutStop {
            assertFalse(f.screen.page().items.any { it.id == "back.hint" })
        }
        assertFalse(f.screen.page().items.any { it.id == "back.hint" })
        assertTrue(SystemClock.uptimeMillis() - armedAt in 0L..2_000L)
        assertEquals(revision, f.owner.state.editRevision)
        f.screen.back()
        assertEquals(0, f.navigations)
        assertEquals("invalid", f.field().value)
        assertTrue(f.screen.page().items.any { it.id == "back.hint" })
        f.screen.back()
        assertEquals(1, f.navigations)
        assertFalse(f.owner.state.hasUnsavedChanges)
    }

    private class Fixture : LifecycleOwner, AutoCloseable {
        private val activity = run {
            // The legacy Robolectric window session samples APP_VISIBLE when the decor is registered.
            val option = "robolectric.areWindowsMarkedVisible"
            val previous = System.setProperty(option, "true")
            try {
                Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
            } finally {
                if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
            }
        }
        private val slots = NativeSettingsDurationSlots()
        private var mounted = false
        private var boundDuration: NativeSettingsDurationModel? = null
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        val context = CountingContext(activity.get())
        val root = FrameLayout(activity.get()).also { activity.get().setContentView(it) }
        // Hydration uses an explicit immutable fixture read below. Background storage scans and
        // hydration retries are parked; this is not IO/cancellation or physical Service coverage.
        private val scope = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        })
        var panelActive = true
        var publishPage = true
        val published = mutableListOf<Int>()
        var renderFailure: RuntimeException? = null
        private var retired = false
        var navigations = 0
        val owner = NativeSettingsOwner(context, root, lifecycle, scope, true,
            isPanelActive = { panelActive }, onThemePreview = {}, releaseInputFocus = {},
            launchDirectory = { error("Unexpected directory launch") }, onBack = { navigations++ })
        var screen = settingsTestScreen(activity.get(), owner, currentRoute = { panelActive })
            private set
        init {
            hydrate()
            owner.start {
                if (panelActive && publishPage) {
                    val page = screen.page()
                    if (mounted) placeWheel(page)
                }
                published.add(owner.snapshot.quickSaveSeconds)
                renderFailure?.let { renderFailure = null; throw it }
            }
            assertTrue(root.isAttachedToWindow)
            assertTrue(SettingsPublicationEnvironmentShadow.queries > 1)
            assertNotNull(owner.notificationEditRevision())
            published.clear()
        }
        fun hydrate() = runBlocking {
            val values = resolveNativeSettingsRestoredDraft(SettingsUiDraft.normalized(SettingsSnapshot(
                oneShotRetentionTime = 300, loopingRetentionTime = 600,
                quickSaveEnabled = true, quickSaveSeconds = 30,
            )), listOf(InputRouteMode.AUTO))
            assertEquals(SettingsDraftHydrationResult.APPLIED, owner.draft.hydrate(
                readDurable = { SettingsDraftBaseline(values, null) }, restoreFields = { it }))
        }
        private fun placeWheel(page: NativePage) {
            slots.retain(page.items)
            val item = page.items.singleOrNull { it.id == "quick.duration" }
            if (item != null) slots.bind(root, item, intArrayOf(0, 0, 0, 320, 160), 0, true, false)
            boundDuration = item?.settingsDuration
        }

        fun wheel(): NativeSettingsDurationWheel {
            mounted = true
            placeWheel(screen.page())
            val decor = activity.get().window.decorView
            val metrics = decor.resources.displayMetrics
            fun exact(pixels: Int) = View.MeasureSpec.makeMeasureSpec(pixels, View.MeasureSpec.EXACTLY)
            decor.measure(exact(maxOf(320, metrics.widthPixels)), exact(maxOf(160, metrics.heightPixels)))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            return mountedWheel()
        }

        fun mountedWheel() = requireNotNull(root.findViewWithTag<NativeSettingsDurationWheel>("quick.duration"))

        fun publicationState() = "bound=${boundDuration?.revision}, live=${boundDuration?.readOwner?.invoke()}, max=${boundDuration?.maximum}, " +
            "draft=${owner.state.editRevision}, seconds=${owner.snapshot.quickSaveSeconds}, " +
            "pending=${owner.notificationDurationInteraction.pending}, published=$published"

        fun assertInputReady(wheel: NativeSettingsDurationWheel, receiver: View) {
            val model = requireNotNull(boundDuration)
            val visible = Rect()
            val onScreen = receiver.getGlobalVisibleRect(visible)
            val status = "receiver=${receiver.javaClass.simpleName} ${receiver.width}x${receiver.height}, " +
                "attached=${receiver.isAttachedToWindow}, shown=${receiver.isShown}, window=${receiver.windowVisibility}, " +
                "focus=${receiver.hasWindowFocus()}, enabled=${receiver.isEnabled}, rect=$visible, ${publicationState()}"
            assertSame(status, mountedWheel(), wheel)
            assertSame(status, root, wheel.parent)
            if (receiver !== wheel) assertSame(status, wheel, receiver.parent)
            assertTrue(status, receiver.isAttachedToWindow && receiver.isShown && receiver.hasWindowFocus() &&
                receiver.windowVisibility == View.VISIBLE && receiver.isEnabled && wheel.isEnabled && onScreen)
            assertEquals(status, 320, wheel.width)
            assertEquals(status, 160, wheel.height)
            assertSame(status, owner.notificationDurationInteraction, model.interaction)
            assertFalse(status, model.interaction.pending)
            assertEquals(status, owner.snapshot.quickSaveSeconds, model.seconds)
            assertEquals(status, owner.state.editRevision, model.revision)
            assertEquals(status, model.revision, model.readOwner())
        }

        fun acceptProgress(wheel: NativeSettingsDurationWheel, seconds: Int) {
            assertInputReady(wheel, wheel)
            assertTrue("Requested $seconds seconds. ${publicationState()}", seconds in 1..requireNotNull(boundDuration).maximum)
            val accepted = setProgress(wheel, seconds)
            assertTrue("SET_PROGRESS($seconds) returned false. ${publicationState()}", accepted)
        }

        fun setProgress(wheel: NativeSettingsDurationWheel, seconds: Int) =
            wheel.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, seconds.toFloat())
            })

        fun field() = screen.page().items.single { it.id == "quick.duration" }
        fun edit(raw: String) {
            assertTrue(field().enabled)
            screen.action("quick.duration", raw)
        }
        fun pauseAndResumeWithoutStop(whilePaused: () -> Unit) {
            activity.pause()
            lifecycle.currentState = Lifecycle.State.STARTED
            whilePaused()
            activity.resume().windowFocusChanged(true)
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        fun hide() {
            panelActive = false
            screen.stop()
            mounted = false
            slots.clear()
            boundDuration = null
        }
        fun reopen() {
            panelActive = true
            screen = settingsTestScreen(activity.get(), owner, currentRoute = { panelActive }, start = false)
            screen.start()
            hydrate()
        }
        fun resumeRetained() {
            panelActive = true
            screen.start()
        }
        fun retire() {
            if (retired) return
            retired = true
            panelActive = false
            slots.clear()
            screen.close()
        }
        override fun close() {
            try { retire() } finally {
                scope.cancel()
                activity.pause().stop().destroy()
            }
        }
    }
}

/** Supply a real owner with fixture-specific storage, focus and lifecycle to the production form. */
internal fun settingsTestScreen(
    hostActivity: ComponentActivity,
    owner: NativeSettingsOwner,
    saved: Bundle? = null,
    currentRoute: () -> Boolean = { true },
    start: Boolean = true,
): NativeSettingsScreen {
    val screen = NativeSettingsScreen(object : NativeScreenHost {
        override val activity = hostActivity
        override val isCurrentRoute get() = currentRoute()
        override fun invalidate() {}
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun navigate(route: String) = error("Unexpected navigation to $route")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
    })
    saved?.let(screen::restoreState)
    NativeSettingsScreen::class.java.getDeclaredField("owner").apply { isAccessible = true }.set(screen, owner)
    if (start) screen.start()
    return screen
}

/** Only the unrelated all-files app-op is fixed. Keep normal Robolectric Environment behavior. */
@Implements(Environment::class)
class SettingsPublicationEnvironmentShadow : ShadowEnvironment() {
    companion object {
        var queries = 0
        @JvmStatic @Implementation fun isExternalStorageManager(): Boolean {
            queries++
            return false
        }
    }
}
