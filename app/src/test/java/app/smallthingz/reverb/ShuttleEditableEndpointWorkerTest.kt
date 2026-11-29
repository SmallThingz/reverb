package app.smallthingz.reverb

import android.app.Application
import android.media.AudioTrack
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [ServiceStateOsShadow::class, ShuttleEndpointAudioTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ShuttleEditableEndpointWorkerTest {
    @Test fun pausedInteriorCaptureEndpointEmitsAnAuditionThatFinishesQuietly() = runEndpoint(saved = false, grow = false)

    @Test fun lastGrowingCaptureEndpointFinishesQuietlyWithoutFadingTheEarlierSeam() = runEndpoint(saved = false, grow = true)

    @Test fun savedRowUnityMatchesNormalGainAndPcmAcrossGrowthAndTheFinalTail() = runEndpoint(saved = true, grow = true)

    @Test fun savedRowCanReturnFromFastGrainsToUnityWithoutASilentOrClippedSeam() =
        runEndpoint(saved = true, grow = true, changeModes = true)

    @Test fun savedTrimDisplayedEofQueuesTheSameFractionalTailAsExactEof() {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("shuttle-displayed-eof-")
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        val cleanup = PreviewFixtureCleanup()
        var ownersDrained = true
        try {
            ServiceStateOsShadow.fixtureRoot = root
            ShadowAudioTrack.setMinBufferSize(256)
            for (rate in listOf(44_100, 48_000, 96_000)) {
                val frames = rate / 20 + 1 // 50 displayed ms, with one additional source frame.
                val pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                    repeat(frames) { frame ->
                        putShort((4_000 + frame).toShort())
                        putShort((-7_000 - frame).toShort())
                    }
                }.array()
                val wav = File(root.toFile(), "$rate.wav").apply {
                    writeBytes(buildWavHeaderBytes(rate, 2, PcmSampleFormat.PCM_16, pcm.size.toLong()) + pcm)
                }
                val row = RecordingEntity(wav.absolutePath, wav.name, "audio/wav", 1L,
                    50L, wav.length(), "PCM", RecordingStorageType.FILE, root.toString(), resolveFileIdentity(wav))
                fun render(end: Double): ByteArray {
                    ShuttleEndpointAudioTrackShadow.reset()
                    ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown()
                    val errors = ConcurrentLinkedQueue<Throwable>()
                    val clock = AtomicLong(1_000_000_000L)
                    val handoffs = AtomicInteger()
                    val controller = TimelineAudioPreviewController(onTrackReleaseFailure = { errors += it },
                        shuttleNowNanos = clock::get)
                    fun waitFor(label: String, ready: () -> Boolean) {
                        // A bounded host wait also terminates when Robolectric's clock is frozen.
                        val deadline = HostTestDeadline(5_000)
                        while (deadline.hasTimeLeft()) {
                            ShadowLooper.idleMainLooper()
                            assertTrue(errors.toString(), errors.isEmpty())
                            if (ready()) return
                            Thread.sleep(2L)
                        }
                        throw AssertionError(label)
                    }
                    val renderCleanup = PreviewFixtureCleanup()
                    var outputAtRelease: ByteArray? = null
                    try {
                        controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), row,
                            atSeconds = .040, rate = 1f, fromSeconds = .007, untilSeconds = end,
                            onStarted = { handoffs.incrementAndGet() },
                            onFailureAfterStart = { errors += AssertionError("EOF shuttle failed") },
                            onSourceCloseFailure = { errors += it })
                        waitFor("EOF shuttle did not play") {
                            ShuttleEndpointAudioTrackShadow.acquiredTracks().singleOrNull()?.playing == true
                        }
                        val track = ShuttleEndpointAudioTrackShadow.single()
                        assertEquals(96_000, track.formatRate()) // Existing trim output policy resamples.
                        assertEquals(2, track.formatChannels())
                        clock.addAndGet(26_000_000L) // Settle an interior endpoint's held taper too.
                        waitFor("EOF shuttle did not finish its terminal taper") {
                            val output = track.bytes()
                            output.size >= 4 && output.takeLast(4).all { it == 0.toByte() }
                        }
                        assertEquals(1, handoffs.get())
                        controller.stopShuttle()
                        waitFor("EOF shuttle did not release") { track.released }
                        outputAtRelease = track.bytes()
                    } catch (error: Throwable) {
                        renderCleanup.record(error)
                    } finally {
                        renderCleanup.attempt { ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown() }
                        if (!renderCleanup.attempt { controller.close() }) ownersDrained = false
                        val workersStopped = renderCleanup.stopWorkers(controller)
                        if (!workersStopped) ownersDrained = false
                        if (!renderCleanup.attempt { ShadowLooper.idleMainLooper() }) ownersDrained = false
                        errors.forEach(renderCleanup::record)
                        if (errors.isNotEmpty()) ownersDrained = false
                        if (workersStopped) {
                            for (retired in ShuttleEndpointAudioTrackShadow.acquiredTracks()) {
                                if (!renderCleanup.attempt { assertEquals(1, retired.releaseCalls) }) ownersDrained = false
                            }
                            outputAtRelease?.let { output -> renderCleanup.attempt {
                                assertArrayEquals("PCM changed after release", output,
                                    ShuttleEndpointAudioTrackShadow.single().bytes())
                            } }
                        }
                    }
                    renderCleanup.throwIfFailed()
                    return checkNotNull(outputAtRelease)
                }
                val exact = render(frames.toDouble() / rate)
                val displayed = render(.050)
                // Independent output geometry: [40ms, source EOF), on the 96kHz output lattice.
                val expectedFrames = frames.toLong() * 96_000 / rate - 3_840L
                assertEquals(expectedFrames * 4, exact.size.toLong())
                assertArrayEquals("Displayed EOF lost/replayed PCM at $rate Hz", exact, displayed)
                val interior = render(.049)
                assertEquals("Interior end must neither truncate nor expand at $rate Hz", 864 * 4, interior.size)
                // Coincident source/output timestamps need no interpolation oracle. Check the
                // untapered body against the original bytes, independently of either EOF route.
                // At 96kHz this checks EVERY steady frame; 44.1/48kHz check their common lattice.
                for (output in listOf(exact, displayed, interior)) {
                    var checked = 0
                    for (frame in 192 until output.size / 4 - 192) {
                        val numerator = (3_840L + frame) * rate
                        if (numerator % 96_000 != 0L) continue
                        val sourceFrame = (numerator / 96_000).toInt()
                        assertArrayEquals("Source PCM differs at $rate Hz / output frame $frame",
                            pcm.copyOfRange(sourceFrame * 4, sourceFrame * 4 + 4),
                            output.copyOfRange(frame * 4, frame * 4 + 4))
                        checked++
                    }
                    assertTrue("No independent source samples checked at $rate Hz", checked > 0)
                }
            }
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (ownersDrained) {
                ServiceStateOsShadow.fixtureRoot = previousRoot
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else {
                cleanup.record(AssertionError("Shuttle cleanup retained ownership and files at $root"))
            }
        }
        cleanup.throwIfFailed()
    }

    private fun runEndpoint(saved: Boolean, grow: Boolean, changeModes: Boolean = false) {
        val sampleRate = 96_000
        val duration = .40
        val lower = .060
        val firstUpper = .180
        val finalUpper = if (grow) .210 else firstUpper
        val sourceFrames = (duration * sampleRate).roundToInt()
        val pcm = ByteBuffer.allocate(sourceFrames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (frame in 0 until sourceFrames) {
                val phase = 2 * PI * frame / sampleRate
                putShort((13_000 + 7_000 * sin(731 * phase)).roundToInt().toShort())
                putShort((-11_000 + 6_000 * sin(1_811 * phase + .37)).roundToInt().toShort())
            }
        }.array()
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("shuttle-endpoint-worker-")
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        val errors = ConcurrentLinkedQueue<Throwable>()
        val handoffs = AtomicInteger(0)
        val clock = AtomicLong(1_000_000_000L)
        val cleanup = PreviewFixtureCleanup()
        var store: PersistentAudioChunkStore? = null
        var snapshot: ReverbService.TimelineSnapshot? = null
        var controller: TimelineAudioPreviewController? = null
        var trackFixtureStarted = false
        try {
            ServiceStateOsShadow.fixtureRoot = root
            ShuttleEndpointAudioTrackShadow.reset()
            trackFixtureStarted = true
            ShadowAudioTrack.setMinBufferSize(256)
            val sourceStore = PersistentAudioChunkStore(root.toFile(), overwriteOldest = false, directorySync = {})
                .also { store = it }
            sourceStore.configure(RetentionMode.SIZE, 2_000_000L, sampleRate, 2, PcmSampleFormat.PCM_16)
            assertEquals(pcm.size, sourceStore.append(pcm, 0, pcm.size))
            sourceStore.sealActiveChunk()
            val sourceSnapshot = ReverbService.TimelineSnapshot(requireNotNull(sourceStore.acquireRange(0.0, duration)))
                .also { snapshot = it }
            val owner = TimelineAudioPreviewController(onTrackReleaseFailure = { errors += it },
                shuttleNowNanos = clock::get).also { controller = it }
            if (saved) {
                val wav = File(root.toFile(), "saved.wav").apply {
                    writeBytes(buildWavHeaderBytes(sampleRate, 2, PcmSampleFormat.PCM_16, pcm.size.toLong()) + pcm)
                }
                val recording = RecordingEntity(wav.absolutePath, wav.name, "audio/wav", 1L,
                    400L, wav.length(), "PCM", RecordingStorageType.FILE, root.toString(), resolveFileIdentity(wav))
                owner.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording,
                    atSeconds = firstUpper, rate = 1f, onStarted = { handoffs.incrementAndGet() },
                    onFailureAfterStart = { errors += AssertionError("Saved-row shuttle failed after handoff") },
                    onSourceCloseFailure = { errors += it }, fromSeconds = lower, untilSeconds = firstUpper)
            } else owner.startShuttle(sourceSnapshot, firstUpper, 1f, lower, firstUpper)

            await("first native write") { ShuttleEndpointAudioTrackShadow.firstWrite.count == 0L }
            val track = ShuttleEndpointAudioTrackShadow.single()
            assertEquals(sampleRate, track.formatRate())
            assertEquals(2, track.formatChannels())
            assertEquals(1f, track.gain, 0f)
            assertEquals(0, handoffs.get())
            assertFalse(track.playing)
            // Admit the expansion while the outgoing write owns the worker,
            // before it can settle the first endpoint as stale.
            if (changeModes) owner.updateShuttle(firstUpper - .002, 2f, lower, finalUpper)
            else if (grow) owner.updateShuttle(finalUpper, 1f, lower, finalUpper)
            ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown()

            val referenceStart = ((firstUpper - .024) * sampleRate).roundToInt()
            val referenceEnd = (finalUpper * sampleRate).roundToInt()
            val taperFrames = sampleRate * 2 / 1000
            val expectedFrames = if (changeModes) {
                await("unity to grain handoff") { track.acceptedWrites >= 2 && track.playing }
                owner.updateShuttle(finalUpper, 1f, lower, finalUpper)
                await("grain to unity handoff") { track.acceptedWrites >= 3 }
                // Duration changes with pitch in the middle. The last unity packet
                // must still hold exactly the same bounded terminal edge.
                track.frameCount + taperFrames
            } else {
                (referenceEnd - referenceStart).also { total ->
                    val steady = total - taperFrames
                    await("steady body with an unsubmitted tail") { track.frameCount >= steady && track.playing }
                    assertEquals(steady, track.frameCount)
                }
            }
            assertEquals(if (saved) 1 else 0, handoffs.get())
            clock.addAndGet(26_000_000L)
            await("terminal taper after the command stalls") { track.frameCount >= expectedFrames }
            assertEquals(expectedFrames, track.frameCount)
            owner.stopShuttle()
            await("shuttle track release") { track.released }
            assertEquals(expectedFrames, track.frameCount)
            val actual = ByteBuffer.wrap(track.bytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val reference = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val lastUnityFrames = sampleRate * 6 / 1000
            val steadyStart = if (changeModes) expectedFrames - lastUnityFrames else taperFrames
            for (frame in steadyStart until expectedFrames - taperFrames) for (channel in 0..1) {
                val normalFrame = if (changeModes) referenceEnd - (expectedFrames - frame) else referenceStart + frame
                val normalSample = reference.get(normalFrame * 2 + channel).toInt()
                val actualSample = actual.get(frame * 2 + channel).toInt()
                assertTrue("PCM discontinuity at frame $frame channel $channel: $normalSample vs $actualSample",
                    abs(actualSample - normalSample) <= 1)
            }
            if (changeModes) {
                assertTrue("The mode transition produced too little or replayed too much PCM",
                    expectedFrames in sampleRate * 50 / 1000..sampleRate * 56 / 1000)
                for (frame in taperFrames + 1 until expectedFrames - taperFrames) for (channel in 0..1) {
                    val actualSample = actual.get(frame * 2 + channel).toInt()
                    val prior = actual.get((frame - 1) * 2 + channel).toInt()
                    assertTrue("Unexpected silence or clipping at $frame", abs(actualSample) in 4_000..21_000)
                    assertTrue("Abrupt sample step at $frame", abs(actualSample - prior) <= 3_000)
                }
            }
            for (channel in 0..1) {
                assertEquals("No untapered sample may be the last queued frame", 0,
                    actual.get((expectedFrames - 1) * 2 + channel).toInt())
                for (frame in expectedFrames - taperFrames / 4 until expectedFrames) {
                    val normalFrame = referenceEnd - (expectedFrames - frame)
                    val expected = reference.get(normalFrame * 2 + channel).toInt()
                    assertTrue("Terminal taper collapsed before frame $frame",
                        abs(actual.get(frame * 2 + channel).toInt()) <= abs(expected) * .20 + 1)
                }
            }
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (trackFixtureStarted) cleanup.attempt { ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown() }
            var ownersDrained = true
            controller?.let { owner ->
                if (!cleanup.attempt { owner.close() }) ownersDrained = false
                if (!cleanup.stopWorkers(owner)) ownersDrained = false
            }
            if (!cleanup.attempt { ShadowLooper.idleMainLooper() }) ownersDrained = false
            errors.forEach(cleanup::record)
            if (errors.isNotEmpty()) ownersDrained = false
            if (ownersDrained && trackFixtureStarted) {
                for (retired in ShuttleEndpointAudioTrackShadow.acquiredTracks()) {
                    if (!cleanup.attempt { assertEquals(1, retired.releaseCalls) }) ownersDrained = false
                }
            }
            // These parents may still be used by a stalled preview worker. Do not unwind
            // them with use{} until the controller's complete cleanup graph has drained.
            if (ownersDrained) {
                val snapshotClosed = cleanup.attempt { snapshot?.close() }
                val storeClosed = cleanup.attempt { store?.close() }
                ownersDrained = snapshotClosed && storeClosed
            }
            if (ownersDrained) {
                ServiceStateOsShadow.fixtureRoot = previousRoot
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else {
                cleanup.record(AssertionError("Shuttle cleanup retained ownership, snapshot/store and files at $root"))
            }
        }
        cleanup.throwIfFailed()
    }

    private fun await(label: String, ready: () -> Boolean) {
        val deadline = HostTestDeadline(5_000)
        while (!ready() && deadline.hasTimeLeft()) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(2L)
        }
        assertTrue(label, ready())
    }
}

