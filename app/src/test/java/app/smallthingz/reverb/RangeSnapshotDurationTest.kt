package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class RangeSnapshotDurationTest : HomeDurationFixture() {
    private val sampleRate = 48_000.0
    private val maximumFrames = 536_870_905L // WAV float stereo whole-frame payload limit.
    private val maximumSeconds = maximumFrames / sampleRate

    private fun openStereoFloat(seconds: Double) = openRange(seconds, 48_000, ChannelMode.STEREO, PcmSampleFormat.PCM_FLOAT)

    @Test
    fun fullSnapshotAtPayloadLimit_usesExactSnapshotEnd() {
        val renderedEnd = maximumSeconds.toFloat()
        assertTrue(renderedEnd.toDouble() > maximumSeconds)
        val selected = rangeSelectionDurationExactSeconds(0f, renderedEnd, maximumSeconds)
        assertEquals(maximumSeconds, selected, 0.0)
        assertTrue(rangeExportSelectionWithinLimit(selected, maximumSeconds))
        openStereoFloat(maximumSeconds)
        var transfers = 0
        callbacks.onDump = { pinned, start, end ->
            transfers++
            assertEquals(0f, start, 0f)
            assertEquals(maximumSeconds, rangeSnapshotEndSeconds(pinned.durationSeconds, start, end), 0.0)
        }
        screen.action("range.submit", "")
        assertEquals(1, transfers)
    }

    @Test
    fun fullSnapshotOneFrameOverPayloadLimit_remainsRejected() {
        val available = (maximumFrames + 1) / sampleRate
        val selected = rangeSelectionDurationExactSeconds(0f, available.toFloat(), available)
        assertEquals(available, selected, 0.0)
        assertFalse(rangeExportSelectionWithinLimit(selected, maximumSeconds))
        openStereoFloat(available)
        callbacks.onDump = { _, _, _ -> throw AssertionError("over-limit range transferred without confirmation") }
        screen.action("range.submit", "")
        assertTrue(screen.page().sheet?.actions?.any { it.id == "export.confirm" } == true)
    }

    @Test
    fun interiorSelection_preservesExactFractionalEndpointSubtraction() {
        val start = 25_847.966796875f
        val end = 74_543.7421875f
        val maximum = 48_695.77382086168
        val selected = rangeSelectionDurationExactSeconds(start, end, 80_000.0)
        assertEquals(48_695.775390625, selected, 0.0)
        assertFalse(rangeExportSelectionWithinLimit(selected, maximum))
    }

    @Test
    fun nonzeroStartAtSnapshotEnd_matchesServiceEndpointClamping() {
        val selected = rangeSelectionDurationExactSeconds(0.25f, maximumSeconds.toFloat(), maximumSeconds)
        assertEquals(maximumSeconds - 0.25, selected, 0.0)
    }

    @Test
    fun unavailableOrEmptySnapshot_neverInventsSelection() {
        for (available in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(0.0, rangeSelectionDurationExactSeconds(0f, 1f, available), 0.0)
        }
        assertEquals(0.0, rangeSelectionDurationExactSeconds(2f, 3f, 1.0), 0.0)
        assertEquals(0.0, rangeSelectionDurationExactSeconds(1f, 0f, 2.0), 0.0)
    }

    @Test
    fun renderedFullEndpointRoundedDown_keepsEveryTerminalFrame() {
        val frames = 536_870_880L
        val available = frames / sampleRate
        assertTrue(available.toFloat().toDouble() < available)
        val end = rangeSnapshotEndSeconds(available, 0f, available.toFloat())
        assertEquals(available, end, 0.0)
        assertEquals(frames, kotlin.math.ceil(end * sampleRate).toLong().coerceAtMost(frames))
    }

    @Test
    fun adjacentInteriorEndpoint_isNotPromotedToSnapshotEnd() {
        val available = 536_870_880L / sampleRate
        val interior = java.lang.Math.nextDown(available.toFloat())
        assertEquals(interior.toDouble(), rangeSnapshotEndSeconds(available, 0f, interior), 0.0)
    }

    @Test
    fun wheelReachableMaximum_usesExactSnapshotEndInBothDirections() {
        val available = 536_879_999L / sampleRate
        assertEquals(11_185f, available.toFloat(), 0f)
        openRange(available)
        for (editEnd in listOf(false, true)) {
            select(editEnd, available / 2)
            resize(50_000.0)
            assertEquals(0.0, endpoint(false), 0.0)
            assertEquals(available, endpoint(true), 0.0)
        }
    }

    @Test
    fun fullDurationAction_doesNotTrimRoundedEndpointWithinExactCap() {
        openStereoFloat(maximumSeconds)
        for (editEnd in listOf(false, true)) {
            select(editEnd, maximumSeconds / 2)
            resize(maximumSeconds)
            assertEquals(0.0, endpoint(false), 0.0)
            assertEquals(maximumSeconds, endpoint(true), 0.0)
        }
    }

    @Test
    fun savedFullRange_remembersZeroEndOffsetAfterRoundingDown() {
        val available = 1_000_000_070L / sampleRate
        assertTrue(available - available.toFloat().toDouble() > 0.0005)
        val remembered = rememberedRangeExportFromSavedRange(available, 0f, available.toFloat())
        assertEquals(0L, remembered!!.endOffsetMillis)
    }
}
