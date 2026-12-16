package app.smallthingz.reverb

/** Synchronous Rust chunk writer. Keep the same descriptor for writes, syncs and recovery. */
internal object CaptureWriter {
    const val SIZE = 0
    const val TIME = 1
    const val LOOPING = 2
    const val PROBE_BOUND = 4 // Configure grant only; legacy Rust ignores this bit and returns -1 for one-shot.

    // Packed one-shot ceiling below an exclusive live bound. Older Rust returns -1.
    const val INTERIOR = 8

    init {
        System.loadLibrary("reverb_file_move")
    }

    external fun available(mode: Int, limit: Long, used: Long, seconds: Double, rate: Int, frame: Int): Long
    /** Without INTERIOR: zero disables. Positive: aligned append ceiling. Negative: probe-only bound (inverted). */
    external fun grant(mode: Int, retention: Long, rate: Int, frame: Int): Long
    external fun trim(mode: Int, limit: Long, used: Long, seconds: Double, units: Long, rate: Int, frame: Int): Long
    const val ACTIVE_BOUNDARY = -1L
    const val RETIRE = -2L

    /** Zero: settled. Positive: aligned prefix bytes to remove. Negative: action above. */
    external fun loopCut(
        mode: Int, limit: Long, used: Long, seconds: Double, frames: Long,
        rate: Int, frame: Int, active: Boolean, exact: Boolean,
    ): Long
    external fun oneShotSuffix(tile: LongArray, remaining: Int, mode: Int, limit: Long, deferred: Boolean): Int
    external fun window(
        tile: LongArray, rows: Int, mode: Int, clock: Int, start: Double, end: Double, endCap: Long,
    ): Boolean
    // Range admission, halo clipping and reference settlement reuse the catalog tile.
    external fun rangeAdmission(tile: LongArray, start: Double, end: Double, duration: Double, rate: Int,
        frameEnd: Long, liveRows: Int, source: java.util.function.LongBinaryOperator?): Int
    enum class RangeEffect {
        ADMIT, LEFT_ENDPOINT, RIGHT_ENDPOINT, LEFT_READ, RIGHT_READ, LEFT_PIN, RIGHT_PIN, FINISH_LEFT, PUBLISH,
        UNDO_SELECTED, UNDO_LEFT, UNDO_RIGHT, INVALID_FRAME, FAILED_READ, ADMIT_PUBLISH,
    }
    external fun rangeTransaction(tile: LongArray, left: Int, right: Int, radius: Int, knownRightFrame: Int,
        effects: java.util.function.LongBinaryOperator): Boolean
    external fun encodeIndex(bytes: ByteArray, first: Int, count: Int, generation: Long, next: Int): Int
    external fun indexSpan(bytes: ByteArray, length: Int, previous: Long, next: Long): Long
    enum class Publish { OPEN, INSPECT, DELETE, REOPEN, COLLISION, PACK, CHECKSUM, WRITE, FORCE, CLOSE, ATOMIC, REPLACE, TOO_BIG }
    external fun publishIndex(count: Int, previous: Long, next: Int, reuse: ByteArray?, output: ChunkIndexSink): Long
    external fun readIndex(input: ChunkIndexInput, length: Int, supersedeGeneration: Long): ByteArray?
    const val TERMINAL = 4 // boundary flags only
    enum class Boundary { CONFIGURE, CHECKPOINT, CLOSE, MAINTAIN, CLEAR, CLEAR_ONE }
    enum class Effect {
        CHANGED, ACTIVE, FINALIZE, APPLY, GRANT, INTERIOR, EXCEEDED, CLEAR_PENDING,
        MARK_PENDING, TRIM_LOOP, TRIM_SINGLE, ACTIVE_HEADER, RETRY_RECORDS, RETRY_MARKERS, INDEX,
        PRESERVATION, LOADED, CLOSE_ACCESS, CLOSED,
        ELIGIBLE, NEEDS_MORE, LOOP_STEP, SINGLE_STEP, EMPTY, REMOVE_FIRST, FINISH_CLEAR,
    }
    enum class Partial { OBSERVE, COMMIT, PRESERVE, RESTORE, LENGTH, POSITION }
    external fun limit(mode: Int, requested: Long, frame: Int): Long
    external fun boundary(operation: Int, mode: Int, requested: Long, rate: Int, channels: Int, sampleBytes: Int,
        defer: Boolean, effects: java.util.function.LongBinaryOperator): Int
    external fun partial(start: Long, requested: Int, frame: Int, effects: java.util.function.LongBinaryOperator): Int
    external fun advanceSlot(bytes: ByteArray, previous: Long, state: Int, checksum: Int, payload: Long, frames: Long): Int