@Implements(AudioTrack::class)
class ShuttleEndpointAudioTrackShadow : ShadowAudioTrack() {
    @RealObject lateinit var track: AudioTrack
    private val sink = ByteArrayOutputStream()
    private var writeCount = 0
    fun formatRate(): Int = track.sampleRate
    fun formatChannels(): Int = track.channelCount
    val frameCount: Int get() = synchronized(sink) { sink.size() / (formatChannels() * 2) }
    val acceptedWrites: Int get() = synchronized(sink) { writeCount }
    @Volatile var playing = false
        private set
    @Volatile var playCalls = 0
        private set
    @Volatile var released = false
        private set
    @Volatile var releaseCalls = 0
        private set
    @Volatile var gain = Float.NaN
        private set

    fun bytes(): ByteArray = synchronized(sink) { sink.toByteArray() }

    @Implementation fun setStartThresholdInFrames(threshold: Int): Int {
        synchronized(tracks) { tracks += this }
        onTrackSetup?.invoke()
        return threshold
    }

    @Implementation fun setVolume(volume: Float): Int {
        gain = volume
        return AudioTrack.SUCCESS
    }

    @Implementation fun write(bytes: ByteArray, offset: Int, length: Int, mode: Int): Int {
        check(mode == AudioTrack.WRITE_BLOCKING || mode == AudioTrack.WRITE_NON_BLOCKING)
        check(length > 0 && length % (formatChannels() * 2) == 0)
        if (frameCount == 0) {
            firstWrite.countDown()
            check(allowFirstWrite.await(5, TimeUnit.SECONDS))
        }
        synchronized(sink) {
            sink.write(bytes, offset, length)
            writeCount++
        }
        return length
    }

    @Implementation override fun play() {
        playCalls++
        playing = true
    }
    @Implementation fun pause() { playing = false }
    @Implementation override fun flush() = Unit
    @Implementation fun release() {
        releaseCalls++
        released = true
    }
    @Implementation override fun getPlaybackHeadPosition(): Int = if (playing) frameCount else 0
    @Implementation fun getUnderrunCount(): Int = 0

    companion object {
        private val tracks = mutableListOf<ShuttleEndpointAudioTrackShadow>()
        @Volatile var onTrackSetup: (() -> Unit)? = null
        lateinit var firstWrite: CountDownLatch
        lateinit var allowFirstWrite: CountDownLatch
        fun single(): ShuttleEndpointAudioTrackShadow = synchronized(tracks) { tracks.single() }
        fun acquiredTracks(): List<ShuttleEndpointAudioTrackShadow> = synchronized(tracks) { tracks.toList() }
        fun reset() {
            synchronized(tracks) { tracks.clear() }
            onTrackSetup = null
            firstWrite = CountDownLatch(1)
            allowFirstWrite = CountDownLatch(1)
        }
    }
}
