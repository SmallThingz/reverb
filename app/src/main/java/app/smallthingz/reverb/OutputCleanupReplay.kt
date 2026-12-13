package app.smallthingz.reverb

import java.util.function.IntUnaryOperator

/** Native replay decides when an exact journal entry may be retired. */
internal object OutputCleanupReplay {
    init { System.loadLibrary("reverb_file_move") }
    external fun scan(raw: String, staging: Boolean, hint: Boolean): IntArray?
    // Resolve both operations before publication; no first-time JNI link after finalize.
    fun stagingPlan(kind: Int, current: Boolean, tracked: Boolean, format: Int) =
        stageRecovery(0, kind, current, tracked, format)
    fun stagingReceipt(previous: Int, published: Boolean) = stageRecovery(1, previous, published, false, 0)
    private external fun stageRecovery(op: Int, code: Int, flag: Boolean, tracked: Boolean, format: Int): Int
    enum class Step {
        CLAIM, OBSERVE, VERIFY, CONFIRM_MISSING, CONFIRM_PARENT, DELETE,
        MATCH_EXPECTED, INSTALL, REVOKE_STAGING, RETIRE_SNAPSHOT, RETIRE_EXACT,
        CLAIM_FRESH, REPLAY_CLAIM, SOURCE_STATE, SOURCE_CHANGED,
    }
    fun run(file: Boolean, claim: Boolean, effect: IntUnaryOperator) = route(0, file, if (claim) 1 else 0, effect)
    fun suppress(file: Boolean, exact: Boolean, effect: IntUnaryOperator) = route(1, file, if (exact) 1 else 0, effect)
    fun settleFile(authority: Boolean, claim: Int, effect: IntUnaryOperator) = route(2, authority, claim, effect)
    private external fun route(route: Int, flag: Boolean, state: Int, effect: IntUnaryOperator): Boolean
}
