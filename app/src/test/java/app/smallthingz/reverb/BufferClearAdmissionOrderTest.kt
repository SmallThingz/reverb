package app.smallthingz.reverb

import app.smallthingz.reverb.ClearPlan.PrepareEffect
import app.smallthingz.reverb.ClearPlan.PrepareEffect.*
import app.smallthingz.reverb.ClearPlan.StartEffect
import app.smallthingz.reverb.ClearPlan.StartEffect.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class BufferClearAdmissionOrderTest {
    // Do not start a Service or perform storage operations. Fault every reachable
    // transition, including the reports, through the same once-loaded native tables and platform dispatcher.
    private fun <E> trace(
        run: ((E) -> Boolean) -> Boolean,
        expected: List<Pair<E, Boolean>>,
        accepted: Boolean,
    ) {
        for (cut in -1..expected.lastIndex) {
            val seen = mutableListOf<E>()
            val failure = IOException("effect fault at $cut")
            fun execute(): Boolean = run { next ->
                val index = seen.size
                seen += next
                val (operation, answer) = expected[index]
                assertEquals(operation, next)
                if (index == cut) throw failure
                answer
            }
            if (cut < 0) assertEquals(accepted, execute())
            else assertSame(failure, assertThrows(IOException::class.java) { execute() })
            val length = if (cut < 0) expected.size else cut + 1
            assertEquals(expected.take(length).map { it.first }, seen)
        }
    }

    @Test fun admissionRejectsOrReportsOnlyTheActualFailedFrontier() {
        val run: ((StartEffect) -> Boolean) -> Boolean = { action ->
            ClearPlan.runStart { action(StartEffect.entries[it]) }
        }
        val begin = listOf(REGISTER to true, FOREGROUND to true)
        trace(run, listOf(REGISTER to false), false)
        trace(run, listOf(REGISTER to true, FOREGROUND to false, FOREGROUND_FAILED to true), false)
        trace(run, begin + (ENQUEUE to true), true)
        trace(run, begin + listOf(ENQUEUE to false, ENQUEUE_REJECTED to true), false)
    }

    @Test fun promotionDoesNotTransferTheOldQueueAuthorityToAReentrantSuccessor() {
        val ticket = Any()
        val successor = Any()
        var active: Any? = null
        val seen = mutableListOf<StartEffect>()
        var queued = 0
        val accepted = ClearPlan.runStart { code ->
            val step = StartEffect.entries[code]
            seen += step
            when (step) {
                REGISTER -> { active = ticket; true }
                FOREGROUND -> { active = successor; true }
                ENQUEUE -> if (active !== ticket) false else { queued++; true }
                ENQUEUE_REJECTED -> {
                    // The platform's obsolete ticket cannot publish onto the successor.
                    if (active === ticket) active = null
                    true
                }
                FOREGROUND_FAILED -> error("foreground did not fail")
            }
        }
        assertFalse(accepted)
        assertSame(successor, active)
        assertEquals(0, queued)
        assertEquals(listOf(REGISTER, FOREGROUND, ENQUEUE, ENQUEUE_REJECTED), seen)
    }

    @Test fun preparationProvesLiveGenerationOnBothSidesOfOptionalDrain() {
        val run: ((PrepareEffect) -> Boolean) -> Boolean = { action ->
            ClearPlan.runPrepare { action(PrepareEffect.entries[it]) }
        }
        val sampled = listOf(CURRENT to true, SAMPLE_GENERATION to true)
        val authorized = sampled + listOf(CURRENT to true, ELIGIBLE to true)
        val held = authorized + (HAS_HELD_AUDIO to true)
        val healthy = held + listOf(HEALTHY to true, DRAIN to true)
        val settled = healthy + (SETTLED to true)

        trace(run, listOf(CURRENT to false), false)
        trace(run, sampled + (CURRENT to false), false)
        trace(run, sampled + listOf(CURRENT to true, ELIGIBLE to false), false)
        trace(run, authorized + listOf(HAS_HELD_AUDIO to false, CURRENT to false), false)
        trace(run, authorized + listOf(HAS_HELD_AUDIO to false, CURRENT to true, ELIGIBLE to true), true)
        trace(run, held + listOf(HEALTHY to false, UNHEALTHY to true), false)
        trace(run, healthy + listOf(SETTLED to false, UNSETTLED to true), false)
        trace(run, settled + (CURRENT to false), false)
        trace(run, settled + listOf(CURRENT to true, ELIGIBLE to false), false)
        trace(run, settled + listOf(CURRENT to true, ELIGIBLE to true), true)
    }

    @Test fun preparationTruthTableMatchesNativeWorkerEligibilityAtSignedGenerationExtremes() {
        for (same in listOf(false, true)) for (enabled in listOf(false, true))
            for (accepted in listOf(Long.MIN_VALUE, -1L, 0L, Long.MAX_VALUE))
                for (current in listOf(Long.MIN_VALUE, -1L, 0L, Long.MAX_VALUE)) {
                    assertEquals(CapturePolicy.clearEligible(false, false, same, enabled, accepted, current),
                        ClearPlan.preparationEligible(same, enabled, accepted, current))
                }
    }
}
