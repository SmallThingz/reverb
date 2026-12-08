package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPreviewLayers.onboardingPreviewCoordinate
import org.junit.Assert.assertEquals
import org.junit.Test

class NativePlainTextGeometryTest {
    @Test fun knownPreviewUsesExactPinnedPivotOperationOrder() {
        val scale = 0.9820000529289246f
        val x = onboardingPreviewCoordinate(0f, 954, -45.79199981689453f, scale) + 63f
        val y = onboardingPreviewCoordinate(0f, 1968, 0f, scale) + 153f
        assertEquals(25.7939453125f, x, 0f)
        assertEquals(170.71197509765625f, y, 0f)
    }
}
