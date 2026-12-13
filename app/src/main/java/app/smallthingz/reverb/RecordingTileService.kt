package app.smallthingz.reverb

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.edit
import java.util.EnumMap
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class RecordingTileSnapshot(
    val listening: Boolean,
    val activeBuffer: ReverbService.BufferSlot?,
    val oneShotEnabled: Boolean,
    val oneShotFull: Boolean,
    val loopingEnabled: Boolean,
    val oneShotSeconds: Float = 0f,
    val loopingSeconds: Float = 0f,
    val commandGeneration: Long = Long.MIN_VALUE,
    val captureGenerationPending: Boolean = false,
    // False for cold/failure placeholders; trust travels with the retained counters.
    val durationCountersKnown: Boolean = false,
)

internal enum class RecordingTileCaptureState { UNAVAILABLE, GENERATION_PENDING, RECORDING }

internal fun recordingTileCaptureState(
    captureAllowed: Boolean,
    nativeInputRecording: Boolean,
    inputGeneration: Long,
    commandGeneration: Long,
): RecordingTileCaptureState = RecordingTileCaptureState.entries[TilePolicy.get(320,
    captureAllowed.bit(1) or nativeInputRecording.bit(2) or
        (inputGeneration == Long.MIN_VALUE).bit(4) or (inputGeneration == commandGeneration).bit(8),
)]

private fun Boolean.bit(mask: Int) = if (this) mask else 0

// One immutable Rust table for both threads. Only equality facts cross the
// policy boundary: generations stay full-width and Android retains all owners.
internal object TilePolicy {
    private val table = CapturePolicy.recordingTiles().also {
        check(it.size == 477) {
            "Recording tile ABI mismatch: expected 477 bytes, got ${it.size}; rebuild Kotlin and Rust together"
        }
    }
    fun get(offset: Int, key: Int): Int = table[offset + key].toInt()

    fun projection(
        slot: ReverbService.BufferSlot,
        snapshot: RecordingTileSnapshot,
        accepted: ReverbService.BufferSlot? = null,
    ): Int = get(0,
        (slot == ReverbService.BufferSlot.ONE_SHOT).bit(1) or snapshot.oneShotEnabled.bit(2) or
            snapshot.oneShotFull.bit(4) or snapshot.loopingEnabled.bit(8) or
            (snapshot.activeBuffer == slot).bit(16) or snapshot.listening.bit(32) or
            (accepted != null).bit(64) or (accepted == slot).bit(128),
    )

    fun runtime(intent: Boolean, active: Boolean, pending: Boolean): Int =
        get(336, intent.bit(1) or active.bit(2) or pending.bit(4))

    fun accepts(blocked: Boolean, owned: Boolean, current: Boolean): Boolean =
        get(344, blocked.bit(1) or owned.bit(2) or current.bit(4)) != 0

    fun publishFallback(stopped: Boolean, identical: Boolean): Boolean =
        get(352, stopped.bit(1) or identical.bit(2)) != 0

    enum class Stop { KEEP, REJECT, RETIRE, FALLBACK }
    fun stop(retiring: Boolean, owner: Boolean, live: Boolean, superseded: Boolean): Stop =
        Stop.entries[get(357, retiring.bit(1) or owner.bit(2) or live.bit(4) or superseded.bit(8))]

    const val COLD = 0
    const val LIVE = 1
    const val TERMINAL = 2
    const val LISTEN = 0
    const val FAILED = 8
    const val TRUSTED = 16
    const val UNKNOWN = 24
    const val DISCARD = 32
    const val READ = 8
    const val MERGE = 16
    const val FORCE = 32
    fun hydration(phase: Int, event: Int): Int = get(373, phase or event)

    const val SCHEDULE_SOURCE = 1
    const val RELEASE_MARKER = 8
    const val FIRST_WAKE_EFFECT = 3
}

internal enum class RecordingTileUiState {
    RECORDING,
    ACTIVE,
    AVAILABLE,
    FULL,
    DISABLED,
}

internal enum class RecordingTileClickAction {
    START,
    SWITCH,
    STOP,
    NONE,
}

internal fun recordingTileUiState(
    bufferSlot: ReverbService.BufferSlot,
    snapshot: RecordingTileSnapshot,
): RecordingTileUiState = RecordingTileUiState.entries[TilePolicy.projection(bufferSlot, snapshot) and 7]

internal fun recordingTileDurationSeconds(
    bufferSlot: ReverbService.BufferSlot,
    snapshot: RecordingTileSnapshot,
): Float = when (bufferSlot) {
    ReverbService.BufferSlot.ONE_SHOT -> snapshot.oneShotSeconds
    ReverbService.BufferSlot.LOOPING -> snapshot.loopingSeconds
}.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f

internal fun recordingTileShowsDuration(
    bufferSlot: ReverbService.BufferSlot,
    snapshot: RecordingTileSnapshot,
): Boolean = TilePolicy.projection(bufferSlot, snapshot) and 32 != 0

internal fun recordingTileRefreshPriority(
    bufferSlot: ReverbService.BufferSlot,
    snapshot: RecordingTileSnapshot,
): Int = if (recordingTileUiState(bufferSlot, snapshot) == RecordingTileUiState.RECORDING) 1 else 0

internal fun isTileCaptureActuallyRecording(
    listeningIntentEnabled: Boolean,
    runtimeCaptureActive: Boolean,
): Boolean = TilePolicy.runtime(listeningIntentEnabled, runtimeCaptureActive, false) and 1 != 0

