package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeOnboardingDraftPlanTest {
    @Test fun restoreHonorsEveryPartialSwitchAndLevelWire() {
        val levels = listOf(Int.MIN_VALUE, 0, 8, 9)
        for (configured in 0..15) for (presence in 0..63) for (values in 0..63) {
            val durableOne = configured and 1 != 0 || configured and 2 == 0
            val durableLoop = configured and 2 != 0
            val durableOutput = configured and 4 != 0
            val durableSilence = configured and 8 != 0
            val defaults = listOf(durableOne, durableLoop, durableOutput, durableSilence, durableOutput, durableSilence)
            var switches = 0
            defaults.forEachIndexed { index, initial ->
                val mask = 1 shl index
                if (if (presence and mask != 0) values and mask != 0 else initial) switches = switches or mask
            }
            for (original in levels) for (selected in levels) {
                val expected = switches or (if (original in 0..8) 64 else 0) or (if (selected in 0..8) 128 else 0)
                assertEquals(expected.toLong(),
                    LibraryRouter.firstRunDraft(0, configured or (presence shl 6) or (values shl 12), original, selected))
            }
        }
    }

    @Test fun configuredAndEditedAudioMergesWithExactSampleInvalidation() {
        val pointDefaults = SilenceGateConfig().points
        val pointEdit = pointDefaults.map { it.copy(db = -70) }
        val curveCases = listOf(SilenceGateConfig(clearanceDb = 0f), null,
            SilenceGateConfig(enabled = true, clearanceDb = -0f),
            SilenceGateConfig(clearanceDb = Float.NaN), SilenceGateConfig(points = pointEdit))
        fun source(draft: NativeOnboardingDraft, fresh: OnboardingAudioSelection): Pair<OnboardingAudioSelection, OnboardingAudioSelection> {
            val original = draft.originalAudio
            val outputUntouched = draft.outputCompression == original.outputCompressionEnabled
            val skipUntouched = draft.skipSilence == original.skipSilenceEnabled
            val levelUntouched = draft.compressionLevel == original.flacCompression
            val curveUntouched = draft.silenceConfig.points == original.silenceConfig?.points
            val histogramUntouched = draft.silenceHistogram == original.silenceHistogram
            val skip = if (skipUntouched) fresh.skipSilenceEnabled else draft.skipSilence
            val next = OnboardingAudioSelection(
                if (outputUntouched) fresh.outputCompressionEnabled else draft.outputCompression,
                skip,
                if (levelUntouched) fresh.flacCompression ?: DEFAULT_FLAC_COMPRESSION else draft.compressionLevel,
                (if (curveUntouched) fresh.silenceConfig ?: SilenceGateConfig() else draft.silenceConfig).copy(enabled = skip),
                if (histogramUntouched) fresh.silenceHistogram else draft.silenceHistogram)
            val baseline = fresh.copy(
                outputCompressionEnabled = if (outputUntouched) fresh.outputCompressionEnabled else original.outputCompressionEnabled,
                skipSilenceEnabled = if (skipUntouched) fresh.skipSilenceEnabled else original.skipSilenceEnabled,
                flacCompression = if (levelUntouched) fresh.flacCompression else original.flacCompression,
                silenceConfig = if (curveUntouched) fresh.silenceConfig else original.silenceConfig,
                silenceHistogram = if (histogramUntouched) fresh.silenceHistogram else original.silenceHistogram)
            return next to baseline
        }
        for (original in curveCases) for (restored in curveCases.filterNotNull()) for (fresh in curveCases) for (flags in 0..127) {
            fun flag(bit: Int) = flags and bit != 0
            val inputChanged = flag(64)
            val initial = OnboardingAudioSelection(flag(1), flag(2), if (flag(4)) 5 else null, original, null)
            val configuration = OnboardingConfiguration(ConfiguredBufferAvailability(false, false), initial,
                compressionAvailable = true, silenceValid = true)
            val draft = NativeOnboardingDraft.restore(configuration, null)
            assertTrue(draft.oneShotEnabled)
            assertFalse(draft.loopingEnabled)
            draft.outputCompression = flag(8)
            draft.skipSilence = flag(16)
            draft.silenceConfig = restored
            draft.silenceHistogram = if (flag(32)) "edited" else null
            for (incoming in listOf(
                OnboardingAudioSelection(!flag(1), !flag(2), null, fresh, "new"),
                OnboardingAudioSelection(flag(1), flag(2), 8, original, null),
            )) {
                val previous = draft.selectedAudio
                val expected = source(draft, incoming)
                assertEquals(inputChanged || previous != expected.first, draft.refreshUntouchedAudio(incoming, inputChanged))
                assertEquals(expected.first, draft.selectedAudio)
                assertEquals(expected.second, draft.originalAudio)
            }
        }
    }

    @Test fun editAndBackPoliciesCoverBlockedEditorAndReentrantCancellation() {
        for (facts in 0..7) for (kind in 0..6) for (value in listOf(Int.MIN_VALUE, 0, 1, 8, 9)) {
            val expected = facts and 1 != 0 && when (kind) {
                0, 1, 3 -> true
                2 -> value == 0 || facts and 4 != 0
                4 -> facts and 2 != 0 && value in 0..8
                5 -> facts and 2 != 0
                else -> false
            }
            assertEquals(if (expected) 1L else 0L, LibraryRouter.firstRunDraft(2, kind, value, facts = facts))
        }
        val navigation = NativeOnboardingNavigationState()
        val a = navigation.begin()
        val b = navigation.begin()
        val c = navigation.begin()
        val trace = mutableListOf<Int>()
        navigation.attachCancellation(b) { trace += 2; navigation.complete(a) }
        navigation.attachCancellation(a) { trace += 1 }
        navigation.attachCancellation(c) { trace += 3 }
        navigation.attachCancellation(b) { trace += 20; navigation.complete(a) }
        val back = navigation.beginPredictiveBack(Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, back.sourcePage)
        assertEquals(Int.MAX_VALUE - 1, back.destinationPage)
        assertEquals(listOf(20, 1, 3), trace)
        navigation.attachCancellation(b) { trace += 21 }
        assertEquals(listOf(20, 1, 3, 21), trace)
        val replacement = navigation.beginPredictiveBack(Int.MIN_VALUE)
        assertEquals(listOf(20, 1, 3, 21, 20, 3), trace)
        navigation.endPredictiveBack(back)
        assertTrue(navigation.ownsPredictiveBack(replacement))
        assertEquals(0, replacement.sourcePage)
        assertEquals(0, replacement.destinationPage)
        navigation.endPredictiveBack(replacement)
        assertNull(navigation.predictiveBackTarget)
    }
}
