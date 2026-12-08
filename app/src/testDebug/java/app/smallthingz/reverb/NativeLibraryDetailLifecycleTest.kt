package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryDetailLifecycleTest {
    @Test fun focusRegainUsesCompletedProofAndClearsSelectionForTheRequestedRecording() = LibraryScreenFixture().use { f ->
        f.start()
        f.tap(f.row(f.a).id, "select")
        f.owner.windowFocusChanged(false)
        val gate = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = gate
        f.request(f.b)
        val scans = f.scans
        gate.complete(f.catalog)
        f.idle()
        assertTrue(f.starts.isEmpty())
        assertTrue(f.page().items.any { it.id == "library.selection.clear" })
        f.owner.windowFocusChanged(true)
        f.idle()
        assertEquals(scans, f.scans)
        assertEquals(listOf(f.b), f.starts)
        assertEquals(1, f.consumed)
        assertFalse(f.page().items.any { it.id == "library.selection.clear" })
        val mounted = f.details.single()
        f.request(f.b, "second-notification")
        assertSame(mounted, f.details.single())
        assertEquals(listOf(f.b, f.b), f.starts)
        assertEquals(2, f.consumed)
    }

    @Test fun pauseWithoutStopRevokesAnInflightScanAndResumeRequiresFreshProof() = LibraryScreenFixture().use { f ->
        f.start()
        val old = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = old
        f.request(f.a)
        val scans = f.scans
        f.owner.pause()
        old.complete(f.catalog)
        f.idle()
        assertTrue(f.starts.isEmpty())
        val fresh = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = fresh
        f.owner.resume().windowFocusChanged(true)
        f.idle()
        assertEquals(scans + 1, f.scans)
        assertTrue(f.starts.isEmpty())
        fresh.complete(f.catalog)
        f.idle()
        assertEquals(listOf(f.a), f.starts)
        assertEquals(1, f.consumed)
    }

    @Test fun explicitRenameCancelRetriesVerifiedNotificationOnce() = LibraryScreenFixture().use { f ->
        f.start()
        f.menu(f.a, "rename")
        f.request(f.b)
        assertTrue(f.starts.isEmpty())
        val scans = f.scans
        f.tap(f.page().items.single { it.id.endsWith(".cancel") }.id)
        assertEquals(listOf(f.b), f.starts)
        assertEquals(1, f.consumed)
        assertEquals(scans, f.scans)
    }

    @Test fun unavailableNotificationQueuesTimedFeedbackWhileScrolledWithUndo() = LibraryScreenFixture().use { f ->
        f.catalog = List(100) { f.recording("item$it") }
        f.start()
        val window = checkNotNull(f.page().libraryWindow)
        window.request(window.revision, 80, 95)
        f.measured = intArrayOf(83, 12)
        f.menu(f.catalog[83], "delete")
        val earlier = AppFeedbackCenter.events.value.map { it.id }.toSet()
        f.request(f.b)
        val event = AppFeedbackCenter.events.value.single { it.id !in earlier }
        try {
            assertEquals(f.host.activity.getString(R.string.recording_unavailable), event.message)
            assertEquals(FeedbackTone.ERROR, event.tone)
            assertTrue(f.page().items.any { it.id.endsWith(".undo") })
            assertFalse(f.page().items.any { it.id == "library.notice" })
            assertTrue(f.starts.isEmpty())
        } finally { AppFeedbackCenter.acknowledge(event.id) }
    }

    @Config(application = RejectPlaybackStartApplication::class)
    @Test fun serviceRejectionPostsAnErrorWithoutLeavingARowNotice() = LibraryScreenFixture().use { f ->
        f.start()
        f.serviceAccepts = false
        val earlier = AppFeedbackCenter.events.value.map { it.id }.toSet()
        f.request(f.a)
        val event = AppFeedbackCenter.events.value.single { it.id !in earlier }
        try {
            assertEquals(rejectedPlaybackMessage(f.host.activity), event.message)
            assertEquals(FeedbackTone.ERROR, event.tone)
            assertEquals(1, f.consumed)
            assertFalse(f.page().items.any { it.id == "library.notice" })
        } finally { AppFeedbackCenter.acknowledge(event.id) }
    }

    @Test fun stopDuringDetailWorkKeepsIntervalAndRawDraftThroughRepeatedVerificationAndPrepare() = LibraryScreenFixture().use { f ->
        f.start()
        f.menu(f.a, "trim")
        val first = f.details.single()
        assertEquals(1, first.interactiveTrims)
        f.host.activity.setContentView(first.view)
        f.idle()
        assertTrue(first.view.isAttachedToWindow && first.view.isShown && first.view.hasWindowFocus())
        first.prepared = true
        first.interval(125, 1700)
        val field = f.page().items.single { it.id.endsWith(".start") }
        f.tap(field.id, "")
        f.screen.stop()
        assertTrue(first.closed)
        val verification = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = verification
        f.start()
        assertEquals(1, f.details.size)
        assertFalse(f.page().editorsReady)
        verification.complete(f.catalog)
        f.idle()
        val second = f.details.last()
        assertEquals(125 to 1700, second.pending)
        assertEquals(0, second.interactiveTrims)
        assertEquals("", f.page().items.single { it.id.endsWith(".start") }.value)
        f.screen.stop()
        assertTrue(second.closed)
        f.start()
        val third = f.details.last()
        assertEquals(3, f.details.size)
        assertEquals(125 to 1700, third.pending)
        assertEquals(0, third.interactiveTrims)
        assertFalse(f.page().editorsReady)
        f.screen.stop()
        f.scanGate = null
        f.catalog = listOf(f.a.copy(fileIdentity = "replacement"), f.b)
        f.start()
        assertEquals(3, f.details.size)
        assertTrue(f.details.all { it.closed })
        assertFalse(f.page().items.any { it.kind == "library-range" })
        assertTrue(f.starts.isEmpty())
    }
}
