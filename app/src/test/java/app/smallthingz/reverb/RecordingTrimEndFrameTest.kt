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

    @Test fun interiorEdgesKeepEachRoutesRoundingAndTheUnselectedPrefix() {
        for (rate in listOf(44_100, 48_000)) {
            val frames = rate + 45L
            val layout = layout(rate, frames)
            for (rounding in RecordingFrameRounding.entries) {
                val expectedFirst = recordingFrameAtMillis(6L, rate, rounding)
                val expectedEnd = recordingFrameAtMillis(66L, rate, rounding)
                assertEquals(expectedEnd, recordingTrimEndFrame(66L, rate, frames, rounding))
                assertEquals(PcmPreviewFrameRange(expectedFirst, expectedEnd),
                    previewFrameRange(6, 66, rate, frames, rounding, useDisplayedEnd = true))
                val displayedEnd = recordingDisplayedDurationMillis(rate, frames)
                assertEquals(PcmPreviewFrameRange(expectedFirst, frames),
                    previewFrameRange(6, displayedEnd.toInt(), rate, frames, rounding, useDisplayedEnd = true))
                val interiorEnd = displayedEnd - 1L
                assertEquals(recordingFrameAtMillis(interiorEnd, rate, rounding),
                    recordingTrimEndFrame(interiorEnd, rate, frames, rounding))
                assertEquals(interiorEnd / 1_000.0,
                    recordingTrimEndSeconds(interiorEnd / 1_000.0, rate, frames), 0.0)
            }
            for (format in ExportFormat.entries) {
                val end = recordingDisplayedDurationMillis(rate, frames)
                val tail = withAdmittedRecordingConversion(layout, format, 6L, end, useDisplayedEnd = true) { it }
                assertEquals(recordingFrameAtMillis(6L, rate, RecordingFrameRounding.FLOOR), tail.firstFrame)
                assertEquals(frames, tail.firstFrame + tail.frameCount)
                val interior = withAdmittedRecordingConversion(layout, format, 6L, 66L, useDisplayedEnd = true) { it }
                val unchanged = withAdmittedRecordingConversion(layout, format, 6L, 66L) { it }
                assertEquals(unchanged, interior)
            }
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
