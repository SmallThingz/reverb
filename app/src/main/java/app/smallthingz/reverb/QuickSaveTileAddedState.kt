package app.smallthingz.reverb

import java.util.concurrent.atomic.AtomicLongArray

/** Observations, not a public query of SystemUI's current tile list. */
internal enum class QuickSaveTileAddedState { ADDED, NOT_ADDED, UNKNOWN }

internal data class QuickSaveTileAddedObservation(
    val revision: String,
    val lifetimeId: String,
    val state: QuickSaveTileAddedState,
) {
    init {
        require(validQuickTileId(revision) && validQuickTileId(lifetimeId))
    }
}

internal fun quickSaveTileAddedState(
    option: QuickSaveTileOption,
    observations: Map<Int, QuickSaveTileAddedObservation>,
): QuickSaveTileAddedState = observations[option.slot]
    ?.takeIf { it.revision == option.revision }?.state ?: QuickSaveTileAddedState.UNKNOWN

internal data class QuickSaveTileAddedHistory(
    val observations: Map<Int, QuickSaveTileAddedObservation>,
    val usedSlots: Set<Int>,
) {
    init {
        require(usedSlots.all { it in 0 until QUICK_SAVE_TILE_COUNT })
        require(usedSlots.containsAll(observations.keys))
    }
}

/** An older install may already have deleted definitions; absent metadata cannot prove virgin slots. */
internal fun missingQuickSaveTileAddedHistory(definitionsPreviouslyStored: Boolean): QuickSaveTileAddedHistory =
    QuickSaveTileAddedHistory(emptyMap(), if (definitionsPreviouslyStored) (0 until QUICK_SAVE_TILE_COUNT).toSet() else emptySet())

internal fun decodeQuickSaveTileAddedStates(raw: String): QuickSaveTileAddedHistory {
    require(raw.length <= 1024) { "Quick-save tile observations exceed their limit" }
    val rows = requireNotNull(CapturePolicy.quickTileRows(raw, true))
    val result = linkedMapOf<Int, QuickSaveTileAddedObservation>()
    val usedSlots = linkedSetOf<Int>()
    for (i in rows.indices step QUICK_TILE_ROW) {
        val slot = rows[i]
        usedSlots.add(slot)
        val start = rows[i + 1]
        if (start != 0) result[slot] = QuickSaveTileAddedObservation(
            raw.substring(start, start + 32), raw.substring(start + 33, start + 65),
            QuickSaveTileAddedState.entries[rows[i + 2]])
    }
    return QuickSaveTileAddedHistory(result, usedSlots)
}

// JNI fields only: slot, state (3 = tombstone), then both exact IDs if present.
internal fun encodeQuickSaveTileAddedStates(history: QuickSaveTileAddedHistory): String {
    require(history.usedSlots.size <= QUICK_SAVE_TILE_COUNT)
    val fields = buildString(history.usedSlots.size * 66) {
        for (slot in history.usedSlots) {
            require(slot in 0 until QUICK_SAVE_TILE_COUNT)
            val value = history.observations[slot]
            append(slot.toChar()).append((value?.state?.ordinal ?: 3).toChar())
            if (value != null) append(value.revision).append(value.lifetimeId)
        }
    }
    return requireNotNull(CapturePolicy.quickTileWire(fields, true))
}

private enum class TileHistoryChoice { OBSERVED, CONTINUITY, PRIOR, NEW_UNKNOWN, NEW_ABSENT }
private fun Boolean.evidence(bit: Int) = if (this) bit else 0

// Feed exact equality facts only, never a fingerprint of the opaque identities.
private fun projectQuickTileObservations(
    options: List<QuickSaveTileOption>,
    durable: Map<Int, QuickSaveTileAddedObservation>,
    continuity: Map<Int, QuickSaveTileAddedObservation> = emptyMap(),
    prior: Map<Int, QuickSaveTileOption>? = null,
    usedSlots: Set<Int> = emptySet(),
): Map<Int, QuickSaveTileAddedObservation> {
    require(options.size <= QUICK_SAVE_TILE_COUNT)
    val editing = prior != null
    var facts = 0L
    for (i in options.indices) {
        val (slot, revision) = options[i]
        val old = prior?.get(slot)
        val expected = if (editing) old?.revision else revision
        val flags = (expected != null && durable[slot]?.revision == expected).evidence(1) or
            (continuity[slot]?.revision == revision).evidence(2) or (old != null).evidence(4) or
            (slot in usedSlots).evidence(8)
        facts = facts or (flags.toLong() shl (i * 4))
    }
    val plan = CapturePolicy.quickTileHistory(options.size, editing, facts)
    return buildMap(options.size) {
        for (i in options.indices) {
            val (slot, revision) = options[i]
            val choice = TileHistoryChoice.entries[(plan ushr (i * 3)) and 7]
            val observation = when (choice) {
                TileHistoryChoice.OBSERVED -> durable.getValue(slot).let { if (editing) it.copy(revision = revision) else it }
                else -> {
                    val lifetime = when (choice) {
                        TileHistoryChoice.CONTINUITY -> continuity.getValue(slot).lifetimeId
                        TileHistoryChoice.PRIOR -> checkNotNull(prior).getValue(slot).revision
                        else -> revision
                    }
                    QuickSaveTileAddedObservation(revision, lifetime,
                        if (choice == TileHistoryChoice.NEW_ABSENT) QuickSaveTileAddedState.NOT_ADDED else QuickSaveTileAddedState.UNKNOWN)
                }
            }
            put(slot, observation)
        }
    }
}

