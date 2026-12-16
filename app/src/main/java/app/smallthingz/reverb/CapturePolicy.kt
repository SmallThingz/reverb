package app.smallthingz.reverb

internal object CapturePolicy {
    init { System.loadLibrary("reverb_file_move") }

    external fun recordingStoragePath(rawPath: String, treePath: String?, mode: Int): Int
    external fun canonicalStorageTreePath(rawPath: String): String?
    external fun recordingNameAccepted(name: String, mode: Int): Boolean
    external fun generatedRecordingName(base: String, suffix: String, extension: String, reserve: Boolean): String?
    external fun readBytes(rate: Int, frame: Int, capacity: Int, visual: Boolean, foreground: Boolean): Int
    external fun bufferBytes(minimum: Int): Int
    external fun supports(flac: Boolean, pcm16: Boolean, rate: Int, channels: Int): Boolean
    external fun legacyChoice(field: Int, value: String): Int
    external fun standardRates(): IntArray
    external fun settingsRates(requested: Int, fallback: Int): IntArray
    external fun resolveRate(requested: Int, flac: Boolean, pcm16: Boolean, channels: Int,
        probe: java.util.function.IntPredicate): Int
    external fun exportSize(flac: Boolean, sampleFormat: Int): Long
    external fun exportFrames(flac: Boolean, pcm16: Boolean, rate: Int, channels: Int, sampleFormat: Int): Long
    external fun exportEdge(mode: Int, available: Double, first: Float, second: Float, limit: Double, end: Boolean): Double
    external fun selectionDuration(snapshot: Boolean, available: Double, start: Float, stop: Float): Double
    external fun durationWheelLimit(snapshot: Boolean, available: Double, start: Float, stop: Float,
        maximum: Double, end: Boolean): Double
    external fun durationRequest(requested: Double, maximum: Double): Float
    external fun durationBoundary(snapshot: Boolean, available: Double, start: Float, stop: Float,
        maximum: Double, end: Boolean): Float
    external fun durationSeconds(count: Int, first: Int, second: Int, third: Int): Int
    external fun convertRetention(toBytes: Boolean, amount: Long, rate: Int, channels: Int, width: Int): Long
    external fun retentionReadout(timeMode: Boolean, seconds: Int, bytes: Long, rate: Int, channels: Int, width: Int): Long
    external fun enabledValue(size: Boolean, frame: Int, enabled: Boolean, current: Long, fallback: Long): Long
    external fun availableBuffers(size: Boolean, loopTime: Long, loopSize: Long, oneTime: Long, oneSize: Long, frame: Int): Int
    const val MANUAL = 0
    const val AVAILABLE = 1
    const val STARTUP = 2
    external fun slot(mode: Int, preferred: Int, enabled: Boolean, full: Boolean, looping: Boolean): Int
    external fun tap(requested: Int, listening: Boolean, active: Int, enabled: Boolean, full: Boolean, looping: Boolean): Int
    external fun settingsLifetime(state: Int, event: Int): Int
    external fun settingsPlan(
        known: Boolean, oldRate: Int, oldFormat: Int, oldSource: Int, oldChannels: Int, oldRoute: Int,
        rate: Int, format: Int, source: Int, channels: Int, route: Int,
    ): Int
    external fun resumeLoop(
        size: Boolean, loopSeconds: Long, loopBytes: Long, oneSeconds: Long, oneBytes: Long, frameBytes: Int,
        looping: Boolean, one: Boolean, hold: Boolean, gate: Boolean, recording: Boolean, unchanged: Boolean,
    ): Boolean
    const val LIVE = 2
    const val DRAIN = 1
    external fun ingress(destroying: Boolean, listening: Boolean, authority: Boolean, enabled: Boolean, blocked: Boolean): Int
    external fun adoptReader(requested: Long, current: Long, listening: Boolean, running: Boolean): Int
    const val RESTART_WORDS = 5
    const val RESTART_ATTEMPTS = 0
    const val RESTART_AT = 1
    const val RETIRE = 0
    const val DETACH = 1
    const val BOUND = 2
    external fun reserveRestart(state: LongArray, continuity: Long, observedAt: Long): Int
    external fun publishRestart(state: LongArray, sameInput: Boolean, installed: Boolean,
        inputContinuity: Long, release: Long, continuity: Long, ingress: Int): Int
    external fun consumeRestart(state: LongArray, sameInput: Boolean, bytes: Int,
        epoch: Long, packet: Long, interrupted: Long): Boolean
    external fun needsStopEvidence(live: Boolean, packets: Int, blocked: Boolean, gate: Boolean,
        epoch: Long, interrupted: Long): Boolean
    // Synchronous cold-path effects, in recorder.rs ABI order.
    enum class StopEpisode { RESERVE, SEALED, QUEUE, DRAIN, FINISH, RESTART, FORCE_RELEASE }
    enum class StopEffect {
        HAS_EPISODE, SAMPLE, ARMED, MISSING_EVIDENCE, PUBLISH_EVIDENCE,
        DRAINED, COMMIT_EVIDENCE, DROP_EVIDENCE, SYNC_FAILED, READING, WATCHDOG,
        CLAIM_DRAIN, DRAIN_POSTED, POST_DRAIN, DESTROYING, OWNS_DRAIN, SAMPLE_INPUT,
        ENABLED, PUBLISH_STOPPED, DRAIN_IO, DROP_DRAIN, RESTART_CURRENT, SAMPLE_DRAIN,
        REQUIRE_NO_EVIDENCE, RETIRE_DRAIN, SAMPLE_RECORD, WATCHDOG_STOP, CLAIM_FORCED_RELEASE,
        REVOKE_FORCED_RELEASE, PUBLISH_VACANCY,
    }
    external fun stopEpisode(episode: Int, effects: java.util.function.IntPredicate): Boolean
    enum class InputEffect {
        SEAL, CURRENT, RELEASE, PREPARE, CREATE, INSTALL, DISCARD, INITIALIZED,
        START, RECORDING, ARM, READY, QUEUE, ACTIVATE,
        PENDING_STOP, SEAL_STOP, RETIRE_STOP, CONFIGURE, SELECT_TARGET, PUBLISH_READY,
        WRITABLE, SAMPLE_GENERATION, PAUSE, RETRY_ALLOWED, RETRY, TRIM,
    }
    const val STARTED = 1
    const val INVALID_INPUT = 2
    external fun startInput(recovery: Boolean, effect: java.util.function.IntPredicate): Int
    external fun drainCurrent(continuity: Long, currentContinuity: Long, command: Long, currentCommand: Long,
        release: Long, currentRelease: Long, owned: Boolean, listening: Boolean, enabled: Boolean): Boolean
    external fun drainOverflow(authority: Boolean, owned: Boolean, epoch: Long, interrupted: Long,
        command: Long, currentCommand: Long, release: Long, currentRelease: Long, enabled: Boolean): Boolean
    external fun syncDue(destroying: Boolean, listening: Boolean, attached: Boolean, previous: Long, now: Long): Boolean
    external fun durabilityInterval(): Long
    const val DROP_FOREGROUND = 1
    const val RESTORE_MIC = 2
    external fun restoreForeground(exportEnded: Boolean, timedOut: Boolean, listening: Boolean, enabled: Boolean, blocked: Boolean): Int
    external fun automaticStop(destroying: Boolean, requested: Long, current: Long, listening: Boolean): Boolean
    external fun stopDisposition(intent: Boolean, incident: Boolean): Int
    external fun probeInputs(routes: Int, route: Int, sources: Int, source: Int, channels: Int, channel: Int,
        formats: Int, format: Int, probe: java.util.function.IntPredicate): Boolean
    const val TOGGLE = 1
    const val EXACT_STOP = 2
    enum class Tap { REJECT, TOGGLE, STOP, REFRESH, TILE_TOGGLE, TILE_STOP }
    external fun tapRoute(tap: Long, lastStop: Long, exact: Boolean, tile: Boolean): Int
    external fun configurationRetry(unavailable: Boolean, blocked: Boolean, admitted: Boolean,
        pending: Boolean, listening: Boolean, closing: Boolean, other: Boolean): Boolean
    external fun routeTap(tap: Long, lastStop: Long, exact: Boolean): Int
    external fun exactStop(ready: Boolean, inputOwned: Boolean, recordOwned: Boolean, release: Long,
        currentRelease: Long, continuity: Long, currentContinuity: Long, sameSlot: Boolean,
        listening: Boolean, enabled: Boolean): Boolean
    const val OPEN_INPUT = 1
    const val RETRY_INPUT = 2
    const val PAUSE_INPUT = 3
    external fun openInput(writable: Boolean, requested: Long, current: Long, destroying: Boolean, listening: Boolean): Int
    external fun recoveryCurrent(destroying: Boolean, sameInput: Boolean, release: Long, currentRelease: Long,
        continuity: Long, currentContinuity: Long, listening: Boolean, enabled: Boolean): Boolean
    const val SELECT = 0
    const val START = 1
    const val STOP = 2
    const val HANDOFF = 3
    const val WRITE_SLOT = 1
    const val WRITE_ENABLED = 2
    const val WRITE_BOTH = 3
    const val RESERVE_STOP = 4
    const val ROLLBACK = 5
    const val RESERVATION_LOST = -2
    external fun intentWrites(valid: Boolean, previous: Boolean, start: Boolean, stored: Boolean): Boolean
    enum class Mutation {
        INVALID, WRITE_SLOT, WRITE_ENABLED, WRITE_BOTH, RESERVE_STOP, ROLLBACK,
        QUEUE_DRAIN, OWN_DRAIN, DURABLE, ACTIVATE, CLEAR_FAILURE, DISCONTINUE,
        VERSION_COMMAND, READ_COMMAND, ACCEPT_CONTROL, INGRESS, SELECT_SLOT, HANDOFF_SLOT, MARK_HANDOFF, ACCEPT_SELECTION,
    }
    const val REFRESH_TILES = 2
    const val ADOPT_READER = 3
    const val BEGIN_CAPTURE = 4
    external fun transition(kind: Int, valid: Boolean, previous: Boolean, stored: Boolean, active: Boolean,
        effect: java.util.function.IntPredicate): Int
    enum class Terminal {
        COMMIT, ROLLBACK, BLOCK_PERSISTENCE, REVOKE_AUTHORITY, RESERVE, OWN_DRAIN, DISABLE,
        NOTICE_CLEARED, NOTICE_RETAINED, DISMISS, PUBLISH, LOST_INTENT, LOST_MARKER,
    }
    external fun terminalStop(full: Boolean, effect: java.util.function.IntPredicate): Int
    const val ADMIT = 0
    const val RETRY_FOCUS = 1
    const val DENIED = 2
    external fun foregroundStep(event: Int, phase: Int, closing: Boolean, enabled: Boolean, timedOut: Boolean,
        blocked: Boolean, focused: Boolean, expected: Long, current: Long, ticket: Long, liveTicket: Long): Int
    const val TRANSFERRED = 1
    const val REFUSED = 2
    external fun shutdown(initialized: Boolean, writer: Boolean, ready: Boolean, listening: Boolean,
        attached: Boolean, effect: java.util.function.IntPredicate): Int
    external fun lifetimeTable(): ByteArray
    external fun recordingTiles(): ByteArray
    external fun recordingTileDisplay(): ByteArray
    enum class SaveNoticeMode { REFRESH, LEGACY }
    enum class SaveNoticeEffect {
        ENSURE, SELECT, CANCEL_MISSING, ORPHANS, PRUNE_RENDERED, ALLOWED, PUBLISH, RETIRE_LEGACY,
        LEGACY_PRESENT, LEGACY_ACTIVE, RESULTS_BLOCKED, DELETE_LEGACY,
    }
    external fun saveNoticePass(mode: Int, loaded: Boolean, effect: java.util.function.IntPredicate)
    external fun quickTileHistory(count: Int, editing: Boolean, facts: Long): Int
    external fun quickTileSlots(occupied: Int, previous: Int): Int
    external fun quickTileComponents(occupied: Int, defaultState: Int, enabled: Int, disabled: Int,
        effect: java.util.function.IntBinaryOperator)
    external fun quickTileRows(raw: String, history: Boolean): IntArray?
    external fun quickTileWire(fields: String, history: Boolean): String?
    external fun quickTileSeconds(amount: Int, unit: Int): Int
    // 0 invalid, 1 admitted, 2 shortened. Unknown final duration is -1.
    external fun quickSaveStatus(seconds: Int, actualMillis: Long): Int
    external fun quickTileCurrent(expected: Long, actual: Long, live: Boolean, matches: Boolean, failed: Boolean): Boolean
    external fun saveStates(): ByteArray
    external fun foregroundTable(): ByteArray
    external fun retentionBytes(mode: Int, oneTime: Long, oneSize: Long, loopTime: Long, loopSize: Long,
        journal: Boolean): ByteArray?
    external fun readRetention(input: ByteArray, fields: LongArray): Int
    external fun retirementMarkerBytes(id: Long, created: Long, rate: Int, channels: Int, format: Int,
        bytes: Long, frames: Long, crc: Int, generation: Long, encodedIdentity: String): ByteArray?
    // Common fields, then v3 payload proof and packed UTF-16 identity offsets.
    external fun readRetirementMarker(trimmed: String): LongArray?
    external fun retentionPreferences(flags: Int, code: Int, oneTime: Long, oneSize: Long, loopTime: Long, loopSize: Long,
        fallbackOneTime: Long, fallbackOneSize: Long, fallbackLoopTime: Long, fallbackLoopSize: Long): LongArray?
    external fun retentionReadPlans(): ByteArray
    external fun retentionValue(size: Boolean, seconds: Long, bytes: Long, frame: Int): Long
    external fun retentionCommit(effect: java.util.function.IntPredicate): Boolean
    external fun retentionTransition(state: LongArray, event: Int, id: Long, flag: Boolean): Int
    external fun sampleControls(): ByteArray
    external fun sampleDeadline(press: Long, admitted: Boolean, held: Boolean): Long
    external fun sampleRemaining(deadline: Long, now: Long): Long
    external fun samplePrefix(press: Long, clocked: Boolean, start: Long, end: Long, rate: Int, frames: Int): Int
    external fun sampleWindow(state: LongArray, event: Int, rate: Int, width: Int, count: Int,
        held: Boolean, released: Boolean, release: Long, end: Long): Int
    external fun bootPacket(command: Long, expected: Long, continuity: Long, current: Long,
        end: Long, after: Long, bytes: Int): Boolean
    external fun bootCurrent(destroying: Boolean, persistenceBlocked: Boolean, foregroundBlocked: Boolean,
        listening: Boolean, valid: Boolean, enabled: Boolean, owned: Boolean, sameRecord: Boolean,
        microphone: Boolean, command: Long, current: Long, continuity: Long, generation: Long): Boolean
    external fun bootQuery(state: LongArray, event: Int, epoch: Long, start: Long, now: Long): Boolean
    external fun bootWorker(mode: Int, effect: java.util.function.IntUnaryOperator): Boolean
    external fun bootNotice(previous: Int, event: Int, value: Boolean, automatic: Boolean): Int
    external fun bootRetryPlan(): Int
    external fun bootDeadline(now: Long): Long
    external fun bootDelay(deadline: Long, now: Long, launches: Int): Long
    external fun bootAllowance(remaining: Long, pending: Boolean): Long
    external fun bootRemaining(created: Long, timeout: Long, now: Long): Long
    external fun bootAdmission(state: Int, event: Int, created: Long, timeout: Long, now: Long,
        visible: Boolean, allowed: Boolean): Int
    external fun inputWitness(state: Int, event: Int, value: Int, pending: Int, open: Boolean): Long
    external fun observationSlot(balance: Int, limit: Int, release: Boolean): Long
    external fun observationRetry(failed: Int): Long
    external fun observationEnd(wall: Long, start: Long, end: Long): Long
    external fun readStartNanos(first: Long, frame: Long, nanos: Long, rate: Int, end: Long, result: LongArray): Boolean
    external fun clearEligible(cancel: Boolean, destroying: Boolean, same: Boolean, enabled: Boolean,
        accepted: Long, current: Long): Boolean
    external fun clearOwnerTable(): ByteArray
    external fun clearProgress(complete: Boolean, total: Long, left: Long, chunks: Int, remaining: Int): Float
    enum class ClearEffect { CURRENT, AWAIT, ADMITTED, SNAPSHOT, RETIRE, PUBLISH }
    const val CLEAR_CANCELLED = 1
    const val CLEAR_COMPLETED = 2
    const val CLEAR_REJECTED = 3
    external fun runClear(effect: java.util.function.IntPredicate): Int
    const val MORE = 1
    const val LEASE_ONLY = 4
    external fun retentionSummary(a: Boolean, ab: Boolean, ap: Boolean, al: Boolean,
        b: Boolean, bb: Boolean, bp: Boolean, bl: Boolean): Int
    enum class Wake { STALE, PARK, INSPECT, DELAY, IMMEDIATE }
    external fun retentionAdmission(effect: java.util.function.IntPredicate): Int
    external fun saveRecoveryPlan(): ByteArray
    external fun savePercent(value: Float): Int
    external fun orderSaves(scratch: LongArray, count: Int): Boolean
    enum class SaveStep {
        BEGIN, RESET, WRITE, PUBLISH, REPLAY, CATALOG, COMMIT, PROVE, REBIND, UNSUPPRESS,
        UNMARK, UNPIN, RETIRE, DONE, SUPPRESSION_PENDING, MARKER_PENDING, INVALID;

