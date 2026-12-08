package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ProgressiveWaveformAccumulator
import app.smallthingz.nativecomponents.reverb.ProgressiveWaveformSnapshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeExportIntegrityTest {
    @Test
    fun rememberedRangeExportStoresLengthAndPositionFromTimelineEnd() {
        assertEquals(
            RememberedRangeExport(selectionLengthMillis = 20_000L, endOffsetMillis = 15_000L),
            rememberedRangeExportFromSavedRange(
                availableSeconds = 100.0,
                startSeconds = 65f,
                endSeconds = 85f,
            ),
        )
        assertEquals(null, rememberedRangeExportFromSavedRange(100.0, 20f, 20f))
        assertEquals(null, rememberedRangeExportFromSavedRange(Double.NaN, 10f, 20f))
        assertEquals(
            RememberedRangeExport(selectionLengthMillis = 12_000L, endOffsetMillis = 15_000L),
            rememberedRangeExportFromSavedRange(
                availableSeconds = 100.0,
                startSeconds = 50f,
                endSeconds = 85f,
                actualSelectionMillis = 12_000L,
            ),
        )
    }

    @Test
    fun rememberedRangeExportRestoresEndRelativeAndFailsOverGracefully() {
        val remembered = RememberedRangeExport(
            selectionLengthMillis = 20_000L,
            endOffsetMillis = 15_000L,
        )

        // A longer timeline preserves both the 20 second length and 15 second end offset.
        assertEquals(RestoredRangeExport(85f, 105f), restoreRememberedRangeExport(120f, remembered))

        // If the old offset leaves too little room, preserve the length and shift toward the end.
        assertEquals(RestoredRangeExport(0f, 20f), restoreRememberedRangeExport(25f, remembered))

        // If even the old export length no longer fits, select everything that still exists.
        assertEquals(RestoredRangeExport(0f, 12f), restoreRememberedRangeExport(12f, remembered))

        // Invalid memory is ignored instead of manufacturing a broken range.
        assertEquals(
            RestoredRangeExport(0f, 50f),
            restoreRememberedRangeExport(50f, RememberedRangeExport(0L, 10_000L)),
        )
        assertEquals(RestoredRangeExport(0f, 50f), restoreRememberedRangeExport(50f, null))
    }

    @Test
    fun progressiveWaveformBatchingPreservesExactFinalPrefixWithBoundedPublishes() {
        val accumulator = ProgressiveWaveformAccumulator(
            bucketCount = RANGE_WAVEFORM_DETAIL_BUCKETS,
            targetPublishCount = 32,
        )
        val updates = mutableListOf<ProgressiveWaveformSnapshot>()
        repeat(RANGE_WAVEFORM_DETAIL_BUCKETS) { index ->
            accumulator.record(
                index = index,
                magnitude = index.toFloat() / RANGE_WAVEFORM_DETAIL_BUCKETS.toFloat(),
            )?.let(updates::add)
        }
        accumulator.finish()?.let(updates::add)

        assertTrue(updates.size <= 32)
        val final = updates.last()
        assertEquals(RANGE_WAVEFORM_DETAIL_BUCKETS, final.builtCount)
        assertEquals(RANGE_WAVEFORM_DETAIL_BUCKETS, final.values.size)
        assertEquals(0f, final.values.first(), 0f)
        assertEquals(
            (RANGE_WAVEFORM_DETAIL_BUCKETS - 1).toFloat() / RANGE_WAVEFORM_DETAIL_BUCKETS.toFloat(),
            final.values.last(),
            0.000001f,
        )
    }

    @Test
    fun waveformSecondPassUsesMoreDetailWithStillFixedSampleBudget() {
        val coarse = RangeWaveformPass.COARSE
        val detail = RangeWaveformPass.DETAIL
        assertTrue(detail.bucketCount >= coarse.bucketCount * 3)
        val coarseFrames = coarse.bucketCount * coarse.probesPerBucket * coarse.framesPerProbe
        val detailFrames = detail.bucketCount * detail.probesPerBucket * detail.framesPerProbe
        assertTrue(coarseFrames > 0)
        assertTrue(detailFrames > coarseFrames)
        // These counts are constants of the UI pass, not functions of clip duration.
        assertEquals(3_840, coarseFrames)
        assertEquals(24_576, detailFrames)
    }

    @Test
    fun waveformNormalizationIsBoundedAndPreservesShape() {
        val normalized = floatArrayOf(0f, 0.25f, 1f, 0.25f, 0f)
            .map(::shapeWaveformMagnitude)
        assertEquals(5, normalized.size)
        assertTrue(normalized.all { it in 0f..1f })
        assertTrue(normalized[2] > normalized[1])
        assertTrue(normalized[1] > normalized[0])
    }
    @Test
    fun exportLimitComparison_usesExactFractionalBoundary() {
        val max = 6 * 3_600.0 + 24 * 60.0 + 16.75
        assertTrue(rangeExportSelectionWithinLimit(max, max))
        assertTrue(rangeExportSelectionWithinLimit(max - 0.001, max))
        assertFalse(rangeExportSelectionWithinLimit(max + 0.001, max))
        assertFalse(rangeExportSelectionWithinLimit(Double.NaN, max))
        assertFalse(rangeExportSelectionWithinLimit(max, Double.NaN))
    }

    @Test
    fun exactEndpointSubtraction_preventsFloatRoundedLimitDisagreement() {
        val start = 25_847.966796875f
        val end = 74_543.7421875f
        val maximum = 48_695.77382086168

        val floatRoundedDuration = (end - start).toDouble()
        val exactEndpointDuration = rangeSelectionDurationExactSeconds(start, end)

        assertEquals(48_695.7734375, floatRoundedDuration, 0.0)
        assertEquals(48_695.775390625, exactEndpointDuration, 0.0)
        assertTrue(rangeExportSelectionWithinLimit(floatRoundedDuration, maximum))
        assertFalse(rangeExportSelectionWithinLimit(exactEndpointDuration, maximum))
    }
}
