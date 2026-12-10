package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.OnboardingViewport
import org.junit.Assert.assertEquals
import org.junit.Test

class NativePagerBeyondBoundsIndicesTest {
    private fun indices(first: Int, last: Int, forward: Boolean, enabled: Boolean, count: Int = 3): List<Int> {
        val bits = OnboardingViewport.beyondBoundsIndices(first, last, forward, enabled, count)
        return listOf(bits.toInt(), (bits shr 32).toInt()).filter { it >= 0 }
    }

    @Test fun fillPageSearchKeepsSourceTwoItemBudget() {
        assertEquals(listOf(1, 2), indices(0, 0, true, true))
        assertEquals(listOf(1, 0), indices(2, 2, false, true))
    }
    @Test fun fractionalViewportBeginsOutsideAlreadyPlacedPages() {
        assertEquals(listOf(2), indices(0, 1, true, true))
        assertEquals(listOf(0), indices(1, 2, false, true))
    }
    @Test fun disabledOrEmptyPagerCannotGenerateFocusNodes() {
        assertEquals(emptyList<Int>(), indices(0, 0, true, false))
        assertEquals(emptyList<Int>(), indices(0, -1, true, true))
        assertEquals(emptyList<Int>(), indices(0, 0, true, true, 0))
    }
    @Test fun edgesDoNotWrapIntoAnotherPage() {
        assertEquals(emptyList<Int>(), indices(2, 2, true, true))
        assertEquals(emptyList<Int>(), indices(0, 0, false, true))
    }
}