internal fun recordingTileSnapshot(
    listeningIntentEnabled: Boolean,
    runtimeCaptureActive: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
    oneShotSeconds: Float = 0f,
    loopingSeconds: Float = 0f,
    commandGeneration: Long = Long.MIN_VALUE,
    captureGenerationPending: Boolean = false,
    durationCountersKnown: Boolean = false,
): RecordingTileSnapshot {
    val facts = TilePolicy.runtime(listeningIntentEnabled, runtimeCaptureActive, captureGenerationPending)
    return RecordingTileSnapshot(
        listening = facts and 1 != 0,
        activeBuffer = activeBuffer,
        oneShotEnabled = oneShotEnabled,
        oneShotFull = oneShotFull,
        loopingEnabled = loopingEnabled,
        oneShotSeconds = oneShotSeconds,
        loopingSeconds = loopingSeconds,
        commandGeneration = commandGeneration,
        captureGenerationPending = facts and 2 != 0,
        durationCountersKnown = durationCountersKnown,
    )
}

internal fun recordingTileClickAction(
    bufferSlot: ReverbService.BufferSlot,
    snapshot: RecordingTileSnapshot,
): RecordingTileClickAction = recordingTileQueuedClickAction(bufferSlot, snapshot, null)

/** Command intent may lead microphone startup; published tile state must still use actual capture. */
internal fun recordingTileQueuedClickAction(
    bufferSlot: ReverbService.BufferSlot,
    snapshot: RecordingTileSnapshot,
    acceptedCaptureBuffer: ReverbService.BufferSlot?,
): RecordingTileClickAction = RecordingTileClickAction.entries[
    (TilePolicy.projection(bufferSlot, snapshot, acceptedCaptureBuffer) shr 3) and 3
]

internal fun stoppedRecordingTileSnapshot(
    persisted: RecordingTileSnapshot,
    live: RecordingTileSnapshot?,
): RecordingTileSnapshot {
    val durations = live?.takeIf { it.durationCountersKnown } ?: persisted
    // A replay after a successful duration write usually already has the correct
    // counters. Reuse it without losing signed zero or noncanonical float bits.
    if (!persisted.listening && !persisted.captureGenerationPending &&
        persisted.durationCountersKnown == durations.durationCountersKnown &&
        persisted.oneShotSeconds.toRawBits() == durations.oneShotSeconds.toRawBits() &&
        persisted.loopingSeconds.toRawBits() == durations.loopingSeconds.toRawBits()) return persisted
    return persisted.copy(
        listening = false,
        captureGenerationPending = false,
        oneShotSeconds = durations.oneShotSeconds,
        loopingSeconds = durations.loopingSeconds,
        durationCountersKnown = durations.durationCountersKnown,
    )
}

internal fun recordingTileSnapshotAfterClear(
    previous: RecordingTileSnapshot,
    bufferSlot: ReverbService.BufferSlot,
): RecordingTileSnapshot = when (bufferSlot) {
    ReverbService.BufferSlot.ONE_SHOT -> previous.copy(oneShotFull = false, oneShotSeconds = 0f)
    ReverbService.BufferSlot.LOOPING -> previous.copy(loopingSeconds = 0f)
}

internal fun failClosedRecordingTileSnapshot(
    previous: RecordingTileSnapshot? = null,
): RecordingTileSnapshot = RecordingTileSnapshot(
    listening = false,
    activeBuffer = null,
    oneShotEnabled = false,
    oneShotFull = false,
    loopingEnabled = false,
    oneShotSeconds = previous?.oneShotSeconds ?: 0f,
    loopingSeconds = previous?.loopingSeconds ?: 0f,
    durationCountersKnown = previous?.durationCountersKnown == true,
)

internal fun runtimeRecordingTileFallbackSnapshot(
    cached: RecordingTileSnapshot?,
    activeBuffer: ReverbService.BufferSlot?,
    oneShotEnabled: Boolean,
    loopingEnabled: Boolean,
): RecordingTileSnapshot = (cached ?: failClosedRecordingTileSnapshot()).copy(
    listening = false,
    captureGenerationPending = false,
    activeBuffer = activeBuffer,
    oneShotEnabled = oneShotEnabled,
    oneShotFull = false,
    loopingEnabled = loopingEnabled,
)

internal fun tileHydrationCanApply(
    expectedGeneration: Long,
    currentGeneration: Long,
    expectedSnapshot: RecordingTileSnapshot?,
    currentSnapshot: RecordingTileSnapshot?,
): Boolean = TilePolicy.accepts(false, currentSnapshot === expectedSnapshot, expectedGeneration == currentGeneration)

internal data class OneShotFullPreferenceRollbackToken(
    val runtimeGeneration: Long,
    val rawValue: DurablePreferenceValueSnapshot,
)

internal data class OneShotFullRuntimeObservationDecision(
    val runtimeGeneration: Long,
    val latestRuntimeValue: Boolean,
    val preferenceWriteRequired: Boolean,
)

internal fun oneShotFullRuntimeObservationDecision(
    currentRuntimeGeneration: Long,
    currentPreferenceValue: Boolean,
    observedFull: Boolean,
): OneShotFullRuntimeObservationDecision = OneShotFullRuntimeObservationDecision(
    runtimeGeneration = currentRuntimeGeneration + 1L,
    latestRuntimeValue = observedFull,
    preferenceWriteRequired = currentPreferenceValue != observedFull,
)

internal fun oneShotFullPreferenceRollbackCorrection(
    rollbackGeneration: Long,
    currentRuntimeGeneration: Long,
    latestRuntimeValue: Boolean?,
): Boolean? =
    latestRuntimeValue?.takeIf { currentRuntimeGeneration != rollbackGeneration }

internal fun recordingTileRefreshTask(
    currentSnapshot: () -> RecordingTileSnapshot,
    render: (RecordingTileSnapshot) -> Unit,
): Runnable = Runnable { render(currentSnapshot()) }

/** A periodic wake-up reads current state at delivery, so multiple queued wakes are redundant. */
internal class PeriodicRecordingTileRefresh(
    private val enqueue: (Runnable) -> Boolean,
    render: Runnable,
) {
    private val queued = AtomicBoolean(false)
    private val task = Runnable {
        // A publication after the render reads its snapshot can still enqueue another wake.
        queued.set(false)
        render.run()
    }

    fun schedule() {
        if (queued.compareAndSet(false, true) && !enqueue(task)) queued.set(false)
    }
}

