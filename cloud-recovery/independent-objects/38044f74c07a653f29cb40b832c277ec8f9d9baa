package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.OnboardingViewport
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeOnboardingPlacedPagesTest {
    private fun placed(width: Int, offset: Long) = OnboardingViewport.geometry(offset, width).let {
        OnboardingViewport.viewportFirst(it)..OnboardingViewport.viewportLast(it)
    }

    @Test fun settledHasOnlyItsOwnPage() {
        assertEquals(0..0, placed(400, 0))
        assertEquals(1..1, placed(400, 400))
        assertEquals(2..2, placed(400, 800))
    }

    @Test fun anyNonzeroFractionPlacesBothNeighborsWithoutAThirdPage() {
        assertEquals(0..1, placed(400, 1))
        assertEquals(0..1, placed(400, 399))
        assertEquals(1..2, placed(400, 401))
        assertEquals(1..2, placed(400, 799))
    }

    @Test fun zeroWidthUsesThePinnedMeasureLastPage() {
        assertEquals(2..2, placed(0, 0))
    }
}
