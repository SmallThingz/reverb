package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeOnboardingNavigationStateTest : OnboardingNavigationContract() {
    internal override fun newNavigation(): NavigationContract = nativeNavigation()

    @Test fun liveButtonDecisionsMatchTheReleasedPagerWhileSettling() {
        for (bits in 0..31) {
            val navigation = NativeOnboardingNavigationState()
            val previous = bits and 1 != 0
            val scrolling = bits and 2 != 0
            val back = bits and 4 != 0
            val pinned = bits and 8 != 0
            val pending = bits and 16 != 0
            if (pending) navigation.begin()
            if (pinned) navigation.beginPredictiveBack(1)
            for (settled in 0..2) for (target in 0..2) {
                val current = minOf(settled, target)
                val expected = when {
                    pinned -> -1
                    previous -> (settled - 1).coerceAtLeast(0)
                    current < 2 -> current + 1
                    scrolling || pending || back -> -1
                    else -> 3
                }
                assertEquals(expected, navigation.footer(previous, settled, target, scrolling, back))
            }
        }
    }

    @Test fun lateAttachmentStillCancelsInOrderDespiteSynchronousCompletion() {
        val navigation = NativeOnboardingNavigationState()
        val first = navigation.begin()
        val second = navigation.begin()
        val order = mutableListOf<Int>()
        navigation.attachCancellation(second) { order += 2; navigation.complete(first) }
        navigation.attachCancellation(first) { order += 1 }
        navigation.beginPredictiveBack(1)
        assertEquals(listOf(2, 1), order)
    }
}