internal fun recordingTileSnapshotMayPublish(
    serviceDestroying: Boolean,
    sampledCommandGeneration: Long,
    currentCommandGeneration: Long,
): Boolean = TilePolicy.accepts(serviceDestroying, true, sampledCommandGeneration == currentCommandGeneration)

internal class RecordingTileHandoff(
    val source: ReverbService.BufferSlot,
    val target: ReverbService.BufferSlot,
    val generation: Long,
    private val cacheGenerationAtStart: Long,
    private val commandGeneration: Long,
) {
    // One lock-confined word: bit 0 reserves the publication wake, higher bits
    // count attempts. The Rust table owns all changes, including early wake-up.
    private var refresh = 0
    val sourceRefreshAttempts: Int get() = refresh ushr 1

    fun step(snapshot: RecordingTileSnapshot, cacheGeneration: Long, event: Int): Int {
        val action = TilePolicy.get(413, event or ((decision(snapshot, cacheGeneration) and 3) shl 2) or
            ((refresh and 1) shl 4) or (sourceRefreshAttempts >= TilePolicy.get(356, 0)).bit(32))
        refresh += action shr 4 // signed high nibble
        return action and 15
    }

    private fun decision(snapshot: RecordingTileSnapshot, cacheGeneration: Long = cacheGenerationAtStart) =
        TilePolicy.get(256,
            (cacheGeneration != cacheGenerationAtStart).bit(1) or
                (snapshot.commandGeneration == commandGeneration).bit(2) or
                snapshot.listening.bit(4) or snapshot.captureGenerationPending.bit(8) or
                (snapshot.activeBuffer == target).bit(16) or (snapshot.activeBuffer == source).bit(32),
        )

    fun shouldRetireFor(snapshot: RecordingTileSnapshot, cacheGeneration: Long): Boolean =
        decision(snapshot, cacheGeneration) and 1 != 0

    fun awaitsSourceRefresh(snapshot: RecordingTileSnapshot, cacheGeneration: Long): Boolean =
        decision(snapshot, cacheGeneration) and 2 != 0

    fun suppressesRecordingState(bufferSlot: ReverbService.BufferSlot, snapshot: RecordingTileSnapshot): Boolean =
        bufferSlot == target && decision(snapshot) and 4 != 0

    fun acknowledgesSource(bufferSlot: ReverbService.BufferSlot, snapshot: RecordingTileSnapshot): Boolean =
        bufferSlot == source && decision(snapshot) and 8 != 0
}

/** A token has no Service reference; a replacement incarnation revokes every older callback. */
internal class RecordingTileObservation internal constructor(val bufferSlot: ReverbService.BufferSlot) {
    // Unknown and present both lack proof of removal. Destruction retains that proof.
    internal var removed = false
    internal var active = true
}

internal enum class RecordingTileHandoffRefresh { SOURCE_RETRY, TARGET_ONLY, FULL_REFRESH }

/** Called under the live-listener lock. Presence is process-local and never inferred from unbinding. */
internal class RecordingTileHandoffController {
    private val observations = EnumMap<ReverbService.BufferSlot, RecordingTileObservation>(ReverbService.BufferSlot::class.java)
    private var nextGeneration = 0L
    var pending: RecordingTileHandoff? = null
        private set

    fun beginObservation(bufferSlot: ReverbService.BufferSlot): RecordingTileObservation =
        RecordingTileObservation(bufferSlot).also { observations[bufferSlot] = it }

    fun isCurrent(observation: RecordingTileObservation): Boolean =
        observation.active && observations[observation.bufferSlot] === observation

    fun observePresent(observation: RecordingTileObservation): Boolean {
        if (!isCurrent(observation)) return false
        observation.removed = false
        return true
    }

    fun observeRemoved(observation: RecordingTileObservation): RecordingTileHandoff? {
        if (!isCurrent(observation)) return null
        observation.removed = true
        return pending?.takeIf { it.source == observation.bufferSlot }
    }

    fun endObservation(observation: RecordingTileObservation) {
        // Destruction revokes callbacks, but does not revoke an explicit removal observation.
        observation.active = false
    }

    fun sourceWasRemoved(bufferSlot: ReverbService.BufferSlot): Boolean =
        observations[bufferSlot]?.removed == true

    fun begin(source: ReverbService.BufferSlot, target: ReverbService.BufferSlot,
              cacheGeneration: Long, commandGeneration: Long) {
        if (source == target) return
        pending = RecordingTileHandoff(source, target, ++nextGeneration, cacheGeneration, commandGeneration)
    }

    private fun step(handoff: RecordingTileHandoff, snapshot: RecordingTileSnapshot,
                     cacheGeneration: Long, event: Int): Int {
        val action = handoff.step(snapshot, cacheGeneration, event)
        if (action and TilePolicy.RELEASE_MARKER != 0) pending = null
        return action and 7
    }

    fun publication(snapshot: RecordingTileSnapshot, cacheGeneration: Long, request: Boolean): Int =
        pending?.let { step(it, snapshot, cacheGeneration, request.bit(1)) } ?: 0

    fun acknowledgeSource(observation: RecordingTileObservation, snapshot: RecordingTileSnapshot): ReverbService.BufferSlot? {
        if (!isCurrent(observation)) return null
        val handoff = pending ?: return null
        if (!handoff.acknowledgesSource(observation.bufferSlot, snapshot)) return null
        pending = null
        return handoff.target
    }

    fun nextRefresh(expected: RecordingTileHandoff, snapshot: RecordingTileSnapshot,
                    cacheGeneration: Long): RecordingTileHandoffRefresh? {
        if (pending !== expected) return null
        val action = step(expected, snapshot, cacheGeneration, 2 or sourceWasRemoved(expected.source).bit(1))
        return if (action == 0) null else RecordingTileHandoffRefresh.entries[action - TilePolicy.FIRST_WAKE_EFFECT]
    }
}

