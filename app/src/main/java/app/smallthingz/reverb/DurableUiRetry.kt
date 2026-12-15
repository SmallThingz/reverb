package app.smallthingz.reverb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val DURABLE_UI_RETRY_INITIAL_MILLIS = 500L

private val committedDurableUiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal fun nextDurableUiRetryDelayMillis(currentMillis: Long): Long =
    LibraryRouter.incident(2, 0, currentMillis)

/** A false-only platform result carries no invented cause. Cancellation keeps coroutine semantics. */
internal data class DurableUiAttemptResult(val succeeded: Boolean, val failure: Exception? = null)

internal suspend fun runDurableUiAttempt(block: suspend () -> Boolean): DurableUiAttemptResult = try {
    DurableUiAttemptResult(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    DurableUiAttemptResult(false, failure)
}

internal suspend fun runDurableUiBooleanAttempt(
    block: suspend () -> Boolean,
): Boolean = runDurableUiAttempt(block).succeeded

internal suspend fun runCommittedDurableUiBooleanAttempt(
    block: suspend () -> Boolean,
): Boolean = runDurableUiBooleanAttempt {
    withContext(Dispatchers.IO + NonCancellable) { block() }
}

internal fun submitCommittedDurableUiBooleanAttempt(
    block: suspend () -> Boolean,
    onTerminal: (Boolean) -> Unit,
) {
    committedDurableUiScope.launch {
        val result = runCommittedDurableUiBooleanAttempt(block)
        runCatching { onTerminal(result) }
    }
}

/** Android owns jobs and failure identities. A superseded draft rereads
 * immediately without resetting the lifetime's failure announcement. */
internal suspend fun hydrateRecordingPreferences(
    pending: () -> Boolean,
    revision: () -> Long = { 0L },
    report: (Exception?) -> Unit,
    read: suspend () -> DurableUiAttemptResult,
) {
    var retry = DURABLE_UI_RETRY_INITIAL_MILLIS
    var reported = false
    while (pending()) {
        val before = revision()
        val outcome = read()
        val state = (if (outcome.succeeded) 1 else 0) or (if (revision() != before) 2 else 0) or
            (if (reported) 4 else 0)
        when (LibraryRouter.route(0x53540006, state)) {
            0 -> return
            1 -> { retry = DURABLE_UI_RETRY_INITIAL_MILLIS; continue }
            2 -> { report(outcome.failure); reported = true }
        }
        kotlinx.coroutines.delay(retry)
        retry = nextDurableUiRetryDelayMillis(retry)
    }
}
