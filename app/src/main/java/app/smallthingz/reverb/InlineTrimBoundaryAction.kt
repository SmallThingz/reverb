package app.smallthingz.reverb

import kotlin.math.roundToInt

/** The same Rust projection drives the rendered buttons and live action check. */
internal fun inlinePlayerFacts(prepared: Boolean, trimMode: Boolean, saving: Boolean,
    released: Boolean, visible: Boolean, resumed: Boolean): Int =
    (if (prepared) 1 else 0) or (if (trimMode) 2 else 0) or (if (saving) 4 else 0) or
        (if (released) 8 else 0) or (if (visible) 16 else 0) or (if (resumed) 32 else 0)

internal fun inlinePlayerChrome(facts: Int) = LibraryRouter.route(0x504c0000, facts)

// Only target/preparation history survives a change to the discrete player facts.
internal fun inlinePlayerBinding(facts: Int, previous: Int) =
    LibraryRouter.route(0x504c0003, facts or (previous and 0x70000))

internal fun inlineTrimBoundaryActionAllowed(
    prepared: Boolean,
    trimMode: Boolean,
    saving: Boolean,
    released: Boolean,
    visible: Boolean,
    resumed: Boolean,
    gestureActive: Boolean,
): Boolean = inlinePlayerChrome(inlinePlayerFacts(prepared, trimMode, saving, released, visible, resumed) or
    (if (gestureActive) 64 else 0)) and 1 != 0

internal fun inlineTrimBoundaryLimits(durationMillis: Int, target: InlineFineSeekTarget): IntRange? {
    val limits = InlineSeek.project(InlineSeek.LIMITS, target, durationMillis)
    return if (limits < 0) null else (limits shr 32).toInt()..limits.toInt()
}

internal fun inlineTrimBoundaryProgressMillis(seconds: Float, durationMillis: Int, target: InlineFineSeekTarget): Double? {
    val bits = InlineSeek.project(InlineSeek.PROGRESS, target, durationMillis, value = seconds.toRawBits())
    return if (bits < 0) null else Double.fromBits(bits)
}

/** Discrete input uses the same boundary policy as dragging, without borrowing a scrub owner. */
internal fun runInlineTrimBoundaryAction(
    values: InlineFineSeekValues,
    durationMillis: Int,
    target: InlineFineSeekTarget,
    requestedMillis: Double,
    ready: Boolean,
    pause: () -> Unit,
    apply: (InlineFineSeekValues) -> Unit,
): Boolean {
    if (!ready || !requestedMillis.isFinite()) return false
    val limits = inlineTrimBoundaryLimits(durationMillis, target) ?: return false
    val requested = requestedMillis.coerceIn(limits.first.toDouble(), limits.last.toDouble()).roundToInt()
    val adjusted = adjustInlineTrimTarget(values, durationMillis, target, requested)
    pause()
    apply(adjusted)
    return true
}
