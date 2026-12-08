package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.runCleanupReportingException
import java.io.IOException
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ShuttleAudioIntegrityTest {
    @Test
    fun shuttleSourceCloseFailure_isReportedWithoutEscapingCleanup() {
        val expected = IOException("close failed")
        var observed: Exception? = null

        runCleanupReportingException(
            cleanup = { throw expected },
            onFailure = { observed = it },
        )

        assertSame(expected, observed)
    }

    @Test
    fun shuttleSourceCloseReporterFailure_cannotEscapeCleanup() {
        runCleanupReportingException(
            cleanup = { throw IOException("close failed") },
            onFailure = { throw IllegalStateException("report failed") },
        )
    }

    @Test
    fun previewExecutorRejection_isALifecycleNoOpInsteadOfCallerCrash() {
        var ran = false
        val direct = java.util.concurrent.Executor { task -> task.run() }
        assertTrue(executeIfAccepted(direct, Runnable { ran = true }))
        assertTrue(ran)

        val rejecting = java.util.concurrent.Executor {
            throw java.util.concurrent.RejectedExecutionException("closed")
        }
        assertFalse(executeIfAccepted(rejecting, Runnable { error("must not run") }))
    }

    @Test
    fun previewDrainWatchdogRequiresContinuousStall() {
        assertFalse(previewPlaybackDrainStalled(1_000L, 2_999L, 2_000L))
        assertTrue(previewPlaybackDrainStalled(1_000L, 3_000L, 2_000L))
        assertFalse(previewPlaybackDrainStalled(3_000L, 2_000L, 2_000L))
    }

    @Test
    fun playbackHeadCounterExtendsUnsignedWraps() {
        val counter = PlaybackHeadFrameCounter()
        assertEquals(0L, counter.update(0))
        assertEquals(2_147_483_647L, counter.update(Int.MAX_VALUE))
        assertEquals(2_147_483_648L, counter.update(Int.MIN_VALUE))
        assertEquals(4_294_967_295L, counter.update(-1))
        assertEquals(4_294_967_301L, counter.update(5))
    }

    @Test
    fun shuttlePositionSanitizesInvalidInputWithoutUsingCatalogDuration() {
        assertEquals(12.5, sanitizedShuttlePositionSeconds(12.5), 0.0)
        assertEquals(0.0, sanitizedShuttlePositionSeconds(-4.0), 0.0)
        assertEquals(0.0, sanitizedShuttlePositionSeconds(Double.NaN), 0.0)
        assertEquals(0.0, sanitizedShuttlePositionSeconds(Double.POSITIVE_INFINITY), 0.0)
    }

    @Test
    fun shuttleSourceHeadUsesOutputHopWithoutRepeatingSlowGrains() {
        val first = nextShuttleSourceAnchorSeconds(null, 10.0, 1f)
        assertEquals(10.0, first!!, 0.000001)

        // A 10 ms target move is below the 16 ms output hop, so replaying would mostly
        // duplicate the previous grain. The audio thread waits instead.
        assertEquals(null, nextShuttleSourceAnchorSeconds(first, 10.010, 1f))
        assertEquals(10.016, nextShuttleSourceAnchorSeconds(first, 10.016, 1f)!!, 0.000001)
        assertEquals(10.016, nextShuttleSourceAnchorSeconds(first, 10.016, 0.5f)!!, 0.000001)

        // Small catch-up errors use bounded hops, but large errors re-anchor instead of
        // allowing audible position to trail a fast long-timeline gesture indefinitely.
        assertEquals(10.032, nextShuttleSourceAnchorSeconds(first, 10.05, 2f)!!, 0.000001)
        assertFalse(shuttleSourceRequiresReanchor(first, 10.05, 2f))
        assertTrue(shuttleSourceRequiresReanchor(first, 11.0, 8f))
        assertTrue(shuttleSourceRequiresReanchor(first, 9.0, -1f))
        assertEquals(11.0, nextShuttleSourceAnchorSeconds(first, 11.0, 8f)!!, 0.000001)
        assertEquals(9.0, nextShuttleSourceAnchorSeconds(first, 9.0, -1f)!!, 0.000001)
        assertEquals(null, nextShuttleSourceAnchorSeconds(first, 10.0, 0f))
    }

    @Test
    fun cachedShuttleSlicesKeepOverlapSampleAligned() {
        fun pcm(samples: IntRange): ByteArray = ByteArray(samples.count() * 2).also { bytes ->
            samples.forEachIndexed { index, sample ->
                bytes[index * 2] = (sample and 0xff).toByte()
                bytes[index * 2 + 1] = ((sample ushr 8) and 0xff).toByte()
            }
        }

        val source = pcm(0..199)
        val first = decode(sliceShuttlePcm16(source, 10.0, 10.032, 10.072, 1_000))
        val second = decode(sliceShuttlePcm16(source, 10.0, 10.064, 10.104, 1_000))
        assertEquals(40, first.size)
        assertEquals(40, second.size)
        assertEquals(first.takeLast(8), second.take(8))
        assertEquals((32..71).toList(), first)
        assertEquals((64..103).toList(), second)
    }

    @Test
    fun shortBoundaryGrainGetsSymmetricWindow() {
        val windowed = decode(windowShuttlePcm16(pcm(1000, 1000, 1000, 1000, 1000, 1000), 3))
        assertEquals(6, windowed.size)
        assertEquals(0, windowed[0])
        assertTrue(windowed[0] < windowed[1])
        assertEquals(1000, windowed[2])
        assertEquals(1000, windowed[3])
        assertTrue(windowed[4] > windowed[5])
        assertEquals(0, windowed[5])
        assertEquals(windowed[0], windowed[5])
        assertEquals(windowed[1], windowed[4])
    }

    @Test
    fun sparseShuttleTailFadesToZeroWithoutChangingFrameCount() {
        val faded = decode(fadeOutShuttlePcm16(pcm(1000, 1000, 1000, 1000, 1000)))
        assertEquals(5, faded.size)
        assertEquals(1000, faded.first())
        assertEquals(0, faded.last())
        assertTrue(faded.zipWithNext().all { (left, right) -> left >= right })
    }

    @Test
    fun shuttlePcmSpeedsAudibleGrainsAndPreservesDirection() {
        val source = pcm(100, 200, 300, 400, 500, 600, 700, 800)
        assertEquals(
            listOf(100, 200, 300, 400, 500, 600, 700, 800),
            decode(transformShuttlePcm16(source, 1f)),
        )
        assertEquals(
            listOf(800, 700, 600, 500, 400, 300, 200, 100),
            decode(transformShuttlePcm16(source, -1f)),
        )

        val longRamp = pcm(*IntArray(32) { 100 + it * 100 })
        val twice = transformShuttlePcm16(longRamp, 2f)
        assertEquals(30, twice.size / 2)
        val forward = decode(twice)
        // Decimation filters the ramp's extended edges; direction and alignment
        // survive, but accelerated endpoint samples need not equal the originals.
        assertTrue(forward.first() in 100 until 200)
        assertTrue(forward.last() in 3101..3200)
        assertTrue(forward.zipWithNext().all { (left, right) -> left < right })
        val reverseTwice = transformShuttlePcm16(longRamp, -2f)
        assertEquals(30, reverseTwice.size / 2)
        assertEquals(forward.reversed(), decode(reverseTwice))
        val eightTimes = transformShuttlePcm16(longRamp, 8f)
        assertEquals(27, eightTimes.size / 2)
        assertTrue(shuttleAudibleSpeed(2f) in 1.04f..1.08f)
        assertTrue(shuttleAudibleSpeed(8f) in 1.14f..1.25f)
        assertEquals(shuttleAudibleSpeed(2f), shuttleAudibleSpeed(-2f), 0f)
        assertEquals(shuttleAudibleSpeed(8f), shuttleAudibleSpeed(-8f), 0f)
        assertTrue(shuttleAudibleSpeed(4_096f) in 1.5f..2f)
        assertEquals(3f, shuttleAudibleSpeed(Float.MAX_VALUE), 0f)
        assertEquals(1f, shuttleAudibleSpeed(0.2f), 0f)
        assertEquals(0.024, shuttleSourceGrainSeconds(1f), 0.000001)
        assertEquals(0.02832, shuttleSourceGrainSeconds(8f), 0.000001)
    }

    @Test
    fun shuttleDecimationKeepsAudiblePassbandAndRejectsAliasingInBothDirections() {
        val amplitude = 16_000
        fun tone(cyclesPerFrame: Double): ByteArray = ByteArray(2_048 * 2).also { bytes ->
            repeat(bytes.size / 2) { frame ->
                val sample = (amplitude * sin(2 * PI * cyclesPerFrame * frame)).roundToInt()
                bytes[frame * 2] = (sample and 0xff).toByte()
                bytes[frame * 2 + 1] = ((sample ushr 8) and 0xff).toByte()
            }
        }
        fun normalizedRms(bytes: ByteArray): Double {
            // Exclude finite-grain edge extension from the steady-state measurement.
            val frames = 128 until bytes.size / 2 - 128
            val energy = frames.sumOf { frame ->
                val sample = ((bytes[frame * 2 + 1].toInt() shl 8) or
                    (bytes[frame * 2].toInt() and 0xff)).toShort().toDouble() / amplitude
                sample * sample
            }
            return sqrt(energy / frames.count())
        }
        for (rate in listOf(8f, -8f)) {
            // The audible pitch must retain this tone; filtering at the 8x
            // transport speed instead would incorrectly remove it.
            val passband = normalizedRms(transformShuttlePcm16(tone(0.2), rate))
            assertEquals("$rate shuttle passband", 1.0 / sqrt(2.0), passband, 0.01)
            val rejected = normalizedRms(transformShuttlePcm16(tone(0.45), rate))
            assertTrue("$rate shuttle aliases with normalized RMS $rejected", rejected < 0.003)
        }
    }

    @Test
    fun shuttleCrossfadeBridgesDiscontinuousGrains() {
        val first = crossfadeShuttlePcm16(null, pcm(0, 0, 1000, 1000), overlapFrames = 2)
        assertEquals(listOf(0, 0), decode(first.output))
        assertEquals(listOf(1000, 1000), decode(first.tail))

        val second = crossfadeShuttlePcm16(first.tail, pcm(-1000, -1000, 0, 0), overlapFrames = 2)
        val mixed = decode(second.output)
        assertEquals(2, mixed.size)
        assertTrue(mixed[0] in 450..500)
        assertTrue(mixed[1] in -500..-450)
        assertEquals(listOf(0, 0), decode(second.tail))
    }

    @Test
    fun stereoShuttleReverseAndSliceKeepLeftRightFrameOrder() {
        val left = intArrayOf(100, 200, 300, 400, 500)
        val right = intArrayOf(-1000, -2000, -3000, -4000, -5000)
        val source = stereoPcm(left, right)
        val reverse = transformShuttlePcm16(source, -1f, channelCount = 2)
        assertEquals(left.reversed(), stereoChannel(reverse, 0))
        assertEquals(right.reversed(), stereoChannel(reverse, 1))
        val slice = sliceShuttlePcm16(source, 10.0, 10.001, 10.004, 1000, channelCount = 2)
        assertEquals(3 * 4, slice.size)
        assertEquals(listOf(200, 300, 400), stereoChannel(slice, 0))
        assertEquals(listOf(-2000, -3000, -4000), stereoChannel(slice, 1))
    }

    @Test
    fun stereoShuttleTransformsMatchIndependentMonoChannelsForTinyAndAcceleratedGrains() {
        for (frames in listOf(1, 2, 3, 8, 97)) {
            val left = IntArray(frames) { 1000 + it * 137 }
            val right = IntArray(frames) { -9000 + it * 73 }
            val source = stereoPcm(left, right)
            for (rate in listOf(-21f, -8f, -2f, -1f, 0f, 1f, 2f, 8f, 21f)) {
                val actual = transformShuttlePcm16(source, rate, channelCount = 2)
                val expectedLeft = transformShuttlePcm16(pcm(*left), rate)
                val expectedRight = transformShuttlePcm16(pcm(*right), rate)
                assertEquals("$frames frames at $rate", expectedLeft.size * 2, actual.size)
                assertEquals("left $frames frames at $rate", decode(expectedLeft), stereoChannel(actual, 0))
                assertEquals("right $frames frames at $rate", decode(expectedRight), stereoChannel(actual, 1))
            }
        }
    }

    @Test
    fun stereoShuttleWindowsAndFadesMatchIndependentMonoChannels() {
        for (frames in listOf(1, 2, 5, 11)) {
            val left = IntArray(frames) { 12000 - it * 311 }
            val right = IntArray(frames) { -3000 - it * 137 }
            val source = stereoPcm(left, right)
            for (edge in listOf(0, 1, 3, 20)) {
                val actual = windowShuttlePcm16(source, edge, channelCount = 2)
                assertEquals(frames * 4, actual.size)
                assertEquals(decode(windowShuttlePcm16(pcm(*left), edge)), stereoChannel(actual, 0))
                assertEquals(decode(windowShuttlePcm16(pcm(*right), edge)), stereoChannel(actual, 1))
            }
            val faded = fadeOutShuttlePcm16(source, channelCount = 2)
            assertEquals(frames * 4, faded.size)
            assertEquals(decode(fadeOutShuttlePcm16(pcm(*left))), stereoChannel(faded, 0))
            assertEquals(decode(fadeOutShuttlePcm16(pcm(*right))), stereoChannel(faded, 1))
        }
    }

    @Test
    fun oppositePolarityStereoSurvivesShuttleTransformAndOverlap() {
        val left = IntArray(2048) { frame ->
            val phase = frame % 128
            (if (phase < 64) phase - 32 else 96 - phase) * 400
        }
        val right = IntArray(left.size) { -left[it] }
        for (rate in listOf(-21f, -8f, -1f, 1f, 8f, 21f)) {
            val transformed = transformShuttlePcm16(stereoPcm(left, right), rate, channelCount = 2)
            val windowed = windowShuttlePcm16(transformed, 16, channelCount = 2)
            val first = crossfadeShuttlePcm16(null, windowed, 16, channelCount = 2)
            val next = crossfadeShuttlePcm16(first.tail, windowed, 16, channelCount = 2)
            for (output in listOf(transformed, windowed, first.output, next.output)) {
                for (channel in 0..1) {
                    val samples = stereoChannel(output, channel)
                    val rms = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)
                    assertTrue("channel $channel at $rate cancelled, RMS=$rms", rms > 1000.0)
                }
            }
        }
    }

    @Test
    fun shuttleTruncatedGrainMixesPendingTailFromMatchingStart() {
        for (reverse in listOf(false, true)) for (channels in 1..2) {
            val signal = IntArray(12) { frame -> if (reverse) 1_900 - frame * 100 else 800 + frame * 100 }
            fun interleaved(frames: Int) = pcm(*IntArray(frames * channels) { index ->
                if (index % channels == 0) signal[index / channels] else -signal[index / channels]
            })
            val result = crossfadeShuttlePcm16(interleaved(8), interleaved(12),
                overlapFrames = 4, channelCount = channels)
            assertEquals(decode(interleaved(8)), decode(result.output))
            assertEquals(decode(interleaved(12)).drop(8 * channels), decode(result.tail))
        }
    }

    @Test
    fun shuttleCompletedBoundaryCannotReemitPartialGrain() {
        for (rate in listOf(-21f, -2f, -1f, 1f, 2f, 21f)) {
            val forward = rate > 0
            val anchor = if (forward) 0.048 else 0.018
            val boundary = if (forward) 0.066 else 0.0
            val completed = shuttleAnchorAfterGrain(anchor, if (forward) anchor else 0.0,
                if (forward) boundary else anchor, 0.066, rate)
            assertEquals(boundary, completed, 0.0)
            repeat(8) { assertEquals(null, nextShuttleSourceAnchorSeconds(completed, boundary, rate)) }
            val interior = shuttleAnchorAfterGrain(0.032, 0.008, 0.056, 0.1, rate)
            assertEquals(0.032, interior, 0.0)
        }
    }

    @Test
    fun shuttleFullGrainOverlapMatchesSourceHopAtAllAudibleRates() {
        for (sampleRate in listOf(48_000, 96_000)) for (channels in 1..2) {
            val fullFrames = (0.024 * sampleRate).roundToInt()
            val overlap = (0.008 * sampleRate).roundToInt()
            val hop = (0.016 * sampleRate).roundToInt()
            for (rate in listOf(-21f, -8f, -2f, -1f, 1f, 2f, 8f, 21f)) {
                val sourceFrames = (shuttleSourceGrainSeconds(rate) * sampleRate).roundToInt()
                val transformed = transformShuttlePcm16(ByteArray(sourceFrames * channels * 2), rate, channels)
                val frames = transformed.size / (channels * 2)
                assertEquals("full grain at $sampleRate/$channels/$rate", fullFrames, frames)
                assertEquals(overlap, shuttleOverlapFrames(frames, overlap))
                assertEquals(hop, frames - shuttleOverlapFrames(frames, overlap))
            }
            for (frames in listOf(0, 1, 2, 3, 4, 7, hop, fullFrames - 2, fullFrames - 1, fullFrames)) {
                val tail = shuttleOverlapFrames(frames, overlap)
                assertTrue(tail in 0..overlap)
                if (frames > 0) assertTrue("boundary grain must retain a body", frames - tail > 0)
                if (frames > 2) assertTrue(tail > 0)
            }
        }
    }

    @Test
    fun shuttleContinuousOneTimesOutputPreservesAlignedSourceThroughBoundaries() {
        verifyContinuousShuttleSource(interleaveWaitingCommands = false)
    }

    @Test
    fun shuttleRepeatedAndSubHopCommandsPreserveContinuousSource() {
        verifyContinuousShuttleSource(interleaveWaitingCommands = true)
    }

    @Test
    fun shuttleWaitingRetainsOrdinaryOverlapButFinishesSparseAuditions() {
        val pending = pcm(100, 200, 300, 400, 500, 600, 700, 800)
        for (rate in listOf(-21f, -2f, -1f, 1f, 2f, 21f)) {
            var tail = pending
            val emitted = java.io.ByteArrayOutputStream()
            repeat(8) {
                if (shuttleWaitFinishesPendingTail(rate) && tail.isNotEmpty()) {
                    emitted.write(fadeOutShuttlePcm16(tail))
                    tail = ByteArray(0)
                }
            }
            assertSame("Ordinary waiting must preserve overlap at $rate", pending, tail)
            assertEquals(0, emitted.size())
        }
        for (rate in listOf(-0.99f, -0.25f, -0.02f, 0f, 0.02f, 0.25f, 0.99f)) {
            var tail = pending
            val emitted = java.io.ByteArrayOutputStream()
            repeat(8) {
                if (shuttleWaitFinishesPendingTail(rate) && tail.isNotEmpty()) {
                    emitted.write(fadeOutShuttlePcm16(tail))
                    tail = ByteArray(0)
                }
            }
            assertTrue("Sparse waiting must finish its tail at $rate", tail.isEmpty())
            assertEquals(pending.size, emitted.size())
            assertEquals(decode(fadeOutShuttlePcm16(pending)), decode(emitted.toByteArray()))
        }
    }

    private fun verifyContinuousShuttleSource(interleaveWaitingCommands: Boolean) {
        for (sampleRate in listOf(48_000, 96_000)) {
            val fullFrames = (0.024 * sampleRate).roundToInt()
            val hop = (0.016 * sampleRate).roundToInt()
            val overlap = (0.008 * sampleRate).roundToInt()
            val lengths = listOf(1, 2, 3, 7, fullFrames, hop * 3 + fullFrames,
                hop * 3 + fullFrames - 1, hop * 3 + fullFrames - 2,
                hop * 3 + (0.012 * sampleRate).roundToInt(),
                hop * 3 + (0.018 * sampleRate).roundToInt())
            for (channels in 1..2) for (reverse in listOf(false, true)) {
                for (tone in listOf(false, true)) for (frames in lengths) {
                    val label = "$sampleRate Hz/$channels channels/reverse=$reverse/tone=$tone/$frames frames/wait=$interleaveWaitingCommands"
                    val samples = IntArray(frames * channels) { index ->
                        val frame = index / channels
                        val signal = if (tone) (12_000 * sin(2 * PI * 250 * frame / sampleRate)).roundToInt()
                            else (frame * 37 % 24_001) - 12_000
                        if (index % channels == 0) signal else -signal
                    }
                    val source = pcm(*samples)
                    val duration = frames.toDouble() / sampleRate
                    val rate = if (reverse) -1f else 1f
                    val output = java.io.ByteArrayOutputStream()
                    var tail = ByteArray(0)
                    var previousAnchor: Double? = null
                    var firstOverlap = 0
                    var finalTailFrames = 0
                    var grains = 0
                    fun finishTail() {
                        if (tail.isNotEmpty()) {
                            finalTailFrames = tail.size / (channels * 2)
                            output.write(fadeOutShuttlePcm16(tail, channels))
                            tail = ByteArray(0)
                        }
                    }
                    // Drive the actual source-anchor, overlap and DSP helpers through a
                    // complete traversal, then continue sending the same endpoint.
                    val commandsPerHop = if (interleaveWaitingCommands) 8 else 1
                    for (command in 0..((frames / hop + 8) * commandsPerHop)) {
                        val step = command / commandsPerHop
                        // Same-target polls alternate with fresh quarter-hop positions,
                        // matching worker polls between faster UI updates.
                        val subHop = if (interleaveWaitingCommands) (command % commandsPerHop) / 2 * 0.25 else 0.0
                        val distance = (step + subHop) * hop / sampleRate
                        val target = if (reverse) (duration - distance).coerceAtLeast(0.0)
                            else distance.coerceAtMost(duration)
                        val anchor = nextShuttleSourceAnchorSeconds(previousAnchor, target, rate)
                        if (anchor == null) {
                            if (shuttleWaitFinishesPendingTail(rate)) finishTail()
                            continue
                        }
                        val span = shuttleSourceGrainSeconds(rate)
                        val start = if (reverse) (anchor - span).coerceAtLeast(0.0) else anchor
                        val end = if (reverse) anchor else (anchor + span).coerceAtMost(duration)
                        assertTrue("$label must not replay an exhausted endpoint", end > start)
                        val grain = transformShuttlePcm16(
                            sliceShuttlePcm16(source, 0.0, start, end, sampleRate, channels), rate, channels,
                        )
                        val grainFrames = grain.size / (channels * 2)
                        val completed = shuttleAnchorAfterGrain(anchor, start, end, duration, rate)
                        if (grainFrames <= 2) {
                            finishTail()
                            output.write(windowShuttlePcm16(grain, grainFrames / 2, channels))
                        } else {
                            val grainOverlap = shuttleOverlapFrames(grainFrames, overlap)
                            if (grains == 0) firstOverlap = grainOverlap
                            val blended = crossfadeShuttlePcm16(tail, grain, grainOverlap, channels)
                            output.write(blended.output)
                            tail = blended.tail
                            if (completed != anchor) finishTail()
                        }
                        previousAnchor = completed
                        grains++
                    }
                    finishTail()
                    val actual = decode(output.toByteArray())
                    assertEquals("$label complete sample count", samples.size, actual.size)
                    // The oracle is the original continuous signal, with only the
                    // intentional first/last envelopes. No grain crossfade is modeled.
                    for (frame in 0 until frames) for (channel in 0 until channels) {
                        val sourceFrame = if (reverse) frames - 1 - frame else frame
                        var expected = samples[sourceFrame * channels + channel]
                        if (frames == 2) expected = 0
                        if (frame < firstOverlap) {
                            val t = (frame + 1).toFloat() / (firstOverlap + 1).toFloat()
                            expected = (expected * t * t * (3f - 2f * t)).roundToInt()
                        }
                        if (finalTailFrames > 0 && frame >= frames - finalTailFrames) {
                            val t = if (finalTailFrames == 1) 1f
                                else (frame - (frames - finalTailFrames)).toFloat() / (finalTailFrames - 1)
                            expected = (expected * (1f - t * t * (3f - 2f * t))).roundToInt()
                        }
                        val actualSample = actual[frame * channels + channel]
                        if (kotlin.math.abs(expected - actualSample) > 1) {
                            assertEquals("$label frame=$frame channel=$channel", expected, actualSample)
                        }
                    }
                }
            }
        }
    }

    private fun stereoPcm(left: IntArray, right: IntArray): ByteArray {
        require(left.size == right.size)
        return pcm(*IntArray(left.size * 2) { index ->
            if (index % 2 == 0) left[index / 2] else right[index / 2]
        })
    }

    private fun stereoChannel(bytes: ByteArray, channel: Int): List<Int> =
        decode(bytes).filterIndexed { index, _ -> index % 2 == channel }

    private fun pcm(vararg samples: Int): ByteArray = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { index, sample ->
            bytes[index * 2] = (sample and 0xff).toByte()
            bytes[index * 2 + 1] = ((sample ushr 8) and 0xff).toByte()
        }
    }

    private fun decode(bytes: ByteArray): List<Int> = (0 until bytes.size / 2).map { index ->
        (((bytes[index * 2 + 1].toInt() shl 8) or (bytes[index * 2].toInt() and 0xff))).toShort().toInt()
    }
}
