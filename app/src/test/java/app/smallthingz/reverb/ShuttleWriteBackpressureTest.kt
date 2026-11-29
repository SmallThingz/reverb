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
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.shadows.ShadowAudioTrack

/** Actual saved-file/controller/reset path; only AudioTrack backpressure is simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, ShuttleBackpressureTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ShuttleWriteBackpressureTest {
    @Test fun normalPreviewStartupNonblockingZeroRetriesSamePcmBeforeStartingAndFinishes() =
        fixture(startShuttle = false) { run ->
            val errors = CopyOnWriteArrayList<Throwable>()
            var prepared = false
            run.owner.prepareRecording(RuntimeEnvironment.getApplication(), run.recording,
                onPrepared = { prepared = true }, onError = { errors += it },
                onSourceCloseFailure = { run.cleanupFailures += it })
            awaitMain("Normal preview source preparation must settle") { prepared || errors.isNotEmpty() }
            assertTrue("Source preparation must precede the injected write: $errors", errors.isEmpty())
            assertTrue(prepared)
            assertTrue(ShuttleBackpressureTrackShadow.tracks.isEmpty())
            ShuttleBackpressureTrackShadow.zeroOnFirstTrack = true
            var started = 0
            var finished = 0
            var acceptedFrames = 0L
            assertTrue(run.owner.playRecording(RuntimeEnvironment.getApplication(), run.recording, 100, 300,
                onProgress = { acceptedFrames = it.acceptedWriteFrames },
                onStarted = { started++ }, onFinished = { finished++ }, onError = { errors += it }))
            awaitMain("Normal preview must finish or report its write failure") { finished != 0 || errors.isNotEmpty() }
            assertTrue("Initial nonblocking zero must be retried, not reported as playback failure: $errors", errors.isEmpty())
            run.joinPlaybackWorker()
            shadowOf(Looper.getMainLooper()).idle()
            val track = ShuttleBackpressureTrackShadow.tracks.single()
            assertEquals(1, track.zeroWrites)
            assertEquals(1, track.plays)
            assertEquals(1, started)
            assertEquals(1, finished)
            assertEquals("All selected PCM must survive the zero return", 19_200L, acceptedFrames)
            val zero = checkNotNull(track.firstZero)
            val progress = checkNotNull(track.firstProgressAfterZero)
            assertEquals(AudioTrack.WRITE_NON_BLOCKING, zero.mode)
            assertEquals(AudioTrack.WRITE_NON_BLOCKING, progress.mode)
            assertEquals(zero.offset, progress.offset)
            assertArrayEquals(zero.pcm, progress.pcm)
            assertEquals(listOf("zero", "progress", "play"), track.resetEvents.take(3))
            assertTrue(track.released.await(5, TimeUnit.SECONDS))
            assertEquals(1, track.releases)
        }

    @Test fun freshEpochNonblockingZeroRetriesSamePcmAndReprimesWithoutAnotherHandoff() = fixture { run ->
        val track = run.contract(ShuttleBackpressureTrackShadow.Plan.ZERO_ONCE)
        awaitMain("Re-prime or terminal recovery must settle") { track.plays == 2 || run.recoveries != 0 }
        assertEquals("A temporary fresh-epoch zero must not terminate the shuttle", 0, run.recoveries)
        assertEquals("The same physical owner must re-prime after capacity returns", 2, track.plays)
        assertSame(track, ShuttleBackpressureTrackShadow.tracks.single())
        assertEquals(1, track.zeroWrites)
        assertEquals(1, run.handoffs)
        assertEquals(0, track.releases)
        val zero = checkNotNull(track.firstZero)
        val progress = checkNotNull(track.firstProgressAfterZero)
        assertEquals(AudioTrack.WRITE_NON_BLOCKING, zero.mode)
        assertEquals(AudioTrack.WRITE_NON_BLOCKING, progress.mode)
        assertEquals("Zero bytes cannot advance the write offset", zero.offset, progress.offset)
        assertArrayEquals("Retry must preserve the unaccepted PCM slice", zero.pcm, progress.pcm)
        assertTrue(progress.pcm.isNotEmpty())
        assertEquals("Play must follow positive fresh-epoch acceptance", listOf("zero", "progress", "play"),
            track.resetEvents.take(3))
    }

    @Test fun cancellationWhileFreshEpochWriteReturnsZeroNeverRetriesPlaysOrRecovers() = fixture { run ->
        val track = run.contract(ShuttleBackpressureTrackShadow.Plan.HOLD_ZERO)
        // Stop wins while the native zero result is held, before the worker can retry it.
        run.owner.stopShuttle()
        track.allowZeroReturn.countDown()
        run.joinPlaybackWorker()
        assertTrue("Cancelled physical owner must be released", track.released.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, track.zeroWrites)
        assertNull(track.firstProgressAfterZero)
        assertEquals(1, track.plays)
        assertEquals(1, track.releases)
        assertEquals(1, run.handoffs)
        assertEquals("Cancellation must not restore an obsolete gesture", 0, run.recoveries)
        assertSame(track, ShuttleBackpressureTrackShadow.tracks.single())
    }

    @Test fun persistentFreshEpochZeroRetriesThenFailsWithinBoundAndRecoversOnce() = fixture { run ->
        val track = run.contract(ShuttleBackpressureTrackShadow.Plan.ALWAYS_ZERO)
        awaitMain("Persistent backpressure must terminate within the host bound") { run.recoveries != 0 }
        run.joinPlaybackWorker()
        assertTrue("Persistent zero must retire its physical owner", track.released.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Zero is backpressure: one zero alone must not be treated as terminal failure", track.zeroWrites > 1)
        assertEquals(1, run.recoveries)
        assertEquals(1, run.handoffs)
        assertEquals(1, track.plays)
        assertEquals(1, track.releases)
        assertNull(track.firstProgressAfterZero)
        val attemptsAtFailure = track.zeroWrites
        run.owner.updateShuttle(.6, 1f, .5, .9)
        run.joinPlaybackWorker()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Terminal failure must stop retry work", attemptsAtFailure, track.zeroWrites)
        assertEquals("Terminal recovery must not replay", 1, run.recoveries)
        assertSame(track, ShuttleBackpressureTrackShadow.tracks.single())
    }

    @Test fun obsoleteZeroReturnsCannotRenewPhysicalStallDeadline() = obsoleteZeroRace(cancel = false)

    @Test fun cancellationWinsExpiredStallOnObsoleteZeroReturn() = obsoleteZeroRace(cancel = true)

    private fun obsoleteZeroRace(cancel: Boolean) = fixture { run ->
        val track = run.contract(ShuttleBackpressureTrackShadow.Plan.GATED_ZERO)
        repeat(4) { index ->
            val pending = track.nextGate()
            // Every return is obsolete before it reaches progress accounting. Four
            // returns span 2.25 s after the first zero, regardless of host scheduling.
            ShuttleBackpressureTrackShadow.now.addAndGet(750_000_000L)
            val lower = .52 + index * .02
            run.owner.updateShuttle(lower, 1f, lower, .9)
            if (cancel && index == 3) run.owner.stopShuttle()
            pending.finish()
        }
        if (!cancel) {
            awaitMain("Expired obsolete zero must fail instead of entering another epoch") {
                run.recoveries != 0 || track.gates.isNotEmpty()
            }
            assertEquals("Epoch replacement must not hide the physical zero-progress deadline", 1, run.recoveries)
        }
        run.joinPlaybackWorker()
        assertTrue(track.released.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(4, track.zeroWrites)
        assertEquals(if (cancel) 0 else 1, run.recoveries)
        assertEquals(1, run.handoffs)
        assertEquals(1, track.plays)
        assertEquals(1, track.releases)
        assertNull(track.firstProgressAfterZero)
        assertTrue("No native retry may survive terminal completion", track.gates.isEmpty())
        assertSame(track, ShuttleBackpressureTrackShadow.tracks.single())
    }

    @Test fun exhaustedUnityIntervalSettlesIdleBeforeLaterZeroGetsFreshAllowance() = fixture { run ->
        val track = run.contract(ShuttleBackpressureTrackShadow.Plan.GATED_ZERO)
        // Record one CURRENT zero first. Reaching the second write proves the
        // no-progress budget is armed; no positive acceptance can clear it.
        track.nextGate().finish()
        val obsolete = track.nextGate()
        run.owner.updateShuttle(.5, 1f, .5, .5)
        ShuttleBackpressureTrackShadow.observeEmptyUnity = true
        obsolete.finish()
        assertTrue("Two actual empty-unity iterations must follow the obsolete return",
            ShuttleBackpressureTrackShadow.emptyUnityIterations.await(5, TimeUnit.SECONDS))
        ShuttleBackpressureTrackShadow.observeEmptyUnity = false
        assertEquals(2, track.zeroWrites)
        assertNull(track.firstProgressAfterZero)
        assertEquals(1, track.plays)
        assertEquals(2, track.flushes)
        assertEquals(0, track.releases)

        // Advance only AFTER the first empty loop settled both newly empty tails.
        // Expanding this interval does not create another transport epoch.
        ShuttleBackpressureTrackShadow.now.addAndGet(3_000_000_000L)
        run.owner.updateShuttle(.55, 1f, .5, .9)
        track.nextGate().finish()
        awaitMain("Fresh demand must retry its first zero, not inherit pre-idle expiry") {
            track.gates.isNotEmpty() || run.recoveries != 0
        }
        assertEquals("Genuine exhausted-interval idle must clear the old stall allowance", 0, run.recoveries)
        track.nextGate().finish(accept = true)
        awaitMain("Positive capacity after idle must re-prime the retained owner") { track.plays == 2 || run.recoveries != 0 }
        assertEquals(0, run.recoveries)
        assertEquals(2, track.plays)
        assertEquals(2, track.flushes)
        assertEquals(3, track.zeroWrites)
        assertEquals(1, run.handoffs)
        assertEquals(0, track.releases)
        assertNotNull(track.firstProgressAfterZero)
        assertSame(track, ShuttleBackpressureTrackShadow.tracks.single())
    }

    private class Run(val owner: TimelineAudioPreviewController, val recording: RecordingEntity,
                      val cleanupFailures: CopyOnWriteArrayList<Throwable>) {
        var handoffs = 0
        var recoveries = 0

        fun contract(plan: ShuttleBackpressureTrackShadow.Plan): ShuttleBackpressureTrackShadow {
            val track = ShuttleBackpressureTrackShadow.tracks.single()
            assertEquals("Initial native play must precede fault injection", 1, track.plays)
            assertEquals(1, handoffs)
            assertEquals(0, recoveries)
            assertEquals(0, track.flushes)
            track.arm(plan)
            owner.updateShuttle(.5, 1f, .5, .9)
            assertTrue("Real contraction must reach a fresh-epoch nonblocking write", track.zeroEntered.await(5, TimeUnit.SECONDS))
            assertTrue("Fault must follow native flush, not the obsolete write", track.flushes >= 1)
            assertEquals(AudioTrack.WRITE_NON_BLOCKING, checkNotNull(track.firstZero).mode)
            return track
        }

        fun joinPlaybackWorker() {
            val worker = TimelineAudioPreviewController::class.java.getDeclaredField("executor")
                .apply { isAccessible = true }.get(owner) as ExecutorService
            worker.submit {}.get(5, TimeUnit.SECONDS)
        }
    }

    private fun fixture(startShuttle: Boolean = true, test: (Run) -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("shuttle-write-backpressure-")
        val cleanup = PreviewFixtureCleanup()
        val failures = CopyOnWriteArrayList<Throwable>()
        var owner: TimelineAudioPreviewController? = null
        var initialized = false
        var drained = true
        try {
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root
            ShuttleBackpressureTrackShadow.reset()
            initialized = true
            ShadowAudioTrack.setMinBufferSize(256)
            val preview = TimelineAudioPreviewController(onTrackReleaseFailure = { failures += it },
                shuttleNowNanos = ShuttleBackpressureTrackShadow::clockNanos).also { owner = it }
            val run = Run(preview, recording(root.resolve("source.wav").toFile()), failures)
            if (startShuttle) {
                preview.startRecordingShuttle(RuntimeEnvironment.getApplication(), run.recording,
                    atSeconds = .1, rate = 1f, fromSeconds = .1, untilSeconds = .9,
                    onStarted = { run.handoffs++ }, onFailureAfterStart = { run.recoveries++ },
                    onSourceCloseFailure = { failures += it })
                awaitMain("Initial handoff must reach native playback") {
                    ShuttleBackpressureTrackShadow.tracks.singleOrNull()?.plays == 1
                }
            }
            test(run)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (initialized) ShuttleBackpressureTrackShadow.tracks.forEach { it.releaseHeldWrites() }
            owner?.let {
                if (!cleanup.attempt { it.close() }) drained = false
                if (!cleanup.stopWorkers(it)) drained = false
            }
            cleanup.attempt { shadowOf(Looper.getMainLooper()).idle() }
            failures.forEach(cleanup::record)
            if (drained) {
                if (initialized) ShuttleBackpressureTrackShadow.tracks.forEach { track ->
                    cleanup.attempt { assertEquals("Exactly one terminal release", 1, track.releases) }
                }
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else cleanup.record(AssertionError("Retained live-owner fixture at $root"))
        }
        cleanup.throwIfFailed()
    }

    private fun awaitMain(message: String, reached: () -> Boolean) {
        val deadline = HostTestDeadline(5_000)
        while (!reached() && deadline.hasTimeLeft()) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1L)
        }
        assertTrue(message, reached())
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
class ShuttleBackpressureTrackShadow : ShadowAudioTrack() {
    enum class Plan { ZERO_ONCE, HOLD_ZERO, ALWAYS_ZERO, GATED_ZERO }
    data class Attempt(val offset: Int, val pcm: ByteArray, val mode: Int)
    class WriteGate {
        private val ready = CountDownLatch(1)
        @Volatile private var accept = false
        fun finish(accept: Boolean = false) { this.accept = accept; ready.countDown() }
        fun awaitResult(): Boolean {
            check(ready.await(10, TimeUnit.SECONDS)) { "Gated zero return was not released" }
            return accept
        }
    }
    private val state = Any()
    private var plan: Plan? = null
    private var resetReady = false
    private var consumedFrames = 0
    private var playing = false
    @Volatile var plays = 0
    @Volatile var flushes = 0
    @Volatile var releases = 0
    @Volatile var zeroWrites = 0
    @Volatile var firstZero: Attempt? = null
    @Volatile var firstProgressAfterZero: Attempt? = null
    val zeroEntered = CountDownLatch(1)
    val allowZeroReturn = CountDownLatch(1)
    val released = CountDownLatch(1)
    val resetEvents = CopyOnWriteArrayList<String>()
    val gates = LinkedBlockingQueue<WriteGate>()
    private val allGates = CopyOnWriteArrayList<WriteGate>()
    @Volatile private var releasingGates = false

    fun nextGate(): WriteGate = checkNotNull(gates.poll(5, TimeUnit.SECONDS)) {
        "Worker did not reach the next controlled native write"
    }

    fun releaseHeldWrites() {
        releasingGates = true
        allowZeroReturn.countDown()
        allGates.forEach { it.finish() }
    }

    fun arm(value: Plan) = synchronized(state) { check(plan == null); plan = value }

    @Implementation fun setVolume(value: Float): Int {
        if (!tracks.contains(this)) {
            tracks += this
            if (zeroOnFirstTrack) synchronized(state) {
                plan = Plan.ZERO_ONCE
                resetReady = true
            }
        }
        return AudioTrack.SUCCESS
    }
    @Implementation fun setStartThresholdInFrames(value: Int): Int = value
    @Implementation fun getPlayState(): Int = synchronized(state) {
        if (playing) AudioTrack.PLAYSTATE_PLAYING else AudioTrack.PLAYSTATE_PAUSED
    }
    @Implementation override fun getPlaybackHeadPosition(): Int = synchronized(state) { consumedFrames }
    @Implementation fun getUnderrunCount(): Int = 0

    @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
        val zeroPlan = synchronized(state) {
            plan?.takeIf { resetReady && (it != Plan.ZERO_ONCE || zeroWrites == 0) }
        }
        if (zeroPlan != null) {
            check(mode == AudioTrack.WRITE_NON_BLOCKING) { "Unprimed retry must remain nonblocking" }
            if (firstZero == null) firstZero = Attempt(offset, bytes.copyOfRange(offset, offset + size), mode)
            if (zeroPlan == Plan.GATED_ZERO) {
                val gate = WriteGate()
                allGates += gate
                gates.put(gate)
                zeroEntered.countDown()
                if (releasingGates) gate.finish()
                if (gate.awaitResult()) {
                    synchronized(state) {
                        plan = null // Capacity is now available for later normal writes too.
                        firstProgressAfterZero = Attempt(offset, bytes.copyOfRange(offset, offset + size), mode)
                        resetEvents += "progress"
                        consumedFrames += size / 2
                    }
                    return size
                }
            }
            zeroWrites++
            if (zeroWrites == 1) resetEvents += "zero"
            // Advance the controller's injected clock, independently of the paused Android clock.
            now.addAndGet(10_000_000L)
            zeroEntered.countDown()
            if (zeroPlan == Plan.HOLD_ZERO) check(allowZeroReturn.await(10, TimeUnit.SECONDS))
            return 0
        }
        synchronized(state) {
            if (resetReady && firstZero != null && firstProgressAfterZero == null) {
                firstProgressAfterZero = Attempt(offset, bytes.copyOfRange(offset, offset + size), mode)
                resetEvents += "progress"
            }
            consumedFrames += size / 2
        }
        return size
    }

    @Implementation override fun play() {
        synchronized(state) {
            check(!resetReady || firstProgressAfterZero != null) { "Zero bytes cannot prime native playback" }
            playing = true
            if (resetReady) resetEvents += "play"
            plays++
        }
    }
    @Implementation fun pause() { synchronized(state) { playing = false } }
    @Implementation override fun flush() {
        synchronized(state) {
            consumedFrames = 0
            flushes++
            if (plan != null) resetReady = true
        }
    }
    @Implementation fun release() { releases++; released.countDown() }

    companion object {
        val tracks = CopyOnWriteArrayList<ShuttleBackpressureTrackShadow>()
        val now = AtomicLong(0L)
        @Volatile var zeroOnFirstTrack = false
        @Volatile var observeEmptyUnity = false
        private val emptyUnityReads = AtomicInteger()
        lateinit var emptyUnityIterations: CountDownLatch

        fun clockNanos(): Long {
            if (observeEmptyUnity && Thread.currentThread().name == "Reverb-range-preview") {
                val stack = Thread.currentThread().stackTrace
                // While admission is fixed at [.5,.5], only the unity loop itself
                // samples this clock outside write-progress accounting. Ignore the
                // obsolete zero's record()/accepted() sample and all UI publication.
                val inRender = stack.any {
                    it.className == "app.smallthingz.reverb.TimelineAudioPreviewController" &&
                        it.methodName.contains("renderTransport")
                }
                val accounting = stack.any { it.className == "app.smallthingz.reverb.PreviewWriteProgress" }
                if (inRender && !accounting && emptyUnityReads.incrementAndGet() >= 2) {
                    emptyUnityIterations.countDown()
                }
            }
            return now.get()
        }

        fun reset() {
            tracks.clear(); now.set(0L); zeroOnFirstTrack = false
            observeEmptyUnity = false; emptyUnityReads.set(0)
            emptyUnityIterations = CountDownLatch(1)
        }
    }
}
