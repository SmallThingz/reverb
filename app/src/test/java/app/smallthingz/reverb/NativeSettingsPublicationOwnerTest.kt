package app.smallthingz.reverb

import androidx.activity.ComponentActivity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Environment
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

/** The current Settings page publishes notification duration as an editable text field. */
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
        assertEquals("edit", field.kind)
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

    @Test fun rendererFailureAfterCommitDoesNotLeaveOwnerPublicationGateHeld() = Fixture().use { f ->
        val expected = IllegalStateException("fixture renderer failure")
        f.renderFailure = expected
        assertSame(expected, assertThrows(IllegalStateException::class.java) { f.edit("31") })
        assertEquals(31, f.owner.snapshot.quickSaveSeconds)
        f.edit("32")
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

    private class WindowRoot(context: Context) : FrameLayout(context) {
        override fun hasWindowFocus() = true // Only focus is simulated; attachment is the real window.
    }

    private class Fixture : LifecycleOwner, AutoCloseable {
        private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        val context = CountingContext(activity.get())
        val root = WindowRoot(context).also { activity.get().setContentView(it) }
        // Hydration uses an explicit immutable fixture read below. Background storage scans and
        // hydration retries are parked; this is not IO/cancellation or physical Service coverage.
        private val scope = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        })
        var panelActive = true
        val published = mutableListOf<Int>()
        var renderFailure: RuntimeException? = null
        private var retired = false
        val owner = NativeSettingsOwner(context, root, lifecycle, scope, true,
            isPanelActive = { panelActive }, onThemePreview = {}, releaseInputFocus = {},
            launchDirectory = { error("Unexpected directory launch") }, onBack = {})
        var screen = settingsTestScreen(activity.get(), owner)
            private set
        init {
            hydrate()
            owner.start {
                if (panelActive) screen.page()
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
        fun field() = screen.page().items.single { it.id == "quick.duration" }
        fun edit(raw: String) {
            assertTrue(field().enabled)
            screen.action("quick.duration", raw)
        }
        fun hide() {
            screen.stop()
            panelActive = false
            owner.setActive(false)
        }
        fun reopen() {
            panelActive = true
            owner.setActive(true)
            hydrate()
            screen = settingsTestScreen(activity.get(), owner)
        }
        fun retire() {
            if (retired) return
            retired = true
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
): NativeSettingsScreen {
    val screen = NativeSettingsScreen(object : NativeScreenHost {
        override val activity = hostActivity
        override fun invalidate() {}
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun navigate(route: String) = error("Unexpected navigation to $route")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
    })
    saved?.let(screen::restoreState)
    NativeSettingsScreen::class.java.getDeclaredField("owner").apply { isAccessible = true }.set(screen, owner)
    screen.start()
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
