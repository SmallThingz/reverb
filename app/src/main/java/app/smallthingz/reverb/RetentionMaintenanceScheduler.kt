package app.smallthingz.reverb

import app.smallthingz.reverb.ServiceWire.Idle

/**
 * Rust owns transitions. A single private monitor makes the committed words and
 * all owner queries atomic. Polls (including the clean durability tick) never
 * enter JNI. No native handle or teardown order is required.
 */
internal class RetentionMaintenanceSchedulerState {
    private val state = LongArray(5) // flags, pass, lifetime, admission, claimed admission
    private companion object {
        const val ACTIVE = 1L
        const val QUEUED = 2L
        const val BLOCKED = 4L
        const val REARM = 0
        const val FAIL_OBSERVATION = 1
        const val CLEAR = 2
        const val OBSERVE = 3
        const val OBSERVE_GENERATION = 4
        const val RETRY = 5
        const val SETTLE = 6
        const val CANCEL = 7
        const val FAIL = 8
        const val CLEAR_GENERATION = 9
        const val SETTLE_WAKE = 16
    }

    private fun transition(event: Int, id: Long = 0, flag: Boolean = false): Int =
        CapturePolicy.retentionTransition(state, event, id, flag).also { check(it >= 0) }

    fun rearmAfterConfiguration() {
        synchronized(state) { transition(REARM) }
    }

    fun observationGeneration(): Long? = synchronized(state) {
        if (state[0] and BLOCKED == 0L) state[3] else null
    }

    fun failObservation(generation: Long): Boolean = synchronized(state) {
        transition(FAIL_OBSERVATION, generation) != 0
    }

    fun isActive(): Boolean = synchronized(state) { state[0] and ACTIVE != 0L }

    fun clear() {
        synchronized(state) { transition(CLEAR) }
    }

    fun claimObservedNeed(needed: Boolean, observedGeneration: Long? = null): Long? = synchronized(state) {
        val claimed = if (observedGeneration == null) transition(OBSERVE, flag = needed)
            else transition(OBSERVE_GENERATION, observedGeneration, needed)
        if (claimed != 0) state[1] else null
    }

    fun claimActiveRetry(): Long? = synchronized(state) {
        if (transition(RETRY) != 0) state[1] else null
    }

    fun completePass(passId: Long, needsMore: Boolean): Boolean =
        settlePass(passId, needsMore, mayWaitForLease = { false }) != RetentionPassCompletion.STALE

    fun settlePass(
        passId: Long,
        needsMore: Boolean,
        mayWaitForLease: () -> Boolean,
    ): RetentionPassCompletion = synchronized(state) {
        val outcome = RetentionPassCompletion.entries[transition(SETTLE, passId, needsMore)]
        // Only ask the live recorder after the old ticket is retired. A reentrant
        // callback can install a new owner; never write stale state on its return.
        if (outcome == RetentionPassCompletion.WAIT_FOR_LEASE && !mayWaitForLease())
            RetentionPassCompletion.RETRY else outcome
    }

    fun settleWake(passId: Long, summary: Int, idle: () -> Boolean): CapturePolicy.Wake {
        val plan = synchronized(state) {
            val choices = transition(SETTLE_WAKE + summary, passId)
            // Read live capture only after publishing retirement. A reentrant
            // observation can own a new ticket: never commit state after idle().
            if (choices ushr 8 != 0 && idle()) choices ushr 8 else choices
        }
        // Match the original second critical section. Rust supplied both choices.
        val selected = if (isActive()) plan ushr 4 else plan
        return CapturePolicy.Wake.entries[(selected and 15) - 1]
    }

    fun ownsPass(passId: Long): Boolean = synchronized(state) {
        state[0] and QUEUED != 0L && state[1] == passId
    }

    fun cancelPass(passId: Long): Boolean = synchronized(state) { transition(CANCEL, passId) != 0 }

    fun failPass(passId: Long): RetentionPassFailure = synchronized(state) {
        RetentionPassFailure.entries[transition(FAIL, passId)]
    }

    fun currentGeneration(): Long? = synchronized(state) {
        if (state[0] and ACTIVE != 0L) state[2] else null
    }