/** Legacy definitions and mismatched metadata are unknown, never inferred absent. */
internal fun reconcileQuickSaveTileAddedStates(
    options: List<QuickSaveTileOption>,
    observations: Map<Int, QuickSaveTileAddedObservation>,
    continuity: Map<Int, QuickSaveTileAddedObservation> = emptyMap(),
): Map<Int, QuickSaveTileAddedObservation> = projectQuickTileObservations(options, observations, continuity)

internal fun quickSaveTileAddedStatesAfterEdit(
    previous: List<QuickSaveTileOption>,
    updated: List<QuickSaveTileOption>,
    history: QuickSaveTileAddedHistory,
): QuickSaveTileAddedHistory {
    val prior = previous.associateBy { it.slot }
    val used = history.usedSlots + prior.keys
    return QuickSaveTileAddedHistory(
        projectQuickTileObservations(updated, history.observations, prior = prior, usedSlots = used),
        used + updated.map { it.slot },
    )
}

/** One TileService instance may observe edits, but must never rebind to a recycled slot. */
internal class QuickSaveTileObservationSession internal constructor(val slot: Int, val generation: Long) {
    internal var lifetimeId: String? = null
    internal var bound = false
}

internal data class QuickSaveTileAddRequest internal constructor(
    val option: QuickSaveTileOption,
    internal val observationGeneration: Long,
)

internal class QuickSaveTileObservationLifetimes {
    private val generations = AtomicLongArray(QUICK_SAVE_TILE_COUNT)
    private val observationGenerations = AtomicLongArray(QUICK_SAVE_TILE_COUNT)

    fun captureAddRequest(option: QuickSaveTileOption): QuickSaveTileAddRequest =
        QuickSaveTileAddRequest(option, observationGenerations.get(option.slot))

    fun addRequestIsCurrent(request: QuickSaveTileAddRequest, options: List<QuickSaveTileOption>): Boolean =
        CapturePolicy.quickTileCurrent(request.observationGeneration, observationGenerations.get(request.option.slot),
            true, options.find { it.slot == request.option.slot } == request.option, false)

    fun observationQueued(session: QuickSaveTileObservationSession) {
        if (session.generation == generations.get(session.slot)) {
            observationGenerations.incrementAndGet(session.slot)
        }
    }

    // Main-thread capture is memory-only; it must not wait behind a preference commit.
    fun capture(slot: Int): QuickSaveTileObservationSession {
        require(slot in 0 until QUICK_SAVE_TILE_COUNT)
        return QuickSaveTileObservationSession(slot, generations.get(slot))
    }

    // All remaining operations run under the definition store's lock.
    fun definitionsCommitted(previous: List<QuickSaveTileOption>, updated: List<QuickSaveTileOption>) {
        var replaced = CapturePolicy.quickTileSlots(quickTileOccupancy(updated), quickTileOccupancy(previous)) ushr 8
        while (replaced != 0) {
            val slot = replaced.countTrailingZeroBits()
            generations.incrementAndGet(slot)
            replaced = replaced and (replaced - 1)
        }
    }

    fun bind(session: QuickSaveTileObservationSession, observations: Map<Int, QuickSaveTileAddedObservation>) {
        check(!session.bound)
        session.bound = true
        if (session.generation == generations.get(session.slot)) {
            session.lifetimeId = observations[session.slot]?.lifetimeId
        }
    }

    fun resolve(session: QuickSaveTileObservationSession, options: List<QuickSaveTileOption>,
                observations: Map<Int, QuickSaveTileAddedObservation>): QuickSaveTileOption? {
        val observation = observations[session.slot] ?: return null
        return options.find { it.slot == session.slot }?.takeIf {
            CapturePolicy.quickTileCurrent(session.generation, generations.get(session.slot), session.bound,
                observation.revision == it.revision, observation.lifetimeId != session.lifetimeId)
        }
    }
}
