package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundSettlementTest {
    @Test fun commandReleaseRequiresEveryLastOwnerToBeGone() {
        for (i in 0 until 2048) {
            fun has(bit: Int) = i and (1 shl bit) != 0
            val pending = has(3) && has(1) && !has(4) && !has(5) && !has(6)
            val retained = has(0) || pending || has(2) || has(7) || has(8) || has(9) || has(10)
            assertEquals("mask $i", !retained, quickTileStartedLifetimeMayStop(has(0), has(1),
                if (has(2)) ReverbService.STATE_LISTENING else ReverbService.STATE_PAUSED,
                has(3), has(4), has(5), has(6), has(7), has(8), has(9), has(10)))
        }
    }

    @Test fun exportPrecedesClearButNeitherEvictsAnInputOrItsPendingRestore() {
        for (i in 0..63) {
            fun has(mask: Int) = i and mask != 0
            val expected = when {
                has(7) -> ForegroundPlan.Settlement.KEEP
                has(8) -> ForegroundPlan.Settlement.EXPORT
                has(16) -> ForegroundPlan.Settlement.CLEAR
                has(32) -> ForegroundPlan.Settlement.KEEP
                else -> ForegroundPlan.Settlement.IDLE
            }
            assertEquals(expected, ForegroundPlan.settle(has(1), has(2), has(4), has(8), has(16), has(32)))
        }
    }

    @Test fun expiredServiceMayNeitherClaimColdExportNorRefreshMicrophoneStatus() {
        for (i in 0..15) {
            fun has(mask: Int) = i and mask != 0
            fun allowed(effect: Int) = ForegroundPlan.allows(effect, has(1), has(2), has(4), has(8))
            assertEquals(!has(3) && has(4), allowed(ForegroundPlan.COLD_EXPORT))
            assertEquals(!has(3) && has(8), allowed(ForegroundPlan.MIC_STATUS))
        }
    }
}
