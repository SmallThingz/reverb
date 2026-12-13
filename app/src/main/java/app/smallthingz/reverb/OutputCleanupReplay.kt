package app.smallthingz.reverb

import java.util.function.IntUnaryOperator

/** Native replay decides when an exact journal entry may be retired. */
internal object OutputCleanupReplay {
    init { System.loadLibrary("reverb_file_move") }
    enum class Step { CLAIM, OBSERVE, VERIFY, CONFIRM_MISSING, CONFIRM_PARENT, DELETE }
    external fun run(file: Boolean, claim: Boolean, effect: IntUnaryOperator): Boolean
}
