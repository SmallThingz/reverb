package app.smallthingz.reverb

import app.smallthingz.reverb.SaveRecoveryPlan.Step.*
import org.junit.Assert.assertEquals
import org.junit.Test

class SaveRecoveryPlanTest {
    @Test fun staleReceiptCannotAdoptCurrentManifest() {
        assertEquals(DROP, SaveRecoveryPlan.next(RECEIVED, false))
        assertEquals(ADOPT, SaveRecoveryPlan.next(RECEIVED, true))
        assertEquals(DONE, SaveRecoveryPlan.next(DROP, true))
    }

    @Test fun onlyNonEmptyForegroundProtectedBatchCanQueueMaterialization() {
        assertEquals(DONE, SaveRecoveryPlan.next(ADOPT, false))
        assertEquals(PROTECT, SaveRecoveryPlan.next(ADOPT, true))
        assertEquals(FAIL, SaveRecoveryPlan.next(PROTECT, true))
        assertEquals(QUEUE, SaveRecoveryPlan.next(PROTECT, false))
    }
}