        fun next(stage: Int, signal: Int = OK): SaveStep = entries[saveStep(ordinal, stage, signal)]
        companion object { const val FAILED = 0; const val OK = 1; const val REVISED = 2 }
    }
    // Inlined ordinals of save_publication::WritingEffect. No enum dispatch table.
    object WritingEffect {
        const val ATTEMPT = 0
        const val MISSING = 1
        const val CONFIRM_MISSING = 2
        const val SLOT = 3
        const val IDENTIFY = 4
        const val PROVE = 5
        const val RECHECK = 6
        const val PRESERVE = 7
        const val PERSIST = 8
        const val CLEANUP = 9
        const val QUEUE = 10
    }
    external fun recoverWriting(stage: Int, storage: Int, attempted: Boolean, created: Boolean,
        saved: Boolean, effect: java.util.function.IntPredicate): Boolean
    enum class SaveProgress { SOURCE, PCM, DRAIN, VERIFIED, RECHECK, PUBLISH, COPY, PUBLISHED, CATALOG, CLEANUP }
    external fun saveStep(previous: Int, stage: Int, signal: Int): Int
    external fun saveMaterialize(stage: Int, effect: java.util.function.IntUnaryOperator): Boolean
    external fun saveProgressValue(step: Int, done: Long, total: Double): Float
    external fun order(rates: IntArray, preference: Int): Int
}

