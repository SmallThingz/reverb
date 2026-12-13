package app.smallthingz.reverb

import android.app.Application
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
    private enum class Case { FOCUS, PAUSE, CHANGED, DESTROY }

    @Test fun verifiedHandoffWaitsForFocusAndGrantsReadOnly() = runCase(Case.FOCUS)
    @Test fun pauseDuringVerificationDoesNotLaunch() = runCase(Case.PAUSE)
    @Test fun changedProviderReturnsToReverbWithoutGrant() = runCase(Case.CHANGED)
    @Test fun destroyCancelsVerificationWithoutLaunching() = runCase(Case.DESTROY)

    private fun runCase(case: Case) {
        val app = RuntimeEnvironment.getApplication()
        val oldIds = AppFeedbackCenter.events.value.map { it.id }.toSet()
        val provider = DelayedProvider()
        provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        val id = provider.uri.toString()
        val generation = if (case == Case.CHANGED) GENERATION + 1 else GENERATION
        val recording = RecordingEntity(
            id, "notified.wav", "audio/wav", 1L, 1000L, SIZE, "PCM",
            RecordingStorageType.MEDIASTORE, MEDIA_STORE_DIRECTORY_ID,
            providerRecordingIdentity(RecordingStorageType.MEDIASTORE, id, SIZE, generation),
        )
        val source = RecordingOpenActivity.intentFor(app, recording).addFlags(INPUT_GRANTS)
        val host = Robolectric.buildActivity(RecordingOpenActivity::class.java, source).setup().visible()
        val activity = host.get()
        var paused = false
        try {
            host.windowFocusChanged(false)
            until("provider query") { provider.entered.count == 0L }
            // Wait for the real main-thread handoff, not merely the end of the I/O query.
            val verification = activity.lifecycleScope.coroutineContext.job.children.single()
            assertNull(shadowOf(activity).nextStartedActivity)
            if (case == Case.PAUSE || case == Case.DESTROY) {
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
                host.windowFocusChanged(true)
            }
            if (case != Case.DESTROY) until("terminal handoff") { activity.isFinishing }
            val opened = shadowOf(activity).nextStartedActivity
            when (case) {
                Case.FOCUS -> {
                    val intent = checkNotNull(opened)
                    assertEquals(Intent.ACTION_VIEW, intent.action)
                    assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
                    assertEquals(recording.mimeType, intent.type)
                    val uri = checkNotNull(intent.data)
                    assertEquals("content", uri.scheme)
                    assertEquals(app.packageName + ".recording-provider", uri.authority)
                    val request = checkNotNull(decodeVerifiedProviderPathSegments(uri.pathSegments))
                    assertEquals(recording.id, request.sourceId)
                    assertEquals(recording.fileIdentity, request.expectedIdentity)
                }
                Case.CHANGED -> {
                    val intent = checkNotNull(opened)
                    assertEquals(MainActivity::class.java.name, intent.component?.className)
                    assertNull(intent.data)
                    assertNull(intent.clipData)
                    assertEquals(0, intent.flags and INPUT_GRANTS)
                }
                Case.PAUSE, Case.DESTROY -> assertNull(opened)
            }
            assertNull(shadowOf(activity).nextStartedActivity)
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