internal class RecordingTileClearToken internal constructor(
    internal val buffer: ReverbService.BufferSlot,
) {
    internal var resolved = false
    internal var observed: RecordingTileSnapshot? = null
    internal var oneShotFull = false
}

internal object RecordingQuickTileStateCache {
    private val stateLock = Any()
    private val oneShotFullPreferenceLock = Any()
    private var oneShotFullRuntimeGeneration = 0L
    private var latestRuntimeOneShotFull: Boolean? = null
    private val persistedReadExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "reverb-tile-persisted-state").apply { isDaemon = true }
    }

    @Volatile
    private var cachedSnapshot: RecordingTileSnapshot? = null
    private var stateGeneration = 0L
    private var readPhase = TilePolicy.COLD

    // Under stateLock. Each generation change installs or releases its own phase;
    // a stale worker can neither publish nor retire a replacement's claim.
    private fun readStep(event: Int): Int {
        val plan = TilePolicy.hydration(readPhase, event)
        readPhase = plan and 7
        return plan
    }

    private var runtimeOwner: Any? = null
    private var runtimeOwnerStopped = false
    private val pendingClears = EnumMap<ReverbService.BufferSlot, RecordingTileClearToken>(ReverbService.BufferSlot::class.java)
    private var completedClearGeneration = 0L
    private var oneShotClearGeneration = 0L

    /** The token has no Service/Context reference and is claimed before any store observation. */
    fun beginRuntime(owner: Any) {
        synchronized(stateLock) {
            runtimeOwner = owner
            runtimeOwnerStopped = false
            cachedSnapshot = failClosedRecordingTileSnapshot(cachedSnapshot)
            stateGeneration++
            readPhase = TilePolicy.COLD
        }
    }

    fun publicationGeneration(): Long = synchronized(stateLock) { stateGeneration }

    fun observationGeneration(): Long = synchronized(stateLock) { completedClearGeneration }

    fun oneShotFullObservationGeneration(): Long = synchronized(stateLock) { oneShotClearGeneration }

    fun publish(
        owner: Any,
        snapshot: RecordingTileSnapshot,
        expectedGeneration: Long? = null,
        durationsObserved: Boolean = false,
    ): Boolean {
        synchronized(stateLock) {
            if (!TilePolicy.accepts(runtimeOwnerStopped, runtimeOwner === owner,
                    expectedGeneration == null || expectedGeneration == completedClearGeneration)) return false
            cachedSnapshot = applyPendingClears(snapshot, durationsObserved)
            stateGeneration++
            readPhase = TilePolicy.LIVE
            return true
        }
    }

    /** Memory-only fallback. This is safe on the recorder audio thread and TileService main thread. */
    fun readNonBlocking(): RecordingTileSnapshot =
        cachedSnapshot ?: failClosedRecordingTileSnapshot()

    fun readCachedOrNull(): RecordingTileSnapshot? = cachedSnapshot

    /** Called under the handoff lock; the callback performs in-memory bookkeeping only. */
    fun <T> withCurrentSnapshot(block: (RecordingTileSnapshot, Long) -> T): T =
        synchronized(stateLock) { block(readNonBlocking(), stateGeneration) }

    fun snapshotOneShotFullPreferenceRollback(
        preferences: android.content.SharedPreferences,
    ): OneShotFullPreferenceRollbackToken = synchronized(oneShotFullPreferenceLock) {
        OneShotFullPreferenceRollbackToken(
            runtimeGeneration = oneShotFullRuntimeGeneration,
            rawValue = preferences.snapshotDurablePreferenceValue(PrefKey.QUICK_TILE_ONE_SHOT_FULL),
        )
    }

    fun observeRuntimeOneShotFull(context: Context, owner: Any, full: Boolean, expectedGeneration: Long? = null) {
        // Load preferences before taking the cache lock; only process-local apply is inside it.
        val preferences = getRecorderPreferences(context.applicationContext)
        preferences.contains(PrefKey.QUICK_TILE_ONE_SHOT_FULL.name)
        synchronized(oneShotFullPreferenceLock) {
            synchronized(stateLock) {
                if (!TilePolicy.accepts(runtimeOwnerStopped, runtimeOwner === owner,
                        expectedGeneration == null || expectedGeneration == oneShotClearGeneration)) return
                pendingClears[ReverbService.BufferSlot.ONE_SHOT]?.oneShotFull = full
                observeRuntimeOneShotFullLocked(preferences, full)
            }
        }
    }

    private fun observeRuntimeOneShotFullLocked(
        preferences: android.content.SharedPreferences,
        full: Boolean,
    ) {
        val decision = oneShotFullRuntimeObservationDecision(
            currentRuntimeGeneration = oneShotFullRuntimeGeneration,
            currentPreferenceValue = preferences.safeBoolean(PrefKey.QUICK_TILE_ONE_SHOT_FULL, false),
            observedFull = full,
        )
        if (decision.preferenceWriteRequired) preferences.edit {
            putBoolean(PrefKey.QUICK_TILE_ONE_SHOT_FULL, full)
        }
        // Every accepted store observation fences a failed Settings rollback, even if equal.
        latestRuntimeOneShotFull = decision.latestRuntimeValue
        oneShotFullRuntimeGeneration = decision.runtimeGeneration
    }

    fun reconcileOneShotFullAfterFailedSettings(
        preferences: android.content.SharedPreferences,
        token: OneShotFullPreferenceRollbackToken,
    ) {
        synchronized(oneShotFullPreferenceLock) {
            val correction = oneShotFullPreferenceRollbackCorrection(
                rollbackGeneration = token.runtimeGeneration,
                currentRuntimeGeneration = oneShotFullRuntimeGeneration,
                latestRuntimeValue = latestRuntimeOneShotFull,
            ) ?: return
            runCatching {
                preferences.edit {
                    putBoolean(PrefKey.QUICK_TILE_ONE_SHOT_FULL, correction)
                }
            }
        }
    }

    fun markServiceStopped(context: Context, owner: Any): RecordingTileSnapshot =
        checkNotNull(finishRuntime(context, stoppedOwner = owner))

    fun markRuntimeUnavailable(context: Context): RecordingTileSnapshot =
        checkNotNull(finishRuntime(context))

    fun markTileStartFailed(context: Context, publicationAtStart: Long): Boolean =
        finishRuntime(context, publicationAtStart = publicationAtStart) != null

    private fun finishRuntime(
        context: Context,
        stoppedOwner: Any? = null,
        publicationAtStart: Long? = null,
    ): RecordingTileSnapshot? {
        val appContext = context.applicationContext
        val stopped: RecordingTileSnapshot
        val expectedGeneration: Long
        synchronized(stateLock) {
            val plan = TilePolicy.stop(stoppedOwner != null, stoppedOwner === runtimeOwner, readPhase == TilePolicy.LIVE,
                publicationAtStart != null && stateGeneration != publicationAtStart)
            when (plan) {
                TilePolicy.Stop.KEEP -> return readNonBlocking()
                TilePolicy.Stop.REJECT -> return null
                TilePolicy.Stop.RETIRE -> runtimeOwnerStopped = true
                TilePolicy.Stop.FALLBACK -> Unit
            }
            stopped = failClosedRecordingTileSnapshot(cachedSnapshot)
            cachedSnapshot = stopped
            stateGeneration++
            readPhase = TilePolicy.TERMINAL
            expectedGeneration = stateGeneration
        }
        scheduleRead(appContext, expectedGeneration, stopped, stoppedOwner)
        return stopped
    }

    fun hydratePersistedAsync(context: Context) {
        val appContext = context.applicationContext
        val expectedGeneration: Long
        val expectedSnapshot: RecordingTileSnapshot?
        synchronized(stateLock) {
            if (readStep(TilePolicy.LISTEN) and TilePolicy.READ == 0) return
            expectedGeneration = stateGeneration
            expectedSnapshot = cachedSnapshot
        }
        scheduleRead(appContext, expectedGeneration, expectedSnapshot, null)
    }

    private fun scheduleRead(
        context: Context, generation: Long, expected: RecordingTileSnapshot?, stoppedOwner: Any?,
    ) {
        try {
            persistedReadExecutor.execute {
                // A Clear may invalidate the read, but not the duty to persist the
                // owner's latest counters. The cache remains usable on write failure.
                if (stoppedOwner != null) runCatching { persistOwnedDurations(context, stoppedOwner) }
                hydrate(context, generation, expected)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(stateLock) {
                if (tileHydrationCanApply(generation, stateGeneration, expected, cachedSnapshot)) {
                    readStep(TilePolicy.DISCARD)
                }
            }
        }
    }

    private fun hydrate(context: Context, generation: Long, expected: RecordingTileSnapshot?) {
        fun current() = tileHydrationCanApply(generation, stateGeneration, expected, cachedSnapshot)
        synchronized(stateLock) { if (!current()) return }
        val persisted = runCatching { readPersisted(context) }.getOrNull() ?: run {
            synchronized(stateLock) {
                if (!current() || readStep(TilePolicy.FAILED) and TilePolicy.READ == 0) return
            }
            // One joined listener, one attempt on this same worker; never retry in a loop.
            runCatching { readPersisted(context) }.getOrNull()
        }
        synchronized(stateLock) {
            if (!current()) return
            if (persisted == null) {
                readStep(TilePolicy.DISCARD)
                return
            }
            val plan = readStep(if (expected?.durationCountersKnown == true) TilePolicy.TRUSTED else TilePolicy.UNKNOWN)
            val fallback = if (plan and TilePolicy.MERGE != 0) stoppedRecordingTileSnapshot(persisted, expected) else persisted
            val hydrated = applyPendingClears(fallback)
            if (!TilePolicy.publishFallback(plan and TilePolicy.FORCE != 0, cachedSnapshot == hydrated)) return
            cachedSnapshot = hydrated
            stateGeneration++
        }
        RecordingQuickTiles.refreshCachedSnapshot(context, requestSystemRefresh = true)
    }

    private fun readPersisted(context: Context): RecordingTileSnapshot {
        val prefs = getRecorderPreferences(context)
        val buffers = getConfiguredBufferAvailability(context)
        return RecordingTileSnapshot(
            listening = false,
            activeBuffer = readCaptureBufferSlotPreference(prefs),
            oneShotEnabled = buffers.oneShotEnabled,
            oneShotFull = prefs.safeBoolean(PrefKey.QUICK_TILE_ONE_SHOT_FULL, false),
            loopingEnabled = buffers.loopingEnabled,
            oneShotSeconds = cachedTileDurationSeconds(
                prefs.safeLong(PrefKey.QUICK_TILE_ONE_SHOT_DURATION_MILLIS, 0L),
            ),
            loopingSeconds = cachedTileDurationSeconds(
                prefs.safeLong(PrefKey.QUICK_TILE_LOOPING_DURATION_MILLIS, 0L),
            ),
            durationCountersKnown = true,
        )
    }

    private fun applyPendingClears(snapshot: RecordingTileSnapshot, observed: Boolean = false): RecordingTileSnapshot {
        // Usually empty. Never allocate EnumMap iterators on periodic recorder publications.
        if (pendingClears.isEmpty()) return snapshot
        val one = pendingClears[ReverbService.BufferSlot.ONE_SHOT]
        val loop = pendingClears[ReverbService.BufferSlot.LOOPING]
        if (observed && snapshot.durationCountersKnown) {
            one?.observed = snapshot
            one?.oneShotFull = snapshot.oneShotFull
            loop?.observed = snapshot
            loop?.oneShotFull = snapshot.oneShotFull
            return snapshot
        }
        return snapshot.copy(
            oneShotSeconds = if (one == null) snapshot.oneShotSeconds else one.observed?.oneShotSeconds ?: 0f,
            oneShotFull = one?.oneShotFull ?: snapshot.oneShotFull,
            loopingSeconds = if (loop == null) snapshot.loopingSeconds else loop.observed?.loopingSeconds ?: 0f,
        )
    }

    fun beginBufferClear(owner: Any, bufferSlot: ReverbService.BufferSlot): RecordingTileClearToken? =
        synchronized(stateLock) {
            if (!TilePolicy.accepts(runtimeOwnerStopped, runtimeOwner === owner, true)) return@synchronized null
            RecordingTileClearToken(bufferSlot)
        }

    fun cancelBufferClear(token: RecordingTileClearToken) {
        synchronized(stateLock) { token.resolved = true }
    }

    fun recordBufferCleared(context: Context, token: RecordingTileClearToken) {
        val appContext = context.applicationContext
        val bufferSlot = token.buffer
        synchronized(stateLock) {
            if (token.resolved) return
            token.resolved = true
            completedClearGeneration++
            if (bufferSlot == ReverbService.BufferSlot.ONE_SHOT) oneShotClearGeneration++
            pendingClears[bufferSlot] = token
            cachedSnapshot = applyPendingClears(cachedSnapshot ?: failClosedRecordingTileSnapshot())
            stateGeneration++
            readStep(TilePolicy.DISCARD)
            // A terminal correction does not reclaim runtime authority after Service teardown.
            // Pending clears also mask any persisted read admitted before this write completes.
        }
        persistedReadExecutor.execute {
            val preferences = getRecorderPreferences(appContext)
            val editor = preferences.edit()
            synchronized(oneShotFullPreferenceLock) {
                synchronized(stateLock) {
                    if (pendingClears[bufferSlot] !== token) return@execute
                    val observed = token.observed
                    if (bufferSlot == ReverbService.BufferSlot.ONE_SHOT) {
                        observeRuntimeOneShotFullLocked(preferences, token.oneShotFull)
                    }
                    // Never persist the other buffer from an old Clear snapshot.
                    editor.apply {
                        putLong(if (bufferSlot == ReverbService.BufferSlot.ONE_SHOT)
                            PrefKey.QUICK_TILE_ONE_SHOT_DURATION_MILLIS
                        else PrefKey.QUICK_TILE_LOOPING_DURATION_MILLIS,
                            quickTileDurationMillis(if (bufferSlot == ReverbService.BufferSlot.ONE_SHOT)
                                observed?.oneShotSeconds ?: 0f else observed?.loopingSeconds ?: 0f))
                    }.apply()
                    pendingClears.remove(bufferSlot)
                }
            }
            RecordingQuickTiles.refreshCachedSnapshot(appContext, true)
            // Clear invalidated older reads. Admit a fresh read at the current stopped generation.
            hydratePersistedAsync(appContext)
        }
    }

    fun persistCurrentDurations(context: Context, owner: Any) {
        val appContext = context.applicationContext
        persistedReadExecutor.execute { persistOwnedDurations(appContext, owner) }
    }

    private fun persistOwnedDurations(context: Context, owner: Any?) {
        val preferences = getRecorderPreferences(context)
        val editor = preferences.edit()
        synchronized(stateLock) {
            if (runtimeOwner !== owner) return
            // Use the current counters, including a Clear accepted after this task was queued.
            val snapshot = cachedSnapshot ?: return
            if (!snapshot.durationCountersKnown) return
            editor.apply {
                putLong(PrefKey.QUICK_TILE_ONE_SHOT_DURATION_MILLIS,
                    quickTileDurationMillis(snapshot.oneShotSeconds))
                putLong(PrefKey.QUICK_TILE_LOOPING_DURATION_MILLIS,
                    quickTileDurationMillis(snapshot.loopingSeconds))
            }.apply()
        }
    }
}

