package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SilenceCurveGesture
import app.smallthingz.nativecomponents.reverb.SilencePoint

import app.smallthingz.nativecomponents.reverb.SettingsCurve
import org.junit.Assert.*
import org.junit.Test

class SettingsCurveProjectionTest {
    @Test fun headerAndHitPlotShareTheMeasuredWidthBoundary() {
        val m = FloatArray(7)
        SettingsCurve.layout(m, 100, 80, 1f, 10f, 13f, 20f, 44f, 44f)
        assertArrayEquals(floatArrayOf(28f, 26f, 84f, 62f), m.copyOf(4), 0f)
        SettingsCurve.layout(m, 99, 80, 1f, 10f, 13f, 20f, 44f, 44f)
        assertArrayEquals(floatArrayOf(28f, 43f, 83f, 62f), m.copyOf(4), 0f)
        val ends = intArrayOf(20, 0, 20_000, -96)
        assertEquals(0, SettingsCurve.hit(ends, 1, m[0], m[1], m[0], m[1], m[2], m[3], 0f))
        assertEquals(1, SettingsCurve.hit(ends, 0, m[2], m[3], m[0], m[1], m[2], m[3], 0f))
    }

    @Test fun pinnedEndpointAndTightNeighborsDoNotOfferFrequencyChanges() {
        val state = SilenceCurveGesture()
        val points = listOf(SilencePoint(20,-96),SilencePoint(21,-95),SilencePoint(22,0),SilencePoint(20_000,0))
        state.bind(points, 0, true)
        assertEquals(SettingsCurve.NEXT or SettingsCurve.DB_UP, state.availableActions())
        state.bind(points, 1, true)
        assertEquals(SettingsCurve.PREV or SettingsCurve.NEXT or SettingsCurve.DB_UP or SettingsCurve.DB_DOWN,
            state.availableActions())
        state.bind(points, 2, true)
        assertEquals(SettingsCurve.PREV or SettingsCurve.NEXT or SettingsCurve.FREQ_UP or SettingsCurve.DB_DOWN,
            state.availableActions())
    }
}
