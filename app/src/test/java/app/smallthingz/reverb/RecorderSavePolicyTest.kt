package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderSavePolicyTest {
    @Test fun deadlineRetryAdmissionAndLifetimeRefusals() {
        repeat(256) { bits ->
            val closed = bits and 1 != 0
            val timeout = bits and 2 != 0
            val stale = bits and 4 != 0
            val exclusive = bits and 8 != 0
            val durable = bits and 16 != 0
            val recovering = bits and 32 != 0
            val foreground = bits and 64 != 0
            val full = bits and 128 != 0
            val plan = SavePolicy.admission(closed, timeout, exclusive, durable, recovering, foreground, full)
            assertEquals(!closed && timeout && foreground && !durable && !exclusive && !recovering,
                plan and SavePolicy.RETRY != 0)
            assertEquals(!closed && !timeout && !exclusive && !full, plan and SavePolicy.SAVE != 0)
            assertEquals(!closed && !timeout && !recovering, plan and SavePolicy.RECOVER != 0)
            assertEquals(!closed && !exclusive && !durable && !recovering, plan and SavePolicy.EXCLUSIVE != 0)
            val rejection = when {
                closed -> DurableSaveLifetimeRejection.SERVICE_STOPPING
                timeout -> DurableSaveLifetimeRejection.FOREGROUND_TIMED_OUT
                stale -> DurableSaveLifetimeRejection.SUPERSEDED_GENERATION
                else -> null
            }
            assertEquals(rejection, DurableSaveLifetimeRejection.entries.getOrNull(
                SavePolicy.rejection(closed, timeout, stale) - 1))
        }
    }

    @Test fun cancellationAndPublicationHaveExactlyOneWinnerIncludingRepeats() {
        for (phase in SavePolicy.OPEN..SavePolicy.FAIL) for (target in SavePolicy.PUBLISH..SavePolicy.FAIL) {
            val accepted = when (target) {
                SavePolicy.COMMIT -> phase == SavePolicy.PUBLISH
                else -> phase == SavePolicy.OPEN
            }
            val next = SavePolicy.transition(phase, target)
            assertEquals(if (accepted) target else 0, next)
            if (accepted) {
                assertEquals(0, SavePolicy.transition(next, target))
                assertEquals(0, SavePolicy.transition(next, SavePolicy.CANCEL))
                assertEquals(0, SavePolicy.transition(next, SavePolicy.FAIL))
            }
        }
    }

    @Test fun detachedOwnersNeverPublishSuccessAndTimeoutCannotBecomeUserCancel() {
        for (closed in listOf(false, true)) {
            assertEquals(if (closed) 0 else SavePolicy.CANCEL, SavePolicy.cancellation(closed, false))
            assertEquals(SavePolicy.FAIL, SavePolicy.cancellation(closed, true))
        }
        for (phase in SavePolicy.OPEN..SavePolicy.FAIL) {
            for (owned in listOf(false, true)) for (ready in listOf(false, true)) {
                val outcome = when {
                    phase == SavePolicy.CANCEL -> SavePolicy.Terminal.CANCELLED
                    phase == SavePolicy.FAIL -> SavePolicy.Terminal.TIMEOUT
                    !ready -> SavePolicy.Terminal.ERROR
                    owned && phase == SavePolicy.COMMIT -> SavePolicy.Terminal.READY
                    else -> null
                }
                assertEquals(outcome, SavePolicy.terminal(phase, owned, ready))
            }
        }
    }
}