internal fun quickTileDurationMillis(seconds: Float): Long {
    if (!seconds.isFinite() || seconds <= 0f) return 0L
    return (seconds.toDouble() * 1_000.0)
        .coerceAtMost(Long.MAX_VALUE.toDouble())
        .toLong()
}

internal fun cachedTileDurationSeconds(durationMillis: Long): Float =
    durationMillis.coerceAtLeast(0L).toDouble().div(1_000.0).toFloat()

internal fun readRecordingTileSnapshotNonBlocking(): RecordingTileSnapshot =
    RecordingQuickTileStateCache.readNonBlocking()

internal object RecordingQuickTiles {
    private val mainHandler = Handler(Looper.getMainLooper())
    // TileService has explicit start/stop/destroy callbacks, so keep strong identity keys and
    // unregister them deterministically. WeakHashMap can mutate its table while GC clears weak
    // keys, which makes even externally synchronized iteration unsafe on Android.
    private val listeningServices = IdentityHashMap<RecordingTileService, Unit>()
    private val handoffs = RecordingTileHandoffController()
    private val connectedRefresh = recordingTileRefreshTask(
        { RecordingQuickTileStateCache.readNonBlocking() }, ::renderConnected,
    )
    private val periodicConnectedRefresh = PeriodicRecordingTileRefresh(mainHandler::post, connectedRefresh)
    private const val HANDOFF_SOURCE_REFRESH_RETRY_MILLIS = 100L

