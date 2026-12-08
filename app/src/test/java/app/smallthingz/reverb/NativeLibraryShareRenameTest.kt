package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryShareRenameTest {
    @Test fun acceptedRenameRetainsEditorAfterOldShareJobTerminates() = Fixture().use { f ->
        val share = f.beginShare()
        f.library.menu(f.other, "rename")
        val editor = f.assertRenameEditor("rename")

        f.finishShare(share)
        assertTrue(share.isCancelled)
        assertEquals(editor, f.assertRenameEditor("rename"))
        assertTrue(f.callerCanNavigate())
        assertNull(f.takeStartedActivity())
        assertTrue(f.newFeedback.isEmpty())
    }

    @Test fun rejectedRenameKeepsPendingShareEligibleForChooser() = Fixture(expandOther = true).use { f ->
        val expanded = f.library.details.single()
        val share = f.beginShare()
        val rename = f.library.page().items.single { it.id.endsWith(".rename") && it.enabled }
        val hold = checkNotNull(recordingMutations.tryBegin(f.other.id))
        try {
            // The row became busy after its enabled Rename action was rendered.
            f.library.screen.action(rename.id, "")
            f.library.idle()
            f.assertExpandedPlayer(expanded)
            f.finishShare(share)
            assertFalse(share.isCancelled)
            f.assertExpandedPlayer(expanded)
            f.assertChooser()
            assertTrue(f.newFeedback.isEmpty())
        } finally { recordingMutations.finish(hold) }
    }

    @Test fun ordinaryShareDeliversChooser() = Fixture().use { f ->
        val share = f.beginShare()
        f.finishShare(share)
        assertFalse(share.isCancelled)
        f.assertChooser()
        assertTrue(f.newFeedback.isEmpty())
    }

    @Test fun ordinaryShareReportsUnavailableRecording() = Fixture(available = false).use { f ->
        val share = f.beginShare()
        f.finishShare(share)
        assertFalse(share.isCancelled)
        f.assertShareFailure()
    }

    @Test fun acceptedRenameDiscardsShareFailureParkedWithoutFocus() = Fixture(available = false).use { f ->
        val share = f.beginShare()
        f.focus(false)
        assertFalse(f.callerCanNavigate())
        f.finishShare(share)
        assertFalse(share.isCancelled)
        assertNull(f.takeStartedActivity())
        assertTrue(f.newFeedback.isEmpty())

        f.library.menu(f.other, "rename")
        val editor = f.assertRenameEditor("rename")
        f.focus(true)
        val field = f.library.page().items.single { it.editorRestoreKey == editor }
        f.library.tap(field.id, "My recording draft")
        assertEquals(editor, f.assertRenameEditor("My recording draft"))
        assertTrue(f.callerCanNavigate())
        assertNull(f.takeStartedActivity())
        assertTrue(f.newFeedback.isEmpty())
    }

    @Test fun pausingStillReportsShareFailureParkedWithoutFocus() = Fixture(available = false).use { f ->
        val share = f.beginShare()
        f.focus(false)
        f.finishShare(share)
        assertTrue(f.newFeedback.isEmpty())

        f.library.owner.pause()
        try {
            f.library.idle()
            f.assertShareFailure()
        } finally { f.library.owner.resume() }
        f.focus(true)
        f.assertShareFailure()
    }

    private class Fixture(available: Boolean = true, expandOther: Boolean = false) : AutoCloseable {
        val library = LibraryScreenFixture()
        private val activity = library.host.activity
        private val provider = DelayedShareProvider(available)
        private val priorFeedbackIds = AppFeedbackCenter.events.value.map { it.id }.toSet()
        val newFeedback get() = AppFeedbackCenter.events.value.filterNot { it.id in priorFeedbackIds }
        private val recording = RecordingEntity(
            provider.uri.toString(), "share.wav", "audio/wav", 1L, 1000L, SIZE, "PCM",
            RecordingStorageType.MEDIASTORE, MEDIA_STORE_DIRECTORY_ID,
            providerRecordingIdentity(RecordingStorageType.MEDIASTORE, provider.uri.toString(), SIZE, GENERATION),
        )
        val other = recording.copy(
            id = "content://media/external/audio/media/731953", displayName = "rename.wav",
            fileIdentity = providerRecordingIdentity(RecordingStorageType.MEDIASTORE,
                "content://media/external/audio/media/731953", SIZE, GENERATION),
        )
        private var started: Job? = null

        init {
            provider.attachInfo(activity, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", provider)
            library.catalog = listOf(recording, other)
            if (expandOther) library.transport.value = RecordingPlaybackState(recording = other, playing = true, generation = 1)
            library.start()
        }

        fun callerCanNavigate() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            activity.window.decorView.let { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() }

        fun focus(focused: Boolean) {
            library.owner.windowFocusChanged(focused)
            library.idle()
            assertEquals(focused, activity.window.decorView.hasWindowFocus())
        }

        fun beginShare(): Job {
            assertTrue(callerCanNavigate())
            library.menu(recording, "share")
            assertNull(library.page().libraryRenameFocus)
            val job = NativeLibraryScreen::class.java.getDeclaredField("shareJob")
                .apply { isAccessible = true }.get(library.screen) as Job
            started = job
            assertTrue("Share must reach the provider", provider.entered.await(5, TimeUnit.SECONDS))
            assertFalse(job.isCompleted)
            assertNull(takeStartedActivity())
            return job
        }

        fun finishShare(job: Job) {
            provider.release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!job.isCompleted && System.nanoTime() < deadline) {
                library.idle()
                if (!job.isCompleted) Thread.sleep(1)
            }
            assertTrue("Provider work must finish", job.isCompleted)
            assertTrue("The provider cursor must close", provider.cursor?.isClosed == true)
        }

        fun assertExpandedPlayer(expected: LibraryScreenFixture.Detail) {
            assertSame(expected, library.details.single())
            assertFalse(expected.closed)
            assertEquals(other.id, library.screen.saveState().getString("id"))
            assertTrue(library.page().items.any { it.id == expected.id && it.kind == "library-range" })
            assertFalse(library.page().items.any { it.id.endsWith(".name-edit") })
        }

        fun assertRenameEditor(value: String): String {
            assertEquals(other.id, library.screen.saveState().getString("id"))
            val page = library.page()
            assertNull(page.sheet)
            val field = page.items.single { it.id.endsWith(".name-edit") }
            assertEquals(value, field.value)
            return checkNotNull(field.editorRestoreKey)
        }

        fun assertShareFailure() {
            assertNull(takeStartedActivity())
            assertNull(library.page().sheet)
            val feedback = newFeedback.single()
            assertEquals(FeedbackTone.ERROR, feedback.tone)
            assertTrue(feedback.message.startsWith(activity.getString(R.string.share_recording_failed)))
        }

        fun takeStartedActivity(): Intent? = shadowOf(activity).nextStartedActivity

        fun assertChooser() {
            val chooser = checkNotNull(takeStartedActivity())
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals(recording.mimeType, send.type)
            val stream = checkNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            assertEquals(recording.id, decodeVerifiedProviderPathSegments(stream.pathSegments)?.sourceId)
            assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(stream, send.clipData?.getItemAt(0)?.uri)
            assertNull(takeStartedActivity())
        }

        override fun close() {
            provider.release.countDown()
            try {
                library.close()
                started?.takeUnless { it.isCompleted }?.let(::finishShare)
            } finally { newFeedback.forEach(AppFeedbackCenter::acknowledgeDisplayed) }
        }
    }

    private class DelayedShareProvider(private val available: Boolean) : ContentProvider() {
        val uri: Uri = Uri.parse("content://media/external/audio/media/731952")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var cursor: MatrixCursor? = null
            private set

        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            check(uri == this.uri)
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "Share provider was never released" }
            val columns = requireNotNull(projection)
            val values = mapOf(
                MediaStore.MediaColumns.SIZE to SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED to 100L,
                MediaStore.MediaColumns.GENERATION_MODIFIED to GENERATION,
                MediaStore.MediaColumns.RELATIVE_PATH to "Music/Reverb/",
            )
            return MatrixCursor(columns).also {
                if (available) it.addRow(columns.map(values::getValue))
                cursor = it
            }
        }

        override fun getType(uri: Uri) = "audio/wav"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read-only test provider")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only test provider")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only test provider")
    }

    private companion object {
        const val SIZE = 32_044L
        const val GENERATION = 9L
    }
}
