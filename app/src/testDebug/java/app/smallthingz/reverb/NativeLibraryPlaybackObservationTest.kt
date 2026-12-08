package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryPlaybackObservationTest {
    private val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
    private val service = Robolectric.buildService(RecordingPlaybackService::class.java).get()
    private val main = shadowOf(Looper.getMainLooper())
    private val a = recording("a")
    private val b = recording("b")
    private var catalog = listOf(a, b)
    private var scans = 0
    private var publications = 0
    private val host = object : NativeScreenHost {
        override val activity = owner.get()
        override fun navigate(route: String) = error(route)
        override fun invalidate() { publications++ }
        override fun previewTheme(mode: AppThemeMode?) = Unit
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
    }
    private val screen = NativeLibraryScreen(host, knownRecordings = { catalog }, refreshRecordings = {
        scans++
        catalog
    })

    private fun recording(name: String) = RecordingEntity("/Music/$name.wav", "$name.wav", "audio/wav",
        1L, 2_000L, 192_044L, "PCM", RecordingStorageType.FILE, "/Music", "identity-$name",
        createdAtMillis = 1L, lastSeenAtMillis = 1L)

    private fun playing(row: RecordingEntity) = RecordingPlaybackState(recording = row, prepared = true,
        playing = true, wantsPlayback = true, positionMillis = 400, durationMillis = 2_000)

    private fun emit(state: RecordingPlaybackState) {
        RecordingPlayback.publish(service, state)
        main.idle()
    }

    private fun open() { screen.start(); main.idle() }

    private fun assertListOnly(expected: List<RecordingEntity>, reason: String) {
        val items = screen.page().items
        assertEquals(reason, expected.map { it.displayName }.sorted(),
            items.filter { it.kind == "library-recording" }.map { it.label }.sorted())
        assertFalse(reason, items.any { it.kind == "library-range" })
        assertFalse(reason, RecordingPlayback.hasPendingStart())
    }

    private fun mountedCatalog(screen: NativeLibraryScreen): List<NativeItem> {
        // This host only counts invalidations. The Android viewport would request
        // its visible slots again after the authoritative list grows.
        val window = checkNotNull(screen.page().libraryWindow)
        assertTrue(window.slots.isNotEmpty())
        window.request(window.revision, 0, window.slots.size)
        return screen.page().items
    }

    @Before fun attach() { RecordingPlayback.attach(service) }

    @After fun close() {
        screen.close()
        RecordingPlayback.publish(service, RecordingPlaybackState())
        RecordingPlayback.detach(service)
        owner.pause().stop().destroy()
    }

    @Test fun pausedPendingEndedAndStoppedPlaybackNeverRestoreOnReopen() {
        for (state in listOf(
            playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 500),
            playing(a).copy(playing = false, wantsPlayback = true, prepared = false),
            playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 2_000),
            RecordingPlaybackState(),
        )) {
            emit(state)
            open()
            assertListOnly(catalog, "Ineligible transport on reopen: $state")
            screen.stop()
        }
    }

    @Test fun reopenRequiresExactIdStorageNonblankIdentityAndSize() {
        for (candidate in listOf(a.copy(id = b.id), a.copy(storageType = RecordingStorageType.DOCUMENT),
            a.copy(fileIdentity = "replacement"), a.copy(fileIdentity = ""), a.copy(fileIdentity = "   "),
            a.copy(sizeBytes = a.sizeBytes + 1))) {
            catalog = listOf(a)
            emit(playing(candidate))
            open()
            assertListOnly(catalog, "Mismatched source: $candidate")
            screen.stop()
        }
        for (identity in listOf("", "   ")) {
            val unidentified = a.copy(fileIdentity = identity)
            catalog = listOf(unidentified)
            emit(playing(unidentified))
            open()
            assertListOnly(catalog, "Equal blank identities")
            screen.stop()
        }
    }

    @Test fun transportSupersessionAfterCheapMissCancelsAuthoritativeRecovery() {
        for (next in listOf(playing(a).copy(generation = 1), playing(a).copy(transportIntentRevision = 1),
            playing(a).copy(playing = false, wantsPlayback = true), playing(b),
            playing(a.copy(fileIdentity = "replacement")))) {
            // A fresh visit must run the cheap read as well as the authoritative one.
            val gate = CompletableDeferred<List<RecordingEntity>>()
            val late = NativeLibraryScreen(host, knownRecordings = { emptyList() }, refreshRecordings = { gate.await() })
            try {
                emit(playing(a))
                late.start()
                main.idle()
                assertFalse(late.page().items.any { it.kind == "library-range" })
                emit(next)
                val current = requireNotNull(next.recording)
                gate.complete(listOf(current))
                main.idle()
                val items = mountedCatalog(late)
                assertEquals(current.displayName, items.single { it.kind == "library-recording" }.label)
                assertFalse("Superseded opening transport: $next", items.any { it.kind == "library-range" })
                assertEquals(next, RecordingPlayback.state.value)
                assertFalse(RecordingPlayback.hasPendingStart())
            } finally { late.close() }
        }
    }

    @Test fun userScrollAfterCheapMissCancelsRestoreWithoutChangingTransport() {
        val gate = CompletableDeferred<List<RecordingEntity>>()
        val late = NativeLibraryScreen(host, knownRecordings = { listOf(b) }, refreshRecordings = { gate.await() })
        try {
            val transport = playing(a)
            emit(transport)
            late.start()
            main.idle()
            val cheap = late.page()
            assertEquals(b.displayName, cheap.items.single { it.kind == "library-recording" }.label)
            requireNotNull(cheap.libraryWindow).onUserScroll()
            gate.complete(listOf(a, b))
            main.idle()
            val items = mountedCatalog(late)
            assertEquals(setOf(a.displayName, b.displayName), items.filter { it.kind == "library-recording" }
                .mapTo(mutableSetOf()) { it.label })
            assertFalse(items.any { it.kind == "library-range" })
            assertEquals(transport, RecordingPlayback.state.value)
            assertFalse(RecordingPlayback.hasPendingStart())
        } finally { late.close() }
    }

    @Test fun indicatorFollowsActualPlayingRatherThanPendingTransportIntent() {
        open()
        fun row(record: RecordingEntity) = screen.page().items.single {
            it.kind.startsWith("library-recording") && it.label == record.displayName
        }
        val idleA = row(a)
        val idleB = row(b)
        val catalogRevision = requireNotNull(screen.page().libraryWindow).revision
        emit(playing(a).copy(playing = false, wantsPlayback = true))
        assertEquals(idleA, row(a))
        emit(playing(a).copy(wantsPlayback = false))
        assertNotEquals("Actual playback must be visible on A's recording row", idleA, row(a))
        assertFalse(screen.page().items.any { it.kind == "library-range" })
        emit(playing(b))
        assertEquals(idleA, row(a))
        assertNotEquals("The indicator must follow B", idleB, row(b))
        emit(playing(b).copy(playing = false, wantsPlayback = true))
        assertEquals(idleB, row(b))
        assertEquals(catalogRevision, requireNotNull(screen.page().libraryWindow).revision)
    }

    @Test fun positionAndTransportMetadataTicksDoNotRepublishOrRescanTheCatalog() {
        open()
        emit(playing(a)) // Playback starting after the list opened must not expand it.
        assertListOnly(catalog, "Playback started mid-visit")
        val before = publications
        val reads = scans
        val revision = requireNotNull(screen.page().libraryWindow).revision
        repeat(50) { tick ->
            emit(playing(a.copy(displayName = "updated label", lastSeenAtMillis = 99L)).copy(
                positionMillis = tick + 1, durationMillis = 3_000, transportIntentRevision = tick.toLong(),
                wantsPlayback = tick % 2 == 0,
                playbackAnchor = PlaybackPositionAnchor(tick + 1, tick.toLong(), true, 3_000, 1L, a.id)))
        }
        assertEquals(before, publications)
        assertEquals(reads, scans)
        assertEquals(revision, requireNotNull(screen.page().libraryWindow).revision)
    }
}
