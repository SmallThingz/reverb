package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeSavedSummary
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Implements(NotifyFileReceiver::class, isInAndroidSdk = false)
class HomeSaveFallbackProbe {
    val delivered = mutableListOf<String>()
    @Implementation fun fileReady(recording: RecordingEntity) { delivered += recording.id }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeSavedNoticeTest : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()
    private val boundRecorder = recorder()
    private val recorderCallbacks = Shadow.extract<HomeClearServiceShadow>(boundRecorder)
    private val saved get() = screen.page().let { page ->
        page.homeCaptureSummary is HomeSavedSummary && page.items.none { it.id == "home.status" }
    }

    @Before fun start() {
        activity.setContentView(FrameLayout(activity), ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        controller.windowFocusChanged(true)
        onInvalidated = { activity.window.decorView.invalidate() }
        bindRecorder()
        frame()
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

    private fun visibleReceiver(): ReverbService.AudioFileReceiver {
        val receiver = submit()
        val decor = activity.window.decorView
        val page = screen.page()
        assertNoncancellableSaving(page)
        assertTrue(page.items.any { it.kind == "blob" })
        assertNull(page.sheet)
        assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
        assertFalse(activity.isFinishing || activity.isDestroyed)
        assertTrue("Decor detached before terminal delivery", decor.isAttachedToWindow)
        assertTrue("Decor hidden before terminal delivery", decor.isShown)
        assertEquals(View.VISIBLE, decor.windowVisibility)
        assertTrue("Decor lost focus before terminal delivery", decor.hasWindowFocus())
        assertTrue("Terminal decor measured ${decor.width} × ${decor.height}", decor.width > 0 && decor.height > 0)
        return receiver
    }

    private fun ready(id: String) {
        visibleReceiver().fileReady(RecordingEntity(id, id, "audio/wav", 0, 1000, 24, "PCM",
            RecordingStorageType.FILE, ""))
        assertTrue("First visible terminal card missing for $id, process feedback=$newEvents", saved)
        val summary = requireNotNull(screen.page().homeCaptureSummary as? HomeSavedSummary)
        assertEquals(id, summary.title)
        val duration = activity.getString(R.string.duration_seconds, 1L)
        assertEquals("$duration • ${formatShortFileSize(24L)}", summary.metadata.subtitle)
        val epochTime = android.text.format.DateFormat.getTimeFormat(activity).format(java.util.Date(0L))
        assertEquals(epochTime, summary.metadata.timestamp)
        assertNull(summary.metadata.playingDescription)
    }

    @Test
    @Config(shadows = [HomeClearServiceShadow::class, HomeSaveFallbackProbe::class],
        instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.NotifyFileReceiver"])
    fun serviceHeldReceiverReleasesHomeOnQueueOrDetachAndCommitsOnce() {
        val prefs = getRecorderPreferences(activity)
        val selection = PrefKey.RANGE_EXPORT_ONE_SHOT_SELECTION_MILLIS
        val offset = PrefKey.RANGE_EXPORT_ONE_SHOT_END_OFFSET_MILLIS
        val oldSelection = prefs.snapshotDurablePreferenceValue(selection)
        val oldOffset = prefs.snapshotDurablePreferenceValue(offset)
        try {
            for (queueFirst in listOf(true, false)) {
                val receiver = submit() as SaveResultReceiver
                val uiTerminal = ReflectionHelpers.getField<AtomicReference<*>>(receiver, "uiTerminal")
                val fallback = ReflectionHelpers.getField<NotifyFileReceiver>(receiver, "fallback")
                val probe = Shadow.extract<HomeSaveFallbackProbe>(fallback)
                assertNotNull(uiTerminal.get())
                assertSame(receiver, ReflectionHelpers.getField<SaveResultReceiver>(screen, "saveReceiver"))
                if (queueFirst) receiver.saveQueued("queued")
                else screen.stop()
                assertNull(uiTerminal.get())
                assertNull(ReflectionHelpers.getField<SaveResultReceiver?>(screen, "saveReceiver"))
                if (queueFirst) screen.stop() else receiver.saveQueued("queued")
                assertTrue(probe.delivered.isEmpty())
                assertTrue(prefs.edit().putLong(selection, 10L).commit())
                val recording = RecordingEntity("result", "result.wav", "audio/wav", 0, 675, 24, "PCM",
                    RecordingStorageType.FILE, "")
                receiver.fileReady(recording)
                receiver.fileReady(recording.copy(id = "duplicate", durationMillis = 225L))
                assertEquals(listOf(recording.id), probe.delivered)
                assertEquals(675L, prefs.safeLong(selection, -1L))
                if (queueFirst) bindRecorder()
            }
        } finally {
            assertTrue(prefs.edit().restoreDurablePreferenceValue(selection, oldSelection)
                .restoreDurablePreferenceValue(offset, oldOffset).commit())
        }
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
        visibleReceiver().fileFailed("Recorder could not finish", null)
        val page = screen.page()
        assertTrue(page.items.any { it.id == "nav:incidents" })
        val sheet = requireNotNull(page.sheet) { "Missing terminal error sheet, process feedback=$newEvents" }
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
