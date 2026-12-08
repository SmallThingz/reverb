package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

private const val START_FAILURE = "Playback service denied by test policy"

class RejectPlaybackStartApplication : Application() {
    override fun startForegroundService(service: Intent): ComponentName? {
        if (service.component?.className == RecordingPlaybackService::class.java.name) {
            throw SecurityException(START_FAILURE)
        }
        return super.startForegroundService(service)
    }
}

internal fun rejectedPlaybackMessage(context: Context) = actionableErrorMessage(
    context, context.getString(R.string.recording_playback_failed), SecurityException(START_FAILURE),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = RejectPlaybackStartApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryFeedbackFailureTest {
    @Test fun rowOpenAndExpandedPlayEachQueueOneServiceCauseWhileUndoIsVisible() = LibraryScreenFixture().use { f ->
        f.serviceAccepts = false
        f.catalog = List(100) { f.recording("row$it") }
        f.start()
        val window = checkNotNull(f.page().libraryWindow)
        window.request(window.revision, 80, 95)
        f.menu(f.catalog[83], "delete")
        val open = f.row(f.catalog[84]).id
        val expected = rejectedPlaybackMessage(f.host.activity)
        fun checkAttempt(attempt: () -> Unit) {
            val before = AppFeedbackCenter.events.value
            attempt()
            val added = AppFeedbackCenter.events.value.filterNot { it in before }
            val event = added.single()
            try {
                assertEquals(expected, event.message)
                assertEquals(FeedbackTone.ERROR, event.tone)
                val page = f.page()
                assertTrue(page.items.any { it.id.endsWith(".undo") })
                assertFalse(page.items.any { it.id == "library.notice" })
            } finally {
                AppFeedbackCenter.acknowledge(event.id)
            }
        }
        checkAttempt {
            f.tap(open)
            assertTrue(f.starts.isEmpty())
            f.host.activity.setContentView(f.details.last().view)
            f.idle()
        }
        checkAttempt { f.tap(f.page().items.single { it.id.endsWith(".play") }.id) }
    }

    @Test fun catalogRetryAfterLoadingRowsQueuesOneErrorWithTheProviderCause() = LibraryScreenFixture().use { f ->
        f.start()
        val originalId = f.row(f.a).id
        val failure = IOException("Catalog read interrupted by provider")
        val before = AppFeedbackCenter.events.value
        val scan = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = scan
        f.tap("library.refresh")
        scan.completeExceptionally(failure)
        f.idle()
        val event = AppFeedbackCenter.events.value.filterNot { it in before }.single()
        try {
            val context = f.host.activity
            assertEquals(actionableErrorMessage(context, context.getString(R.string.recordings_refresh_failed), failure), event.message)
            assertEquals(FeedbackTone.ERROR, event.tone)
            val shown = f.pageShowingSlot(originalId)
            val retained = shown.items.single { it.id == originalId && it.kind.startsWith("library-recording") }
            assertEquals(f.a.displayName, retained.label)
            f.scanGate = null
            f.tap("library.refresh")
            assertEquals(listOf(event), AppFeedbackCenter.events.value.filterNot { it in before })
        } finally {
            AppFeedbackCenter.acknowledge(event.id)
        }
    }
}
