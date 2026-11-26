package app.smallthingz.reverb

import android.app.Application
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [ServiceStateOsShadow::class, ShuttleEndpointAudioTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ShuttlePlaybackLevelTest {
    @Test fun rangePcmLevelTracksOrdinaryRangePlayFromTheFirstWrite() = comparePlayback(saved = false)

    @Test fun savedScrubPcmLevelTracksOrdinaryTrimPlayFromTheFirstWrite() = comparePlayback(saved = true)

    private fun comparePlayback(saved: Boolean) {
        val root = Files.createTempDirectory("scrub-playback-level-")
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        ServiceStateOsShadow.fixtureRoot = root
        ShadowAudioTrack.setMinBufferSize(256)
        try {
            val pcm = fixturePcm()
            if (saved) {
                val wav = File(root.toFile(), "level.wav").apply {
                    writeBytes(buildWavHeaderBytes(SOURCE_RATE, 2, PcmSampleFormat.PCM_16, pcm.size.toLong()) + pcm)
                }
                val recording = RecordingEntity(wav.absolutePath, wav.name, "audio/wav", 1L,
                    1_000L, wav.length(), "PCM", RecordingStorageType.FILE, root.toString(), resolveFileIdentity(wav))
                val app = RuntimeEnvironment.getApplication()
                compare(
                    play = { owner, finished, errors ->
                        val prepared = AtomicBoolean()
                        owner.prepareRecording(app, recording, { prepared.set(true) }, { errors += it }, { errors += it })
                        await("ordinary Trim reader preparation", errors) { prepared.get() }
                        owner.playRecording(app, recording, CUE_MS, CUE_MS + 400,
                            onProgress = {}, onStarted = {}, onFinished = { finished.set(true) }, onError = { errors += it })
                    },
                    startShuttle = { owner, rate, errors ->
                        owner.startRecordingShuttle(app, recording, CUE, rate, fromSeconds = LOWER, untilSeconds = UPPER,
                            onFailureAfterStart = { errors += AssertionError("Saved shuttle failed after first write") },
                            onSourceCloseFailure = { errors += it })
                    },
                )
            } else {
                PersistentAudioChunkStore(root.toFile(), overwriteOldest = false, directorySync = {}).use { store ->
                    store.configure(RetentionMode.SIZE, 2_000_000L, SOURCE_RATE, 2, PcmSampleFormat.PCM_16)
                    assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                    store.sealActiveChunk()
                    ReverbService.TimelineSnapshot(requireNotNull(store.acquireRange(0.0, 1.0))).use { snapshot ->
                        compare(
                            play = { owner, finished, errors ->
                                owner.play(snapshot, CUE, CUE + .400, onStarted = {},
                                    onFinished = { finished.set(true) }, onError = { errors += it })
                            },
                            startShuttle = { owner, rate, _ ->
                                owner.startShuttle(snapshot, CUE, rate, LOWER, UPPER)
                            },
                        )
                    }
                }
            }
        } finally {
            ServiceStateOsShadow.fixtureRoot = previousRoot
            root.toFile().deleteRecursively()
        }
    }

    private fun compare(
        play: (TimelineAudioPreviewController, AtomicBoolean, ConcurrentLinkedQueue<Throwable>) -> Boolean,
        startShuttle: (TimelineAudioPreviewController, Float, ConcurrentLinkedQueue<Throwable>) -> Unit,
    ) {
        val ordinary = withController { owner, errors ->
            val finished = AtomicBoolean()
            ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown()
            assertTrue(play(owner, finished, errors))
            await("ordinary playback finished", errors) { finished.get() }
            capture(ShuttleEndpointAudioTrackShadow.single())
        }
        // Exact unity provides a control. Both nearby rates exercise the grain path across
        // cache refills. An isolated slow gesture checks the first audition, including its
        // entrance, without requiring continuous output at intentionally sparse rates.
        for (rate in listOf(1f, .91f, 1.09f, .35f)) {
            val continuous = rate == .91f || rate == 1.09f
            val clock = AtomicLong(1_000_000_000L)
            val waits = AtomicInteger()
            val continueWorker = Semaphore(0)
            val onWait: ((Float) -> Unit)? = if (continuous) {
                { _ -> waits.incrementAndGet(); continueWorker.acquire() }
            } else null
            val scrub = withController(clock::get, onWait, releaseWait = { continueWorker.release() }) { owner, errors ->
                startShuttle(owner, rate, errors)
                await("${rate}x first AudioTrack write", errors) { ShuttleEndpointAudioTrackShadow.firstWrite.count == 0L }
                val track = ShuttleEndpointAudioTrackShadow.single()
                ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown()
                await("${rate}x startup packet", errors) {
                    track.playing && track.frameCount >= track.formatRate() * STARTUP_MS / 1_000
                }
                if (continuous) {
                    await("initial shuttle target wait", errors) { waits.get() == 1 }
                    repeat(18) { step ->
                        val elapsedMs = (step + 1) * 16
                        clock.addAndGet(16_000_000L)
                        owner.updateShuttle(CUE + rate.toDouble() * elapsedMs / 1_000.0, rate, LOWER, UPPER)
                        continueWorker.release()
                        await("rate ${rate}x command at ${elapsedMs}ms", errors) { waits.get() == step + 2 }
                    }
                }
                capture(track)
            }
            for (channel in 0..1) {
                val expectedPeak = ordinary.level(channel, 0, 80).peak
                assertTrue("Ordinary reference channel $channel is silent", expectedPeak > 1_000)
                assertTrue("${rate}x entry must still begin quietly on channel $channel",
                    abs(scrub.samples.get(channel).toInt() * scrub.gain) <= expectedPeak * .02 + 1)
                assertLevel(ordinary, scrub, rate, channel, 0, STARTUP_MS)
                if (continuous) {
                    // Probe inward body windows before and after the normalized cache refills.
                    for (startMs in listOf(32, 144, 240)) {
                        assertLevel(ordinary, scrub, rate, channel, startMs, startMs + 32)
                    }
                }
            }
        }
    }

    private fun assertLevel(ordinary: PcmPort, scrub: PcmPort, rate: Float, channel: Int, fromMs: Int, untilMs: Int) {
        val reference = ordinary.level(channel, fromMs, untilMs)
        val actual = scrub.level(channel, fromMs, untilMs)
        val label = "${rate}x channel $channel ${fromMs}–${untilMs}ms"
        // A 3 dB startup allowance leaves room for a short click-prevention taper.
        // Raw clipping and excessive peak gain remain failures regardless of RMS.
        assertTrue("$label RMS ${actual.rms} vs ordinary ${reference.rms}",
            actual.rms >= reference.rms / sqrt(2.0) && actual.rms <= reference.rms * 1.12)
        assertTrue("$label clipped or exceeded ordinary peak: ${actual.peak} vs ${reference.peak}",
            !actual.clipped && actual.peak <= reference.peak * 1.12)
    }

    private data class Level(val rms: Double, val peak: Double, val clipped: Boolean)

    private class PcmPort(bytes: ByteArray, private val rate: Int, val gain: Float) {
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

        fun level(channel: Int, fromMs: Int, untilMs: Int): Level {
            val first = fromMs * rate / 1_000
            val end = untilMs * rate / 1_000
            assertTrue("Missing PCM for window $fromMs–${untilMs}ms at ${rate}Hz", end <= samples.limit() / 2)
            var squares = 0.0
            var peak = 0.0
            var clipped = false
            for (frame in first until end) {
                val raw = samples.get(frame * 2 + channel).toInt()
                clipped = clipped || raw == Short.MIN_VALUE.toInt() || raw == Short.MAX_VALUE.toInt()
                val value = raw.toDouble() * gain
                squares += value * value
                peak = maxOf(peak, abs(value))
            }
            return Level(sqrt(squares / (end - first)), peak, clipped)
        }
    }

    private fun capture(track: ShuttleEndpointAudioTrackShadow): PcmPort {
        assertEquals(2, track.formatChannels())
        assertTrue("Missing AudioTrack gain", track.gain.isFinite() && track.gain > 0f)
        return PcmPort(track.bytes(), track.formatRate(), track.gain)
    }

    private fun <T> withController(
        shuttleClock: () -> Long = { 1_000_000_000L },
        onWait: ((Float) -> Unit)? = null,
        releaseWait: () -> Unit = {},
        block: (TimelineAudioPreviewController, ConcurrentLinkedQueue<Throwable>) -> T,
    ): T {
        val errors = ConcurrentLinkedQueue<Throwable>()
        ShuttleEndpointAudioTrackShadow.reset()
        val owner = TimelineAudioPreviewController(onTrackReleaseFailure = { errors += it },
            shuttleNowNanos = shuttleClock, onShuttleTargetWait = onWait)
        return withOwnedResource(owner, release = { controller ->
            ShuttleEndpointAudioTrackShadow.allowFirstWrite.countDown()
            controller.close()
            releaseWait()
            for (name in listOf("executor", "controlExecutor", "releaseExecutor")) {
                val executor = TimelineAudioPreviewController::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.get(controller) as ExecutorService
                assertTrue("$name did not terminate", executor.awaitTermination(5, TimeUnit.SECONDS))
            }
            ShadowLooper.idleMainLooper()
            assertTrue(errors.toString(), errors.isEmpty())
        }) { controller -> block(controller, errors) }
    }

    private fun await(label: String, errors: ConcurrentLinkedQueue<Throwable>, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ready() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            errors.peek()?.let { throw it }
            Thread.sleep(1L)
        }
        assertTrue(label, ready())
    }

    private fun fixturePcm(): ByteArray = ByteBuffer.allocate(SOURCE_RATE * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        repeat(SOURCE_RATE) { frame ->
            val phase = 2 * PI * frame / SOURCE_RATE
            // Low-level signal on the left, hot signal with little headroom on the right.
            putShort((2_400 * sin(500 * phase + .73)).roundToInt().toShort())
            putShort((30_000 * sin(750 * phase + .47)).roundToInt().toShort())
        }
    }.array()

    private companion object {
        const val SOURCE_RATE = 44_100
        const val CUE_MS = 141
        const val CUE = .141
        const val LOWER = .021
        const val UPPER = .777
        const val STARTUP_MS = 8
    }
}