internal fun captureReadByteCount(
    sampleRate: Int,
    frameBytes: Int,
    capacityBytes: Int,
    visualizationActive: Boolean,
    appUiForeground: Boolean,
): Int = CapturePolicy.readBytes(sampleRate, frameBytes, capacityBytes, visualizationActive, appUiForeground)

// Rust-generated continuation table: no JNI or callback per recovered job.
internal object SaveRecoveryPlan {
    enum class Step { RECEIVED, DROP, ADOPT, PROTECT, FAIL, QUEUE, DONE }
    private val table = CapturePolicy.saveRecoveryPlan().also { check(it.size == Step.entries.size * 2) }
    fun next(previous: Step, result: Boolean): Step =
        Step.entries[table[(previous.ordinal shl 1) + if (result) 1 else 0].toInt()]
}

// Stable ABI for the Rust-generated Save admission and export transition table.
internal object SavePolicy {
    private val table = CapturePolicy.saveStates().also { check(it.size == 463) }
    fun buffered(state: Int, event: Int): Int = table[324 + state * 6 + event].toInt()
    const val RETRY = 4
    const val SAVE = 8
    const val RECOVER = 16
    const val EXCLUSIVE = 32
    const val OPEN = 0
    const val PUBLISH = 1
    const val COMMIT = 2
    const val CANCEL = 3
    const val FAIL = 4