    fun clearGeneration(generation: Long): Boolean = synchronized(state) {
        transition(CLEAR_GENERATION, generation) != 0
    }
}

internal enum class RetentionPassFailure { BLOCKED, ALREADY_BLOCKED, SUPERSEDED, IGNORED }

internal enum class RetentionPassCompletion { STALE, COMPLETE, RETRY, WAIT_FOR_LEASE }

/** Store observations cannot cross a successful configuration or a latched failure boundary. */
internal fun observeRetentionMaintenancePass(
    state: RetentionMaintenanceSchedulerState,
    observe: () -> Boolean,
    onFailure: (Exception) -> Unit,
): Long? {
    val generation = state.observationGeneration() ?: return null
    val needed = try {
        observe()
    } catch (error: Exception) {
        if (state.failObservation(generation)) onFailure(error)
        return null
    }
    return state.claimObservedNeed(needed, generation)
}

/** Latch before failure cleanup: a successful seal must not retry the same failed maintenance. */
internal fun settleFailedRetentionPass(
    state: RetentionMaintenanceSchedulerState,
    passId: Long,
    onFailure: () -> Unit,
    onSuperseded: () -> Unit,
    onAlreadyBlocked: () -> Unit,
) {
    when (state.failPass(passId)) {
        RetentionPassFailure.BLOCKED -> onFailure()
        RetentionPassFailure.SUPERSEDED -> onSuperseded()
        RetentionPassFailure.ALREADY_BLOCKED -> onAlreadyBlocked()
        RetentionPassFailure.IGNORED -> Unit
    }
}

/** A claimed pass cannot touch storage until its current foreground owner accepts it on main. */
internal fun admitRetentionPassOnMain(
    state: RetentionMaintenanceSchedulerState,
    passId: Long,
    post: (Runnable) -> Boolean,
    mayRun: () -> Boolean,
    protect: () -> Boolean,
    submit: (Long) -> Unit,
    rejected: () -> Unit,
) {
    fun retire() { if (state.cancelPass(passId)) rejected() }
    val task = Runnable {
        val decision = CapturePolicy.retentionAdmission { effect ->
            when (effect) {
                0 -> state.ownsPass(passId)
                1 -> mayRun()
                2 -> protect()
                else -> error("Unknown retention admission effect")
            }
        }
        when (decision) {
            -1 -> retire()
            1 -> submit(passId)
        }
    }
    if (!post(task)) retire()
}

/** Called on main after capture, export and Clear have relinquished their foreground owners. */
internal fun settleIdleServiceLifetime(
    retention: RetentionMaintenanceSchedulerState,
    protectRetention: () -> Boolean,
    settingsActive: () -> Boolean,
    stopForeground: () -> Unit,
    stopService: () -> Unit,
) {
    val generation = retention.currentGeneration()
    ServiceWire.idle(generation != null) { op ->
        when (Idle.entries[op]) {
            Idle.PROTECT -> return@idle protectRetention()
            Idle.RETIRE -> retention.clearGeneration(checkNotNull(generation))
            Idle.ACTIVE -> return@idle retention.isActive()
            Idle.DROP -> stopForeground()
            Idle.SETTINGS -> return@idle settingsActive()
            Idle.STOP -> stopService()
        }
        true
    }
}

/** One pending audio wake per service, never a cached store observation. */
internal class RetentionReleaseHint(
    private val post: (Runnable) -> Boolean,
    private val inspect: () -> Unit,
    private val retry: (Runnable) -> Boolean,
) : Runnable, () -> Unit {
    private var queued = false

    // Only a refused release wake retries via main. The non-store observation
    // path calls enqueue() directly so rejection there cannot loop back to main.
    override fun invoke() { enqueue(release = true) }

    // Serialize enqueue success with concurrent releases. Handler.post only
    // queues work; no store I/O, lifetime admission or cleanup runs here.
    @Synchronized fun enqueue(release: Boolean = false): Boolean {
        if (queued) return true
        queued = true
        var accepted = false
        try {
            accepted = post(this) || (release && retry(this))
            return accepted
        } finally {
            if (!accepted) queued = false
        }
    }

    override fun run() {
        synchronized(this) { queued = false }
        inspect() // A release during inspection must be able to request another pass.
    }
}
