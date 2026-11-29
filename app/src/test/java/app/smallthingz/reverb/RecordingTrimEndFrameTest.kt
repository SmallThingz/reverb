package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecordingTrimEndFrameTest {
    @Test fun displayedEndPreservesFractionalTailsAndTinySourcesInSavePlaybackAndShuttle() {
        for (rate in listOf(44_100, 48_000)) {
            for (frames in listOf(1L, 17L, 400L, 44_145L, 48_001L)) {
                val layout = layout(rate, frames)
                val displayedEnd = (layout.durationSeconds * 1_000.0).toLong().coerceAtLeast(1L)
                for (rounding in RecordingFrameRounding.entries) {
                    val end = recordingTrimEndFrame(displayedEnd, rate, frames, rounding)
                    assertEquals(frames, end)
                    val expected = PcmPreviewFrameRange(0, frames)
                    assertEquals(expected, previewFrameRange(0, displayedEnd.toInt(), rate, frames, rounding,
                        useDisplayedEnd = true))
                    val shuttleEnd = recordingTrimEndSeconds(displayedEnd / 1_000.0, rate, frames)
                    assertEquals(expected, recordingShuttleFrameRange(0.0, shuttleEnd, rate, frames, rounding))
                }
                for (format in ExportFormat.entries) {
                    val plan = withAdmittedRecordingConversion(layout, format, 0L, displayedEnd,
                        useDisplayedEnd = true) { it }
                    assertEquals(0L, plan.firstFrame)
                    assertEquals(frames, plan.frameCount)
                }
            }
        }
    }

    @Test fun oddRateNonzeroSelectionsDistinguishDisplayedEofFromInteriorAndLiteralTime() {
        // Independently tabulated [7ms, 19ms), with a displayed 20ms EOF.
        // Each pair is floor/nearest; no production rounding helper supplies the oracle.
        data class Case(val rate: Int, val frames: Long, val first: List<Long>,
                        val interiorEnd: List<Long>, val literalEnd: List<Long>)
        val cases = listOf(
            Case(11_025, 221, listOf(77, 77), listOf(209, 209), listOf(220, 221)),
            Case(22_051, 445, listOf(154, 154), listOf(418, 419), listOf(441, 441)),
            Case(44_117, 883, listOf(308, 309), listOf(838, 838), listOf(882, 882)),
        )
        for (case in cases) {
            for ((index, rounding) in RecordingFrameRounding.entries.withIndex()) {
                val first = case.first[index]
                val interior = PcmPreviewFrameRange(first, case.interiorEnd[index])
                assertEquals(case.frames, recordingTrimEndFrame(20, case.rate, case.frames, rounding))
                assertEquals(interior, previewFrameRange(7, 19, case.rate, case.frames, rounding,
                    useDisplayedEnd = true))
                assertEquals(PcmPreviewFrameRange(first, case.frames),
                    previewFrameRange(7, 20, case.rate, case.frames, rounding, useDisplayedEnd = true))
                assertEquals(PcmPreviewFrameRange(first, case.literalEnd[index]),
                    previewFrameRange(7, 20, case.rate, case.frames, rounding))
                assertEquals(interior, recordingShuttleFrameRange(.007,
                    recordingTrimEndSeconds(.019, case.rate, case.frames), case.rate, case.frames, rounding))
                assertEquals(PcmPreviewFrameRange(first, case.frames), recordingShuttleFrameRange(.007,
                    recordingTrimEndSeconds(.020, case.rate, case.frames), case.rate, case.frames, rounding))
            }
            for (channels in 1..2) for (sampleFormat in PcmSampleFormat.entries) for (format in ExportFormat.entries) {
                val layout = WavPcmLayout(case.rate, channels, sampleFormat, 13L,
                    case.frames * channels * sampleFormat.bytesPerSample)
                val expectedCount = case.frames - case.first[0]
                var acquisitions = 0
                assertThrows(RecordingOutputCapacityException::class.java) {
                    withAdmittedRecordingConversion(layout, format, 7L, 20L,
                        maximumOutputFrames = expectedCount - 1, useDisplayedEnd = true) { acquisitions++ }
                }
                assertEquals("Over-capacity EOF must reject before acquiring output", 0, acquisitions)
                val tail = withAdmittedRecordingConversion(layout, format, 7L, 20L,
                    maximumOutputFrames = expectedCount, useDisplayedEnd = true) { acquisitions++; it }
                assertEquals(1, acquisitions)
                assertEquals(case.first[0], tail.firstFrame)
                assertEquals(expectedCount, tail.frameCount)
                assertEquals(if (format == ExportFormat.FLAC) PcmSampleFormat.PCM_16 else sampleFormat,
                    tail.sampleFormat)
                val interior = withAdmittedRecordingConversion(layout, format, 7L, 19L,
                    useDisplayedEnd = true) { it }
                assertEquals(case.first[0], interior.firstFrame)
                assertEquals(case.interiorEnd[0] - case.first[0], interior.frameCount)
                val literal = withAdmittedRecordingConversion(layout, format, 7L, 20L) { it }
                assertEquals(case.first[0], literal.firstFrame)
                assertEquals(case.literalEnd[0] - case.first[0], literal.frameCount)
            }
        }
    }

    @Test fun defaultCapacityUsesContainerAndOutputGeometryBeforeAcquisition() {
        for (channels in 1..2) for (sampleFormat in PcmSampleFormat.entries) for (format in ExportFormat.entries) {
            // RIFF ChunkSize excludes 8 bytes; PCM headers are 44 bytes, float headers 58.
            // The payload must be even after padding. FLAC STREAMINFO has a 36-bit frame count.
            val maximum = if (format == ExportFormat.FLAC) (1L shl 36) - 1 else {
                val headerBytes = if (sampleFormat == PcmSampleFormat.PCM_FLOAT) 58 else 44
                val evenPayload = ((1L shl 32) - 1 + 8 - headerBytes) / 2 * 2
                evenPayload / (channels * sampleFormat.bytesPerSample)
            }
            val frames = maximum + 155 // A 7ms prefix at 22051Hz is exactly 154 whole frames.
            val layout = WavPcmLayout(22_051, channels, sampleFormat, 13,
                frames * channels * sampleFormat.bytesPerSample)
            var acquisitions = 0
            assertThrows(RecordingOutputCapacityException::class.java) {
                withAdmittedRecordingConversion(layout, format, 7L, null) { acquisitions++ }
            }
            assertEquals(0, acquisitions)
            val atLimit = withAdmittedRecordingFrameRange(layout, format, 154, maximum) { acquisitions++; it }
            assertEquals(1, acquisitions)
            assertEquals(maximum, atLimit.frameCount)
        }
    }

    @Test fun explicitTimedConversionAndCapacityAdmissionRemainExact() {
        for ((rate, frames, endMillis, literalFrames) in listOf(
            listOf(44_100L, 44_145L, 1_001L, 44_144L),
            listOf(48_000L, 48_001L, 1_000L, 48_000L),
        )) for (format in ExportFormat.entries) {
            val layout = layout(rate.toInt(), frames)
            // The same endpoint is a literal timed subrange unless the trim UI explicitly opts in.
            val explicit = withAdmittedRecordingConversion(layout, format, 0L, endMillis) { it }
            assertEquals(literalFrames, explicit.frameCount)
            assertEquals(literalFrames, previewFrameRange(0, endMillis.toInt(), rate.toInt(), frames).frameCount)
            assertThrows(RecordingOutputCapacityException::class.java) {
                withAdmittedRecordingConversion(layout, format, 0L, endMillis,
                    maximumOutputFrames = frames - 1L, useDisplayedEnd = true) { fail("Acquired over-limit output") }
            }
            val exact = withAdmittedRecordingConversion(layout, format, 0L, endMillis,
                maximumOutputFrames = frames, useDisplayedEnd = true) { it }
            assertEquals(frames, exact.frameCount)
            assertEquals(exact, withAdmittedRecordingConversion(layout, format, 0L, null) { it })
        }
    }

    @Test fun anEmptyPreviewAndTheIntDurationCapNeverExpandToEof() {
        for (rounding in RecordingFrameRounding.entries) {
            assertEquals(0L, previewFrameRange(1_001, 1_001, 44_100, 44_145L, rounding,
                useDisplayedEnd = true).frameCount)
            val frames = (Int.MAX_VALUE.toLong() + 100L) * 48L + 1L
            assertEquals(Int.MAX_VALUE.toLong() * 48L,
                recordingTrimEndFrame(Int.MAX_VALUE.toLong(), 48_000, frames, rounding))
        }
    }

    private fun layout(rate: Int, frames: Long) = WavPcmLayout(rate, 2, PcmSampleFormat.PCM_16, 0L, frames * 4L)
}
