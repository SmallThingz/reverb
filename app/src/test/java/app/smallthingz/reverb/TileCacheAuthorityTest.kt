package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class TileCacheAuthorityTest {
    @Test fun staleStopsOrFailedStartsCannotRevokeCurrentRuntimeState() {
        val flags = listOf(false, true)
        for (retire in flags) for (sameOwner in flags) for (live in flags) for (changed in flags) {
            val expected = when {
                retire && !sameOwner -> TilePolicy.Stop.KEEP
                live && changed -> TilePolicy.Stop.REJECT
                retire -> TilePolicy.Stop.RETIRE
                else -> TilePolicy.Stop.FALLBACK
            }
            assertEquals(expected, TilePolicy.stop(retire, sameOwner, live, changed))
        }
    }

    @Test fun stopHydrationCannotClaimOrReleaseTheOrdinaryListenerTicket() {
        val flags = listOf(false, true)
        for (ticket in flags) for (stop in flags) for (live in flags) for (current in flags) {
            val plan = TilePolicy.hydration(ticket, stop, live, current)
            assertEquals(!stop && !live && !ticket, plan and TilePolicy.CLAIM != 0)
            assertEquals(!stop && ticket, plan and TilePolicy.RELEASE != 0)
            assertEquals(!live && current, plan and TilePolicy.APPLY != 0)
        }
    }
}
