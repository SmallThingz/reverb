package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class QuickTileOwnerPlanTest {
    @Test fun packageManagerChangesStopAtTheFirstRejectedComponent() {
        val trace = mutableListOf<Pair<Int, Int>>()
        val failure = SecurityException("PackageManager denied the component change")
        val caught = assertThrows(SecurityException::class.java) {
            CapturePolicy.quickTileComponents(0b0010, 0, 1, 2) { slot, state ->
                trace.add(slot to state)
                if (state != -1) throw failure
                0 // Manifest default is already disabled on unused slot zero.
            }
        }
        assertSame(failure, caught)
        assertEquals(listOf(0 to -1, 1 to -1, 1 to 1), trace)
    }

    @Test fun defaultDisabledUnusedTileDoesNotReceiveAnExplicitOverride() {
        val trace = mutableListOf<Pair<Int, Int>>()
        CapturePolicy.quickTileComponents(1, 0, 1, 2) { slot, state ->
            if (state == -1) {
                when (slot) {
                    0 -> 0 // Occupied and still default: must enable.
                    1 -> 1 // Removed: must disable.
                    2 -> 2 // Explicit disabled: keep.
                    else -> 0 // Default disabled: keep.
                }
            } else {
                trace.add(slot to state)
                0
            }
        }
        assertEquals(listOf(0 to 1, 1 to 2), trace)
    }
}
