package app.smallthingz.reverb

import app.smallthingz.reverb.reference.rangeFineTuneDeltaSeconds
import app.smallthingz.reverb.reference.rangeFineTuneShuttleRate
import app.smallthingz.reverb.reference.rangeFineTuneTimelineRate
import app.smallthingz.reverb.reference.rangeFineTuneSeekPull
import smallthingz.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Released scalar inputs and opening geometry retained alongside the native controller cases. */
class ReleasedRangeEditorMathTest {
    @Test
    fun blobMorphUsesMeasuredRendererGeometryExactly() {
        assertEquals(0.330f, rangeBlobBaseRadiusFraction(active = true, enabled = true, activity = 0f), 0.000001f)
        assertEquals(0.348f, rangeBlobBaseRadiusFraction(active = true, enabled = true, activity = 1f), 0.000001f)
        assertEquals(0.1843f, rangeBlobBaseRadiusFraction(active = false, enabled = true, activity = 1f), 0.000001f)
        assertEquals(0.1796f, rangeBlobBaseRadiusFraction(active = false, enabled = false, activity = 1f), 0.000001f)

        val source = rangeMorphSourceGeometry(
            rootBoundsInRoot = Rect(10f, 20f, 1010f, 2020f),
            blobBoundsInRoot = Rect(210f, 320f, 810f, 920f),
            active = true,
            enabled = true,
            activity = 0f,
        )!!
        assertEquals(396f, source.bodyDiameterPx, 0.0001f)
        assertEquals(500f, source.centerXInLocalPx, 0.0001f)
        assertEquals(600f, source.centerYInLocalPx, 0.0001f)

        assertEquals(0.4f, rangeBlobMorphStartScaleX(200f, 500f), 0.0001f)
        val renderedSource = rangeMorphSourceGeometry(
            rootBoundsInRoot = Rect(10f, 20f, 610f, 820f),
            blobBoundsInRoot = Rect(160f, 220f, 460f, 520f),
            active = false,
            enabled = true,
            activity = 0f,
            renderedBaseRadiusFraction = 0.25f,
        )!!
        assertEquals(150f, renderedSource.bodyDiameterPx, 0.0001f)

        assertEquals(200f / 146f, rangeBlobMorphStartScaleY(200f, 146f), 0.0001f)
        assertEquals(-150f, rangeBlobMorphTranslation(0f, 100f, 250f), 0.0001f)
        assertEquals(-75f, rangeBlobMorphTranslation(0.5f, 100f, 250f), 0.0001f)
        assertEquals(0f, rangeBlobMorphTranslation(1f, 100f, 250f), 0.0001f)
        assertTrue(RANGE_BLOB_MORPH_HANDOFF_PROGRESS in 0.05f..0.10f)
        assertEquals(128, rangeWaveformRenderPointCount(512, 0.5f))
        assertEquals(256, rangeWaveformRenderPointCount(512, 0.9f))
        assertEquals(512, rangeWaveformRenderPointCount(512, 1f))
    }

    @Test
    fun fineTuneHasNearZeroDeadZoneAndAggressiveHorizontalEdges() {
        assertEquals(0f, rangeFineTuneTimelineRate(0f, 0f), 0f)
        assertTrue(rangeFineTuneTimelineRate(0.006f, 0f) > 0f)
        assertTrue(rangeFineTuneTimelineRate(-0.006f, 0f) < 0f)
        val near = rangeFineTuneTimelineRate(0.05f, 0f)
        val middle = rangeFineTuneTimelineRate(0.5f, 0f)
        val edge = rangeFineTuneTimelineRate(1f, 0f)
        assertTrue(middle > near * 2f)
        assertTrue(edge > middle * 8f)
    }

    @Test
    fun fineTuneVerticalAxisControlsPrecisionAndSpeed() {
        val center = rangeFineTuneTimelineRate(0.45f, 0f)
        val fastUp = rangeFineTuneTimelineRate(0.45f, -0.65f)
        val preciseDown = rangeFineTuneTimelineRate(0.45f, 0.65f)
        assertTrue(fastUp > center * 2f)
        assertTrue(preciseDown < center * 0.35f)
        assertTrue(rangeFineTuneTimelineRate(-0.45f, -0.65f) < -center * 2f)
    }

    @Test
    fun fineTuneMovementIsTimelineRelative() {
        val shortDelta = rangeFineTuneDeltaSeconds(
            horizontalPull = 0.6f,
            verticalPull = 0f,
            durationSeconds = 30f,
            dtSeconds = 0.25f,
        )
        val longDelta = rangeFineTuneDeltaSeconds(
            horizontalPull = 0.6f,
            verticalPull = 0f,
            durationSeconds = 300f,
            dtSeconds = 0.25f,
        )
        assertTrue(shortDelta > 0f)
        assertEquals(shortDelta * 10f, longDelta, 0.0001f)
        assertEquals(
            shortDelta / 30f,
            longDelta / 300f,
            0.000001f,
        )
    }

    @Test
    fun fineTuneShuttleRateUsesActualSourceTimeVelocity() {
        val short = rangeFineTuneShuttleRate(0.50f, 0f, 20f)
        val long = rangeFineTuneShuttleRate(0.50f, 0f, 200f)
        assertTrue(short > 0f)
        assertEquals(short * 10f, long, 0.0001f)
        assertEquals(-short, rangeFineTuneShuttleRate(-0.50f, 0f, 20f), 0.0001f)
        assertTrue(rangeFineTuneShuttleRate(0.50f, -0.65f, 20f) > short)
        assertTrue(rangeFineTuneShuttleRate(0.50f, 0.65f, 20f) < short)

        val shortClipEdge = rangeFineTuneShuttleRate(1f, 0f, 20f)
        val longClipEdge = rangeFineTuneShuttleRate(1f, 0f, 200f)
        assertTrue(shortClipEdge in 1f..1.3f)
        assertTrue(shuttleAudibleSpeed(shortClipEdge) in 1f..1.03f)
        assertTrue(longClipEdge > 3f)
        assertTrue(shuttleAudibleSpeed(longClipEdge) < longClipEdge)
    }

    @Test
    fun fineTuneSeekGainIsSeparateFromPuckGeometry() {
        assertEquals(0.5f, rangeFineTuneSeekPull(0.31f), 0.0001f)
        assertEquals(1f, rangeFineTuneSeekPull(0.80f), 0f)
        val vertical = rangeFineTuneVerticalDragPull(
            startRawVertical = 0f,
            dragDeltaY = 30f,
            verticalTravel = 40f * 2.35f,
        )
        assertTrue(vertical < 0.35f)
    }
}
