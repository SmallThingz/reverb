package app.smallthingz.reverb

/** Phases 0..5 are publication events. Other events are private to the owner. */
internal object ClearPlan {
    const val USER = 6
    const val PLATFORM = 7
    const val TEARDOWN = 8
    const val SAMPLE = 9
    const val ACK = 32
    const val RELEASE = 64
    const val CANCEL_TILE = 128
    private const val START_PLAN = 288
    private const val PREPARE_PLAN = START_PLAN + 5 * 3
    private const val PREPARE_ELIGIBILITY = PREPARE_PLAN + 12 * 3
    private const val ACCEPT = -2
    private val table = CapturePolicy.clearOwnerTable().also { check(it.size == PREPARE_ELIGIBILITY + 8) }

    enum class StartEffect { REGISTER, FOREGROUND, ENQUEUE, FOREGROUND_FAILED, ENQUEUE_REJECTED }
    enum class PrepareEffect { CURRENT, SAMPLE_GENERATION, ELIGIBLE, HAS_HELD_AUDIO, HEALTHY,
        UNHEALTHY, DRAIN, SETTLED, UNSETTLED }

    fun runStart(effect: java.util.function.IntPredicate): Boolean = dispatch(START_PLAN, effect)
    fun runPrepare(effect: java.util.function.IntPredicate): Boolean = dispatch(PREPARE_PLAN, effect)

    // Interpreter only: Rust selects the next effect from the observed verdict.
    // A failed effect propagates without entering another JNI call or effect.
    private fun dispatch(base: Int, effect: java.util.function.IntPredicate): Boolean {
        var node = 0
        while (node >= 0) {
            val row = base + node * 3
            val observed = effect.test(table[row].toInt())
            node = table[row + if (observed) 2 else 1].toInt()
        }
        return node == ACCEPT
    }

    fun preparationEligible(same: Boolean, enabled: Boolean, accepted: Long, current: Long): Boolean {
        val key = (if (same) 1 else 0) or (if (enabled) 2 else 0) or (if (accepted == current) 4 else 0)
        return table[PREPARE_ELIGIBILITY + key].toInt() != 0
    }

    fun start(closed: Boolean, ready: Boolean, destroying: Boolean, executor: Boolean,
        occupied: Boolean, enabled: Boolean, same: Boolean): Boolean {
        var key = if (closed) 1 else 0
        if (ready) key = key or 2
        if (destroying) key = key or 4
        if (executor) key = key or 8
        if (occupied) key = key or 16
        if (enabled) key = key or 32
        if (same) key = key or 64
        return table[160 + key].toInt() != 0
    }

    fun read(event: Int, state: Int, closed: Boolean = false, destroying: Boolean = false): Int =
        table[event * 16 + state + (if (closed) 4 else 0) + (if (destroying) 8 else 0)].toInt() and 255

    fun phase(plan: Int): BufferClearPhase = BufferClearPhase.entries[(plan and 7) - 1]
}

/** Never takes the recorder intent or store lock. Admission and status publication
 * use the same short monitor; the worker can poll cancellation without blocking. */
internal open class BufferClearOwner(val id: Long, private val admissionLock: Any) {
    @Volatile private var signals = 0
    val cancelRequested: Boolean get() = signals and 1 != 0
    val failureRequested: Boolean get() = signals and 2 != 0

    fun request(event: Int, closed: Boolean, destroying: Boolean): Int = synchronized(admissionLock) {
        val plan = ClearPlan.read(event, signals, closed, destroying)
        if (plan != 0) signals = (plan ushr 3) and 3
        plan
    }

    fun publication(phase: BufferClearPhase): Int = ClearPlan.read(phase.ordinal, signals)

    // Read cancellation, then the failure escalation, then live teardown. Do not
    // re-sample the disposition under the later terminal publication lock.
    inline fun cancellationTerminal(destroying: () -> Boolean): BufferClearPhase {
        val cancelled = cancelRequested
        val failed = failureRequested
        return bufferClearCancellationTerminal(failed, cancelled, destroying())
    }
}