    fun beginObservation(bufferSlot: ReverbService.BufferSlot): RecordingTileObservation =
        synchronized(listeningServices) { handoffs.beginObservation(bufferSlot) }

    fun observePresent(observation: RecordingTileObservation): Boolean =
        synchronized(listeningServices) { handoffs.observePresent(observation) }

    fun observeRemoved(service: RecordingTileService, observation: RecordingTileObservation) {
        val handoff = synchronized(listeningServices) {
            listeningServices.remove(service)
            handoffs.observeRemoved(observation)
        } ?: return
        retryHandoffSourceRefresh(service.applicationContext, handoff, null)
    }

    fun endObservation(service: RecordingTileService, observation: RecordingTileObservation) {
        synchronized(listeningServices) {
            listeningServices.remove(service)
            handoffs.endObservation(observation)
        }
    }

    fun observationIsCurrent(observation: RecordingTileObservation): Boolean =
        synchronized(listeningServices) { handoffs.isCurrent(observation) }

    fun register(service: RecordingTileService) {
        synchronized(listeningServices) { listeningServices[service] = Unit }
    }

    fun unregister(service: RecordingTileService) {
        synchronized(listeningServices) { listeningServices.remove(service) }
    }

    fun hasListeningServices(): Boolean =
        synchronized(listeningServices) { listeningServices.isNotEmpty() }

