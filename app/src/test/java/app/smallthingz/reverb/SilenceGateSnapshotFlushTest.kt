package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SilencePoint

import android.app.Application
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real gate PCM/source positions and the Service's shared Save/snapshot flush, without native capture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SilenceGateSnapshotFlushTest {
    @Test fun repeatedSnapshotsPreserveSoftContinuationAndNeverReplayAcceptedPcm() {
        val source = pcm(2048 to -20.0, 11_000 to -40.02)
        val uninterrupted = Sample(source).apply { acceptThrough(totalFrames); finish() }
        assertArrayEquals(source, uninterrupted.output.toByteArray())

        for (coalesce in listOf(false, true)) {
            val sample = Sample(source, coalesce)
            // First drain is inside the guaranteed hold; later drains are soft continuation.
            for (boundary in listOf(3109, 4500, 6100, 8000, 11_000, sample.totalFrames)) {
                sample.acceptThrough(boundary)
                sample.gate.flush()
                assertEquals("Snapshot includes its accepted prefix", boundary.toLong(), sample.gate.retainedFrames)
                sample.assertKeptRanges(0 until boundary)
                val writes = sample.writes
                sample.gate.flush()
                assertEquals("An empty snapshot cannot replay PCM", writes, sample.writes)
            }
            sample.finish()
            assertArrayEquals(source, sample.output.toByteArray())
            assertEquals(0, sample.gaps)
        }
    }

    @Test fun closedSnapshotsAdvanceSourcePositionAndLoudReopeningKeepsOnlyItsExactSuffix() {
        // Each side is unambiguous: digital silence must be dropped and this loud tone
        // must be retained. Flush at the transition deliberately removes FFT lookahead;
        // this is not an assertion of arbitrary-window spectral equivalence.
        val quietEnd = 4096
        val source = pcm(quietEnd to Double.NEGATIVE_INFINITY, 5003 to -20.0)
        for (coalesce in listOf(false, true)) {
            val sample = Sample(source, coalesce)
            for (boundary in listOf(257, 1103, quietEnd)) {
                sample.acceptThrough(boundary)
                sample.gate.flush()
                sample.gate.flush()
                sample.assertKeptRanges()
                assertEquals(boundary.toLong(), sample.gate.skippedFrames)
                assertTrue(sample.gate.suppressingSilence)
                assertEquals(1, sample.gaps)
            }
            for (boundary in listOf(quietEnd + 317, quietEnd + 2101, sample.totalFrames)) {
                sample.acceptThrough(boundary)
                sample.gate.flush()
                sample.assertKeptRanges(quietEnd until boundary)
                assertEquals(quietEnd.toLong(), sample.gate.skippedFrames)
                assertFalse(sample.gate.suppressingSilence)
                assertEquals(1, sample.gaps)
            }
            sample.finish()
            sample.assertKeptRanges(quietEnd until sample.totalFrames)
        }
    }

    @Test fun snapshotWithinGuaranteedHoldKeepsQuietPcmAfterTheBoundary() {
        val source = pcm(2048 to -20.0, 2400 to Double.NEGATIVE_INFINITY)
        val sample = Sample(source)
        for (boundary in listOf(3109, sample.totalFrames)) {
            sample.acceptThrough(boundary)
            sample.gate.flush()
        }
        sample.finish()
        assertArrayEquals("Quiet PCM still belongs to the existing 200ms hold", source, sample.output.toByteArray())
    }

    @Test fun repeatedSnapshotsCannotRearmContinuationOrReopenAClosedGate() {
        val sample = Sample(pcm(2048 to -20.0, 30_000 to -40.02))
        for (boundary in listOf(3109, 4500, 6100, 8000, 11_000, 14_000, 16_384, 20_000, 24_000, sample.totalFrames)) {
            sample.acceptThrough(boundary)
            sample.gate.flush()
        }
        sample.finish()
        val deadline = sample.lastBaselineEnd + RATE
        assertTrue("Continuation must survive well beyond the hold", sample.lastEnd > sample.lastBaselineEnd + RATE / 2)
        assertTrue("Snapshots must not extend the one-second release", sample.lastEnd <= deadline)
        assertTrue(sample.gate.skippedFrames > 0)
        assertEquals(1, sample.gaps)
    }

    @Test fun drainingAnalysisWindowsStillProtectsTransientTailsAndFollowingOnsets() {
        for (first in listOf(0, 2016)) {
            val source = ByteBuffer.allocate(4096 * FRAME_BYTES).order(ByteOrder.nativeOrder()).apply {
                repeat(4096) { frame ->
                    val relative = frame - 2048 - first
                    putFloat(if (relative in 0 until 32)
                        (0.25 * sin(2 * PI * 1000 * relative / RATE)).toFloat() else 0f)
                }
            }.array()
            val sample = Sample(source)
            sample.acceptThrough(2048)
            sample.gate.flush()
            assertTrue(sample.gate.suppressingSilence)
            sample.acceptThrough(sample.totalFrames)
            sample.gate.flush()
            sample.finish()
            for (frame in 2048 + first until 2048 + first + 32) {
                assertTrue("Snapshot lost transient frame $frame", sample.kept[frame])
            }
        }
    }

    @Test fun serviceSaveAndSnapshotFlushKeepTheSameGateForEitherCaptureDestination() {
        for (slot in ReverbService.BufferSlot.entries) {
            val sample = Sample(pcm(2048 to -20.0, 11_000 to -40.02))
            val service = service(sample.gate, slot)
            // Both Save (including an inactive-buffer Save) and timeline snapshots call this
            // same destination-independent flush. Neither may replace the active gate.
            for (boundary in listOf(3109, 6100, 8000, 11_000, sample.totalFrames)) {
                sample.acceptThrough(boundary)
                invoke(service, "flushAudioRecord")
                assertSame(sample.gate, get(service, "silenceGateStream"))
                assertEquals(slot, get(service, "silenceGateSlot"))
                assertEquals(boundary.toLong(), sample.gate.retainedFrames)
                invoke(service, "flushAudioRecord")
            }
            invoke(service, "finishSilenceGate")
            assertNull(get(service, "silenceGateStream"))
            sample.finish()
            assertArrayEquals(sample.source, sample.output.toByteArray())
        }
    }

    @Test fun sinkStopDuringSnapshotCannotRecursivelyFlushOrLeaveATerminalGateInstalled() {
        for (invalidateEpoch in listOf(false, true)) {
            val sample = Sample(pcm(600 to -20.0))
            val service = service(sample.gate, ReverbService.BufferSlot.ONE_SHOT)
            sample.acceptThrough(100)
            invoke(service, "flushAudioRecord")
            sample.assertKeptRanges(0 until 100)
            sample.onAudio = {
                // Stop and continuity invalidation are independent terminal conditions.
                if (invalidateEpoch) (get(service, "captureContinuityGeneration") as AtomicLong).incrementAndGet()
                else set(service, "state", ReverbService.STATE_PAUSED)
                invoke(service, "finishSilenceGate")
                invoke(service, "flushAudioRecord")
            }
            sample.acceptThrough(sample.totalFrames)
            invoke(service, "flushAudioRecord")
            assertNull(get(service, "silenceGateStream"))
            assertNull(get(service, "silenceGateSlot"))
            assertEquals(false, get(service, "silenceGateDelivering"))
            assertEquals(2, sample.writes)
            invoke(service, "flushAudioRecord")
            invoke(service, "finishSilenceGate")
            assertThrows(IllegalStateException::class.java) {
                sample.gate.accept(sample.source, 0, FRAME_BYTES)
            }
            sample.finish()
            sample.assertKeptRanges(0 until sample.totalFrames)
        }
    }

    @Test fun failedSnapshotAppendIsNeverReplayedByFlushFinishOrMoreInput() {
        for (slot in ReverbService.BufferSlot.entries) for (prefixFrames in listOf(0, 17, 600)) {
            val rejection = IOException("uncertain snapshot append after $prefixFrames frames")
            val sample = Sample(pcm(900 to -20.0))
            val service = service(sample.gate, slot)
            for (boundary in listOf(100, 300)) {
                sample.acceptThrough(boundary)
                invoke(service, "flushAudioRecord")
                sample.assertKeptRanges(0 until boundary)
            }
            sample.appendLimitFrames = prefixFrames
            sample.onAudio = { throw rejection }
            sample.acceptThrough(sample.totalFrames)
            val thrown = assertThrows(InvocationTargetException::class.java) { invoke(service, "flushAudioRecord") }
            assertSame(rejection, thrown.cause)
            assertEquals(false, get(service, "silenceGateDelivering"))
            assertThrows(IllegalStateException::class.java) {
                sample.gate.accept(sample.source, 0, FRAME_BYTES)
            }
            invoke(service, "flushAudioRecord")
            invoke(service, "finishSilenceGate")
            invoke(service, "finishSilenceGate")
            assertNull(get(service, "silenceGateStream"))
            assertNull(get(service, "silenceGateSlot"))
            sample.gate.flush()
            sample.gate.finish()
            assertThrows(IllegalStateException::class.java) {
                sample.gate.accept(sample.source, 0, sample.source.size)
            }
            assertEquals(listOf(0L to 100, 100L to 200, 300L to 600), sample.spans)
            assertEquals(3, sample.writes)
            assertEquals(0, sample.gaps)
            assertArrayEquals(sample.source.copyOfRange(0, (300 + prefixFrames) * FRAME_BYTES),
                sample.output.toByteArray())
        }
    }

    private class Sample(val source: ByteArray, private val coalesce: Boolean = true) {
        val totalFrames = source.size / FRAME_BYTES
        val output = ByteArrayOutputStream()
        val kept = BooleanArray(totalFrames)
        val spans = mutableListOf<Pair<Long, Int>>()
        var writes = 0
        var gaps = 0
        var lastEnd = 0L
        var lastBaselineEnd = -1L
        var onAudio: (() -> Unit)? = null
        var appendLimitFrames: Int? = null
        private var acceptedFrames = 0
        private var analyzedFrames = 0L
        private val config = SilenceGateConfig(true, listOf(SilencePoint(20, -40), SilencePoint(20_000, -40)))
        val gate = SilenceGateStream(RATE, 1, PcmSampleFormat.PCM_FLOAT, config, object : SilenceGateOutput {
            override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) {
                assertTrue("Only nonempty whole PCM frames may be offered", count > 0 && count % FRAME_BYTES == 0)
                assertTrue("No duplicate/backwards source positions", sourceFrame >= lastEnd)
                val end = sourceFrame + count / FRAME_BYTES
                assertTrue(end <= totalFrames)
                assertArrayEquals(source.copyOfRange(sourceFrame.toInt() * FRAME_BYTES, end.toInt() * FRAME_BYTES),
                    bytes.copyOfRange(offset, offset + count))
                for (frame in sourceFrame.toInt() until end.toInt()) {
                    assertFalse("Source frame $frame was delivered twice", kept[frame])
                    kept[frame] = true
                }
                lastEnd = end
                spans += sourceFrame to count / FRAME_BYTES
                writes++
                output.write(bytes, offset, appendLimitFrames?.let { minOf(count, it * FRAME_BYTES) } ?: count)
                onAudio?.invoke()
            }
            override fun gap() { gaps++ }
        }, onSpectrum = { spectrum, count ->
            if (count > 0) {
                if (spectrum.exceeds(config)) lastBaselineEnd = analyzedFrames + count
                analyzedFrames += count
            }
        })

        fun acceptThrough(frame: Int) {
            val count = (frame - acceptedFrames) * FRAME_BYTES
            val packet = ByteArray(count + 2 * FRAME_BYTES) { 0x5a.toByte() }
            source.copyInto(packet, FRAME_BYTES, acceptedFrames * FRAME_BYTES, frame * FRAME_BYTES)
            gate.accept(packet, FRAME_BYTES, count, coalesce)
            packet.fill(0x5a.toByte()) // Native read storage may be reused before the snapshot.
            acceptedFrames = frame
        }

        fun assertKeptRanges(vararg ranges: IntRange) {
            // Expected membership comes from the fixture, never emitted spans or spectrum decisions.
            val expected = ByteArrayOutputStream()
            val expectedKept = BooleanArray(totalFrames)
            for (range in ranges) {
                for (frame in range) expectedKept[frame] = true
                expected.write(source, range.first * FRAME_BYTES, range.count() * FRAME_BYTES)
            }
            assertArrayEquals("Exact source-frame membership", expectedKept, kept)
            assertArrayEquals("Exact PCM for the independently selected ranges", expected.toByteArray(), output.toByteArray())
        }

        fun finish() {
            gate.finish()
            val completedWrites = writes
            gate.finish()
            gate.flush()
            assertEquals(completedWrites, writes)
            assertEquals(totalFrames.toLong(), gate.retainedFrames + gate.skippedFrames)
            assertEquals(gate.retainedFrames * FRAME_BYTES, output.size().toLong())
        }
    }

    private fun service(gate: SilenceGateStream, slot: ReverbService.BufferSlot): ReverbService =
        Robolectric.buildService(ReverbService::class.java).get().also { service ->
            set(service, "audioHandler", Handler(Looper.getMainLooper()))
            set(service, "state", ReverbService.STATE_LISTENING)
            set(service, "activeBufferSlot", slot)
            set(service, "silenceGateSlot", slot)
            set(service, "silenceGateStream", gate)
            set(service, "silenceGateEpoch", (get(service, "captureContinuityGeneration") as AtomicLong).get())
        }

    private fun get(service: ReverbService, name: String): Any? =
        ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private fun set(service: ReverbService, name: String, value: Any) =
        ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)

    private fun invoke(service: ReverbService, name: String) {
        ReverbService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service)
    }

    private fun pcm(vararg sections: Pair<Int, Double>): ByteArray =
        ByteBuffer.allocate(sections.sumOf { it.first } * FRAME_BYTES).order(ByteOrder.nativeOrder()).apply {
            var frame = 0
            for ((count, db) in sections) {
                val amplitude = 10.0.pow(db / 20)
                repeat(count) { putFloat((amplitude * sin(2 * PI * 1000 * frame++ / RATE)).toFloat()) }
            }
        }.array()

    private companion object {
        const val RATE = 16_000
        const val FRAME_BYTES = 4
    }
}
