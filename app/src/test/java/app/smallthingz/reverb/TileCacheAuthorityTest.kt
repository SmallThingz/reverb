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

    @Test fun alreadyCurrentFallbackNeedsNoCopyButSignedZeroIsRetained() {
        val persisted = failClosedRecordingTileSnapshot().copy(durationCountersKnown = true)
        assertSame(persisted, stoppedRecordingTileSnapshot(persisted, persisted.copy(listening = true)))
        val live = persisted.copy(oneShotSeconds = -0f)
        assertEquals((-0f).toRawBits(), stoppedRecordingTileSnapshot(persisted, live).oneShotSeconds.toRawBits())
    }

    @Test fun oneReadPerGenerationAndAtMostOneJoinedRetry() = with(TilePolicy) {
        val listener = hydration(COLD, LISTEN)
        assertTrue(listener and READ != 0)
        assertEquals(0, hydration(listener and 7, LISTEN) and READ)
        assertEquals(COLD, hydration(listener and 7, FAILED))
        assertEquals(COLD, hydration(listener and 7, TRUSTED))
        assertEquals(LIVE, hydration(LIVE, LISTEN))
        assertEquals(LIVE, hydration(LIVE, DISCARD))

        val joined = hydration(TERMINAL, LISTEN)
        assertEquals(0, joined and READ)
        assertEquals(joined, hydration(joined, LISTEN))
        assertEquals(TERMINAL or READ, hydration(joined, FAILED))
        val stopped = hydration(TERMINAL, FAILED)
        assertEquals(stopped, hydration(joined, DISCARD))
        assertEquals(COLD or FORCE, hydration(joined, UNKNOWN))
        assertEquals(stopped or FORCE or MERGE, hydration(joined, TRUSTED))
        val refresh = hydration(stopped, LISTEN)
        assertTrue(refresh and READ != 0)
        assertEquals(stopped or MERGE, hydration(refresh and 7, TRUSTED))
        assertEquals(COLD, hydration(refresh and 7, UNKNOWN))
    }
}
