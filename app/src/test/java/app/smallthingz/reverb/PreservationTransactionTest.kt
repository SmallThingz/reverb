package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Preservation
import app.smallthingz.reverb.CaptureWriter.Preservation.*
import app.smallthingz.reverb.CaptureWriter.Preserve
import app.smallthingz.reverb.CaptureWriter.Preserve.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class PreservationTransactionTest {
    @Test fun moveRetryAndCopyOnlyStopAtEveryFailureAndNeverUseStaleProof() {
        val failure = IOException("injected preservation fault")
        fun trace(operation: Preservation, expected: Boolean, vararg plan: Pair<Preserve, Boolean>) {
            var cursor = 0
            fun run(fault: Int) = CaptureWriter.preserve(operation.ordinal) { code ->
                val (step, result) = plan[cursor++]
                assertEquals(step, Preserve.entries[code])
                if (cursor == fault) throw failure
                result
            }
            assertEquals(expected, run(-1))
            assertEquals(plan.size, cursor)
            for (at in 1..plan.size) {
                cursor = 0
                assertSame(failure, runCatching { run(at) }.exceptionOrNull())
                assertEquals(at, cursor)
            }
        }
        val moved = arrayOf(Preserve.MOVE to true, MOVED to true, SOURCE_MISSING to true)
        val barriers = arrayOf(SYNC_TARGET to true, SYNC_SOURCE to true)
        val absent = arrayOf(SOURCE_MISSING to true, MOVED to true)
        val unchanged = arrayOf(TARGET_MISSING to true, UNCHANGED to true)
        val fallback = arrayOf(Preserve.MOVE to true, MOVED to false, *unchanged, RELEASE to true)
        val copy = arrayOf(COPY to true, VERIFY_TARGET to true, VERIFY_SOURCE to true, VERIFY_IDENTITY to true, COMMIT_COPY to true)
        trace(Preservation.MOVE, true, *moved, *barriers, MOVED to true, RELEASE to true)
        trace(Preservation.MOVE, false, *moved, SYNC_TARGET to false)
        trace(Preservation.MOVE, false, *moved, *barriers, MOVED to false, CHANGED to true)
        trace(Preservation.MOVE, false, Preserve.MOVE to true, MOVED to true, SOURCE_MISSING to false,
            TARGET_MISSING to false, UNCERTAIN to true)
        trace(Preservation.MOVE, false, Preserve.MOVE to true, MOVED to false, TARGET_MISSING to true,
            UNCHANGED to false, UNCERTAIN to true)
        trace(RETRY, true, SOURCE_PRESENT to true, *unchanged, RELEASE to true)
        trace(RETRY, true, SOURCE_PRESENT to false, *absent, *barriers, *absent, RELEASE to true)
        trace(RETRY, false, SOURCE_PRESENT to false, *absent, *barriers, SOURCE_MISSING to false, PENDING_CHANGED to true)
        trace(RETRY, false, SOURCE_PRESENT to true, TARGET_MISSING to false, SOURCE_MISSING to false, PENDING_CHANGED to true)
        trace(COPY_ONLY, true, *copy)
        trace(Preservation.MOVE, false, *fallback, *copy, CLAIM to false)
        for (proof in listOf(false, true)) {
            trace(Preservation.MOVE, true, *fallback, *copy, CLAIM to true, PROOF to proof,
                (if (proof) UNLINK else RESCUE) to true)
        }
        assertFalse(CaptureWriter.preserve(-1) { error("invalid operation") })
    }
}
