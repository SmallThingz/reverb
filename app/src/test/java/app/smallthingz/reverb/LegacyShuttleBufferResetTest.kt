package app.smallthingz.reverb

import android.app.Application
import android.media.AudioTrack
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack

/** Real saved-file/controller pressure route; the API30 sink models delayed hardware startup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class,
    shadows = [JournalHostIoShadow::class, LegacyBufferTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LegacyShuttleBufferResetTest {
    @Test fun api30ReprimeRestoresAdaptedBufferOnlyAfterPendingStartConsumesFrames() = exercise(3_072)
    @Test fun api30ClampedRestorationIsOneBoundedAttempt() = exercise(2_560)
    @Test fun api30RejectedRestorationIsOneBoundedAttempt() = exercise(AudioTrack.ERROR_BAD_VALUE)

    private fun exercise(restorationResult: Int) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("legacy-shuttle-buffer-")
        val cleanup = PreviewFixtureCleanup()
        val failures = CopyOnWriteArrayList<Throwable>()
        val now = AtomicLong(0L)
        var owner: TimelineAudioPreviewController? = null
        var initialized = false
        var drained = true
        try {
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root
            LegacyBufferTrackShadow.reset()
            initialized = true
            ShadowAudioTrack.setMinBufferSize(256)
            val recording = recording(root.resolve("source.wav").toFile())
            val preview = TimelineAudioPreviewController(onTrackReleaseFailure = { failures += it },
                shuttleNowNanos = now::get).also { owner = it }
            var handoffs = 0
            preview.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording,
                atSeconds = .1, rate = 1f, fromSeconds = .1, untilSeconds = .9,
                onStarted = { handoffs++ }, onFailureAfterStart = { fail("Unexpected shuttle recovery") },
                onSourceCloseFailure = { failures += it })
            val first = nextWrite()
            assertEquals(2_112, first.frames) // 24 ms prime minus the 2 ms retained tail.
            deliver(first)
            awaitMain { LegacyBufferTrackShadow.tracks.singleOrNull()?.playCalls == 1 }
            val track = LegacyBufferTrackShadow.tracks.single()
            assertEquals(96_000, track.platformTrack.sampleRate)
            assertEquals(2_112, track.platformTrack.bufferSizeInFrames)
            track.startHardwareAndConsumeQueued()
            track.autoConsume = true

            // Every write is a controlled native boundary. Gesture time and target
            // advance together; the real worker samples low queue/increasing underruns.
            var held: LegacyBufferTrackShadow.WriteRequest? = null
            for (hop in 1..20) {
                now.addAndGet(16_000_000L)
                preview.updateShuttle(.1 + hop * .016, 1f, .1, .9)
                val request = nextWrite()
                if (track.adaptationRequests().size == 1) {
                    held = request
                    break
                }
                deliver(request)
            }
            assertNotNull("Real worker pressure must request the 3072-frame adaptation", held)
            assertEquals(3_072, track.platformTrack.bufferSizeInFrames)
            assertEquals(1, handoffs)

            // Pause interrupts the held old write. The same physical track is flushed.
            track.autoConsume = false
            track.restorationResult = restorationResult
            preview.updateShuttle(.5, 1f, .5, .9)
            assertTrue(LegacyBufferTrackShadow.flushed.tryAcquire(5, TimeUnit.SECONDS))
            val reprime = nextWrite()
            assertEquals(2_112, reprime.frames)
            deliver(reprime)
            awaitMain { track.playCalls == 2 }
            val pending = nextWrite() // First play path has fully returned; next write is held.
            assertSame(track, LegacyBufferTrackShadow.tracks.single())
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.platformTrack.playState)
            assertEquals("Play requested is not hardware progress", 0, track.platformTrack.playbackHeadPosition)
            assertEquals(2_112, track.queuedFrames())
            assertEquals("Do not raise a pending legacy startup threshold", 2_112,
                track.platformTrack.bufferSizeInFrames)
            assertEquals("No restoration before physical startup proof", 1, track.adaptationRequests().size)

            // Only now let hardware consume the prime; a later worker observation may
            // restore the retained adaptation. No Kotlin budget is injected or inspected.
            track.startHardwareAndConsumeQueued()
            assertTrue(track.platformTrack.playbackHeadPosition > 0)
            track.autoConsume = true
            deliver(pending)
            var hop = 0
            held = null
            while (hop < 12) {
                hop++
                now.addAndGet(16_000_000L)
                preview.updateShuttle(.5 + hop * .016, 1f, .5, .9)
                val request = nextWrite()
                if (track.adaptationRequests().size == 2) {
                    held = request
                    break
                }
                deliver(request)
            }
            assertNotNull("Retained adaptation must be restored after re-prime", held)
            val restored = track.adaptationRequests().last()
            assertTrue("Restoration requires consumed PCM, not PLAYSTATE_PLAYING", restored.head > 0)
            assertEquals(restorationResult, restored.result)
            assertEquals(if (restorationResult > 0) restorationResult else 2_112,
                track.platformTrack.bufferSizeInFrames)
            assertEquals(0, track.unsafeStartupGrowth)
            assertEquals(1, handoffs)
            deliver(checkNotNull(held))
            repeat(6) {
                hop++
                now.addAndGet(16_000_000L)
                preview.updateShuttle(.5 + hop * .016, 1f, .5, .9)
                deliver(nextWrite())
            }
            assertEquals("Clamp/error must not cause resize retries every hop", 2, track.adaptationRequests().size)
            assertSame(track, LegacyBufferTrackShadow.tracks.single())
            assertEquals(listOf(2_112, 3_072, 2_112, 3_072), track.resizes.map { it.requested })
            println("API30 effective-buffer sequence result=$restorationResult: ${track.resizes}; handoffs=$handoffs")
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (initialized) LegacyBufferTrackShadow.releaseAllWrites()
            owner?.let {
                if (!cleanup.attempt { it.close() }) drained = false
                if (!cleanup.stopWorkers(it)) drained = false
            }
            cleanup.attempt { shadowOf(Looper.getMainLooper()).idle() }
            failures.forEach(cleanup::record)
            if (drained) {
                if (initialized) LegacyBufferTrackShadow.tracks.forEach { track ->
                    cleanup.attempt { assertEquals(1, track.releases) }
                }
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else cleanup.record(AssertionError("Retained live-owner fixture at $root"))
        }
        cleanup.throwIfFailed()
    }

    private fun nextWrite(): LegacyBufferTrackShadow.WriteRequest = checkNotNull(
        LegacyBufferTrackShadow.writes.poll(5, TimeUnit.SECONDS)) { "Worker did not reach next native write" }

    private fun deliver(request: LegacyBufferTrackShadow.WriteRequest) {
        request.allow.countDown()
        assertTrue(request.returned.await(5, TimeUnit.SECONDS))
    }

    private fun awaitMain(reached: () -> Boolean) {
        val deadline = HostTestDeadline(5_000)
        while (!reached() && deadline.hasTimeLeft()) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1L)
        }
        assertTrue("Main/worker handoff did not finish", reached())
    }

    private fun recording(file: File): RecordingEntity {
        val frames = 96_000
        val wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(value: String) { value.forEach { wav.put(it.code.toByte()) } }
        tag("RIFF"); wav.putInt(36 + frames * 2); tag("WAVE"); tag("fmt "); wav.putInt(16)
        wav.putShort(1); wav.putShort(1); wav.putInt(96_000); wav.putInt(192_000)
        wav.putShort(2); wav.putShort(16); tag("data"); wav.putInt(frames * 2)
        repeat(frames) { wav.putShort(1_234) }
        file.writeBytes(wav.array())
        return RecordingEntity(id = file.absolutePath, displayName = file.name, mimeType = "audio/wav",
            startedAtMillis = 1L, durationMillis = 1_000L, sizeBytes = file.length(), codecSummary = "PCM",
            storageType = RecordingStorageType.FILE, directoryId = file.parent, fileIdentity = resolveFileIdentity(file),
            createdAtMillis = 1L, lastSeenAtMillis = 1L)
    }
}

@Implements(AudioTrack::class)
class LegacyBufferTrackShadow : ShadowAudioTrack() {
    @RealObject lateinit var platformTrack: AudioTrack
    class WriteRequest(val frames: Int) {
        val allow = CountDownLatch(1)
        val returned = CountDownLatch(1)
        @Volatile var interruptedByPause = false
    }
    data class Resize(val requested: Int, val result: Int, val head: Int, val queued: Int)
    val resizes = CopyOnWriteArrayList<Resize>()
    private val state = Any()
    private var effectiveFrames = 8_192
    private var queued = 0
    private var head = 0
    private var playRequested = false
    private var hardwareStarted = false
    private var underruns = 0
    @Volatile private var inFlight: WriteRequest? = null
    @Volatile var autoConsume = false
    @Volatile var restorationResult = 3_072
    @Volatile var playCalls = 0
    @Volatile var releases = 0
    @Volatile var unsafeStartupGrowth = 0

    fun adaptationRequests(): List<Resize> = resizes.filter { it.requested == 3_072 }
    fun queuedFrames(): Int = synchronized(state) { queued }
    fun startHardwareAndConsumeQueued() = synchronized(state) {
        check(playRequested && queued >= effectiveFrames) { "Hardware cannot start below the effective threshold" }
        hardwareStarted = true
        head += queued
        queued = 0
    }

    @Implementation fun setVolume(value: Float): Int {
        if (!tracks.contains(this)) tracks += this
        return AudioTrack.SUCCESS
    }
    @Implementation fun getBufferSizeInFrames(): Int = synchronized(state) { effectiveFrames }
    @Implementation fun getBufferCapacityInFrames(): Int = 8_192
    @Implementation fun getPlayState(): Int = synchronized(state) {
        if (playRequested) AudioTrack.PLAYSTATE_PLAYING else AudioTrack.PLAYSTATE_PAUSED
    }
    @Implementation fun getUnderrunCount(): Int = synchronized(state) { ++underruns }
    @Implementation override fun getPlaybackHeadPosition(): Int = synchronized(state) { head }
    @Implementation fun setBufferSizeInFrames(value: Int): Int = synchronized(state) {
        if (playRequested && !hardwareStarted && value > queued) unsafeStartupGrowth++
        val result = if (value == 3_072 && adaptationRequests().isNotEmpty()) restorationResult else value
        if (result > 0) effectiveFrames = result.coerceAtMost(8_192)
        resizes += Resize(value, result, head, queued)
        result
    }
    @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
        check(offset >= 0 && size > 0 && offset + size <= bytes.size && size % 2 == 0)
        val request = WriteRequest(size / 2)
        inFlight = request
        allWrites += request
        writes.put(request)
        try {
            check(request.allow.await(10, TimeUnit.SECONDS))
            if (request.interruptedByPause) return 0
            synchronized(state) {
                check(queued + request.frames <= effectiveFrames) { "Write exceeds effective native buffer" }
                queued += request.frames
                if (autoConsume && hardwareStarted && playRequested) {
                    head += queued
                    queued = 0
                }
            }
            return size
        } finally {
            inFlight = null
            request.returned.countDown()
        }
    }
    @Implementation override fun play() = synchronized(state) {
        check(queued >= effectiveFrames) { "Legacy play attempted before its startup threshold was filled" }
        playRequested = true
        hardwareStarted = false // Calling play is deliberately not proof of device consumption.
        playCalls++
        Unit
    }
    @Implementation fun pause() {
        synchronized(state) { playRequested = false; hardwareStarted = false }
        inFlight?.let { it.interruptedByPause = true; it.allow.countDown() }
    }
    @Implementation override fun flush() {
        synchronized(state) { queued = 0; head = 0 }
        flushed.release()
    }
    @Implementation fun release() { releases++ }

    companion object {
        val tracks = CopyOnWriteArrayList<LegacyBufferTrackShadow>()
        val writes = LinkedBlockingQueue<WriteRequest>()
        private val allWrites = CopyOnWriteArrayList<WriteRequest>()
        lateinit var flushed: Semaphore
        fun reset() { tracks.clear(); writes.clear(); allWrites.clear(); flushed = Semaphore(0) }
        fun releaseAllWrites() { allWrites.forEach { it.interruptedByPause = true; it.allow.countDown() } }
    }
}
