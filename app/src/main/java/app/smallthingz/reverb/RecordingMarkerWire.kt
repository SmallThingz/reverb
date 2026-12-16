package app.smallthingz.reverb

import java.io.DataInputStream
import java.io.DataOutputStream

internal object RecordingMarkerWire {
    init { System.loadLibrary("reverb_file_move") }
    const val LEGACY = 37
    const val CURRENT = 41
    const val FIELDS = 7
    external fun encode(
        bytes: ByteArray, armed: Boolean, pid: Int, elapsed: Long, started: Long,
        armedElapsed: Long, packageUpdate: Long, boot: Int,
    ): Boolean
    external fun decode(bytes: ByteArray, hasBoot: Boolean, output: LongArray): Boolean
    // RIP1 version:8, row bytes:8, owner count:16. A negative result rejects the header.
    external fun pendingHeader(bytes: ByteArray, writeCount: Int, maximum: Int): Int
    external fun pendingBlock(bytes: ByteArray, fields: LongArray, version: Int, rows: Int, write: Boolean): Boolean
    // RIP2 version, current marker, retained count, owner triples, optional four SHA-256 words.
    external fun readProcessState(input: DataInputStream): LongArray?
    external fun writeProcessState(output: DataOutputStream, pid: Int, started: Long, owners: LongArray): Boolean
    // Capture result: -1 failed proof, 0 settled, 1 pending. Zero plan stops replay.
    const val PENDING = 1
    const val PROVE = 2
    const val FINAL = 8
    external fun startupPass(pass: Int, capture: Int, processPending: Boolean): Int
    external fun processSweep(count: Int, cursor: Int): Long
    external fun restartedAt(armed: Boolean, boot: Int, nowBoot: Int, armWall: Long,
        armElapsed: Long, wall: Long, elapsed: Long): Long
    external fun exitSlot(pid: Int, from: Long, through: Long, capture: Boolean, candidates: LongArray): Int
    external fun unexpectedAppExit(reason: Int, status: Int): Boolean
    const val SESSION = 1
    const val REFERENCE = 2
    const val EXACT = 4
    const val WRITE_FAILED = 1
    const val PUBLISHED = 2
    const val READ = 3
    const val PROCESS_READ = 4
    const val KNOWN_STOP = 5
    const val PRIOR_CAPTURE = 6
    const val START_CAPTURE = 7
    const val REPLAY_TARGET = 1
    const val WAKE = 4
    external fun barrier(event: Int, state: Int = 0, proof: Int = 0): Int
    external fun outage(facts: Int, pid: Int, start: Long, arm: Long, expected: Int, birth: Long, stopped: Long): Int
    external fun offer(queue: Int, existing: LongArray, pid: Int, started: Long, proof: Long, boundary: Long = 0): Int
    // Existing history followed by owner facts. Result indexes retain exact JVM object identities.
    external fun history(rows: LongArray, count: Int, action: Int, argument: Long): IntArray?
    external fun matchIncident(
        leftKind: Int, leftPid: Int, leftStarted: Long, leftArmed: Long, leftOccurred: Long, leftObservation: Long,
        rightKind: Int, rightPid: Int, rightStarted: Long, rightArmed: Long, rightOccurred: Long, rightObservation: Long,
    ): Int
}
