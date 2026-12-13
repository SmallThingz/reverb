package app.smallthingz.reverb

import android.app.Application
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Looper
import com.sun.management.ThreadMXBean
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioTrack

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, PreviewBoundaryTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PreviewAudioTrackBoundaryTest {
    @Test fun timelineUnityRefillKeepsExactPcmIndependentOwnershipAndFailureBoundaries() =
        withUnityRefillSnapshot { snapshot, pcm ->
            fun read(first: Int, end: Int): ByteArray? = readTimelineUnityPcm16(
                snapshot, first / 96_000.0, end / 96_000.0,
                first / 96_000.0, end / 96_000.0, 96_000, 2, checkAdmission = {},
            )
            for ((first, end) in listOf(0 to 3_840, 0 to 11_520, 3_840 to 15_360, 23_999 to 24_000)) {
                val expected = pcm.copyOfRange(first * 4, end * 4)
                val output = checkNotNull(read(first, end))
                assertArrayEquals("Exact source PCM [$first,$end)", expected, output)
                output.fill(0)
                assertArrayEquals("Returned buffer must not alias retained source storage", expected, read(first, end))
            }
            assertNull(read(3_840, 3_840))
            assertThrows(IllegalStateException::class.java) { read(23_040, 24_960) }
            val cancellation = java.util.concurrent.CancellationException("unity refill cancelled")
            assertSame(cancellation, assertThrows(java.util.concurrent.CancellationException::class.java) {
                readTimelineUnityPcm16(snapshot, 0.0, .120, 0.0, .120, 96_000, 2,
                    checkAdmission = { throw cancellation })
            })
            // The failed read and cancellation must not poison or release the parent snapshot.
            assertArrayEquals(pcm.copyOfRange(0, 46_080), read(0, 11_520))
        }

    @Test fun sharedTimelineScratchRetainsNeitherCrcProofNorReturnedPcm() =
        withUnityRefillSnapshot { snapshot, _ ->
            val scratch = PcmNormalizer.SegmentScratch()
            fun read(end: Double, reuse: PcmNormalizer.SegmentScratch) = checkNotNull(
                readTimelineUnityPcm16(snapshot, 0.0, end, 0.0, .250, 48_000, 2, reuse) {})
            fun grain(reuse: PcmNormalizer.SegmentScratch) = checkNotNull(
                readTimelineShuttlePcm16(snapshot, .020, .060, 48_000, 2, reuse) {})
            val reference = grain(PcmNormalizer.SegmentScratch())
            val first = read(.120, scratch)
            val expected = first.copyOf()
            val middle = grain(scratch)
            assertArrayEquals(reference, middle)
            val short = read(.040, PcmNormalizer.SegmentScratch())
            assertArrayEquals(short, read(.040, scratch))
            // Damage the unselected suffix, not the returned slice. A reused CRC gap
            // buffer must still be refilled and checked on every read.
            val segment = checkNotNull(snapshot.readShuttleSegments(0.0, .040) { it.single() })
            java.io.RandomAccessFile(segment.record.file, "rw").use { file ->
                val at = segment.payloadOffsetBytes + segment.payloadBytesAtAcquire - 1
                file.seek(at)
                val value = file.readUnsignedByte()
                try {
                    file.seek(at)
                    file.write(value xor 1)
                    assertThrows(java.io.IOException::class.java) { grain(scratch) }
                    assertThrows(java.io.IOException::class.java) { read(.040, scratch) }
                } finally {
                    file.seek(at)
                    file.write(value)
                }
            }
            assertArrayEquals(short, read(.040, scratch))
            assertArrayEquals(reference, grain(scratch))
            assertArrayEquals(expected, first)
            assertArrayEquals(reference, middle)
        }

    @Test fun warmGrainRefillAllocatesTheOwnedOutputButNotAnotherSourceOrCrcBuffer() =
        withUnityRefillSnapshot { snapshot, _ ->
            val bean = checkNotNull(ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java))
            assertTrue(bean.isThreadAllocatedMemoryEnabled)
            val scratch = PcmNormalizer.SegmentScratch()
            for (rate in intArrayOf(96_000, 48_000)) {
                fun read() = checkNotNull(readTimelineShuttlePcm16(snapshot, .020, .140, rate, 2, scratch) {})
                val expected = read()
                repeat(32) { assertArrayEquals(expected, read()) }
                val count = 64
                var allocated = 0L
                repeat(count) {
                    val before = bean.currentThreadAllocatedBytes
                    val pcm = read()
                    allocated += bean.currentThreadAllocatedBytes - before
                    assertArrayEquals(expected, pcm)
                }
                println("Grain refill at $rate Hz: ${allocated / count} bytes/read; output=${expected.size}")
                // The unselected suffix alone exceeds 40 KiB even after outward frame rounding.
                assertTrue("Per-read scratch allocated", allocated <= count * (expected.size + 8_192L))
            }
        }

    @Test fun timelineUnityRefillAllocationScalesWithoutASecondOwnedOutputCopy() =
        withUnityRefillSnapshot { snapshot, pcm ->
            val bean = checkNotNull(ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)) {
                "Host allocation measurement requires ThreadMXBean"
            }
            assertTrue("Host thread allocation accounting must be enabled", bean.isThreadAllocatedMemoryEnabled)
            val scratch = PcmNormalizer.SegmentScratch()
            fun read(end: Double): ByteArray = checkNotNull(readTimelineUnityPcm16(
                snapshot, 0.0, end, 0.0, end, 96_000, 2, scratch, checkAdmission = {},
            ))
            val smallBytes = 15_360 // 40 ms, 96 kHz stereo PCM16.
            val largeBytes = 46_080 // 120 ms; still one normalization batch.
            assertArrayEquals(pcm.copyOfRange(0, smallBytes), read(.040))
            assertArrayEquals(pcm.copyOfRange(0, largeBytes), read(.120))
            repeat(64) { read(.040); read(.120) }
            val iterations = 64
            var smallAllocated = 0L
            var largeAllocated = 0L
            var emittedBytes = 0L
            var checksum = 0L
            repeat(iterations) {
                val beforeSmall = bean.currentThreadAllocatedBytes
                val small = read(.040)
                smallAllocated += bean.currentThreadAllocatedBytes - beforeSmall
                emittedBytes += small.size
                checksum += small[small.lastIndex].toLong()
                val beforeLarge = bean.currentThreadAllocatedBytes
                val large = read(.120)
                largeAllocated += bean.currentThreadAllocatedBytes - beforeLarge
                emittedBytes += large.size
                checksum += large[large.lastIndex].toLong()
            }
            assertEquals(iterations.toLong() * (smallBytes + largeBytes), emittedBytes)
            assertEquals(iterations.toLong() * (pcm[smallBytes - 1].toLong() + pcm[largeBytes - 1]), checksum)
            val difference = largeAllocated - smallAllocated
            // Both reads verify the SAME 96,000-byte source payload and use one batch.
            // After warm-up only the owned output should scale with length. A new
            // CRC gap would add up to 64 KiB/read, well above the 8 KiB allowance.
            val budget = iterations * (largeBytes - smallBytes + 8_192L)
            assertTrue("Per-read CRC gap allocated", smallAllocated <= iterations * (smallBytes + 8_192L))
            println("Unity refill allocation: small=$smallAllocated large=$largeAllocated " +
                "bytes/$iterations reads each; difference=$difference budget=$budget; " +
                "output delta=${largeBytes - smallBytes} bytes/read")
            assertTrue("Refill allocation difference $difference exceeds $budget bytes", difference in 0L..budget)
        }

    private fun withUnityRefillSnapshot(test: (ReverbService.TimelineSnapshot, ByteArray) -> Unit) =
        fixture(false, prepareSource = false) { _, _ ->
            val pcm = ByteArray(96_000) { ((it * 37) xor (it ushr 7)).toByte() }
            val root = File(checkNotNull(ServiceStateOsShadow.fixtureRoot).toFile(), "unity-refill")
            // No playback worker receives this store/snapshot. Synchronous use owns both
            // until every read returns, and preserves primary errors through cleanup.
            PersistentAudioChunkStore(root, overwriteOldest = false, directorySync = {}).use { store ->
                store.configure(RetentionMode.SIZE, 2_000_000L, 96_000, 2, PcmSampleFormat.PCM_16)
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                store.sealActiveChunk()
                ReverbService.TimelineSnapshot(checkNotNull(store.acquireRange(0.0, .250))).use { snapshot ->
                    test(snapshot, pcm)
                }
            }
        }

    @Test fun unityTailPartitionsExactPcmAcrossEmptyShortAndSteadyPackets() {
        for (rate in listOf(44_100, 48_000, 96_000)) for (channels in 1..2) {
            val frameBytes = channels * 2
            // Independent integer rounding for the specified 2 ms retained tail.
            val retainedBytes = ((rate * 2 + 500) / 1_000) * frameBytes
            val tail = ShuttleUnityTail(rate, channels)
            val source = ByteArrayOutputStream()
            val delivered = ByteArrayOutputStream()
            val sizes = listOf(0, frameBytes, retainedBytes / frameBytes / 2 * frameBytes,
                0, retainedBytes, rate * 16 / 1_000 * frameBytes, frameBytes, 0)
            sizes.forEachIndexed { index, size ->
                val packet = ByteArray(size) { ((source.size() + it) * 37 + index * 11).toByte() }
                val original = packet.copyOf()
                source.write(packet)
                val body = tail.append(packet, index.toLong())
                delivered.write(body)
                assertArrayEquals("Append mutated source PCM", original, packet)
                val sourceBytes = source.toByteArray()
                assertArrayEquals("Incorrect partition at $rate Hz/$channels channels, packet $index",
                    sourceBytes.copyOf((sourceBytes.size - retainedBytes).coerceAtLeast(0)),
                    delivered.toByteArray())
            }
            delivered.write(tail.takePending())
            assertArrayEquals(source.toByteArray(), delivered.toByteArray())
            assertEquals(0, tail.takePending().size)
        }
    }

    @Test fun unityTailSeededOverlapBlendsWithoutDuplicatingSourceFrames() {
        for (channels in 1..2) {
            val tail = ShuttleUnityTail(48_000, channels)
            val seed = ByteBuffer.allocate(2 * channels * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(2 * channels) { putShort(1_080) }
            }.array()
            val packet = ByteArray(200 * channels * 2)
            tail.seedOverlap(seed, 0L)
            assertTrue(tail.overlapsNext)
            val body = tail.append(packet, 1L)
            val actual = body + tail.takePending()
            val expected = ByteBuffer.allocate(packet.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                // Smoothstep at 1/3 and 2/3 leaves exactly 20/27 and 7/27 of 1080.
                repeat(channels) { putShort(800) }
                repeat(channels) { putShort(280) }
            }.array()
            assertArrayEquals(expected, actual)
            assertEquals((200 - 96) * channels * 2, body.size)
            assertFalse(tail.overlapsNext)
            assertFalse(tail.needsFadeIn)
        }
    }

    @Test fun steadyUnityTailAvoidsAFullJoinedPacketAllocation() {
        val bean = checkNotNull(ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)) {
            "Host allocation measurement requires ThreadMXBean"
        }
        assertTrue("Host thread allocation accounting must be enabled", bean.isThreadAllocatedMemoryEnabled)
        val tail = ShuttleUnityTail(96_000, 2)
        val packet = ByteArray(1_536 * 4) { (it * 37).toByte() }
        repeat(128) { tail.append(packet, it.toLong()) }
        val iterations = 256
        var emittedBytes = 0
        var checksum = 0
        val before = bean.currentThreadAllocatedBytes
        repeat(iterations) {
            val output = tail.append(packet, it.toLong())
            emittedBytes += output.size
            checksum += output[0].toInt()
        }
        val allocated = bean.currentThreadAllocatedBytes - before
        assertEquals(iterations * packet.size, emittedBytes)
        assertEquals(iterations * packet[packet.size - 768].toInt(), checksum)
        // Body + 2 ms tail require 6,912 payload bytes. Allow 1 KiB for headers and
        // host instrumentation; the former joined copy alone adds another 6,912.
        val budget = iterations * (packet.size + 768L + 1_024L)
        println("Unity tail allocation: $allocated bytes/$iterations appends; budget=$budget bytes; " +
            "bytes per append=${allocated.toDouble() / iterations}")
        assertTrue("Allocated $allocated bytes for $iterations packets; budget $budget",
            allocated in 0L..budget)
    }

    @Test fun actualPreviewEmitsExactSelectedFramesThroughPartialNativeWritesAndReleasesOnce() = fixture(false) { controller, recording ->
        var started = 0
        var finished = 0
        val errors = mutableListOf<Throwable>()
        val samples = mutableListOf<PreviewPlaybackSample>()
        assertTrue(controller.playRecording(RuntimeEnvironment.getApplication(), recording, 2, 5,
            samples::add, { started++ }, { finished++ }, errors::add))
        await(PreviewBoundaryTrackShadow.released, "track release")
        drainMain()
        assertEquals(1, started)
        assertEquals(1, finished)
        assertTrue(errors.toString(), errors.isEmpty())
        val track = PreviewBoundaryTrackShadow.single()
        assertArrayEquals(expectedSelection(), track.acceptedBytes())
        assertEquals(1, track.events.count { it.first == "play" })
        assertTrue(track.events.count { it.first == "write" } > 1)
        assertTrue(samples.isNotEmpty())
        assertEquals(.005, samples.last().positionSeconds, 0.0)
        assertTrue(samples.all { it.positionSeconds in .002.. .005 && it.queuedUntilSeconds <= .005 })
        assertTerminalOnce(track)
    }

    @Test fun preparedPreviewDisplayedEofEmitsExactSourcePcmWhileInteriorEndStaysBounded() {
        // Native preview uses the WAV trim route's nearest-frame policy. These edges are
        // tabulated independently, including the fractional tail beyond displayed 20ms.
        data class Case(val rate: Int, val frames: Int, val first: Int, val interiorEnd: Int)
        for (case in listOf(Case(22_051, 445, 154, 419), Case(44_117, 883, 309, 838))) {
            for (channels in 1..2) for (pcm8 in listOf(false, true)) for (endMillis in listOf(19, 20)) {
                val sourceSampleBytes = if (pcm8) 1 else 2
                val pcm = ByteBuffer.allocate(case.frames * channels * sourceSampleBytes)
                    .order(ByteOrder.LITTLE_ENDIAN).apply {
                        repeat(case.frames) { frame -> repeat(channels) { channel ->
                            if (pcm8) put(((frame * 37 + channel * 97) xor (frame ushr 3)).toByte())
                            else putShort((frame * 29 + channel * 8_003 - 12_000).toShort())
                        } }
                    }.array()
                val endFrame = if (endMillis == 20) case.frames else case.interiorEnd
                val selected = pcm.copyOfRange(case.first * channels * sourceSampleBytes,
                    endFrame * channels * sourceSampleBytes)
                val expected = if (pcm8) ByteArray(selected.size * 2) { index ->
                    if (index % 2 == 0) 0 else (selected[index / 2].toInt() xor 0x80).toByte()
                } else selected
                var started = 0
                var finished = 0
                val completed = CountDownLatch(1)
                val errors = mutableListOf<Throwable>()
                val samples = mutableListOf<PreviewPlaybackSample>()
                fixture(false, sourceWriter = { file ->
                    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                    fun tag(text: String) { text.forEach { header.put(it.code.toByte()) } }
                    tag("RIFF"); header.putInt(36 + pcm.size); tag("WAVE"); tag("fmt "); header.putInt(16)
                    header.putShort(1); header.putShort(channels.toShort()); header.putInt(case.rate)
                    header.putInt(case.rate * channels * sourceSampleBytes)
                    header.putShort((channels * sourceSampleBytes).toShort())
                    header.putShort((8 * sourceSampleBytes).toShort()); tag("data"); header.putInt(pcm.size)
                    // PCM8 mono has an odd payload; RIFF includes one physical pad byte.
                    val padding = if (pcm.size % 2 == 0) ByteArray(0) else byteArrayOf(0)
                    header.putInt(4, 36 + pcm.size + padding.size)
                    file.writeBytes(header.array() + pcm + padding)
                    20
                }) { controller, recording ->
                    assertEquals(ExportFormat.WAV, getConfiguredOutputFormat(RuntimeEnvironment.getApplication()))
                    PreviewBoundaryTrackShadow.maximumWrite = 7 * channels * 2
                    val sourceBytes = File(recording.id).readBytes()
                    assertTrue(controller.playRecording(RuntimeEnvironment.getApplication(), recording, 7, endMillis,
                        samples::add, { started++ }, { finished++; completed.countDown() },
                        { errors += it; completed.countDown() }))
                    awaitMain(completed)
                    await(PreviewBoundaryTrackShadow.released, "fractional EOF preview release")
                    assertArrayEquals(sourceBytes, File(recording.id).readBytes())
                }
                // Fixture joins every worker and drains Main before observing the final output.
                val track = PreviewBoundaryTrackShadow.single()
                assertEquals(1, started)
                assertEquals(1, finished)
                assertTrue(errors.toString(), errors.isEmpty())
                assertEquals(case.rate, track.formatRate())
                assertEquals(channels, track.formatChannels())
                assertEquals(AudioFormat.ENCODING_PCM_16BIT, track.formatEncoding())
                assertEquals((endFrame - case.first) * channels * 2, track.acceptedBytes().size)
                assertArrayEquals("$case / channels=$channels / pcm8=$pcm8 / end=$endMillis",
                    expected, track.acceptedBytes())
                assertEquals(1, track.events.count { it.first == "play" })
                assertTrue(track.events.count { it.first == "write" } > 1)
                assertTrue(samples.isNotEmpty())
                assertEquals(endFrame.toDouble() / case.rate, samples.last().positionSeconds, 0.0)
                assertTrue(samples.all { it.queuedUntilSeconds <= endFrame.toDouble() / case.rate })
                assertTerminalOnce(track)
            }
        }
    }

    @Test fun stopDuringAdmittedNativeWriteRevokesPlayAndLaterWritesAndQueuedCallbacks() = fixture(true) { controller, recording ->
        var started = 0
        var finished = 0
        val errors = mutableListOf<Throwable>()
        val samples = mutableListOf<PreviewPlaybackSample>()
        assertTrue(controller.playRecording(RuntimeEnvironment.getApplication(), recording, 2, 5,
            samples::add, { started++ }, { finished++ }, errors::add))
        await(PreviewBoundaryTrackShadow.writeEntered, "first native write")
        controller.stop()
        // pause+flush occurs on the real control worker after synchronous ownership retirement.
        await(PreviewBoundaryTrackShadow.quiet, "retired track pause and flush")
        assertEquals(1L, PreviewBoundaryTrackShadow.allowWriteReturn.count)
        PreviewBoundaryTrackShadow.allowWriteReturn.countDown()
        await(PreviewBoundaryTrackShadow.released, "retired track release")
        drainMain()
        val track = PreviewBoundaryTrackShadow.single()
        assertArrayEquals(expectedSelection().copyOf(34), track.acceptedBytes())
        assertEquals(1, track.events.count { it.first == "write" })
        assertEquals(0, track.events.count { it.first == "play" })
        assertEquals(0, started)
        assertEquals(0, finished)
        assertTrue(samples.isEmpty())
        assertTrue(errors.isEmpty())
        controller.stop()
        controller.close()
        controller.close()
        awaitWorkers(controller)
        drainMain()
        assertEquals(0, started)
        assertEquals(0, finished)
        assertTrue(samples.isEmpty())
        assertTrue(errors.isEmpty())
        assertTerminalOnce(track)
    }

    @Test fun secondNativeWriteFailureReportsOnceAndRetiresTheActualTrackAfterItsExactPrefix() {
        var started = 0
        var finished = 0
        val errors = mutableListOf<Throwable>()
        val failureDelivered = CountDownLatch(1)
        fixture(false) { controller, recording ->
            PreviewBoundaryTrackShadow.failWriteAt = 2
            assertTrue(controller.playRecording(RuntimeEnvironment.getApplication(), recording, 2, 5,
                {}, { started++ }, { finished++ }, { error -> errors += error; failureDelivered.countDown() }))
            awaitMain(failureDelivered)
            await(PreviewBoundaryTrackShadow.released, "failed track terminal release")
            assertEquals(1, started)
            assertEquals(0, finished)
            assertEquals(1, errors.size)
            assertTrue(errors.single() is java.io.IOException)
            assertEquals("Audio preview write failed: -2", errors.single().message)
            val track = PreviewBoundaryTrackShadow.single()
            assertArrayEquals(expectedSelection().copyOf(34), track.acceptedBytes())
            assertEquals(2, track.events.count { it.first == "write" })
            assertEquals(1, track.events.count { it.first == "play" })
            assertTerminalOnce(track)
            controller.stop()
        }
        // fixture closes and joins stream/control/release workers, then drains Main.
        // Successful terminal release returns the actual controller's shared native-track permit.
        drainMain()
        assertEquals(1, started)
        assertEquals(0, finished)
        assertEquals(1, errors.size)
        assertEquals("Audio preview write failed: -2", errors.single().message)
        val retired = PreviewBoundaryTrackShadow.single()
        assertArrayEquals(expectedSelection().copyOf(34), retired.acceptedBytes())
        assertEquals(2, retired.events.count { it.first == "write" })
        assertEquals(1, retired.events.count { it.first == "play" })
        assertTerminalOnce(retired)
    }

    @Test fun rejectedNativeStartThresholdReleasesAcquiredTrackBeforeOneErrorAndNeverPlays() {
        var started = 0
        var finished = 0
        var releasedBeforeError = false
        val errors = mutableListOf<Throwable>()
        val samples = mutableListOf<PreviewPlaybackSample>()
        val failureDelivered = CountDownLatch(1)
        fixture(false, acquiredOnlyCleanup = true) { controller, recording ->
            PreviewBoundaryTrackShadow.thresholdResult = 0
            assertTrue(controller.playRecording(RuntimeEnvironment.getApplication(), recording, 2, 5,
                samples::add, { started++ }, { finished++ }, { error ->
                    releasedBeforeError = PreviewBoundaryTrackShadow.single().events.map { it.first } == listOf("release") &&
                        PreviewBoundaryTrackShadow.released.count == 0L
                    errors += error
                    failureDelivered.countDown()
                }))
            awaitMain(failureDelivered)
            assertTrue("Acquired track must release before playback failure callback", releasedBeforeError)
            assertEquals(1, errors.size)
            assertTrue(errors.single() is java.io.IOException)
            assertEquals("Unable to configure audio preview start threshold: 0", errors.single().message)
            assertEquals(0, started)
            assertEquals(0, finished)
            assertTrue(samples.isEmpty())
            assertArrayEquals(ByteArray(0), PreviewBoundaryTrackShadow.single().acceptedBytes())
            assertAcquiredReleaseOnce(PreviewBoundaryTrackShadow.single())
            controller.stop()
        }
        // All worker owners are joined and Main drained by fixture before these final assertions.
        drainMain()
        assertTrue(releasedBeforeError)
        assertEquals(1, errors.size)
        assertEquals("Unable to configure audio preview start threshold: 0", errors.single().message)
        assertEquals(0, started)
        assertEquals(0, finished)
        assertTrue(samples.isEmpty())
        assertArrayEquals(ByteArray(0), PreviewBoundaryTrackShadow.single().acceptedBytes())
        assertAcquiredReleaseOnce(PreviewBoundaryTrackShadow.single())
    }

    @Test fun actualSavedShuttlePrimesBeforeHandoffAndWritesContiguousUnityPcmOnOneTrackThenStops() {
        var handedOff = 0
        var failedAfterStart = 0
        val sourceFailures = CopyOnWriteArrayList<Throwable>()
        val handoff = CountDownLatch(1)
        fixture(false, shuttleSource = true) { controller, recording ->
            PreviewBoundaryTrackShadow.maximumWrite = 3072
            PreviewBoundaryTrackShadow.firstByteTarget = 3072
            PreviewBoundaryTrackShadow.secondByteTarget = 7296
            controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording,
                atSeconds = .010, rate = 1f,
                onStarted = { handedOff++; handoff.countDown() },
                onFailureAfterStart = { failedAfterStart++ },
                onSourceCloseFailure = sourceFailures::add,
                fromSeconds = .010, untilSeconds = .070)
            await(PreviewBoundaryTrackShadow.firstBodyAccepted, "first unity PCM accepted before handoff")
            val track = PreviewBoundaryTrackShadow.single()
            assertEquals(96_000, track.formatRate())
            assertEquals(1, track.formatChannels())
            assertEquals(AudioFormat.ENCODING_PCM_16BIT, track.formatEncoding())
            assertEquals(3072, track.acceptedBytes().size)
            assertEquals(0, handedOff)
            assertEquals(0, track.events.count { it.first == "play" })
            awaitMain(handoff)
            await(PreviewBoundaryTrackShadow.played, "shuttle native play after main handoff")
            assertEquals(1, handedOff)
            controller.updateShuttle(atSeconds = .026, rate = 1f, fromSeconds = .010, untilSeconds = .070)
            await(PreviewBoundaryTrackShadow.secondBodyAccepted, "contiguous unity PCM on the persistent track")
            assertSame(track, PreviewBoundaryTrackShadow.single())
            assertUnityShuttlePrefix(track)
            controller.stopShuttle()
            await(PreviewBoundaryTrackShadow.released, "shuttle terminal release")
            drainMain()
            assertEquals(1, handedOff)
            assertEquals(0, failedAfterStart)
            assertTrue(sourceFailures.toString(), sourceFailures.isEmpty())
        }
        // The shared fixture has now closed and joined every worker and drained Main.
        assertUnityShuttlePrefix(PreviewBoundaryTrackShadow.single())
        assertTerminalOnce(PreviewBoundaryTrackShadow.single())
        assertEquals(1, handedOff)
        assertEquals(0, failedAfterStart)
        assertTrue(sourceFailures.toString(), sourceFailures.isEmpty())
    }

    private fun assertUnityShuttlePrefix(track: PreviewBoundaryTrackShadow) {
        val bytes = track.acceptedBytes()
        assertEquals(7296, bytes.size)
        assertEquals(3, track.events.count { it.first == "write" })
        assertEquals(1, track.events.count { it.first == "play" })
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        // The first 2 ms are the entry taper. The rest must match native PCM exactly,
        // including the partial first write and the held-tail join with the next packet.
        for (index in 0 until samples.limit()) {
            val expected = shuttleFixtureSample(960 + index)
            val value = samples.get(index).toInt()
            if (index < 192) assertTrue("Excluded or clipped source sample at $index: $value", value in 0..expected)
            else assertEquals("Selected-source sample $index", expected, value)
        }
    }

    @Test
    @Config(sdk = [28])
    fun revokingLibraryShuttleDuringLegacyBufferSizingPreventsNativePlay() =
        fixture(false, shuttleSource = true, shuttleSampleRate = 48_000) { controller, recording ->
            val app = RuntimeEnvironment.getApplication()
            val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L), resumePlayback = true)
            val handoff = CountDownLatch(1)
            var recoveries = 0
            PreviewBoundaryTrackShadow.allowResizeReturn = CountDownLatch(1)
            controller.startRecordingShuttle(app, recording, .010, 1f,
                onStarted = {
                    authority.acknowledgePlaybackSuspended()
                    handoff.countDown()
                },
                onFailureAfterStart = { recoveries++ },
                fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = authority)
            awaitMain(handoff)
            await(PreviewBoundaryTrackShadow.resizeEntered, "legacy native buffer sizing")
            val old = PreviewBoundaryTrackShadow.single()
            val primedFrames = old.acceptedBytes().size / (Short.SIZE_BYTES * old.formatChannels())
            assertTrue(primedFrames >= 16)
            authority.revoke()
            PreviewBoundaryTrackShadow.allowResizeReturn.countDown()
            await(PreviewBoundaryTrackShadow.released, "retired legacy shuttle release")
            drainMain()
            assertEquals(
                listOf("write", "resize", "resize-return:$primedFrames", "pause", "flush", "release"),
                old.events.map { it.first },
            )
            assertEquals(0, recoveries)

            val successor = RecordingScrubAuthority(RecordingScrubKey(8L, 3L))
            val successorHandoff = CountDownLatch(1)
            controller.startRecordingShuttle(app, recording, .010, 1f,
                onStarted = { successorHandoff.countDown() },
                fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = successor)
            awaitMain(successorHandoff)
            await(PreviewBoundaryTrackShadow.played, "current legacy shuttle native play")
            val tracks = PreviewBoundaryTrackShadow.instances()
            assertEquals(2, tracks.size)
            assertSame(old, tracks[0])
            assertEquals(1, tracks[1].events.count { it.first == "play" })
        }

    @Test fun actualLibraryShuttleKeepsPlayerSessionAcrossDirectionReversal() =
        fixture(false, shuttleSource = true, shuttleSampleRate = 48_000) { controller, recording ->
            val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L), playbackAudioSessionId = 273)
            var handedOff = 0
            val initial = CountDownLatch(1)
            val replacement = CountDownLatch(1)
            controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording, .010, 1f,
                onStarted = {
                    handedOff++
                    if (handedOff == 1) initial.countDown() else replacement.countDown()
                },
                fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = authority)
            awaitMain(initial)
            await(PreviewBoundaryTrackShadow.played, "first track playing")
            PreviewBoundaryTrackShadow.played = CountDownLatch(1)
            controller.updateShuttle(.040, -1f, .010, .070)
            awaitMain(replacement)
            await(PreviewBoundaryTrackShadow.played, "replacement track playing")
            val tracks = PreviewBoundaryTrackShadow.instances()
            assertEquals(listOf(273, 273), tracks.map { it.platformTrack.audioSessionId })
            assertEquals(listOf(48_000, 48_000), tracks.map { it.formatRate() })
        }

    @Test fun rejectedSharedSessionKeepsTheNativeLibraryOutputWithAnIndependentSession() =
        fixture(false, shuttleSource = true, shuttleSampleRate = 48_000, rejectedSessionId = 273) { controller, recording ->
            val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L), playbackAudioSessionId = 273)
            val handoff = CountDownLatch(1)
            controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording, .010, 1f,
                onStarted = { handoff.countDown() },
                fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = authority)
            awaitMain(handoff)
            await(PreviewBoundaryTrackShadow.played, "independent track playing")
            val tracks = PreviewBoundaryTrackShadow.instances()
            assertEquals(2, tracks.size)
            assertEquals(273, tracks[0].platformTrack.audioSessionId)
            assertNotEquals(273, tracks[1].platformTrack.audioSessionId)
            assertEquals(listOf(48_000, 48_000), tracks.map { it.formatRate() })
            assertTrue(tracks[0].acceptedBytes().isEmpty())
        }

    @Test fun replacementFirstWriteFailureRequestsRecoveryAfterAcknowledgedSuspension() =
        checkReplacementFirstWriteFailure(acknowledged = true, revokeBeforeDelivery = false)

    @Test fun replacementFirstWriteFailureWithoutSuspensionDoesNotRequestRecovery() =
        checkReplacementFirstWriteFailure(acknowledged = false, revokeBeforeDelivery = false)

    @Test fun revokedAuthoritySuppressesQueuedReplacementRecovery() =
        checkReplacementFirstWriteFailure(acknowledged = true, revokeBeforeDelivery = true)

    private fun checkReplacementFirstWriteFailure(acknowledged: Boolean, revokeBeforeDelivery: Boolean) =
        fixture(false, shuttleSource = true) { controller, recording ->
            val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L), resumePlayback = true)
            val handoff = CountDownLatch(1)
            var recoveries = 0
            PreviewBoundaryTrackShadow.maximumWrite = 3072
            PreviewBoundaryTrackShadow.failWriteAt = 1
            PreviewBoundaryTrackShadow.failTrackNumber = 2
            val bothReleased = CountDownLatch(2)
            PreviewBoundaryTrackShadow.released = bothReleased

            controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording, .010, 1f,
                onStarted = {
                    if (acknowledged) authority.acknowledgePlaybackSuspended()
                    handoff.countDown()
                },
                onFailureAfterStart = { recoveries++ },
                fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = authority)
            awaitMain(handoff)
            await(PreviewBoundaryTrackShadow.played, "first track played after handoff")
            assertEquals(acknowledged, authority.playbackSuspended)
            controller.updateShuttle(.040, 0f, .010, .070)
            controller.updateShuttle(.040, -1f, .010, .070)
            await(bothReleased, "original and rejected replacement retired")
            assertEquals("main delivery is still pending", 0, recoveries)
            if (revokeBeforeDelivery) authority.revoke()
            drainMain()

            assertEquals(if (acknowledged && !revokeBeforeDelivery) 1 else 0, recoveries)
            val tracks = PreviewBoundaryTrackShadow.instances()
            assertEquals(2, tracks.size)
            assertEquals(1, tracks[0].events.count { it.first == "play" })
            assertEquals(listOf("write", "pause", "flush", "release"), tracks[1].events.map { it.first })
            assertTrue(tracks[1].acceptedBytes().isEmpty())
        }

    @Test fun initialFirstWriteFailureBeforeSuspensionDoesNotRequestRecovery() = fixture(false, shuttleSource = true) { controller, recording ->
        val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L), resumePlayback = true)
        var handoffs = 0
        var recoveries = 0
        PreviewBoundaryTrackShadow.failWriteAt = 1

        controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording, .010, 1f,
            onStarted = { handoffs++ }, onFailureAfterStart = { recoveries++ },
            fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = authority)
        await(PreviewBoundaryTrackShadow.released, "unprimed initial track retired")
        drainMain()

        assertEquals(0, handoffs)
        assertEquals(0, recoveries)
        assertFalse(authority.playbackSuspended)
        assertEquals(listOf("write", "pause", "flush", "release"), PreviewBoundaryTrackShadow.single().events.map { it.first })
    }

    @Test fun drainedShuttleParksUntilChangedThenReleasesOnCancellationOrAuthorityRevocation() {
        for (revoke in listOf(false, true)) {
            val clock = java.util.concurrent.atomic.AtomicLong()
            val waits = java.util.concurrent.LinkedBlockingQueue<Thread>()
            fixture(false, shuttleSource = true, shuttleClock = clock::get,
                onShuttleTargetWait = { waits.offer(Thread.currentThread()) }) { controller, recording ->
                val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L))
                val started = CountDownLatch(1)
                fun awaitDrained() {
                    val worker = checkNotNull(waits.poll(10, TimeUnit.SECONDS)) { "Missing fresh wait" }
                    clock.addAndGet(32_000_000L)
                    assertSame("Missing stale wait", worker, waits.poll(10, TimeUnit.SECONDS))
                    val deadline = HostTestDeadline(10_000)
                    while (worker.state != Thread.State.WAITING && deadline.hasTimeLeft()) Thread.sleep(1L)
                    assertEquals("No timer should be armed once the tail drains", Thread.State.WAITING, worker.state)
                }
                controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording, .010, .91f,
                    onStarted = { started.countDown() }, fromSeconds = .010, untilSeconds = .070,
                    ordinaryAuthority = authority)
                awaitMain(started)
                awaitDrained()
                val track = PreviewBoundaryTrackShadow.single()
                val first = track.acceptedBytes()
                assertTrue(first.isNotEmpty())
                controller.updateShuttle(.040, .89f, .010, .070)
                awaitDrained()
                val second = track.acceptedBytes()
                assertTrue(second.size > first.size)
                assertArrayEquals(first, second.copyOf(first.size))
                if (revoke) authority.revoke() else controller.stopShuttle()
                await(PreviewBoundaryTrackShadow.released, "idle track release")
                assertArrayEquals(second, track.acceptedBytes())
            }
        }
    }

    @Test fun replacementSourceOpenFailureRequestsRecoveryAfterAcknowledgedSuspension() {
        val originalWaiting = CountDownLatch(1)
        val originalCanExit = CountDownLatch(1)
        fixture(false, shuttleSource = true, prepareSource = false, onShuttleTargetWait = {
            originalWaiting.countDown()
            check(originalCanExit.await(10, TimeUnit.SECONDS))
        }) { controller, recording ->
            val authority = RecordingScrubAuthority(RecordingScrubKey(7L, 3L), resumePlayback = true)
            val handoff = CountDownLatch(1)
            val recovery = CountDownLatch(1)
            var recoveries = 0
            PreviewBoundaryTrackShadow.maximumWrite = 3072

            try {
                controller.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording, .010, .91f,
                    onStarted = { authority.acknowledgePlaybackSuspended(); handoff.countDown() },
                    onFailureAfterStart = { recoveries++; recovery.countDown() },
                    fromSeconds = .010, untilSeconds = .070, ordinaryAuthority = authority)
                awaitMain(handoff)
                await(PreviewBoundaryTrackShadow.played, "original source opened and played")
                await(originalWaiting, "old worker parked away from source reads")
                // Remove only this fixture while its original worker is parked. The replacement must open it again.
                assertTrue(File(recording.id).delete())
                controller.updateShuttle(.040, -1f, .010, .070)
            } finally {
                originalCanExit.countDown()
            }
            awaitMain(recovery)
            await(PreviewBoundaryTrackShadow.released, "original track retired")
            drainMain()

            assertEquals(1, recoveries)
            assertEquals(1, PreviewBoundaryTrackShadow.single().events.count { it.first == "play" })
        }
    }

    @Test fun cleanupInterruptsEveryWorkerWithoutReplacingThePrimaryFailure() {
        val workers = listOf("first", "second").map { name ->
            name to Executors.newSingleThreadExecutor()
        }
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(2)
        val testCleanup = PreviewFixtureCleanup()
        try {
            workers.forEach { (_, worker) -> worker.execute {
                entered.countDown()
                try { release.await() } catch (_: InterruptedException) { interrupted.countDown() }
            } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val primary = AssertionError("original PCM oracle")
            val cleanup = PreviewFixtureCleanup().apply { record(primary) }
            assertTrue(cleanup.stopWorkers(workers, graceMillis = 25, rejoinMillis = 1_000))
            assertEquals(0L, interrupted.count)
            assertTrue(workers.all { it.second.isTerminated })
            assertSame(primary, assertThrows(AssertionError::class.java) { cleanup.throwIfFailed() })
            assertEquals("Both join timeouts must remain visible", 2, primary.suppressed.size)
            for ((name, _) in workers) assertTrue(primary.suppressed.any { it.message?.startsWith(name) == true })
        } catch (error: Throwable) {
            testCleanup.record(error)
        } finally {
            release.countDown()
            for ((_, worker) in workers) testCleanup.attempt {
                worker.shutdownNow()
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            }
        }
        testCleanup.throwIfFailed()
    }

    @Test fun cleanupRetainsOwnershipForLiveWorkersAndDiscardedCleanupTasks() {
        for (resistsInterrupt in listOf(false, true)) {
            val worker = Executors.newSingleThreadExecutor()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val queuedCleanupRan = CountDownLatch(1)
            val testCleanup = PreviewFixtureCleanup()
            try {
                worker.execute {
                    entered.countDown()
                    var waiting = true
                    while (waiting) {
                        try { release.await(); waiting = false }
                        catch (_: InterruptedException) {
                            interrupted.countDown()
                            if (!resistsInterrupt) waiting = false
                        }
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                if (!resistsInterrupt) worker.execute { queuedCleanupRan.countDown() }
                val cleanup = PreviewFixtureCleanup()
                assertFalse(cleanup.stopWorkers(listOf("owned" to worker),
                    graceMillis = 25, rejoinMillis = 1_000))
                assertTrue("Fallback must reach the real worker", interrupted.await(5, TimeUnit.SECONDS))
                assertEquals(1L, queuedCleanupRan.count)
                assertEquals(!resistsInterrupt, worker.isTerminated)
                val failure = checkNotNull(cleanup.failure)
                val reason = if (resistsInterrupt) "survived bounded interrupt/rejoin" else "discarded 1 queued cleanup tasks"
                assertTrue(failure.suppressed.any { it.message?.contains(reason) == true })
            } catch (error: Throwable) {
                testCleanup.record(error)
            } finally {
                // The negative control has a separate exit gate; it never leaves its real
                // interrupt-resistant worker running after this test finishes.
                release.countDown()
                testCleanup.attempt {
                    worker.shutdownNow()
                    assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
                }
            }
            testCleanup.throwIfFailed()
        }
    }

    private fun fixture(
        blockFirstWrite: Boolean, acquiredOnlyCleanup: Boolean = false, shuttleSource: Boolean = false,
        shuttleClock: () -> Long = { 0L }, prepareSource: Boolean = true,
        onShuttleTargetWait: ((Float) -> Unit)? = null,
        shuttleSampleRate: Int = 96_000,
        rejectedSessionId: Int? = null,
        sourceWriter: ((File) -> Int)? = null,
        test: (TimelineAudioPreviewController, RecordingEntity) -> Unit,
    ) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        JournalHostIoShadow.reset()
        val root = Files.createTempDirectory("preview-track-boundary-")
        val cleanupFailures = mutableListOf<Throwable>()
        var controller: TimelineAudioPreviewController? = null
        var trackFixtureStarted = false
        val cleanup = PreviewFixtureCleanup()
        try {
            ServiceStateOsShadow.fixtureRoot = root
            PreviewBoundaryTrackShadow.reset(blockFirstWrite)
            PreviewBoundaryTrackShadow.rejectedSessionId = rejectedSessionId
            trackFixtureStarted = true
            ShadowAudioTrack.setMinBufferSize(256)
            val source = root.resolve("source.wav").toFile()
            val sourceDurationMillis = sourceWriter?.invoke(source) ?: run {
                writeWav(source, shuttleSource, shuttleSampleRate)
                if (shuttleSource) 80 else 10
            }
            val recording = RecordingEntity(id = source.absolutePath, displayName = source.name, mimeType = "audio/wav",
                startedAtMillis = 1L, durationMillis = sourceDurationMillis.toLong(), sizeBytes = source.length(), codecSummary = "PCM",
                storageType = RecordingStorageType.FILE, directoryId = root.toString(), fileIdentity = resolveFileIdentity(source),
                createdAtMillis = 1L, lastSeenAtMillis = 1L)
            val owner = TimelineAudioPreviewController(onTrackReleaseFailure = {
                synchronized(cleanupFailures) { cleanupFailures += it }
            }, shuttleNowNanos = shuttleClock, onShuttleTargetWait = onShuttleTargetWait).also { controller = it }
            if (prepareSource) {
                val prepared = CountDownLatch(1)
                val errors = mutableListOf<Throwable>()
                owner.prepareRecording(RuntimeEnvironment.getApplication(), recording,
                    { assertEquals(sourceDurationMillis, it); prepared.countDown() }, { errors += it; prepared.countDown() },
                    { synchronized(cleanupFailures) { cleanupFailures += it } })
                awaitMain(prepared)
                assertTrue(errors.toString(), errors.isEmpty())
            }
            test(owner, recording)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (trackFixtureStarted) {
                cleanup.attempt { PreviewBoundaryTrackShadow.allowWriteReturn.countDown() }
                cleanup.attempt { PreviewBoundaryTrackShadow.allowResizeReturn.countDown() }
            }
            var ownersDrained = true
            controller?.let { owner ->
                if (!cleanup.attempt { owner.close() }) ownersDrained = false
                // Always attempt every worker, even when close or an earlier join failed.
                if (!cleanup.stopWorkers(owner)) ownersDrained = false
            }
            if (!cleanup.attempt { drainMain() }) ownersDrained = false
            synchronized(cleanupFailures) {
                cleanupFailures.forEach(cleanup::record)
                if (cleanupFailures.isNotEmpty()) ownersDrained = false
            }
            if (ownersDrained) {
                for (track in PreviewBoundaryTrackShadow.instances()) {
                    if (!cleanup.attempt {
                        if (acquiredOnlyCleanup || track.platformTrack.audioSessionId == rejectedSessionId) {
                            assertAcquiredReleaseOnce(track)
                        } else assertTerminalOnce(track)
                    }) ownersDrained = false
                }
            }
            if (ownersDrained) {
                if (!cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }) ownersDrained = false
            }
            if (ownersDrained) {
                ServiceStateOsShadow.fixtureRoot = null
                // Keep failed-test evidence, but never unlink a live worker's files.
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else {
                cleanup.record(AssertionError("Preview cleanup retained ownership and files at $root"))
            }
        }
        cleanup.throwIfFailed()
    }

    private fun awaitWorkers(controller: TimelineAudioPreviewController) {
        // This is an in-test observation. The fixture's terminal owner performs fallback;
        // keeping it there prevents a discarded cleanup task losing its ownership record.
        val cleanup = PreviewFixtureCleanup()
        for (name in listOf("executor", "controlExecutor", "releaseExecutor")) cleanup.attempt {
            val worker = TimelineAudioPreviewController::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(controller) as ExecutorService
            assertTrue("$name did not terminate", worker.awaitTermination(5, TimeUnit.SECONDS))
        }
        cleanup.throwIfFailed()
    }

    private fun assertAcquiredReleaseOnce(track: PreviewBoundaryTrackShadow) {
        assertEquals(listOf("release"), track.events.map { it.first })
        assertNotEquals("Acquired release must stay off test/main caller", Thread.currentThread().name, track.events.single().second)
    }

    private fun assertTerminalOnce(track: PreviewBoundaryTrackShadow) {
        for (name in listOf("pause", "flush", "release")) {
            val events = track.events.filter { it.first == name }
            assertEquals(name, 1, events.size)
            assertNotEquals("$name must stay off test/main caller", Thread.currentThread().name, events.single().second)
        }
    }

    private fun await(latch: CountDownLatch, label: String) = assertTrue(label, latch.await(10, TimeUnit.SECONDS))
    private fun drainMain() = shadowOf(Looper.getMainLooper()).idle()
    private fun awaitMain(latch: CountDownLatch) {
        val deadline = HostTestDeadline(10_000)
        while (latch.count != 0L && deadline.hasTimeLeft()) {
            drainMain()
            latch.await(5, TimeUnit.MILLISECONDS)
        }
        assertEquals("main callback", 0L, latch.count)
    }

    private fun expectedSelection(): ByteArray = ByteBuffer.allocate(288).order(ByteOrder.LITTLE_ENDIAN).apply {
        for (frame in 96 until 240) putShort((frame - 168).toShort())
    }.array()

    private fun shuttleFixtureSample(frame: Int): Int = if (frame in 960 until 6720) 500 + frame % 2_000 else 30_000

    private fun writeWav(file: File, shuttleSource: Boolean, shuttleSampleRate: Int) {
        val rate = if (shuttleSource) shuttleSampleRate else 48_000
        val frames = rate * (if (shuttleSource) 80 else 10) / 1000
        val payload = frames * 2
        val buffer = ByteBuffer.allocate(44 + payload).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(text: String) { text.forEach { buffer.put(it.code.toByte()) } }
        tag("RIFF"); buffer.putInt(36 + payload); tag("WAVE"); tag("fmt "); buffer.putInt(16)
        buffer.putShort(1); buffer.putShort(1); buffer.putInt(rate); buffer.putInt(rate * 2)
        buffer.putShort(2); buffer.putShort(16); tag("data"); buffer.putInt(payload)
        for (frame in 0 until frames) {
            val sample = if (shuttleSource) shuttleFixtureSample(frame)
                else if (frame in 96 until 240) frame - 168 else 30_000
            buffer.putShort(sample.toShort())
        }
        file.writeBytes(buffer.array())
    }
}

/** Test-only terminal ownership: a successful fallback still reports the original timeout. */
internal class PreviewFixtureCleanup {
    var failure: Throwable? = null
        private set

    fun record(error: Throwable) {
        val primary = failure
        if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
    }

    fun attempt(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (error: Throwable) {
        record(error)
        false
    }

    fun throwIfFailed() { failure?.let { throw it } }

    fun stopWorkers(controller: TimelineAudioPreviewController): Boolean {
        val workers = mutableListOf<Pair<String, ExecutorService>>()
        var allFound = true
        for (name in listOf("executor", "controlExecutor", "releaseExecutor")) {
            if (!attempt {
                val worker = TimelineAudioPreviewController::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.get(controller) as ExecutorService
                workers += name to worker
            }) allFound = false
        }
        val drained = stopWorkers(workers)
        return allFound && drained
    }

    fun stopWorkers(workers: List<Pair<String, ExecutorService>>,
                    graceMillis: Long = 5_000, rejoinMillis: Long = 5_000): Boolean {
        var drained = true
        var restoreInterrupt = Thread.interrupted()
        if (restoreInterrupt) record(InterruptedException("Fixture cleanup began interrupted"))
        fun await(worker: ExecutorService, millis: Long): Boolean = try {
            worker.awaitTermination(millis, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            restoreInterrupt = true
            record(error)
            false
        } catch (error: Throwable) {
            record(error)
            false
        }
        try {
            // Keep downstream cleanup queues alive until their upstream producer finishes.
            for ((name, worker) in workers) {
                if (!attempt { worker.shutdown() }) drained = false
                if (!await(worker, graceMillis)) {
                    record(AssertionError("$name did not terminate within ${graceMillis}ms; interrupting"))
                    if (!attempt {
                        val dropped = worker.shutdownNow()
                        if (dropped.isNotEmpty()) {
                            // A removed close/release task is lost ownership, even if no thread survives.
                            drained = false
                            record(AssertionError("$name discarded ${dropped.size} queued cleanup tasks"))
                        }
                    }) drained = false
                    if (!await(worker, rejoinMillis)) {
                        drained = false
                        record(AssertionError("$name survived bounded interrupt/rejoin; retain fixture ownership"))
                    }
                }
                if (!worker.isTerminated) drained = false
            }
        } finally {
            if (restoreInterrupt) Thread.currentThread().interrupt()
        }
        return drained
    }
}

/** Only the platform sink is simulated; inherited Robolectric native_setup builds the real AudioTrack API owner. */
@Implements(AudioTrack::class)
class PreviewBoundaryTrackShadow : ShadowAudioTrack() {
    @RealObject lateinit var platformTrack: AudioTrack
    fun formatRate(): Int = platformTrack.sampleRate
    fun formatChannels(): Int = platformTrack.channelCount
    fun formatEncoding(): Int = platformTrack.audioFormat
    private val sink = ByteArrayOutputStream()
    private val recorded = mutableListOf<Pair<String, String>>()
    private var started = false
    val events: List<Pair<String, String>> get() = synchronized(this) { recorded.toList() }
    fun acceptedBytes(): ByteArray = synchronized(this) { sink.toByteArray() }
    private fun event(name: String) = synchronized(this) { recorded += name to Thread.currentThread().name }

    @Implementation fun setStartThresholdInFrames(value: Int): Int {
        check(value == 1)
        synchronized(tracks) { if (!tracks.contains(this)) tracks += this }
        return if (platformTrack.audioSessionId == rejectedSessionId) 0 else thresholdResult
    }
    @Implementation fun setVolume(value: Float): Int {
        check(value == expectedVolume)
        synchronized(tracks) { if (!tracks.contains(this)) tracks += this }
        return AudioTrack.SUCCESS
    }
    @Implementation fun setBufferSizeInFrames(value: Int): Int {
        event("resize")
        resizeEntered.countDown()
        check(allowResizeReturn.await(10, TimeUnit.SECONDS))
        event("resize-return:$value")
        return value
    }
    @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
        check(size > 0 && offset >= 0 && offset + size <= bytes.size && size % 2 == 0)
        check(mode == AudioTrack.WRITE_BLOCKING || mode == AudioTrack.WRITE_NON_BLOCKING)
        event("write")
        if (failWriteAt > 0 && events.count { it.first == "write" } == failWriteAt &&
            (failTrackNumber == 0 || synchronized(tracks) { tracks.indexOf(this) + 1 == failTrackNumber })
        ) return AudioTrack.ERROR_BAD_VALUE
        writeEntered.countDown()
        if (blockFirst && events.count { it.first == "write" } == 1) check(allowWriteReturn.await(10, TimeUnit.SECONDS))
        val accepted = minOf(size, maximumWrite)
        val total = synchronized(this) { sink.write(bytes, offset, accepted); sink.size() }
        if (total >= firstByteTarget) firstBodyAccepted.countDown()
        if (total >= secondByteTarget) secondBodyAccepted.countDown()
        return accepted
    }
    @Implementation override fun play() { synchronized(this) { started = true }; event("play"); played.countDown() }
    @Implementation fun pause() { event("pause") }
    @Implementation override fun flush() { event("flush"); quiet.countDown() }
    @Implementation fun release() { event("release"); released.countDown() }
    @Implementation override fun getPlaybackHeadPosition(): Int = synchronized(this) { if (started) sink.size() / (2 * platformTrack.channelCount) else 0 }

    companion object {
        private val tracks = mutableListOf<PreviewBoundaryTrackShadow>()
        private var blockFirst = false
        @Volatile var expectedVolume = 1f
        @Volatile var maximumWrite = 34
        @Volatile var firstByteTarget = Int.MAX_VALUE
        @Volatile var secondByteTarget = Int.MAX_VALUE
        lateinit var firstBodyAccepted: CountDownLatch
        lateinit var secondBodyAccepted: CountDownLatch
        lateinit var played: CountDownLatch
        @Volatile var failWriteAt = 0
        @Volatile var failTrackNumber = 0
        @Volatile var thresholdResult = 1
        @Volatile var rejectedSessionId: Int? = null
        lateinit var writeEntered: CountDownLatch
        lateinit var allowWriteReturn: CountDownLatch
        lateinit var resizeEntered: CountDownLatch
        lateinit var allowResizeReturn: CountDownLatch
        lateinit var quiet: CountDownLatch
        lateinit var released: CountDownLatch
        fun single(): PreviewBoundaryTrackShadow = synchronized(tracks) { tracks.single() }
        fun instances(): List<PreviewBoundaryTrackShadow> = synchronized(tracks) { tracks.toList() }
        fun reset(block: Boolean) {
            synchronized(tracks) { tracks.clear() }
            blockFirst = block
            expectedVolume = 1f; maximumWrite = 34
            firstByteTarget = Int.MAX_VALUE; secondByteTarget = Int.MAX_VALUE
            firstBodyAccepted = CountDownLatch(1); secondBodyAccepted = CountDownLatch(1)
            played = CountDownLatch(1)
            failWriteAt = 0
            failTrackNumber = 0
            thresholdResult = 1
            rejectedSessionId = null
            writeEntered = CountDownLatch(1); allowWriteReturn = CountDownLatch(1)
            resizeEntered = CountDownLatch(1); allowResizeReturn = CountDownLatch(0)
            quiet = CountDownLatch(1); released = CountDownLatch(1)
        }
    }
}
