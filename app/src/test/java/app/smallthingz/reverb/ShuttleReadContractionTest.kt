package app.smallthingz.reverb

import android.app.Application
import android.media.AudioTrack
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack

/** Only schedules a real conversion checkpoint; source reads and transport admission stay real. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    instrumentedPackages = ["app.smallthingz.reverb.PcmRateConverterKt"],
    shadows = [JournalHostIoShadow::class, ShuttleReadCheckpointShadow::class,
        ShuttleReadTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ShuttleReadContractionTest {
    @Test fun unityContractionInsideCapturedSourceReadKeepsOwnerAndContinues() =
        interruptedRead(1f, "readTimelineUnityPcm16")

    @Test fun nearUnityContractionInsideCapturedSourceReadKeepsOwnerAndContinues() =
        interruptedRead(.9903736f, "readTimelineShuttlePcm16")

    @Test fun acceleratedContractionInsideCapturedSourceReadKeepsOwnerAndContinues() =
        interruptedRead(1.7826f, "readTimelineShuttlePcm16")

    private fun interruptedRead(rate: Float, expectedRead: String) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("shuttle-read-contraction-")
        val cleanup = PreviewFixtureCleanup()
        val failures = CopyOnWriteArrayList<Throwable>()
        val clock = AtomicLong(1_000_000_000L)
        var controller: TimelineAudioPreviewController? = null
        var snapshot: ReverbService.TimelineSnapshot? = null
        var store: PersistentAudioChunkStore? = null
        var drained = true
        try {
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root
            ShuttleReadCheckpointShadow.reset()
            ShuttleReadTrackShadow.tracks.clear()
            ShadowAudioTrack.setMinBufferSize(256)
            val pcm = ByteBuffer.allocate(RATE * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(RATE) { frame ->
                    // The first read is obsolete. Later positive/negative regions prove that
                    // the surviving worker follows new targets rather than replaying its prime.
                    putShort(when {
                        frame < RATE / 2 -> 30_000
                        frame < RATE * 78 / 100 -> 1_234
                        else -> -1_234
                    }.toShort())
                }
            }.array()
            val ownedStore = PersistentAudioChunkStore(File(root.toFile(), "store"),
                overwriteOldest = false, directorySync = {}).also { store = it }
            ownedStore.configure(RetentionMode.SIZE, 2_000_000L, RATE, 1, PcmSampleFormat.PCM_16)
            assertEquals(pcm.size, ownedStore.append(pcm, 0, pcm.size))
            ownedStore.sealActiveChunk()
            val ownedSnapshot = ReverbService.TimelineSnapshot(
                checkNotNull(ownedStore.acquireRange(0.0, 1.0)),
            ).also { snapshot = it }
            val preview = TimelineAudioPreviewController(onTrackReleaseFailure = { failures += it },
                shuttleNowNanos = clock::get).also { controller = it }

            preview.startShuttle(ownedSnapshot, .100, rate, 0.0, 1.0)
            assertTrue("Source CRC admission checkpoint was not reached",
                ShuttleReadCheckpointShadow.entered.await(5, TimeUnit.SECONDS))
            assertEquals(expectedRead, ShuttleReadCheckpointShadow.readPath.get())
            assertEquals("Hold after reading the first source CRC block", 3,
                ShuttleReadCheckpointShadow.sourceChecks.get())
            val track = ShuttleReadTrackShadow.tracks.single()
            assertEquals(RATE, track.platformTrack.sampleRate)
            assertEquals(0, track.writes.get())

            preview.updateShuttle(.550, rate, .500, 1.0)
            await("Reset while obsolete source read remains held", failures) { track.flushes.get() == 1 }
            ShuttleReadCheckpointShadow.resume.countDown()
            await("Latest selection re-primes after interrupted source read", failures) { track.plays.get() == 1 }
            val thrown = checkNotNull(ShuttleReadCheckpointShadow.thrown.get())
            assertEquals("ShuttleTransportChanged", thrown.javaClass.simpleName)
            assertEquals(1, ShuttleReadTrackShadow.tracks.size)
            assertSame(track, ShuttleReadTrackShadow.tracks.single())
            assertEquals(0, track.releases.get())
            assertBoundedPcm(track.pcm(), positive = true)

            // A second contraction must still find the running worker, not a dead token
            // left behind by conversion cancellation or an IOException translation.
            clock.addAndGet(40_000_000L)
            preview.updateShuttle(.700, rate, .600, 1.0)
            await("A later contraction re-primes the same owner", failures) { track.plays.get() == 2 }
            assertEquals(2, track.flushes.get())
            assertSame(track, ShuttleReadTrackShadow.tracks.single())
            assertBoundedPcm(track.pcm(), positive = true)

            // No contraction now: ordinary target movement must advance this transport
            // into a different, independently identifiable source region.
            clock.addAndGet(40_000_000L)
            preview.updateShuttle(.820, rate, .600, 1.0)
            await("Surviving transport consumes newly targeted source PCM", failures) {
                samples(track.pcm()).any { it < -100 }
            }
            assertBoundedPcm(track.pcm(), positive = false)
            assertEquals(2, track.plays.get())
            assertEquals(2, track.flushes.get())
            assertEquals(1, ShuttleReadTrackShadow.tracks.size)
            assertEquals(0, track.releases.get())
            preview.stopShuttle()
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            ShuttleReadCheckpointShadow.resume.countDown()
            controller?.let {
                if (!cleanup.attempt { it.close() }) drained = false
                if (!cleanup.stopWorkers(it)) drained = false
            }
            cleanup.attempt { shadowOf(Looper.getMainLooper()).idle() }
            failures.forEach(cleanup::record)
            if (drained) {
                ShuttleReadTrackShadow.tracks.forEach { track ->
                    cleanup.attempt { assertEquals("One terminal release per physical owner", 1, track.releases.get()) }
                }
                cleanup.attempt { snapshot?.close() }
                cleanup.attempt { store?.close() }
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else cleanup.record(AssertionError("Retained live-owner fixture at $root"))
        }
        cleanup.throwIfFailed()
    }

    private fun assertBoundedPcm(bytes: ByteArray, positive: Boolean) {
        assertEquals(0, bytes.size % 2)
        val values = samples(bytes)
        assertTrue("Real admitted PCM must reach the sink", values.any { it != 0 })
        // Permit filter ringing at the valid positive/negative transition, while
        // excluding the 30,000-valued PCM outside the contracted selection.
        assertTrue("Obsolete source PCM escaped the read cancellation", values.all { it in -2_000..2_000 })
        if (positive) assertTrue("The new selection must prime from its positive region", values.any { it > 100 })
    }

    private fun samples(bytes: ByteArray): List<Int> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return List(buffer.remaining()) { buffer.get(it).toInt() }
    }

    private fun await(label: String, failures: List<Throwable>, ready: () -> Boolean) {
        val deadline = HostTestDeadline(5_000)
        while (!ready() && deadline.hasTimeLeft()) {
            failures.firstOrNull()?.let { throw it }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2L)
        }
        failures.firstOrNull()?.let { throw it }
        assertTrue(label, ready())
    }

    private companion object { const val RATE = 96_000 }
}

@Implements(className = "app.smallthingz.reverb.PcmRateConverterKt", isInAndroidSdk = false)
class ShuttleReadCheckpointShadow {
    companion object {
        private val armed = AtomicBoolean()
        val sourceChecks = AtomicInteger()
        val readPath = AtomicReference<String?>()
        val thrown = AtomicReference<Throwable?>()
        lateinit var entered: CountDownLatch
        lateinit var resume: CountDownLatch

        fun reset() {
            sourceChecks.set(0); readPath.set(null); thrown.set(null)
            entered = CountDownLatch(1); resume = CountDownLatch(1)
            armed.set(true)
        }

        @JvmStatic @Implementation fun checkPcmConversionNotInterrupted() {
            var intercepted = false
            if (armed.get() && Thread.currentThread().name == "Reverb-range-preview") {
                val stack = Thread.currentThread().stackTrace
                val readingPayload = stack.any {
                    it.className == "app.smallthingz.reverb.PcmNormalizer" &&
                        it.methodName.startsWith("readVerifiedSegment")
                }
                if (readingPayload && sourceChecks.incrementAndGet() == 3 && armed.compareAndSet(true, false)) {
                    readPath.set(stack.firstOrNull {
                        it.className == "app.smallthingz.reverb.RangeExportAudioKt" &&
                            it.methodName in setOf("readTimelineUnityPcm16", "readTimelineShuttlePcm16")
                    }?.methodName)
                    intercepted = true
                    entered.countDown()
                    check(resume.await(10, TimeUnit.SECONDS)) { "Source admission checkpoint was not released" }
                }
            }
            try {
                // Invoke the original checkpoint, including its real ThreadLocal admission.
                // No synthetic cancellation or replacement source/controller is introduced.
                @Suppress("UNCHECKED_CAST")
                val type = Class.forName("app.smallthingz.reverb.PcmRateConverterKt") as Class<Any>
                Shadow.directlyOn<Any?, Any>(type, "checkPcmConversionNotInterrupted")
            } catch (error: Throwable) {
                if (intercepted) thrown.set(error)
                throw error
            }
        }
    }
}

@Implements(AudioTrack::class)
class ShuttleReadTrackShadow : ShadowAudioTrack() {
    @RealObject lateinit var platformTrack: AudioTrack
    private val queue = ByteArrayOutputStream()
    val writes = AtomicInteger()
    val plays = AtomicInteger()
    val flushes = AtomicInteger()
    val releases = AtomicInteger()
    fun pcm(): ByteArray = synchronized(queue) { queue.toByteArray() }

    @Implementation fun setStartThresholdInFrames(value: Int): Int = value
    @Implementation fun setVolume(value: Float): Int {
        tracks.addIfAbsent(this)
        return AudioTrack.SUCCESS
    }
    @Implementation fun write(bytes: ByteArray, offset: Int, count: Int, mode: Int): Int {
        check(mode == AudioTrack.WRITE_BLOCKING || mode == AudioTrack.WRITE_NON_BLOCKING)
        synchronized(queue) { queue.write(bytes, offset, count) }
        writes.incrementAndGet()
        return count
    }
    @Implementation override fun play() { plays.incrementAndGet() }
    @Implementation fun pause() = Unit
    @Implementation override fun flush() {
        synchronized(queue) { queue.reset() }
        flushes.incrementAndGet()
    }
    @Implementation fun release() { releases.incrementAndGet() }
    @Implementation override fun getPlaybackHeadPosition(): Int = synchronized(queue) { queue.size() / 2 }
    @Implementation fun getUnderrunCount(): Int = 0

    companion object { val tracks = CopyOnWriteArrayList<ShuttleReadTrackShadow>() }
}