    fun rejection(closed: Boolean, timeout: Boolean, superseded: Boolean): Int =
        table[(if (closed) 1 else 0) or (if (timeout) 2 else 0) or (if (superseded) 4 else 0)].toInt() and 3

    fun admission(closed: Boolean, timeout: Boolean, exclusive: Boolean, durable: Boolean,
        recovering: Boolean, foreground: Boolean, full: Boolean): Int {
        var key = if (closed) 1 else 0
        if (timeout) key = key or 2
        if (exclusive) key = key or 8
        if (durable) key = key or 16
        if (recovering) key = key or 32
        if (foreground) key = key or 64
        if (full) key = key or 128
        return table[key].toInt()
    }

    fun transition(phase: Int, target: Int): Int = table[256 + phase * 4 + target - 1].toInt()

    enum class Terminal { ERROR, READY, CANCELLED, TIMEOUT }
    fun terminal(phase: Int, owned: Boolean, ready: Boolean): Terminal? {
        val key = phase * 4 + (if (owned) 1 else 0) + (if (ready) 2 else 0)
        return Terminal.entries.getOrNull(table[276 + key].toInt() - 1)
    }
    fun cancellation(closed: Boolean, timeout: Boolean): Int =
        table[296 + (if (closed) 1 else 0) + (if (timeout) 2 else 0)].toInt()

