package app.smallthingz.reverb

import java.io.IOException
import java.util.function.IntUnaryOperator

/** Synchronous storage effects; descriptors and captured proof objects never cross JNI. */
internal object DurablePinProgram {
    enum class Operation { BATCH, CLAIM, WRITE, COMMIT, ADMIT, SEALED, RESERVE, ABANDON }

    enum class Effect {
        CHECK_OLD_OBJECTS, CLAIM, WRITE_OWNED, UNREGISTER, CHECK_NEW_OBJECTS, LAST_AUTHORITY, FORCE_REFS, FORCE_STORE, FORCE_CHUNKS,
        BATCH_AUTHORITY, INVALIDATE_MEMBERSHIP, ENSURE_REFS, MARKER_ABSENT, PENDING_UNOWNED, CREATE_PENDING, IDENTIFY_PENDING,
        OPEN_PENDING, BIND_PENDING_FD, EMPTY_PENDING, INSTALL_OWNER, CLOSE_FAILED_CLAIM,
        WRITE_BYTES, FORCE_FILE, PROVE_WRITTEN, COMMIT,
        RENAME, PROVE_PUBLISHED,
        IN_SEALED_LEASE, QUEUED_DURABLE, PUBLISH_JOB, ADMISSION_OWNERSHIP, ABANDON_RESERVED, REPORT_OWNED,
        RESOLVE_REQUEST, RESERVE, LINK, PINS_DURABLE, WRITE_QUEUE,
        ROOT_MISSING, CREATE_ROOT, ROOT_IDENTITY, FORCE_PARENT, CHECK_CAPACITY, RESOLVE_DIRECTORY, EXCLUSIVE_MKDIR,
        RETURN_RESERVATION, FORCE_ROOT, CHECK_RESERVATION_PATH, CHECK_RESERVATION_ROOT, CHECK_RESERVATION_DIRECTORY,
        CHECK_EMPTY, REPEAT_DIRECTORY_IDENTITY, REPEAT_ROOT_IDENTITY, REMOVE_DIRECTORY,
    }

    init { System.loadLibrary("reverb_file_move") }
    private external fun runProgram(operation: Int, effect: IntUnaryOperator): Boolean

    fun run(operation: Operation, catchErrors: Boolean = true, effect: (Effect, Throwable?) -> Int) {
        var primary: Throwable? = null
        val accepted = runProgram(operation.ordinal) { step ->
            val op = Effect.entries[step]
            try {
                effect(op, primary)
            } catch (failure: Throwable) {
                if (!catchErrors && failure !is Exception) throw failure
                val previous = primary
                if (previous == null || op == Effect.UNREGISTER || op == Effect.REPORT_OWNED) primary = failure
                else if (previous !== failure) previous.addSuppressed(failure)
                -1
            }
        }
        primary?.let { throw it }
        if (!accepted) throw IOException("Unable to settle durable PCM publication")
    }
}
