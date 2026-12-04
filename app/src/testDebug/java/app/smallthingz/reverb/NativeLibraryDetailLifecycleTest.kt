package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

internal class LibraryScreenFixture(
    rowIo: CoroutineDispatcher = Dispatchers.IO,
    describeLocation: (Context, RecordingEntity) -> String = ::describeRecordingLocation,
) : AutoCloseable {
    val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
    private val main = shadowOf(Looper.getMainLooper())
    fun idle() { main.idle() }
    val a = recording("A")
    val b = recording("B")
    var catalog = listOf(a, b)
    var scanGate: CompletableDeferred<List<RecordingEntity>>? = null
    var scans = 0
    var consumed = 0
    val starts = mutableListOf<RecordingEntity>()
    val details = mutableListOf<Detail>()
    var serviceAccepts = true
    val transport = MutableStateFlow(RecordingPlaybackState())
    var measured: IntArray? = null
    val placements = mutableListOf<Pair<String, Int>>()
    val host = object : NativeScreenHost {
        override val activity = owner.get()
        override fun navigate(route: String) = error(route)
        override fun invalidate() = Unit
        override fun viewportPosition(rows: List<String>) = measured?.copyOf()
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) { placements += rows[index] to offset }
        override fun previewTheme(mode: AppThemeMode?) = Unit
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
    }
    val screen = NativeLibraryScreen(host, knownRecordings = { catalog }, refreshRecordings = {
        scans++
        scanGate?.await() ?: catalog
    }, openDetail = { context, row, id, _, _, _ ->
        check(details.all { it.closed }) { "Previous range owner still mounted" }
        Detail(id, View(context), row.durationMillis.toInt()).also(details::add)
    }, playSaved = { context, row ->
        starts += row
        if (!serviceAccepts) RecordingPlayback.play(context, row)
    },
        stopPlayback = {}, submitDeletion = { _, rows ->
            CompletableDeferred(RecordingDeletionBatchResult(List(rows.size) { false }, false))
        }, playbackState = transport, rowIo = rowIo, describeLocation = describeLocation)

    fun recording(name: String) = RecordingEntity(id = "/Music/$name.wav", displayName = "$name.wav",
        mimeType = "audio/wav", startedAtMillis = 1000, durationMillis = 2000, sizeBytes = 8000,
        codecSummary = "PCM", directoryId = "Music", storageType = RecordingStorageType.FILE, fileIdentity = "inode-$name")
    fun start() { screen.start(); idle() }
    fun page() = screen.page()
    fun row(record: RecordingEntity) = page().items.single { it.label == record.displayName && it.kind.startsWith("library-recording") }
    fun tap(id: String, value: String = "") {
        assertTrue("Action $id", page().items.any { it.id == id && it.enabled })
        screen.action(id, value)
        idle()
    }
    fun menu(record: RecordingEntity, option: String) {
        val id = row(record).id
        tap(id, "long-press")
        tap("$id.$option")
    }
    fun request(record: RecordingEntity, token: String = "notification") {
        screen.openSavedRecording(RecordingPlaybackRequest(token, record.id, record.storageType, record.fileIdentity)) { consumed++ }
        idle()
    }
    override fun close() {
        screen.close()
        owner.pause().stop().destroy()
    }

    // The screen owns admission and release. This port lets the test hold prepare and waveform
    // completion across lifecycle events without opening a device audio track or loading JNI.
    class Detail(override val id: String, override val view: View, override val duration: Int) : NativeLibraryDetail {
        override var start = 0
        override var end = duration
        override var cursor = 0
        override var trimming = false
        override val previewPlaying = false
        override var prepared = false
        override var loadingWaveform = true
        override val touchedPosition = false
        var pending: Pair<Int, Int>? = null
        override val selectedStart get() = pending?.first ?: start
        override val selectedEnd get() = pending?.second ?: end
        var interactiveTrims = 0
        var closed = false
        val waveformReads = mutableListOf<RecordingEntity>()
        val seeks = mutableListOf<Int>()
        override fun loadWaveform(recording: RecordingEntity) { waveformReads += recording }
        override fun playback(state: RecordingPlaybackState) = Unit
        override fun trim() { interactiveTrims++; trimming = true }
        override fun restoreTrim(from: Int, until: Int) { trimming = true; pending = from to until }
        override fun leaveTrim() { trimming = false }
        override fun seek(millis: Int) { seeks += millis; cursor = millis }
        override fun interval(lower: Int, upper: Int) { start = lower; end = upper }
        override fun stopPreview() = Unit
        override fun togglePreview() = error("Unexpected preview")
        override fun close() { check(!closed); closed = true }
    }
}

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
