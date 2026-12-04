package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import androidx.activity.ComponentActivity
import java.util.concurrent.TimeUnit

/** Stop at the recorder handoff. Queue and terminal events go through the exact receiver
 * constructed for Home's pinned export, including its real UI and terminal callbacks. */
@Implements(ReverbService::class, isInAndroidSdk = false)
class HomeExportServiceShadow {
    lateinit var receiver: ReverbService.AudioFileReceiver
    @Implementation
    fun dumpRecordingRange(snapshot: ReverbService.TimelineSnapshot, start: Float, end: Float,
                           receiver: ReverbService.AudioFileReceiver, name: String) {
        this.receiver = receiver
        snapshot.close()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeExportServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeSavedNoticeTest {
    @get:Rule val temp = TemporaryFolder()
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = controller.get()
    private val host = object : NativeScreenHost {
        override val activity get() = this@NativeHomeSavedNoticeTest.activity
        override fun invalidate() { activity.window.decorView.invalidate() }
        override fun navigate(route: String) = error(route)
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun previewTheme(mode: AppThemeMode?) {}
    }
    private val screen = NativeHomeScreen(host, NativeBlobBinding(activity))
    private val recorder = Robolectric.buildService(ReverbService::class.java).get()
    private val main = shadowOf(Looper.getMainLooper())
    private val saved get() = screen.page().items.singleOrNull { it.id == "home.status" }?.label ==
        activity.getString(R.string.recording_saved)

    @Before fun start() {
        shadowOf(activity.application).grantPermissions(RECORD_AUDIO)
        activity.setContentView(FrameLayout(activity))
        controller.visible().windowFocusChanged(true)
        screen.start()
        frame()
        assertTrue(activity.window.decorView.hasWindowFocus())
        assertTrue(activity.window.decorView.width > 0)
    }
    @After fun close() {
        screen.close()
        controller.pause().stop().destroy()
    }

    private fun frame() {
        activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
        main.idleFor(80, TimeUnit.MILLISECONDS)
    }

    private fun submit(): ReverbService.AudioFileReceiver {
        PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {}).use { store ->
            val snapshot = ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000, 1.0))
            screen.submitPinnedExport(recorder, ExportRange(0f, 1f, null), snapshot)
        }
        return Shadow.extract<HomeExportServiceShadow>(recorder).receiver
    }

    private fun ready(id: String) {
        submit().fileReady(RecordingEntity(id, id, "audio/wav", 0, 1000, 24, "PCM",
            RecordingStorageType.FILE, ""))
        assertTrue(saved)
    }

    @Test fun queueAdmissionDoesNotAnnounceCommittedRecording() {
        fun files() = screen.page().items.single { it.id == "nav:library" }
        assertTrue(files().enabled)
        val receiver = submit()
        assertFalse(files().enabled)
        screen.action("nav:library", "")
        receiver.saveQueued("durable-job")
        frame()
        assertTrue(files().enabled)
        assertFalse(saved)
        assertFalse(screen.page().items.any { it.id == "home.status" })
    }

    @Test fun failedExportKeepsHomeBeneathTheDismissibleErrorSheet() {
        submit().fileFailed("Recorder could not finish", null)
        val page = screen.page()
        assertTrue(page.items.any { it.id == "nav:incidents" })
        val sheet = requireNotNull(page.sheet)
        assertEquals("Recorder could not finish", sheet.message)
        assertEquals(sheet.dismissId, sheet.actions.single().id)
        screen.action("nav:incidents", "")
        assertEquals(sheet, screen.page().sheet)
        screen.action(sheet.dismissId, "")
        assertNull(screen.page().sheet)
        assertFalse(screen.back())
    }

    @Test fun stopRetainsSavedAndStartsAFullDeadlineWhenHomeIsVisibleAgain() {
        ready("one")
        frame()
        main.idleFor(950, TimeUnit.MILLISECONDS)
        screen.stop()
        main.idleFor(3000, TimeUnit.MILLISECONDS)
        screen.start()
        assertTrue(saved)
        frame()
        main.idleFor(1000, TimeUnit.MILLISECONDS)
        assertTrue(saved)
        main.idleFor(600, TimeUnit.MILLISECONDS)
        assertFalse(saved)
    }

    @Test fun retiredDeadlineCannotDismissTheNextVisibleRecording() {
        ready("first")
        frame()
        main.idleFor(1000, TimeUnit.MILLISECONDS)
        ready("next")
        frame()
        main.idleFor(650, TimeUnit.MILLISECONDS)
        assertTrue(saved)
        main.idleFor(900, TimeUnit.MILLISECONDS)
        assertFalse(saved)
    }
}