    fun beginHandoff(
        source: ReverbService.BufferSlot,
        target: ReverbService.BufferSlot,
        commandGeneration: Long,
    ) {
        if (source == target) return
        synchronized(listeningServices) {
            RecordingQuickTileStateCache.withCurrentSnapshot { _, cacheGeneration ->
                handoffs.begin(source, target, cacheGeneration, commandGeneration)
            }
        }
        // Do not ask SystemUI to refresh until the recorder publishes the target snapshot.
        // Requesting before that can paint the old state again and be coalesced with the
        // important post-switch refresh.
    }

    fun suppressRecordingState(
        bufferSlot: ReverbService.BufferSlot,
        snapshot: RecordingTileSnapshot,
    ): Boolean = synchronized(listeningServices) {
        handoffs.pending?.suppressesRecordingState(bufferSlot, snapshot) == true
    }

    fun onTileRendered(
        service: RecordingTileService,
        observation: RecordingTileObservation,
        snapshot: RecordingTileSnapshot,
    ) {
        val targetToRefresh = synchronized(listeningServices) {
            handoffs.acknowledgeSource(observation, snapshot)
        } ?: return
        requestRefresh(context = service, only = targetToRefresh)
    }

    // Only a posted retry retains the application context and exact marker.
    // Reuse it for this chain; independent wakes still validate at delivery.
    private class SourceWake(private val context: Context, private val handoff: RecordingTileHandoff) : Runnable {
        override fun run() = retryHandoffSourceRefresh(context, handoff, this)
    }

    private fun retryHandoffSourceRefresh(
        context: Context,
        handoff: RecordingTileHandoff,
        wake: SourceWake?,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // Lifecycle observations are main-thread events. A queued refresh must re-read them,
            // not carry a removed-source decision across a new incarnation/add/listen callback.
            mainHandler.post(wake ?: SourceWake(context, handoff))
            return
        }
        when (synchronized(listeningServices) {
            RecordingQuickTileStateCache.withCurrentSnapshot { current, cacheGeneration ->
                handoffs.nextRefresh(handoff, current, cacheGeneration)
            }
        }) {
            null -> return
            RecordingTileHandoffRefresh.TARGET_ONLY -> {
                requestRefresh(context, only = handoff.target)
                return
            }
            RecordingTileHandoffRefresh.FULL_REFRESH -> {
                // Unknown/present source retains the existing bounded acknowledgement fallback.
                requestRefresh(context)
                return
            }
            RecordingTileHandoffRefresh.SOURCE_RETRY -> Unit
        }
        requestRefresh(context, only = handoff.source)
        mainHandler.postDelayed(wake ?: SourceWake(context, handoff), HANDOFF_SOURCE_REFRESH_RETRY_MILLIS)
    }

    internal fun refreshCachedSnapshot(
        context: Context,
        requestSystemRefresh: Boolean,
        periodicRefresh: Boolean = false,
    ) {
        val requestFullRefresh: Boolean
        val handoffToRefresh: RecordingTileHandoff?
        synchronized(listeningServices) {
            // Lock order is handoff registry -> cache. Cache writers dispatch only after
            // releasing stateLock, so a delayed hydration is a wake-up, never old authority.
            val action = RecordingQuickTileStateCache.withCurrentSnapshot { current, cacheGeneration ->
                handoffs.publication(current, cacheGeneration, requestSystemRefresh)
            }
            requestFullRefresh = requestSystemRefresh && action == 0
            handoffToRefresh = if (action == TilePolicy.SCHEDULE_SOURCE) handoffs.pending else null
        }
        when {
            Looper.myLooper() == Looper.getMainLooper() -> connectedRefresh.run()
            periodicRefresh && !requestSystemRefresh -> periodicConnectedRefresh.schedule()
            else -> mainHandler.post(connectedRefresh)
        }
        handoffToRefresh?.let { retryHandoffSourceRefresh(context.applicationContext, it, null) }
        if (requestFullRefresh) requestRefresh(context)
    }

    private fun renderConnected(current: RecordingTileSnapshot) {
        // A queued render may outlive a Stop, handoff, or Service teardown. Its snapshot and
        // listeners are read at delivery, so neither can replay an old recorder lifetime.
        val services = synchronized(listeningServices) { listeningServices.keys.toList() }
        // Deactivate the old recording tile before activating the new one. Each concrete
        // service has a fixed buffer slot, so callbacks cannot change priority.
        for (priority in 0..1) {
            for (index in services.indices) {
                val service = services[index]
                if (service.refreshPriority(current) == priority) service.refreshFromSnapshot(current)
            }
        }
    }

    fun requestRefresh(
        context: Context,
        only: ReverbService.BufferSlot? = null,
    ) {
        val appContext = context.applicationContext
        for ((slot, tileService) in TILE_SERVICES) {
            if (only != null && slot != only) continue
            runCatching {
                TileService.requestListeningState(appContext, ComponentName(appContext, tileService))
            }
        }
    }

    private val TILE_SERVICES = arrayOf(
        ReverbService.BufferSlot.ONE_SHOT to OneShotRecordingTileService::class.java,
        ReverbService.BufferSlot.LOOPING to LoopingRecordingTileService::class.java,
    )
}

abstract class RecordingTileService : TileService() {
    protected abstract val bufferSlot: ReverbService.BufferSlot
    protected abstract val labelRes: Int
    protected abstract val iconRes: Int

