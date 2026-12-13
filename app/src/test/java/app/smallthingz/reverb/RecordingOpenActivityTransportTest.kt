package app.smallthingz.reverb

import android.app.Application
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingOpenActivityTransportTest {
    private enum class Case { FOCUS, LEGACY, PAUSE, CHANGED, DESTROY, PAUSED_FAILURE, HELD_SUCCESS, HELD_FAILURE }

    @Test fun verifiedHandoffWaitsForFocusAndGrantsReadOnly() = runCase(Case.FOCUS)
    @Test fun legacyStorageNamePreservesDefaultsWithoutForwardingInboundGrants() = runCase(Case.LEGACY)

    @Test fun malformedExtrasNeverChooseAProviderOrUseIncomingData() {
        val app = RuntimeEnvironment.getApplication()
        fun source() = Intent(Intent.ACTION_VIEW, Uri.parse("content://media/external/audio/media/1"))
            .putExtra("recording_id", "not a canonical provider id")
            .putExtra("recording_file_identity", "proof")
            .addFlags(INPUT_GRANTS)
        fun reject(intent: Intent) = assertNull(buildVerifiedOpenIntent(app, intent))
        reject(source())
        for (code in listOf(-128, -1, 0, 4, 127)) reject(source().putExtra("recording_storage_type", code.toByte()))
        for (name in listOf("1", "2", "3", "document", "MEDIASTORE ", "")) {
            reject(source().putExtra("recording_storage_type", name))
        }
        reject(source().putExtra("recording_storage_type", 3)) // Int is not a Byte
        for (name in listOf("MEDIASTORE", "DOCUMENT")) {
            val provider = source().putExtra("recording_storage_type", name)
            reject(Intent(provider).putExtra("recording_id", "\u00a0\u202f"))
            reject(Intent(provider).putExtra("recording_file_identity", "\u3000"))
            // Bad canonical IDs still reach the real provider authority, not a new null path.
            assertThrows(IllegalArgumentException::class.java) { buildVerifiedOpenIntent(app, provider) }
        }
        reject(source().putExtra("recording_storage_type", "FILE"))
    }

    @Test fun pauseDuringVerificationDoesNotLaunch() = runCase(Case.PAUSE)
    @Test fun changedProviderReturnsToReverbWithoutGrant() = runCase(Case.CHANGED)
    @Test fun destroyCancelsVerificationWithoutLaunching() = runCase(Case.DESTROY)

    @Test fun pauseDrainsHeldProofWithoutLaunching() = runCase(Case.HELD_SUCCESS)
    @Test fun pauseDrainsHeldCauseWithoutNavigating() = runCase(Case.HELD_FAILURE)
    @Test fun failedReadAfterPauseReportsOriginalCauseOnce() = runCase(Case.PAUSED_FAILURE)

    private fun runCase(case: Case) {
        val app = RuntimeEnvironment.getApplication()
        val oldIds = AppFeedbackCenter.events.value.map { it.id }.toSet()
        val provider = DelayedProvider()
        provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        val id = provider.uri.toString()
        val changed = case == Case.CHANGED || case == Case.PAUSED_FAILURE || case == Case.HELD_FAILURE
        val generation = if (changed) GENERATION + 1 else GENERATION
        val recording = RecordingEntity(
            id, "notified.wav", "audio/wav", 1L, 1000L, SIZE, "PCM",
            RecordingStorageType.MEDIASTORE, MEDIA_STORE_DIRECTORY_ID,
            providerRecordingIdentity(RecordingStorageType.MEDIASTORE, id, SIZE, generation),
        )
        val source = RecordingOpenActivity.intentFor(app, recording).addFlags(INPUT_GRANTS)
        assertEquals(RecordingOpenActivity::class.java.name, source.component?.className)
        assertEquals(recording.storageType.storageCode, source.getByteExtra("recording_storage_type", 0))
        source.clipData = ClipData.newPlainText("unrelated", "must not leak")
        source.data = Uri.parse("content://other/never-forward")
        if (case == Case.LEGACY) {
            source.putExtra("recording_storage_type", "MEDIASTORE")
            source.putExtra("recording_mime_type", "\u202f")
            source.putExtra("recording_display_name", "\u00a0")
            source.putExtra("recording_size_bytes", -7L)
        }
        val host = Robolectric.buildActivity(RecordingOpenActivity::class.java, source).setup().visible()
        val activity = host.get()
        var paused = false
        try {
            host.windowFocusChanged(false)
            until("provider query") { provider.entered.count == 0L }
            // Wait for the real main-thread handoff, not merely the end of the I/O query.
            val verification = activity.lifecycleScope.coroutineContext.job.children.single()
            assertNull(shadowOf(activity).nextStartedActivity)
            if (case == Case.PAUSE || case == Case.DESTROY || case == Case.PAUSED_FAILURE) {
                host.pause()
                paused = true
            }
            if (case == Case.DESTROY) host.stop().destroy()
            provider.release.countDown()
            until("verification completion") { verification.isCompleted }
            assertTrue(provider.cursor?.isClosed == true)
            assertEquals(case == Case.DESTROY, verification.isCancelled)
            assertNull(shadowOf(activity).nextStartedActivity)
            if (!paused) {
                assertFalse(activity.isFinishing)
                if (case == Case.HELD_SUCCESS || case == Case.HELD_FAILURE) {
                    host.pause()
                    paused = true
                } else host.windowFocusChanged(true)
            }
            if (case != Case.DESTROY) until("terminal handoff") { activity.isFinishing }
            val opened = shadowOf(activity).nextStartedActivity
            when (case) {
                Case.FOCUS, Case.LEGACY -> {
                    val intent = checkNotNull(opened)
                    assertEquals(Intent.ACTION_VIEW, intent.action)
                    assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
                    assertNull(intent.clipData)
                    assertNull(intent.extras)
                    assertEquals(if (case == Case.LEGACY) FALLBACK_MIME_TYPE_AUDIO else recording.mimeType, intent.type)
                    val uri = checkNotNull(intent.data)
                    assertEquals("content", uri.scheme)
                    assertEquals(app.packageName + ".recording-provider", uri.authority)
                    val request = checkNotNull(decodeVerifiedProviderPathSegments(uri.pathSegments))
                    assertEquals(RecordingStorageType.MEDIASTORE, request.storageType)
                    assertEquals(intent.type, request.mimeType)
                    assertEquals(if (case == Case.LEGACY) "recording" else recording.displayName, request.displayName)
                    assertEquals(if (case == Case.LEGACY) 0L else SIZE, request.sizeBytes)
                    assertEquals(recording.id, request.sourceId)
                    assertEquals(recording.fileIdentity, request.expectedIdentity)
                }
                Case.CHANGED -> {
                    val intent = checkNotNull(opened)
                    assertEquals(MainActivity::class.java.name, intent.component?.className)
                    assertNull(intent.data)
                    assertNull(intent.clipData)
                    assertNull(intent.extras)
                    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP, intent.flags)
                }
                Case.PAUSE, Case.DESTROY, Case.HELD_SUCCESS, Case.PAUSED_FAILURE, Case.HELD_FAILURE ->
                    assertNull(opened)
            }
            if (case != Case.DESTROY) {
                // Another focus event cannot replay a delivered or retired proof.
                activity.onWindowFocusChanged(true)
            }
            assertNull(shadowOf(activity).nextStartedActivity)
            val feedback = AppFeedbackCenter.events.value.filterNot { it.id in oldIds }
            if (changed) {
                val expected = actionableErrorMessage(activity, activity.getString(R.string.recording_open_unverified),
                    IllegalStateException("Recording changed in provider: $id"))
                assertEquals(expected, feedback.single().message)
                assertEquals(FeedbackTone.ERROR, feedback.single().tone)
            } else assertTrue(feedback.isEmpty())
        } finally {
            provider.release.countDown()
            if (!paused) host.pause()
            if (!activity.isDestroyed) host.stop().destroy()
            AppFeedbackCenter.events.value.filterNot { it.id in oldIds }.forEach { AppFeedbackCenter.acknowledge(it.id) }
        }
    }

    private fun until(boundary: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $boundary" }
            Thread.sleep(10)
        }
    }

    private class DelayedProvider : ContentProvider() {
        val uri: Uri = Uri.parse("content://media/external/audio/media/731952")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var cursor: MatrixCursor? = null
            private set

        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            check(uri == this.uri)
            check(Looper.myLooper() !== Looper.getMainLooper())
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "Provider was never released" }
            val columns = requireNotNull(projection)
            val values = mapOf(
                MediaStore.MediaColumns.SIZE to SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED to 100L,
                MediaStore.MediaColumns.GENERATION_MODIFIED to GENERATION,
                MediaStore.MediaColumns.RELATIVE_PATH to "Music/Reverb/",
            )
            return MatrixCursor(columns).also {
                it.addRow(columns.map(values::getValue))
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
        const val INPUT_GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    }
}