    const val HANDOFF = 1
    const val RETRYABLE = 2
    const val ALERT = 4
    fun presentation(phase: Int, retired: Boolean, startup: Boolean): Int =
        table[300 + phase + (if (retired) 4 else 0) + (if (startup) 8 else 0)].toInt()
    fun refresh(loaded: Boolean, failure: Boolean, explicit: Boolean): Int =
        table[316 + (if (loaded) 1 else 0) + (if (failure) 2 else 0) + (if (explicit) 4 else 0)].toInt()

    // Packed publication table shared with scan, receipt, failure and retirement.
    enum class Scan { SKIP, RETIRE, RECOVER, QUEUE, FAIL }
    private fun publication(index: Int): Int =
        (table[360 + index / 2].toInt() ushr ((index and 1) * 4)) and 15
    private fun flag(value: Boolean, mask: Int): Int = if (value) mask else 0
    fun scan(stage: Int, owned: Boolean, active: Boolean, error: Boolean): Scan {
        val code = publication((if (stage in 1..9) stage else 0) * 8 +
            flag(owned, 1) + flag(active, 2) + flag(error, 4))
        return Scan.entries[(code shl 28) shr 28] // signed nibble, including invalid -1
    }

    const val CAN_RETIRE = 1
    const val ADOPT = 2
    const val MATERIALIZE = 4
    fun receipt(owned: Boolean, retired: Boolean, same: Boolean, absent: Boolean,
        hydrated: Boolean, recovering: Boolean): Int = publication(80 + flag(owned, 1) +
        flag(retired, 2) + flag(same, 4) + flag(absent, 8) + flag(hydrated, 16) + flag(recovering, 32))