    enum class CreateChunk {
        PIN, LIVE, LIVE_COLLISION, SOURCE, DISK_COLLISION, UNKNOWN_SOURCE, MARKER, PENDING_MARKER,
        UNKNOWN_MARKER, DELETE_MARKER, MARKER_FAILURE, FORCE_CHUNKS, TIMESTAMP, PREDECESSOR,
        PREPARE, RESERVE, OPEN, HEADER_PIN, HEADER, NEXT, PUBLISH,
    }
    external fun createChunk(bytes: ByteArray, id: Int, predecessor: Long, io: java.util.function.LongBinaryOperator): Boolean
    enum class SealChunk { GUARD, PREPARE, SLOT_PIN, SLOT_WRITE, ENCODE_FAILED, CLOSE, CLEAR, DROP_EMPTY, POISON, CONTINUE }
    external fun sealChunk(bytes: ByteArray, previous: Long, payload: Long, frames: Long,
        continuing: Boolean, io: java.util.function.LongBinaryOperator): Boolean

    enum class LiveRetirement { CLEAR_HEAD, TRIM_HEAD, TRIM_TAIL }
    enum class RetireLive {
        TAIL, VERIFY, HAS_ACTIVE_PAYLOAD, SEAL, MARKER, CLOSE, REMOVE, ROLLBACK, ROLLBACK_FAILED,
        CLOSE_FAILURE, PENDING, KEEP_BARRIER, CLEAR_BARRIER, HAS_LEASE, REMEMBER, DELETE, REPORT,
    }
    external fun retireLive(kind: Int, io: java.util.function.LongBinaryOperator): Int
    enum class RetryMarker { WORKER_OWNED, REMOVE }
    external fun retryMarkers(ids: IntArray, count: Int, preserveWorker: Boolean, io: java.util.function.LongBinaryOperator): Boolean
    enum class Retirement {
        PINNED, DEFER, RECOVER, PENDING_MARKER, FORCE_MARKER, CLEAR_BARRIER,
        EXISTING_CLAIM, FORCE_CHUNKS, SOURCE_STATE, REGULAR, PROOF, PRESERVE_SOURCE,
        ACQUIRE, INVALIDATE, CLAIM_STATE, CLAIM_PROOF, UNLINK, PRESERVE_CLAIM,
        FORGET_CLAIM, REMOVE_MARKER, RELEASE, REMEMBER, UNAVAILABLE, NOT_REGULAR,
    }
    external fun matchesRetirement(fields: LongArray, id: Long, created: Long, rate: Int, channels: Int,
        format: Int, payload: Long, frames: Long, checksum: Int, generation: Long): Boolean
    external fun retire(replayOnly: Boolean, effects: java.util.function.IntUnaryOperator): Boolean
    enum class Recovery { NUMERIC, HIDDEN, FINISH }
    enum class Cold {
        MATCH, SAME_OBJECT, BIND, PINNED, UNBLOCK, KEEP, VERIFY, REPLAY, AMBIGUOUS,
        CLAIM, UNLINK, PRESERVE, STAGE, CHUNKS, NEXT, ABSENT, RECHECK, REMOVE, MARKERS, RELEASE,
    }
    external fun cold(operation: Int, deferred: Boolean, count: Int, ids: IntArray,
        effects: java.util.function.LongBinaryOperator): Int
    enum class Preservation { MOVE, RETRY, COPY_ONLY }
    enum class Preserve {
        MOVE, SOURCE_PRESENT, SOURCE_MISSING, TARGET_MISSING, UNCHANGED, MOVED,
        SYNC_TARGET, SYNC_SOURCE, RELEASE, UNCERTAIN, CHANGED, PENDING_CHANGED,
        COPY, VERIFY_TARGET, VERIFY_SOURCE, VERIFY_IDENTITY, COMMIT_COPY,
        CLAIM, PROOF, UNLINK, RESCUE,
    }
    external fun preserve(operation: Int, effects: java.util.function.IntPredicate): Boolean
    enum class Shrink { ACTIVE_SYNC, PENDING, PIN, FORCE_ACTIVE, MARK, RETIRE, SHORTEN, NEXT, COUNT, TILE, PREPARE, REFRESH_TAIL, EXCEEDS }
    external fun shrink(mode: Int, limit: Long, firstCut: Long, deferred: Boolean, exact: Boolean, catalog: LongArray?,
        effects: java.util.function.LongBinaryOperator): Int
    enum class Truncate {
        PIN_AND_DISARM, REQUIRE_UNREFERENCED, INVALID_SPAN, FINALIZE, MARKERS, PREPARE,
        OPEN, COPY, SEAL, CLOSE, READ_REPLACEMENT, MOVE, READ_TARGET, MATCHES, ORIGINAL, UNCERTAIN, INSTALL, FORCE, RESTORE,
    }
    external fun truncate(payload: Long, offset: Long, keep: Long, frame: Int, rate: Int, created: Long,
        effects: java.util.function.LongBinaryOperator): Boolean
    enum class OpenStore {
        DIRECTORIES, PRESERVED_STATE, PRESERVED_UNAVAILABLE, FORCE_PRESERVED, FORCE_CHUNKS, PRESERVED_COMPLETE,
        RETRY_PRESERVATION, DISCARD_TEMP, RECOVER_PINS, LOADED, CHECKPOINT,
    }
    external fun openStore(source: ChunkStoreOpen): Boolean
    external fun reconcile(projection: ByteArray?, chunks: ChunkRecovery): Boolean
    const val DUPLICATE_ID = -2
    /** With next = -1, order the full ring or report a repeated row ID. */
    external fun orderRecovered(ids: IntArray, next: Long): Int
    external fun checkpoint(header: ByteArray): Int
    external fun chunkFacts(header: ByteArray, length: Long, facts: LongArray): Int
    enum class Reopen { PIN, SCRATCH, CHECKSUM, ACCESS, PRESERVE, LENGTH, CLOSE, SEAL }
    external fun reopenActive(actual: Long, aligned: Long, durable: Long, checksum: Int, io: java.util.function.LongBinaryOperator): Int
    external fun encodeChunkHeader(
        bytes: ByteArray, id: Int, created: Long, rate: Int, channels: Int, format: Int,
        continues: Boolean, state: Int, checksum: Int, payload: Long, frames: Long,
    ): Boolean
    external fun encodeChunkSlot(
        bytes: ByteArray, generation: Long, state: Int, checksum: Int, payload: Long, frames: Long,
    ): Int
    external fun recover(actual: Long, frame: Int, finalized: Boolean, payload: Long, frames: Long): Long
    external fun trimSuffix(payload: Long, offset: Long, keep: Long, frame: Int): Long
    external fun prefix(start: Long, observed: Long, requested: Int, frame: Int): Int

    /** Zero: stop. Positive: write count. Negative: write the inverted count and seal. */
    external fun plan(
        count: Int, mode: Int, retention: Long, used: Long, seconds: Double,
        rate: Int, frame: Int, payload: Long,
    ): Int
}

/** Invocation-local projection of the store under its existing monitor. */
internal interface ChunkRecovery {
    fun evidence(ids: IntArray, buffer: ByteArray, count: Int)
    fun partition(indexed: Boolean): IntArray
    fun preserve(ids: IntArray, count: Int, gaps: Int)
    fun retired(buffer: ByteArray): Int
    fun publish(ids: IntArray, generation: Long, next: Int)
}

/** Cold store effects are synchronous under the store monitor. */
internal interface ChunkStoreOpen {
    fun phase(operation: Int, slot: Int): Int
    fun slot(slot: Int, supersede: Long): ByteArray?
    fun inventory(): ChunkRecovery
}
