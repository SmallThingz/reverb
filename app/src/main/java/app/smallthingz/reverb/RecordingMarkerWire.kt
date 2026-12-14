package app.smallthingz.reverb

internal object RecordingMarkerWire {
    init { System.loadLibrary("reverb_file_move") }
    const val LEGACY = 37
    const val CURRENT = 41
    const val FIELDS = 7
    const val PROCESS_OWNER_BYTES = 20
    const val PROCESS_OWNERS_PER_BLOCK = 64
    external fun encode(
        bytes: ByteArray, armed: Boolean, pid: Int, elapsed: Long, started: Long,
        armedElapsed: Long, packageUpdate: Long, boot: Int,
    ): Boolean
    external fun decode(bytes: ByteArray, hasBoot: Boolean, output: LongArray): Boolean
    // RIP1 version:8, row bytes:8, owner count:16. A negative result rejects the header.
    external fun pendingHeader(bytes: ByteArray, writeCount: Int, maximum: Int): Int
    external fun pendingBlock(bytes: ByteArray, fields: LongArray, version: Int, rows: Int, write: Boolean): Boolean
    external fun selectProcessOwners(block: ByteArray, rows: Int, output: LongArray, previous: Int): Int
    // Capture result: -1 failed proof, 0 settled, 1 pending. Zero plan stops replay.
    const val PENDING = 1
    const val PROVE = 2
    const val FINAL = 8
    external fun startupPass(pass: Int, capture: Int, processPending: Boolean): Int
    external fun processSweep(count: Int, cursor: Int): Long
    external fun unexpectedAppExit(reason: Int, status: Int): Boolean
    const val SESSION = 1
    const val REFERENCE = 2
    const val EXACT = 4
    external fun matchIncident(
        leftKind: Int, leftPid: Int, leftStarted: Long, leftArmed: Long, leftOccurred: Long, leftObservation: Long,
        rightKind: Int, rightPid: Int, rightStarted: Long, rightArmed: Long, rightOccurred: Long, rightObservation: Long,
    ): Int
}