    private var tileListening = false
    private var tileDestroyed = false
    private var actionGeneration = 0L
    private var tileIcon: Icon? = null
    private lateinit var tileObservation: RecordingTileObservation

    override fun onCreate() {
        super.onCreate()
        tileObservation = RecordingQuickTiles.beginObservation(bufferSlot)
    }

    private fun refreshFromCacheAndHydrate() {
        updateTile(readRecordingTileSnapshotNonBlocking())
        RecordingQuickTileStateCache.hydratePersistedAsync(this)
    }

    override fun onTileAdded() {
        super.onTileAdded()
        if (!RecordingQuickTiles.observePresent(tileObservation)) return
        refreshFromCacheAndHydrate()
    }

    override fun onTileRemoved() {
        actionGeneration++
        tileListening = false
        RecordingQuickTiles.observeRemoved(this, tileObservation)
        super.onTileRemoved()
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!RecordingQuickTiles.observePresent(tileObservation)) return
        tileListening = true
        RecordingQuickTiles.register(this)
        refreshFromCacheAndHydrate()
    }

    override fun onStopListening() {
        tileListening = false
        RecordingQuickTiles.unregister(this)
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            refreshFromCacheAndHydrate()
            return
        }
        val generation = actionGeneration
        val action = { dispatchTileAction(generation) }
        if (isLocked) unlockAndRun(action) else action()
    }

    override fun onDestroy() {
        actionGeneration++
        tileDestroyed = true
        tileListening = false
        RecordingQuickTiles.endObservation(this, tileObservation)
        super.onDestroy()
    }

    private fun dispatchTileAction(generation: Long) {
        // SystemUI is free to destroy this TileService as soon as the click collapses the shade.
        // Transfer ownership synchronously to ReverbService's started lifetime instead of binding
        // from this short-lived component and losing the action during normal TileService teardown.
        if (tileDestroyed || generation != actionGeneration ||
            !RecordingQuickTiles.observationIsCurrent(tileObservation)) return
        val intent = Intent(this, ReverbService::class.java)
            .setAction(ReverbService.ACTION_QUICK_TILE_COMMAND)
            .putExtra(ReverbService.EXTRA_QUICK_TILE_BUFFER_SLOT, bufferSlot.storageCode.toInt())
        val publicationAtStart = RecordingQuickTileStateCache.publicationGeneration()
        val started = runCatching {
            requireServiceStarted { startForegroundService(intent) }
        }.isSuccess
        if (!started && RecordingQuickTileStateCache.markTileStartFailed(this, publicationAtStart)) {
            RecordingQuickTiles.refreshCachedSnapshot(this, requestSystemRefresh = true)
        }
    }

    internal fun refreshPriority(snapshot: RecordingTileSnapshot): Int =
        recordingTileRefreshPriority(bufferSlot, snapshot)

    internal fun refreshFromSnapshot(snapshot: RecordingTileSnapshot) {
        if (tileListening && RecordingQuickTiles.observationIsCurrent(tileObservation)) updateTile(snapshot)
    }

    private fun updateTile(snapshot: RecordingTileSnapshot) {
        val tile = qsTile ?: return
        val rawUiState = recordingTileUiState(bufferSlot, snapshot)
        val uiState = if (
            rawUiState == RecordingTileUiState.RECORDING &&
            RecordingQuickTiles.suppressRecordingState(bufferSlot, snapshot)
        ) {
            RecordingTileUiState.ACTIVE
        } else {
            rawUiState
        }
        val permissionGranted =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val status = if (!permissionGranted) {
            getString(R.string.quick_tile_permission)
        } else {
            when (uiState) {
                RecordingTileUiState.RECORDING -> getString(R.string.quick_tile_recording)
                RecordingTileUiState.ACTIVE,
                RecordingTileUiState.AVAILABLE,
                -> getString(R.string.quick_tile_stopped)
                RecordingTileUiState.FULL -> getString(R.string.quick_tile_full)
                RecordingTileUiState.DISABLED -> getString(R.string.quick_tile_off)
            }
        }
        val showDuration = permissionGranted && recordingTileShowsDuration(bufferSlot, snapshot)
        val duration = if (showDuration) formatShortTimer(recordingTileDurationSeconds(bufferSlot, snapshot)) else ""
        tile.label = getString(labelRes)
        tile.icon = tileIcon ?: Icon.createWithResource(this, iconRes).also { tileIcon = it }
        tile.state = if (!permissionGranted) {
            Tile.STATE_UNAVAILABLE
        } else {
            when (uiState) {
                RecordingTileUiState.RECORDING -> Tile.STATE_ACTIVE
                RecordingTileUiState.ACTIVE,
                RecordingTileUiState.AVAILABLE,
                -> Tile.STATE_INACTIVE
                RecordingTileUiState.FULL,
                RecordingTileUiState.DISABLED,
                -> Tile.STATE_UNAVAILABLE
            }
        }
        tile.contentDescription = when {
            !permissionGranted -> "${tile.label}, $status"
            showDuration -> "${tile.label}, $status, $duration"
            else -> "${tile.label}, $status"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !permissionGranted -> status
                showDuration -> duration
                else -> status
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = when {
                !permissionGranted -> status
                showDuration -> "$status, $duration"
                else -> status
            }
        }
        tile.updateTile()
        RecordingQuickTiles.onTileRendered(this, tileObservation, snapshot)
    }

}

class OneShotRecordingTileService : RecordingTileService() {
    override val bufferSlot = ReverbService.BufferSlot.ONE_SHOT
    override val labelRes = R.string.quick_tile_one_shot
    override val iconRes = R.drawable.ic_qs_one_shot
}

class LoopingRecordingTileService : RecordingTileService() {
    override val bufferSlot = ReverbService.BufferSlot.LOOPING
    override val labelRes = R.string.quick_tile_looping
    override val iconRes = R.drawable.ic_qs_looping
}
