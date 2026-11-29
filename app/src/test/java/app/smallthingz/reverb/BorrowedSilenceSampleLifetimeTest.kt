package app.smallthingz.reverb

import android.Manifest
import android.app.Application
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real Service sampling admission and guarded terminal release; no native reads or storage IO. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
@LooperMode(LooperMode.Mode.PAUSED)
class BorrowedSilenceSampleLifetimeTest {
    @Test fun terminalInputReleaseDropsBorrowedSampleBufferOwnershipWithoutAnotherPcmPacket() = withFixture { f ->
        val request = f.admit(held = true)
        // One real admitted frame allocates both the held tail and the spectral analyzer.
        request.accept(ByteArray(2), 0, 2, 48_000, 1, PcmSampleFormat.PCM_16)
        assertEquals(48_000, (read(request, "tail") as ByteArray).size)
        val retainedBefore = retainedSampleArrayBytes(f.service)
        assertTrue("Measure allocated analyzer arrays as well as the 48,000-byte tail", retainedBefore > 48_000L)
        assertTrue(request.running())

        // Close first: cancellation removes the timer but the stopped capture may never
        // deliver another packet to clear the Service's sampling reference.
        f.closeSample(request)
        val cancelled = request.state.value
        assertTrue(cancelled.cancelled)
        assertEquals(retainedBefore, retainedSampleArrayBytes(f.service))
        assertTrue(retire(f.service))
        assertEquals(cancelled, request.state.value)
        assertEquals(1, f.input.stops)
        assertEquals(1, f.input.releases)
        assertNull(read(f.service, "audioRecord"))
        assertFalse(request.awaitingResult())
        assertEquals("Retired sampling still roots $retainedBefore bytes of allocated primitive buffers",
            0L, retainedSampleArrayBytes(f.service))
        assertNull(read(f.service, "silenceSampleRequest"))
        // Measurement follows reachability from the Service, not clearing arrays owned by
        // this test's local request. No weak reference, GC request, heap estimate or sleep.
        assertEquals(retainedBefore, sampleArrayBytes(request))
        assertTrue(retire(f.service))
        assertEquals(1, f.input.releases)
    }

    @Test fun terminalInputReleaseDropsTimedOutBorrowedBuffersAndPreservesTimeout() = withFixture { f ->
        val request = f.admit(held = true)
        request.accept(ByteArray(2), 0, 2, 48_000, 1, PcmSampleFormat.PCM_16)
        val retainedBefore = retainedSampleArrayBytes(f.service)
        assertTrue(retainedBefore > 48_000L)
        // Exercise the actual Service main-handler timer, including its rearm from the
        // three-second startup deadline to the sixty-second admitted held deadline.
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(java.time.Duration.ofMillis(59_999))
        assertTrue(request.awaitingResult())
        main.idleFor(java.time.Duration.ofMillis(1))
        val timedOut = request.state.value
        assertEquals(f.service.getString(R.string.silence_sample_failed), timedOut.error)
        assertFalse(timedOut.cancelled)
        assertFalse(request.awaitingResult())
        assertEquals(retainedBefore, retainedSampleArrayBytes(f.service))

        // The final writer release can follow timer expiry while draining Stop. No new
        // PCM or cancellation may be required to release the Service's buffer ownership.
        assertTrue(retire(f.service))
        assertEquals(timedOut, request.state.value)
        assertEquals("Timed-out sampling still roots $retainedBefore bytes of primitive buffers",
            0L, retainedSampleArrayBytes(f.service))
        assertEquals(retainedBefore, sampleArrayBytes(request))
        assertEquals(1, f.input.stops)
        assertEquals(1, f.input.releases)
        main.idleFor(java.time.Duration.ofSeconds(60))
        assertEquals("A terminal timer must not revive or overwrite its result", timedOut, request.state.value)
    }

    @Test fun terminalInputReleasePreservesCompletedBorrowedResult() = withFixture { f ->
        val request = f.admit(held = false)
        val pcm = ByteArray(8_000 * 4 * 2)
        request.accept(pcm, 0, pcm.size, 8_000, 1, PcmSampleFormat.PCM_16)
        val completed = request.state.value
        assertTrue(completed.complete)
        assertFalse(completed.awaitingRecorderCleanup)
        // Model completion immediately before processCapturedAudio clears its field.
        assertSame(request, read(f.service, "silenceSampleRequest"))
        assertTrue(retire(f.service))
        assertEquals(completed, request.state.value)
        assertEquals(8_000, silenceCalibrationResult(request.state.value).sampleRate)
        assertNull(read(f.service, "silenceSampleRequest"))
        assertEquals(1, f.input.releases)
    }

    @Test fun staleInputReleaseCannotRetireReplacementSamplingOwner() = withFixture { f ->
        val request = f.admit(held = true)
        request.accept(ByteArray(2), 0, 2, 48_000, 1, PcmSampleFormat.PCM_16)
        val retained = retainedSampleArrayBytes(f.service)
        val constructor = inputOwner.getDeclaredConstructor(CaptureAudioInput::class.java,
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType).apply { isAccessible = true }
        for (stale in listOf(constructor.newInstance(Input(), 0L, 0L),
                constructor.newInstance(f.input, 0L, -1L))) {
            assertFalse(retire(f.service, stale))
            assertSame(request, read(f.service, "silenceSampleRequest"))
            assertSame(f.input, read(f.service, "audioRecord"))
            assertEquals(retained, retainedSampleArrayBytes(f.service))
            assertTrue(request.running())
            assertEquals(0, f.input.stops)
            assertEquals(0, f.input.releases)
        }
        assertTrue(retire(f.service))
        assertFalse("The released borrowed input cannot supply more sampling PCM", request.running())
        assertNotNull(request.state.value.error)
    }

