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
    external fun encodeIndex(bytes: ByteArray, first: Int, count: Int, generation: Long, next: Int): Int
    external fun indexSpan(bytes: ByteArray, length: Int, previous: Long, next: Long): Long
    external fun readIndex(input: ChunkIndexInput, length: Int, supersedeGeneration: Long): ByteArray?
    const val DUPLICATE_ID = -2
    /** With next = -1, order the full ring or report a repeated row ID. */
    external fun orderRecovered(ids: IntArray, next: Long): Int
    external fun checkpoint(header: ByteArray): Int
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
