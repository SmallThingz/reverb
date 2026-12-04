package app.smallthingz.reverb

import android.app.Application
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeSavedNoticeTest : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()
    private val boundRecorder = recorder()
    private val recorderCallbacks = Shadow.extract<HomeClearServiceShadow>(boundRecorder)
    private val saved get() = screen.page().items.singleOrNull { it.id == "home.status" }?.label ==
        activity.getString(R.string.recording_saved)

    @Before fun start() {
        activity.setContentView(FrameLayout(activity))
        onInvalidated = { activity.window.decorView.invalidate() }
        bindRecorder()
        frame()
        assertTrue(activity.window.decorView.hasWindowFocus())
        assertTrue(activity.window.decorView.width > 0)
    }

    private fun bindRecorder() {
        val previousReads = recorderCallbacks.reads.size
        connect(boundRecorder)
        assertEquals(previousReads + 1, recorderCallbacks.reads.size)
        recorderCallbacks.reads.last().state(1, false, ReverbService.BufferSlot.ONE_SHOT,
            1f, 4096L, 0f, 0L, true, false, true, RetentionMode.TIME, false)
        assertTrue(screen.page().items.single { it.id == "home.full.one" }.enabled)
    }

    private fun frame() {
        activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
        main.idleFor(80, TimeUnit.MILLISECONDS)
    }

    private fun submit(): ReverbService.AudioFileReceiver {
        PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {}).use { store ->
            val snapshot = ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000, 1.0))
            val previousRequests = recorderCallbacks.snapshotSlots.size
            screen.action("home.full.one", "")
            assertEquals(previousRequests + 1, recorderCallbacks.snapshotSlots.size)
            assertEquals(ReverbService.BufferSlot.ONE_SHOT, recorderCallbacks.snapshotSlots.last())
            recorderCallbacks.snapshotReply(snapshot)
        }
        return recorderCallbacks.exportReceiver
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
        val firstConnection = activity.connections.single()
        screen.stop()
        assertTrue(activity.connections.isEmpty())
        main.idleFor(3000, TimeUnit.MILLISECONDS)
        bindRecorder()
        assertNotSame(firstConnection, activity.connections.single())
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