    enum class Delivery { QUEUED, DIRECT, CLAIM }
    fun delivery(before: Boolean, destroying: Boolean, timeout: Boolean, stale: Boolean, receipt: Boolean): Delivery =
        Delivery.entries[publication(144 + flag(before, 1) + flag(destroying, 2) + flag(timeout, 4) +
            flag(stale, 8) + flag(receipt, 16))]

    const val RETIRE_ABSENT = 0
    const val RETIRE_REMOVE = 1
    const val RETIRE_HANDOFF = 2
    fun retirement(present: Boolean, published: Boolean): Int =
        publication(176 + flag(present, 1) + flag(published, 2))
    fun canClaimFailure(current: Boolean, claimed: Boolean): Boolean =
        publication(180 + flag(current, 1) + flag(claimed, 2)) != 0
    val retainedHandoffLimit: Int get() = table[452].toInt() and 255

    fun progress(phase: CapturePolicy.SaveProgress, now: Long, previous: Long, done: Long, total: Double): Float {
        val step = phase.ordinal
        val delay = table[453 + step].toInt() and 255
        // Clock age uses JVM signed wrapping subtraction, like the released kernel.
        if (delay != 0 && now - previous < delay) return -1f
        return CapturePolicy.saveProgressValue(step, done, total)
    }
}
