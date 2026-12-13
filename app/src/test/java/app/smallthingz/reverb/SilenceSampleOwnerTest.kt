package app.smallthingz.reverb

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioRecord
import android.os.Binder
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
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
    @Test(timeout = 5_000)
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest", "app.smallthingz.reverb.SilenceCalibrationKt"])
    fun collectorIgnoresSelectedStartupTimeoutAfterFirstPcmExtendsDeadline() {
        CollectorDeadlineFixture().use { fixture ->
            fixture.dispatcher.drain()
            assertEquals(1, fixture.starts)
            val startupTimeout = fixture.dispatcher.onlyTimeout()
            assertEquals(fixture.pressNanos + 3_250_000_000L, startupTimeout.atNanos)
            // The timeout is due, but neither it nor the deadline-flow continuation
            // has been delivered. First PCM wins before the collector's local decision.
            fixture.dispatcher.advanceTo(startupTimeout.atNanos)
            assertEquals(0L, fixture.request.remainingTimeoutMillis())
            fixture.admitFirstPcm()
            assertEquals(6_750L, fixture.request.remainingTimeoutMillis())
            fixture.dispatcher.fire(startupTimeout)
            fixture.dispatcher.drain()

            assertNull("Expired startup continuation ignored the newly published deadline", fixture.failure)
            assertFalse(fixture.job.isCompleted)
            assertEquals(0, fixture.closes)
            assertEquals(fixture.pressNanos + 10_250_000_000L, fixture.dispatcher.onlyTimeout().atNanos)

            fixture.dispatcher.advanceTo(fixture.dispatcher.nowNanos + 4_000_000_000L)
            val rest = ByteArray(8_000 * 4 * 2 - 16)
            fixture.request.accept(rest, 0, rest.size, 8_000, 1, PcmSampleFormat.PCM_16,
                readEndedAtNanos = fixture.dispatcher.nowNanos)
            fixture.dispatcher.drain()
            assertNull(fixture.failure)
            assertTrue(fixture.job.isCompleted)
            assertDigitalQuietResult(requireNotNull(fixture.result))
            assertEquals(1, fixture.closes)
        }
    }

    @Test(timeout = 5_000)
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest", "app.smallthingz.reverb.SilenceCalibrationKt"])
    fun collectorGenuineStartupExpiryStillTimesOutAndClosesOnce() {
        CollectorDeadlineFixture().use { fixture ->
            fixture.dispatcher.drain()
            val timeout = fixture.dispatcher.onlyTimeout()
            assertEquals(fixture.pressNanos + 3_250_000_000L, timeout.atNanos)
            fixture.dispatcher.advanceTo(timeout.atNanos - 1_000_000L)
            fixture.dispatcher.drain()
            assertFalse(fixture.job.isCompleted)
            assertEquals(0, fixture.closes)
            fixture.dispatcher.advanceTo(timeout.atNanos)
            fixture.dispatcher.fire(timeout)
            fixture.dispatcher.drain()
            assertTrue(fixture.failure is SilenceCalibrationTimedOut)
            assertNull(fixture.result)
            assertTrue(fixture.job.isCompleted)
            assertEquals(1, fixture.closes)
        }
    }

    @Test(timeout = 5_000)
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest", "app.smallthingz.reverb.SilenceCalibrationKt"])
    fun collectorFixedTimeoutDoesNotGainRequestExtensionOrGrace() {
        CollectorDeadlineFixture(fixedTimeoutMillis = 100L).use { fixture ->
            fixture.dispatcher.drain()
            val timeout = fixture.dispatcher.onlyTimeout()
            assertEquals(fixture.pressNanos + 100_000_000L, timeout.atNanos)
            fixture.dispatcher.advanceTo(timeout.atNanos - 1_000_000L)
            fixture.dispatcher.drain()
            assertFalse(fixture.job.isCompleted)
            fixture.dispatcher.advanceTo(timeout.atNanos)
            fixture.admitFirstPcm()
            assertEquals(9_900L, fixture.request.remainingTimeoutMillis())
            fixture.dispatcher.fire(timeout)
            fixture.dispatcher.drain()
            assertTrue(fixture.failure is SilenceCalibrationTimedOut)
            assertNull(fixture.result)
            assertTrue(fixture.job.isCompleted)
            assertEquals(1, fixture.closes)
        }
    }

    private class CollectorDeadlineFixture(fixedTimeoutMillis: Long? = null) : java.io.Closeable {
        val request = SilenceSampleRequest()
        val pressNanos = request.deadlineNanos.value - 3_000_000_000L
        val dispatcher = CollectorDeadlineDispatcher(pressNanos)
        private val owner = Job()
        var starts = 0
        var closes = 0
        var result: SilenceCalibrationResult? = null
        var failure: Throwable? = null
        val job = CoroutineScope(owner + dispatcher).launch {
            try {
                result = calibrateSilence({ object : SilenceSampler {
                    override val request = this@CollectorDeadlineFixture.request
                    override fun start() { starts++ }
                    override fun close() { closes++; request.cancel() }
                } }, {}, samplingTimeoutMillis = fixedTimeoutMillis)
            } catch (error: Throwable) { failure = error }
        }

        fun admitFirstPcm() {
            val bytes = ByteArray(16)
            request.acceptCaptured(bytes, 0, bytes.size, 8_000, 1, PcmSampleFormat.PCM_16,
                captureStartedAtNanos = dispatcher.nowNanos - 1_000_000L,
                readEndedAtNanos = dispatcher.nowNanos)
        }

        override fun close() {
            owner.cancel()
            dispatcher.drain()
            assertTrue("Collector must terminate even after the regression assertion fails", job.isCompleted)
            assertFalse(owner.children.any())
            assertEquals("Sampler cleanup must execute exactly once", 1, closes)
            assertTrue(request.cancelled.get())
            assertEquals(0, dispatcher.liveTimeoutCount())
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private class CollectorDeadlineDispatcher(var nowNanos: Long) : CoroutineDispatcher(), Delay {
        private val pending = java.util.ArrayDeque<Runnable>()
        private val timeouts = mutableListOf<Timeout>()
        class Timeout(val atNanos: Long, val block: Runnable) : DisposableHandle {
            var disposed = false
            var fired = false
            override fun dispose() { disposed = true }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
            Timeout(nowNanos + timeMillis * 1_000_000L, block).also { timeouts += it }
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            throw AssertionError("Collector unexpectedly requested a suspending delay")
        }

        fun onlyTimeout(): Timeout = timeouts.filter { !it.disposed && !it.fired }.single()
        fun liveTimeoutCount(): Int = timeouts.count { !it.disposed && !it.fired }
        fun advanceTo(targetNanos: Long) {
            val delta = targetNanos - nowNanos
            require(delta >= 0L && delta % 1_000_000L == 0L)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(delta, TimeUnit.NANOSECONDS)
            nowNanos = targetNanos
        }
        fun fire(timeout: Timeout) {
            check(nowNanos >= timeout.atNanos && !timeout.disposed && !timeout.fired)
            timeout.fired = true
            timeout.block.run()
        }
        fun drain() {
            val deadline = HostTestDeadline(3_000)
            var turns = 0
            while (pending.isNotEmpty()) {
                check(++turns <= 10_000 && deadline.hasTimeLeft()) { "Collector failed to reach runnable quiescence" }
                pending.removeFirst().run()
            }
        }
    }

    @Test(timeout = 5_000) fun completedPcmSurvivesBindingCallbacksBeforeCalibrationCollectsIt() = runBlocking {
        for (callback in Callback.entries) {
            val context = BindingContext()
            val request = SilenceSampleRequest(startedAtNanos = 0L)
            val owner = SilenceSampleOwner(context, request = request)
            val sampler = object : SilenceSampler by owner {
                override fun start() {
                    owner.start()
                    feed(request)
                    val completed = request.state.value
                    assertTrue(completed.complete)
                    callback.deliver(context)
                    assertEquals(callback.name, completed, request.state.value)
                }
            }
            val actual = calibrateSilence({ sampler }, {})
            assertDigitalQuietResult(actual)
            assertEquals(1, context.unbinds)
            owner.close()
            callback.deliver(context)
            assertEquals(1, context.unbinds)
        }
    }

    @Test(timeout = 5_000) fun queuedCompletionAndCancellationHaveOneBindingOwnerAndOnlyLiveCollectorPublishes() = runBlocking {
        for ((completeFirst, cancel) in listOf(false to true, true to true, true to false)) {
            val context = BindingContext()
            val request = SilenceSampleRequest(startedAtNanos = 0L)
            val owner = SilenceSampleOwner(context, request = request)
            var closes = 0
            var published: SilenceCalibrationResult? = null
            val collecting = CompletableDeferred<Unit>()
            val sampler = object : SilenceSampler by owner {
                override fun close() { closes++; owner.close() }
            }
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                // Fixed timeout avoids comparing this fixture's zero-based capture clock
                // with host uptime while the real StateFlow collector is suspended.
                published = calibrateSilence({ sampler }, {
                    if (context.binds == 1 && !it.complete) collecting.complete(Unit)
                }, samplingTimeoutMillis = 2_000)
            }
            try {
                collecting.await()
                assertEquals(1, context.binds)
                assertTrue(request.running())
                if (completeFirst) {
                    feed(request)
                    assertTrue(request.state.value.complete)
                }
                // No yield between publication and cancellation: the collector's queued
                // continuation cannot consume the completed sample before cancellation.
                if (cancel) job.cancelAndJoin() else job.join()
                assertEquals(cancel, job.isCancelled)
                assertEquals(1, closes)
                assertEquals(1, context.unbinds)
                if (cancel) assertNull(published) else assertDigitalQuietResult(requireNotNull(published))
                val terminal = request.state.value
                assertTrue(terminal.cancelled)
                assertFalse(terminal.complete)
                feed(request)
                for (callback in Callback.entries) callback.deliver(context)
                assertEquals(terminal, request.state.value)
                if (cancel) assertNull(published) else assertDigitalQuietResult(requireNotNull(published))
            } finally {
                job.cancelAndJoin()
                owner.close()
            }
            assertEquals(1, context.unbinds)
        }
    }

    @Test(timeout = 5_000) fun staleCalibrationOwnerAtCompletedProgressCannotPublishAndStillUnbinds() = runBlocking {
        val context = BindingContext()
        val request = SilenceSampleRequest(startedAtNanos = 0L)
        val owner = SilenceSampleOwner(context, request = request)
        val revoked = CancellationException("Settings owner changed before result delivery")
        var closes = 0
        var completedProgress = 0
        val sampler = object : SilenceSampler by owner {
            override fun start() { owner.start(); feed(request) }
            override fun close() { closes++; owner.close() }
        }
        try {
            calibrateSilence({ sampler }, { state ->
                if (state.complete) { completedProgress++; throw revoked }
            })
            fail("Revoked Settings ownership cannot receive a calibration result")
        } catch (actual: CancellationException) {
            assertSame(revoked, actual)
        } finally { owner.close() }
        assertEquals(1, completedProgress)
        assertEquals(1, closes)
        assertEquals(1, context.unbinds)
        assertTrue(request.state.value.cancelled)
    }

    @Test fun serviceIdleSamplingCleanupOwnsCompletionCancellationAndReleaseFailure() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val incidentScope = RecordingIncidentStore::class.java.getDeclaredField("historyMutationScope")
            .apply { isAccessible = true }.get(RecordingIncidentStore) as CoroutineScope
        val incidentJob = requireNotNull(incidentScope.coroutineContext[Job])
        val priorJobs = incidentJob.children.toSet()
        val priorFeedback = AppFeedbackCenter.events.value.toList()
        check(priorFeedback.isEmpty()) { "Another fixture owns feedback" }
        try {
            // Healthy cleanup is the negative control: a fixture that never reaches PCM
            // completion must not make the failure variants pass accidentally.
            for (failureAt in listOf<String?>(null, "stop", "release", "cancelled-release")) {
                val request = SilenceSampleRequest()
                val cleanup = IOException("injected $failureAt cleanup failure")
                val input = CompletingInput(request, failureAt, cleanup)
                val service = Robolectric.buildService(IdleSamplingService::class.java).get()
                service.input = input
                setServiceField(service, "audioHandler", Handler(Looper.getMainLooper()))
                setServiceField(service, "sampleRate", 8_000)
                setServiceField(service, "configuredCaptureSnapshot", ReverbService.RecorderConfigurationSnapshot(
                    ExportFormat.WAV, ExportCodec.PCM_16, PcmSampleFormat.PCM_16, 8_000,
                    AudioSourceMode.MIC, ChannelMode.MONO, InputRouteMode.AUTO,
                ))
                // Invoke the actual Service idle loop, substituting only config loading and
                // native input construction. No request.fail handoff is supplied by the test.
                ReverbService::class.java.getDeclaredMethod("sampleSilenceWhileIdle",
                    SilenceSampleRequest::class.java, SilenceCalibrationInput::class.java)
                    .apply { isAccessible = true }.invoke(service, request, null)
                assertEquals(1, service.creations)
                assertEquals(100, input.reads) // 100 x 320 mono frames = four seconds at 8 kHz.
                assertEquals(listOf("start", "stop", "release"), input.lifecycle)
                assertEquals("Four seconds of PCM reached native cleanup", 4_000L, input.elapsedAtStop)
                if (failureAt == null) {
                    assertDigitalQuietResult(silenceCalibrationResult(request.state.value))
                    assertTrue(AppFeedbackCenter.events.value.isEmpty())
                } else {
                    assertFalse(request.state.value.complete)
                    if (failureAt == "cancelled-release") {
                        assertTrue(request.state.value.cancelled)
                        assertNull(request.state.value.error)
                    } else {
                        assertSame(cleanup, request.state.value.errorCause)
                        assertEquals(service.getString(R.string.silence_sample_failed), request.state.value.error)
                    }
                    assertThrows(IllegalArgumentException::class.java) {
                        silenceCalibrationResult(request.state.value)
                    }
                    if (failureAt.endsWith("release")) {
                        val feedback = AppFeedbackCenter.events.value.single()
                        assertEquals(FeedbackTone.ERROR, feedback.tone)
                        assertTrue(feedback.message.contains(service.getString(R.string.audio_input_release_failed)))
                        AppFeedbackCenter.acknowledge(feedback.id)
                    } else assertTrue(AppFeedbackCenter.events.value.isEmpty())
                }
                request.cancel()
                // A terminal input belongs only to this idle invocation, never the main
                // recorder field that later Service teardown would release a second time.
                assertNull(ReverbService::class.java.getDeclaredField("audioRecord")
                    .apply { isAccessible = true }.get(service))
            }
        } finally {
            try {
                withTimeout(3_000) { (incidentJob.children.toSet() - priorJobs).forEach { it.join() } }
            } finally {
                while (true) {
                    val event = AppFeedbackCenter.events.value.firstOrNull() ?: break
                    AppFeedbackCenter.acknowledge(event.id)
                }
                assertEquals(priorFeedback, AppFeedbackCenter.events.value)
            }
        }
    }

    @Test(timeout = 15_000) fun idleCalibrationCannotPublishBeforeSuccessfulNativeRelease() =
        idleCalibrationReleaseRace(failRelease = false, cancelBeforeCollection = false)

    @Test(timeout = 15_000) fun idleCalibrationRejectsNativeReleaseFailureAfterPcmCompletion() =
        idleCalibrationReleaseRace(failRelease = true, cancelBeforeCollection = false)

    @Test(timeout = 15_000) fun cancelledIdleCalibrationStillReportsHeldNativeReleaseFailure() =
        idleCalibrationReleaseRace(failRelease = true, cancelBeforeCollection = true)

    @Test(timeout = 15_000) fun heldIdleCalibrationCannotPublishBeforeSuccessfulNativeRelease() =
        idleCalibrationReleaseRace(failRelease = false, cancelBeforeCollection = false, held = true)

    @Test fun finishedPcmIgnoresLateControlsAndBindingFailureWhileAwaitingCleanup() {
        // Timed, released hold and held-to-tap conversion share the same publication barrier.
        for (mode in listOf("timed", "held", "tap")) {
            val request = SilenceSampleRequest(held = mode != "timed", startedAtNanos = 0L)
            request.deferCompletionUntilRecorderCleanup()
            feed(request)
            if (mode == "held") request.finishHold(atNanos = 4_000_000_000L)
            if (mode == "tap") request.useTimedSample()
            request.processPendingControl()
            val pending = request.state.value
            assertEquals(4_000L, pending.elapsedMillis)
            assertEquals(1f, pending.progress, 0f)
            assertTrue(pending.awaitingRecorderCleanup)
            assertFalse(pending.complete)
            assertFalse(request.running())
            assertTrue(request.awaitingResult())
            request.failIfRunning("late binding callback")
            request.finishHold(atNanos = 5_000_000_000L)
            request.useTimedSample()
            request.processPendingControl()
            feed(request)
            assertEquals("Finished PCM must not be reanalyzed or revoked by a binding callback", pending, request.state.value)
            request.completeRecorderCleanup()
            assertDigitalQuietResult(silenceCalibrationResult(request.state.value))
            assertFalse(request.awaitingResult())
            val completed = request.state.value
            request.completeRecorderCleanup()
            assertEquals(completed, request.state.value)
        }
    }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun expiredStartupObservationCannotFailPcmThatExtendedTheDeadlineBeforeTimeoutPublication() {
        for (held in listOf(false, true)) {
            val request = SilenceSampleRequest(held = held)
            val startupDeadline = request.deadlineNanos.value
            org.robolectric.shadows.ShadowSystemClock.advanceBy(3_000L, TimeUnit.MILLISECONDS)
            assertEquals(0L, request.remainingTimeoutMillis())

            // sampleSilence's main timer has observed expiry, but has not acquired
            // controlLock in failSamplingTimeout yet. The audio owner, which passed
            // its own admission check before expiry, wins that lock with first PCM.
            val bytes = ByteArray(16)
            request.acceptCaptured(bytes, 0, bytes.size, 8_000, 1, PcmSampleFormat.PCM_16,
                captureStartedAtNanos = startupDeadline - 1_000_000L,
                readEndedAtNanos = startupDeadline)
            assertEquals(if (held) 57_000L else 7_000L, request.remainingTimeoutMillis())
            val admitted = request.state.value

            assertEquals(if (held) 57_000L else 7_000L, request.failSamplingTimeout("stale startup expiry"))

            assertEquals("A stale timer observation cannot revoke newly admitted PCM", admitted, request.state.value)
            assertTrue(request.running())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(
                if (held) 57_000L else 7_000L, TimeUnit.MILLISECONDS)
            assertEquals(0L, request.remainingTimeoutMillis())
            assertEquals(0L, request.failSamplingTimeout("current sampling expiry"))
            assertEquals("current sampling expiry", request.state.value.error)
            assertFalse(request.awaitingResult())
        }
    }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun serviceStartupTimeoutRearmsAfterPcmExtendsAnAlreadyObservedExpiry() {
        for (held in listOf(false, true)) {
            val service = Robolectric.buildService(IdleSamplingService::class.java).get()
            val audioHandler = Handler(Looper.getMainLooper())
            setServiceField(service, "audioHandler", audioHandler)
            val request = SilenceSampleRequest(held = held)
            val startupDeadline = request.deadlineNanos.value
            val main = shadowOf(Looper.getMainLooper())
            var extensions = 0
            try {
                service.sampleSilence(request)
                // Replace audio admission only; the Service's distinct main handler
                // retains the actual startup timer and every subsequent reschedule.
                audioHandler.removeCallbacksAndMessages(null)
                main.idle()
                assertEquals(3_000L, request.remainingTimeoutMillis())

                // getString obtains resources between the timer's expiry observation
                // and failSamplingTimeout. This test-only platform seam models the
                // audio owner winning controlLock there, without a production hook.
                service.beforeResourcesRead = {
                    assertEquals(0L, request.remainingTimeoutMillis())
                    val bytes = ByteArray(16)
                    request.acceptCaptured(bytes, 0, bytes.size, 8_000, 1, PcmSampleFormat.PCM_16,
                        captureStartedAtNanos = startupDeadline - 1_000_000L,
                        readEndedAtNanos = startupDeadline)
                    extensions++
                }
                main.idleFor(java.time.Duration.ofMillis(3_000))
                assertEquals("The actual startup timer must reach the interleaving", 1, extensions)
                assertTrue(request.running())
                assertNull(request.state.value.error)
                val remaining = if (held) 57_000L else 7_000L
                assertEquals(remaining, request.remainingTimeoutMillis())

                main.idleFor(java.time.Duration.ofMillis(remaining - 1L))
                assertEquals(1L, request.remainingTimeoutMillis())
                assertTrue(request.running())
                main.idleFor(java.time.Duration.ofMillis(1))
                assertEquals(0L, request.remainingTimeoutMillis())
                assertEquals("Suppressing stale failure alone must not lose the timer",
                    service.getString(R.string.silence_sample_failed), request.state.value.error)
                assertFalse(request.awaitingResult())
            } finally {
                service.beforeResourcesRead = null
                request.cancel()
                main.idle()
            }
        }
    }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun serviceTimeoutStillOwnsFinishedPcmAwaitingRecorderCleanup() {
        val service = Robolectric.buildService(ReverbService::class.java).get()
        val audioHandler = Handler(Looper.getMainLooper())
        setServiceField(service, "audioHandler", audioHandler)
        val request = SilenceSampleRequest()
        service.sampleSilence(request)
        // Keep the real main-handler deadline; replace only queued audio admission/control.
        audioHandler.removeCallbacksAndMessages(null)
        request.deferCompletionUntilRecorderCleanup()
        val silence = ByteArray(8_000 * 4 * 2)
        request.accept(silence, 0, silence.size, 8_000, 1, PcmSampleFormat.PCM_16)
        assertFalse(request.running())
        assertTrue(request.awaitingResult())
        try {
            // The request's System.nanoTime calls must share the handler's virtual clock.
            // Plain Kotlin classes are not automatically instrumented like Android classes.
            assertEquals(10_000L, request.remainingTimeoutMillis())
            val pending = request.state.value
            assertTrue(pending.awaitingRecorderCleanup)
            val main = shadowOf(Looper.getMainLooper())
            main.idle() // Arm the actual Service timeout while PCM is already finished.
            main.idleFor(java.time.Duration.ofMillis(9_999))
            assertEquals(1L, request.remainingTimeoutMillis())
            assertEquals("Cleanup remains pending before the deadline", pending, request.state.value)
            main.idleFor(java.time.Duration.ofMillis(1))
            assertEquals(0L, request.remainingTimeoutMillis())
            val timedOut = request.state.value
            assertEquals(service.getString(R.string.silence_sample_failed), timedOut.error)
            assertFalse(timedOut.complete)
            assertFalse(request.awaitingResult())
            request.completeRecorderCleanup()
            assertEquals("Late successful release cannot revive a timed-out result", timedOut, request.state.value)
        } finally {
            request.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun activeRecordingSamplingDoesNotWaitForBorrowedRecorderCleanup() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val service = Robolectric.buildService(IdleSamplingService::class.java).get()
        val request = SilenceSampleRequest()
        val input = CompletingInput(request, null, IOException("unused borrowed-input cleanup"))
        setServiceField(service, "audioHandler", Handler(Looper.getMainLooper()))
        setServiceField(service, "audioRecord", input)
        setServiceField(service, "state", ReverbService.STATE_LISTENING)
        setServiceField(service, "captureStoresAdmitted", true)
        setServiceField(service, "captureStoresReady", true)
        setServiceField(service, "configuredCaptureSnapshot", ReverbService.RecorderConfigurationSnapshot(
            ExportFormat.WAV, ExportCodec.PCM_16, PcmSampleFormat.PCM_16, 8_000,
            AudioSourceMode.MIC, ChannelMode.MONO, InputRouteMode.AUTO,
        ))
        try {
            service.sampleSilence(request)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(request, ReverbService::class.java.getDeclaredField("silenceSampleRequest")
                .apply { isAccessible = true }.get(service))
            val silence = ByteArray(8_000 * 4 * 2)
            request.accept(silence, 0, silence.size, 8_000, 1, PcmSampleFormat.PCM_16)
            assertDigitalQuietResult(silenceCalibrationResult(request.state.value))
            assertFalse(request.state.value.awaitingRecorderCleanup)
            assertEquals(0, service.creations)
            assertTrue("Borrowed input must not be stopped or released by calibration", input.lifecycle.isEmpty())
        } finally {
            request.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            ReverbService::class.java.getDeclaredField("audioRecord").apply { isAccessible = true }.set(service, null)
        }
    }

    private fun idleCalibrationReleaseRace(failRelease: Boolean, cancelBeforeCollection: Boolean,
        held: Boolean = false): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val context = BindingContext()
        val request = SilenceSampleRequest(held = held)
        val owner = SilenceSampleOwner(context, request = request)
        val releaseEntered = CountDownLatch(1)
        val allowRelease = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>()
        val releaseFailure = IOException("held native release failed")
        val input = CompletingInput(request, if (failRelease) "release" else null, releaseFailure,
            releaseHoldAtLastRead = held) {
            releaseEntered.countDown()
            check(allowRelease.await(5, TimeUnit.SECONDS)) { "Test did not relinquish native release" }
        }
        val service = Robolectric.buildService(IdleSamplingService::class.java).get()
        service.input = input
        setServiceField(service, "sampleRate", 8_000)
        setServiceField(service, "configuredCaptureSnapshot", ReverbService.RecorderConfigurationSnapshot(
            ExportFormat.WAV, ExportCodec.PCM_16, PcmSampleFormat.PCM_16, 8_000,
            AudioSourceMode.MIC, ChannelMode.MONO, InputRouteMode.AUTO,
        ))
        val incidentScope = RecordingIncidentStore::class.java.getDeclaredField("historyMutationScope")
            .apply { isAccessible = true }.get(RecordingIncidentStore) as CoroutineScope
        val incidentJob = requireNotNull(incidentScope.coroutineContext[Job])
        val priorJobs = incidentJob.children.toSet()
        check(AppFeedbackCenter.events.value.isEmpty()) { "Another fixture owns feedback" }
        val worker = Thread({
            try {
                Looper.prepare()
                setServiceField(service, "audioHandler", Handler(requireNotNull(Looper.myLooper())))
                ReverbService::class.java.getDeclaredMethod("sampleSilenceWhileIdle",
                    SilenceSampleRequest::class.java, SilenceCalibrationInput::class.java)
                    .apply { isAccessible = true }.invoke(service, request, null)
            } catch (failure: Throwable) {
                workerFailure.set((failure as? java.lang.reflect.InvocationTargetException)?.cause ?: failure)
            } finally { Looper.myLooper()?.quit() }
        }, "silence-calibration-release-race").apply { isDaemon = true }
        var closes = 0
        var published: SilenceCalibrationResult? = null
        var collectionFailure: Throwable? = null
        val sampler = object : SilenceSampler by owner {
            override fun start() {
                owner.start()
                worker.start()
                check(releaseEntered.await(3, TimeUnit.SECONDS)) {
                    "Service did not reach native release: ${workerFailure.get()}"
                }
                // Revocation happens after all PCM arrived but before the collector can
                // consume it, while the Service still owns its blocked native release.
                if (cancelBeforeCollection) request.cancel()
            }
            override fun close() { closes++; owner.close() }
        }
        val dispatcher = QueuedCollectorDispatcher()
        // An explicitly owned scope cannot strand runBlocking's structured parent if a
        // broken collector fails to drain. Every descendant is checked during cleanup.
        val collectorOwner = Job()
        val collector = CoroutineScope(collectorOwner + dispatcher).launch {
            try {
                published = calibrateSilence({ sampler }, {}, samplingTimeoutMillis = 4_000)
            } catch (failure: Throwable) {
                collectionFailure = failure
                if (failure is CancellationException) throw failure
            }
        }
        var failure: Throwable? = null
        var interrupted = false
        fun recordFailure(error: Throwable) {
            if (error is InterruptedException) interrupted = true
            val primary = failure
            if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
        }
        fun cleanup(block: () -> Unit) {
            try { block() } catch (error: Throwable) { recordFailure(error) }
        }
        try {
            // Includes the collector's combine/StateFlow children and their continuations.
            // Removing calibrateSilence's synchronous terminal fast path must not evade
            // this observation by postponing consumption until after native release.
            dispatcher.drain()
            assertEquals("The Service must reach release before collection is inspected", 0L, releaseEntered.count)
            assertEquals(100, input.reads)
            assertEquals("Real Service admitted all four seconds before cleanup", 4_000L, input.elapsedAtStop)
            assertEquals(1L, allowRelease.count)
            assertTrue("Native release is still owned by the Service", worker.isAlive)
            val publishedBeforeRelease = published
            val failedBeforeRelease = collectionFailure
            allowRelease.countDown()
            worker.join(3_000)
            assertFalse("Idle-loop worker must terminate after its release is allowed", worker.isAlive)
            workerFailure.getAndSet(null)?.let { throw AssertionError("Idle-loop worker failed", it) }
            dispatcher.drain()
            assertTrue("Cleanup terminal state must settle the collector", collector.isCompleted)
            assertEquals(1, service.creations)
            assertEquals(listOf("start", "stop", "release"), input.lifecycle)
            assertEquals(1, closes)
            assertEquals(1, context.unbinds)
            if (failRelease) {
                val feedback = AppFeedbackCenter.events.value.single()
                assertEquals(FeedbackTone.ERROR, feedback.tone)
                assertTrue(feedback.message.contains(service.getString(R.string.audio_input_release_failed)))
            } else assertTrue(AppFeedbackCenter.events.value.isEmpty())
            assertNull("Completed PCM must not escape before native release succeeds", publishedBeforeRelease)
            if (cancelBeforeCollection) {
                assertTrue(collectionFailure is CancellationException)
                assertNull(published)
                assertTrue(request.state.value.cancelled)
                assertNull(request.state.value.error)
            } else {
                assertNull("Pending cleanup is not a calibration failure", failedBeforeRelease)
                if (failRelease) {
                    assertSame(releaseFailure, collectionFailure)
                    assertNull(published)
                } else {
                    assertNull(collectionFailure)
                    assertDigitalQuietResult(requireNotNull(published))
                }
            }
        } catch (error: Throwable) {
            recordFailure(error)
        } finally {
            interrupted = Thread.interrupted() || interrupted
            allowRelease.countDown()
            cleanup { request.cancel() }
            cleanup { collectorOwner.cancel() }
            cleanup { dispatcher.drain() }
            cleanup { worker.join(3_000) }
            if (worker.isAlive) {
                cleanup { throw AssertionError("Native release worker exceeded its graceful join") }
                cleanup { worker.interrupt() }
                cleanup { worker.join(3_000) }
            }
            cleanup { check(!worker.isAlive) { "Native release worker survived interrupt/rejoin; preserving global evidence" } }
            if (!worker.isAlive) workerFailure.getAndSet(null)?.let(::recordFailure)
            cleanup { dispatcher.drain() }
            cleanup { check(collectorOwner.isCompleted) { "Collector descendants did not terminate" } }
            cleanup { owner.close() }
            // A live worker can still report release failure. Never erase that evidence
            // or clean shared state out from under an unfinished terminal owner.
            if (!worker.isAlive && collectorOwner.isCompleted) {
                var incidentsDrained = false
                try {
                    withContext(NonCancellable) {
                        withTimeout(3_000) { (incidentJob.children.toSet() - priorJobs).forEach { it.join() } }
                    }
                    incidentsDrained = true
                } catch (error: Throwable) { recordFailure(error) }
                if (incidentsDrained) cleanup {
                    while (true) {
                        val event = AppFeedbackCenter.events.value.firstOrNull() ?: break
                        AppFeedbackCenter.acknowledge(event.id)
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure?.let { throw it }
    }

    /** Real runnable quiescence, without advancing deadlines or yielding to a guessed scheduler turn. */
    private class QueuedCollectorDispatcher : CoroutineDispatcher() {
        private val pending = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.add(block) }
        fun drain() {
            val deadline = HostTestDeadline(3_000)
            var turns = 0
            while (true) {
                if (pending.peek() == null) return
                check(++turns <= 10_000 && deadline.hasTimeLeft()) { "Collector did not reach runnable quiescence" }
                // Keep the task queued on a bound failure so cancellation can still drain it.
                requireNotNull(pending.poll()).run()
            }
        }
    }

    @Test fun bindingCanRetireBeforeAnAcceptedBindReturns() {
        for (callback in listOf(Callback.NULL_BINDING, Callback.BINDING_DIED, null)) {
            val context = BindingContext()
            val owner = SilenceSampleOwner(context)
            context.bindResult = {
                if (callback == null) owner.release() else callback.deliver(context)
                assertEquals(0, context.unbinds) // No lease until bindService returns true.
                true
            }
            owner.start()
            assertEquals(1, context.unbinds)
            assertEquals(callback == null, owner.request.running())
            val retired = owner.request.state.value
            for (late in Callback.entries) late.deliver(context)
            assertSame(retired, owner.request.state.value)
            assertThrows(IllegalStateException::class.java) { owner.start() }
            owner.close()
            assertEquals(1, context.binds)
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun onlyALiveBindingHandsOffToTheRealRecorderBinder() {
        // Immediate admission rejection distinguishes service handoff from a binding error.
        // No capture queue, input or recorder worker is started.
        val service = Robolectric.buildService(ReverbService::class.java).get()
        setServiceField(service, "serviceDestroying", true)
        val binder = service.BackgroundRecorderBinder()
        for (retire in listOf(false, true)) {
            val context = BindingContext()
            // A hold does not queue the timed-sample control wakeup on attach.
            val owner = SilenceSampleOwner(context, request = SilenceSampleRequest(held = true))
            owner.start()
            assertThrows(IllegalStateException::class.java) { owner.start() }
            if (retire) owner.release()
            context.connection.onServiceConnected(context.component, binder)
            if (retire) assertTrue(owner.request.running())
            else assertEquals(context.getString(R.string.silence_sample_failed), owner.request.state.value.error)
            owner.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, context.unbinds)
        }
    }

    @Test fun rejectedOrThrowingBindDoesNotCreateUnbindDebt() {
        val failure = SecurityException("bind denied")
        for (throws in listOf(false, true)) {
            val context = BindingContext()
            val owner = SilenceSampleOwner(context)
            context.bindResult = { if (throws) throw failure else false }
            owner.start()
            val result = owner.request.state.value
            assertEquals(context.getString(if (throws) R.string.silence_sample_failed
                else R.string.failure_sampling_connection), result.error)
            assertSame(if (throws) failure else null, result.errorCause)
            owner.close()
            assertEquals(0, context.unbinds)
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
        assertDigitalQuietResult(silenceCalibrationResult(request.state.value))
    }

    private fun assertDigitalQuietResult(actual: SilenceCalibrationResult) {
        // Independent fixture oracle: digital zero has a -120 dB graph floor. The
        // measured band clamps to -96 dB; knots wholly above 4 kHz use -50 dB.
        assertEquals(8_000, actual.sampleRate)
        assertEquals(List(96) { -120f }, actual.peaks)
        assertEquals(listOf(20, 40, 80, 160, 315, 630, 1250, 2500, 5000).map { SilencePoint(it, -96) } +
            listOf(SilencePoint(10_000, -50), SilencePoint(20_000, -50)), actual.points)
    }

    private fun feed(request: SilenceSampleRequest) {
        val bytes = ByteArray(8_000 * 4 * 2)
        request.acceptCaptured(bytes, 0, bytes.size, 8_000, 1, PcmSampleFormat.PCM_16,
            captureStartedAtNanos = 0L, readEndedAtNanos = 4_000_000_000L)
    }

    class IdleSamplingService : ReverbService() {
        internal lateinit var input: CaptureAudioInput
        internal var creations = 0
        internal var beforeResourcesRead: (() -> Unit)? = null
        override fun getResources(): android.content.res.Resources {
            val callback = beforeResourcesRead
            beforeResourcesRead = null
            callback?.invoke()
            return super.getResources()
        }
        override fun loadConfiguration() = Unit
        override fun createAudioRecord(): CaptureAudioInput { creations++; return input }
    }

    private class CompletingInput(
        private val request: SilenceSampleRequest,
        private val failureAt: String?,
        private val cleanup: IOException,
        private val releaseHoldAtLastRead: Boolean = false,
        private val beforeRelease: () -> Unit = {},
    ) : CaptureAudioInput {
        val lifecycle = mutableListOf<String>()
        var reads = 0
        var elapsedAtStop = 0L
        override val state: Int get() = AudioRecord.STATE_INITIALIZED
        override val recordingState: Int get() = AudioRecord.RECORDSTATE_RECORDING
        override fun startRecording() { lifecycle += "start" }
        override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int {
            check(++reads <= 100) { "Idle sampling did not terminate after four seconds of PCM" }
            assertEquals(640, sizeInBytes)
            assertEquals(AudioRecord.READ_NON_BLOCKING, readMode)
            repeat(sizeInBytes) { buffer.put(0.toByte()) }
            return sizeInBytes
        }
        override fun lastReadStartedAtNanos(readEndedAtNanos: Long): Long {
            if (releaseHoldAtLastRead && reads == 100) request.finishHold(atNanos = readEndedAtNanos)
            return readEndedAtNanos
        }
        override fun stop() {
            lifecycle += "stop"
            elapsedAtStop = request.state.value.elapsedMillis
            if (failureAt == "cancelled-release") request.cancel()
            if (failureAt == "stop") throw cleanup
        }
        override fun release() {
            lifecycle += "release"
            beforeRelease()
            if (failureAt?.endsWith("release") == true) throw cleanup
        }
    }

    private fun setServiceField(service: ReverbService, name: String, value: Any) {
        ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    private class BindingContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        var bindResult: () -> Boolean = { true }
        lateinit var connection: ServiceConnection
        var binds = 0
        var unbinds = 0
        val component = ComponentName(this, ReverbService::class.java)
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            connection = conn
            binds++
            return bindResult()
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