    @Test fun nativeCleanupCannotClearAReentrantReplacementSample() = withFixture { f ->
        val old = f.admit(held = true)
        old.accept(ByteArray(2), 0, 2, 48_000, 1, PcmSampleFormat.PCM_16)
        val replacementInput = Input()
        var replacement: SilenceSampleRequest? = null
        var retainedAtStop: Any? = null
        var oldRunningAtStop = false
        var callbackFailure: Throwable? = null
        f.input.onStop = {
            // Native stop exceptions are deliberately swallowed by the production release
            // boundary. Record observations here and assert outside that boundary.
            retainedAtStop = read(f.service, "silenceSampleRequest")
            oldRunningAtStop = old.running()
            try {
                write(f.service, "audioRecord", replacementInput)
                replacement = f.admit(held = true)
            } catch (error: Throwable) { callbackFailure = error }
        }
        assertTrue(retire(f.service))
        callbackFailure?.let { throw AssertionError("Reentrant sampling admission failed", it) }
        val current = requireNotNull(replacement)
        assertSame(current, read(f.service, "silenceSampleRequest"))
        assertSame(replacementInput, read(f.service, "audioRecord"))
        assertTrue(current.running())
        assertEquals(1, f.input.stops)
        assertEquals(1, f.input.releases)
        assertEquals(0, replacementInput.releases)
        assertNull("Retire sampling before calling native cleanup", retainedAtStop)
        assertFalse(oldRunningAtStop)
        f.closeSample(old)
        assertSame(current, read(f.service, "silenceSampleRequest"))
        assertTrue(retire(f.service))
        assertEquals(1, replacementInput.releases)
        assertNull(read(f.service, "silenceSampleRequest"))
    }

    private class Fixture {
        val service = Robolectric.buildService(ReverbService::class.java).get()
        val input = Input()
        private val owners = mutableListOf<Pair<SilenceSampleRequest, SilenceSampleOwner>>()
        init {
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
            write(service, "audioHandler", Handler(Looper.getMainLooper()))
            write(service, "captureStoresAdmitted", true)
            write(service, "captureStoresReady", true)
            write(service, "state", ReverbService.STATE_LISTENING)
            write(service, "audioRecord", input)
            write(service, "configuredCaptureSnapshot", ReverbService.RecorderConfigurationSnapshot(
                ExportFormat.WAV, ExportCodec.PCM_16, PcmSampleFormat.PCM_16, 48_000,
                AudioSourceMode.MIC, ChannelMode.MONO, InputRouteMode.AUTO,
            ))
        }
        fun admit(held: Boolean): SilenceSampleRequest {
            val request = SilenceSampleRequest(held)
            owners += request to SilenceSampleOwner(service, request = request)
            service.sampleSilence(request)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(request.running())
            assertSame(request, read(service, "silenceSampleRequest"))
            return request
        }
        fun closeSample(request: SilenceSampleRequest) {
            owners.single { it.first === request }.second.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun cleanup() {
            input.onStop = {}
            owners.forEach { it.second.close() }
            shadowOf(Looper.getMainLooper()).idle()
            retire(service)
            // .get() deliberately owns neither Service startup nor disk stores/threads.
            write(service, "silenceSampleRequest", null)
        }
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        val f = Fixture()
        var failure: Throwable? = null
        try { block(f) } catch (error: Throwable) { failure = error; throw error }
        finally {
            try { f.cleanup() } catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) throw cleanup
                if (cleanup !== primary) primary.addSuppressed(cleanup)
            }
        }
    }

    private class Input : CaptureAudioInput {
        var stops = 0
        var releases = 0
        var onStop: () -> Unit = {}
        override val state = AudioRecord.STATE_INITIALIZED
        override val recordingState = AudioRecord.RECORDSTATE_RECORDING
        override fun startRecording() = error("Sampling must borrow the already-running input")
        override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int =
            error("This fixture feeds sampling PCM explicitly")
        override fun stop() { stops++; onStop() }
        override fun release() { releases++ }
    }

    companion object {
        private val inputOwner = ReverbService::class.java.declaredClasses.single {
            it.simpleName == "CaptureInputOperationOwner"
        }
        private fun retire(service: ReverbService, owner: Any? = null): Boolean =
            ReverbService::class.java.getDeclaredMethod("releaseAudioRecordIfOwned", inputOwner)
                .apply { isAccessible = true }.invoke(service, owner) as Boolean
        private fun read(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
        private fun write(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.set(owner, value)
        private fun retainedSampleArrayBytes(service: ReverbService): Long =
            (read(service, "silenceSampleRequest") as? SilenceSampleRequest)?.let(::sampleArrayBytes) ?: 0L
        private fun sampleArrayBytes(request: SilenceSampleRequest): Long {
            val analyzer = read(request, "analyzer")
            val spectrum = analyzer?.let { read(it, "spectrum") }
            val arrays = IdentityHashMap<Any, Boolean>()
            // Exact primitive payload in the known sample/analysis owners. Object headers,
            // boxed peaks, and any lazy scratch are excluded: this is a retained-byte lower bound.
            return listOfNotNull(request, analyzer, spectrum).sumOf { owner ->
                owner.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.sumOf { field ->
                    val value = field.apply { isAccessible = true }.get(owner)
                    if (value == null || arrays.put(value, true) != null) 0L else when (value) {
                        is ByteArray -> value.size.toLong()
                        is IntArray -> value.size * 4L
                        is FloatArray -> value.size * 4L
                        is DoubleArray -> value.size * 8L
                        is LongArray -> value.size * 8L
                        else -> 0L
                    }
                }
            }
        }
    }
}
