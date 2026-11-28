package app.smallthingz.reverb

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.Looper
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SilenceSampleOwnerTest {
    @Test fun completedPcmSurvivesBindingCallbacksBeforeCalibrationCollectsIt() = runBlocking {
        for (callback in Callback.entries) {
            val context = BindingContext()
            val request = SilenceSampleRequest(startedAtNanos = 0L)
            val owner = SilenceSampleOwner(context, request = request)
            var expected: SilenceCalibrationResult? = null
            val sampler = object : SilenceSampler by owner {
                override fun start() {
                    owner.start()
                    feed(request)
                    val completed = request.state.value
                    expected = silenceCalibrationResult(completed)
                    callback.deliver(context)
                    assertEquals(callback.name, completed, request.state.value)
                }
            }
            val actual = calibrateSilence({ sampler }, {})
            assertEquals(expected, actual)
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun bindingFailuresStillRejectRunningSamplesAndReleaseDeadBindings() {
        for (callback in Callback.entries) {
            val context = BindingContext()
            val owner = SilenceSampleOwner(context)
            owner.start()
            try {
                callback.deliver(context)
                assertFalse(owner.request.running())
                assertFalse(owner.request.state.value.complete)
                assertEquals(context.getString(R.string.failure_sampling_connection), owner.request.state.value.error)
                assertEquals(if (callback.releases) 1 else 0, context.unbinds)
            } finally { owner.close() }
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun releasedBindingsCannotFailAStillRunningRequest() {
        for (callback in Callback.entries) {
            val context = BindingContext()
            val owner = SilenceSampleOwner(context)
            owner.start()
            owner.release()
            val before = owner.request.state.value
            callback.deliver(context)
            assertEquals(before, owner.request.state.value)
            assertTrue(owner.request.running())
            owner.close()
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun bindingCallbacksPreserveCancellationAndOriginalFailureCause() {
        for (cancelled in listOf(false, true)) for (callback in Callback.entries) {
            val context = BindingContext()
            val owner = SilenceSampleOwner(context)
            owner.start()
            try {
                if (cancelled) owner.request.cancel()
                else owner.request.fail("read failed", IOException("native read"))
                val before = owner.request.state.value
                callback.deliver(context)
                assertEquals(before, owner.request.state.value)
            } finally { owner.close() }
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun queuedHoldWakeupDoesNotRecheckMicrophoneAfterIdleLoopCompletes() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        // Attach context without starting storage or microphone workers. Keep the real
        // sampleSilence wakeup, while this fixture supplies the admitted PCM directly.
        val service = Robolectric.buildService(ReverbService::class.java).get()
        val audioHandler = Handler(Looper.getMainLooper())
        ReverbService::class.java.getDeclaredField("audioHandler").apply {
            isAccessible = true
            set(service, audioHandler)
        }
        val request = SilenceSampleRequest(held = true, startedAtNanos = 0L)
        service.sampleSilence(request)
        audioHandler.removeCallbacksAndMessages(null) // Replace only the initial admission.
        feed(request)
        request.finishHold(atNanos = 4_000_000_000L) // Queue the real control wakeup.
        request.processPendingControl() // The idle loop finishes before yielding its queue.
        val completed = request.state.value
        assertTrue(completed.complete)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(completed, request.state.value)
        silenceCalibrationResult(request.state.value)
    }

    @Test fun temporaryRecorderCleanupFailureStillInvalidatesCompletedPcm() {
        for (failRelease in listOf(false, true)) {
            val request = SilenceSampleRequest(startedAtNanos = 0L)
            feed(request)
            assertTrue(request.state.value.complete)
            val cleanup = IOException(if (failRelease) "release failed" else "stop failed")
            val reports = mutableListOf<Throwable>()
            var releases = 0
            val failure = releaseSilenceSampleRecorder(
                primaryFailure = null,
                stop = { if (!failRelease) throw cleanup },
                release = { releases++; if (failRelease) throw cleanup },
                onReleaseFailure = { reports += it },
            )
            // Same terminal cleanup path as sampleSilenceWhileIdle's finally block.
            request.fail("Sampling failed", failure)
            request.failIfRunning("late disconnect")
            assertFalse(request.state.value.complete)
            assertSame(cleanup, request.state.value.errorCause)
            assertEquals("Sampling failed", request.state.value.error)
            assertEquals(1, releases)
            assertEquals(if (failRelease) listOf(cleanup) else emptyList<Throwable>(), reports)
        }
    }

    private fun feed(request: SilenceSampleRequest) {
        val bytes = ByteArray(8_000 * 4 * 2)
        request.acceptCaptured(bytes, 0, bytes.size, 8_000, 1, PcmSampleFormat.PCM_16,
            captureStartedAtNanos = 0L, readEndedAtNanos = 4_000_000_000L)
    }

    private class BindingContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        lateinit var connection: ServiceConnection
        var unbinds = 0
        val component = ComponentName(this, ReverbService::class.java)
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            connection = conn
            return true
        }
        override fun unbindService(conn: ServiceConnection) {
            assertSame(connection, conn)
            unbinds++
        }
    }

    private enum class Callback(val releases: Boolean = false) {
        DISCONNECTED, NULL_BINDING(true), BINDING_DIED(true), INVALID_BINDER;

        fun deliver(context: BindingContext) {
            when (this) {
                DISCONNECTED -> context.connection.onServiceDisconnected(context.component)
                NULL_BINDING -> context.connection.onNullBinding(context.component)
                BINDING_DIED -> context.connection.onBindingDied(context.component)
                INVALID_BINDER -> context.connection.onServiceConnected(context.component, Binder())
            }
        }
    }
}
