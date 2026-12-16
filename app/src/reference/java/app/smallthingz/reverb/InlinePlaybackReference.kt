package app.smallthingz.reverb

import kotlin.math.roundToInt

// The released renderer and differential host fixtures still exercise this old JVM holder.
// The shipped controller drives Rust transport directly; neither production variant sees this file.
internal data class InlineFineSeekValues(
    val cursorMillis: Int,
    val startMillis: Int,
    val endMillis: Int,
)

/** Low bits match the stable playhead/start/end targets in reverb_ui::seek. */
internal object InlineSeek {
    const val ABSOLUTE = 0
    const val STEP = 4
    const val CURSOR = 8
    const val HIT = 12
    const val PREVIEW = 16
    const val LIMITS = 20
    const val PROGRESS = 24
    const val MOVE = 28
    const val FINE = 32

    fun project(op: Int, target: InlineFineSeekTarget, duration: Int = 0, start: Int = 0, end: Int = 0,
        value: Int = 0, aux: Int = 0): Long =
        LibraryRouter.seek(op or target.ordinal, duration, start, end, value, aux)

    fun adjusted(values: InlineFineSeekValues, duration: Int, target: InlineFineSeekTarget,
        value: Int, op: Int): InlineFineSeekValues {
        val bounds = project(op, target, duration, values.startMillis, values.endMillis, value)
        val cursor = project(CURSOR, target, duration, value = values.cursorMillis,
            aux = if (target == InlineFineSeekTarget.PLAYHEAD) value else 0)
        return InlineFineSeekValues(cursor.toInt(), (bounds shr 32).toInt(), bounds.toInt())
    }
}

internal fun adjustInlineTrimTarget(
    values: InlineFineSeekValues, durationMillis: Int, target: InlineFineSeekTarget, requestedMillis: Int,
): InlineFineSeekValues {
    require(target != InlineFineSeekTarget.PLAYHEAD)
    return InlineSeek.adjusted(values, durationMillis, target, requestedMillis, InlineSeek.ABSOLUTE)
}

internal fun adjustInlineFineSeekTarget(
    values: InlineFineSeekValues, durationMillis: Int, target: InlineFineSeekTarget, deltaMillis: Int,
): InlineFineSeekValues = InlineSeek.adjusted(values, durationMillis, target, deltaMillis, InlineSeek.STEP)

internal fun inlineTrimGestureTarget(
    pointerMillis: Int, startMillis: Int, endMillis: Int, handleThresholdMillis: Int,
    activeBoundary: InlineFineSeekTarget,
): InlineFineSeekTarget {
    require(activeBoundary != InlineFineSeekTarget.PLAYHEAD)
    val index = InlineSeek.project(InlineSeek.HIT, activeBoundary, 0, startMillis, endMillis,
        pointerMillis, handleThresholdMillis)
    return InlineFineSeekTarget.entries[index.toInt()]
}

internal fun inlineShuttleFailureShouldResume(
    shuttleActive: Boolean,
    resumeAfterScrub: Boolean,
    lifecycleResumed: Boolean,
): Boolean = shuttleActive && resumeAfterScrub && lifecycleResumed

internal inline fun handleInlinePlaybackError(
    ownsPlaybackResources: Boolean,
    shouldReportFailure: Boolean,
    releaseResources: () -> Unit,
    reportFailure: () -> Unit,
) {
    if (!ownsPlaybackResources) return
    releaseResources()
    if (shouldReportFailure) reportFailure()
}

internal class InlinePlayerBookkeeping {
    val seeks = InlinePlaybackSeekQueue()
    val fineSeekPosition = InlineFineSeekPosition()
    var seekResumeOwner: InlinePlaybackRowOwner? = null
        private set
    var resumeAfterScrub = false
    var released = false
    var fineSeekShuttleActive = false
    var initialAutoStartPending = true

    fun requestSeek(position: Int, resumeOwner: InlinePlaybackRowOwner?): Int? {
        seekResumeOwner = resumeOwner
        return seeks.request(position, resumePlayback = resumeOwner != null)
    }

    fun revokeSeekResume() {
        seeks.resume = false
        seekResumeOwner = null
    }

    fun revokeResume() {
        fineSeekPosition.reset()
        revokeSeekResume()
        resumeAfterScrub = false
    }

    fun retireExpansion(pause: () -> Unit) {
        initialAutoStartPending = false
        revokeResume()
        pause()
    }
}

internal fun inlinePlaybackCallbackIsCurrent(
    released: Boolean,
    disposed: Boolean,
    samePlayer: Boolean,
): Boolean = !released && !disposed && samePlayer

internal inline fun submitInlinePlaybackAutoStart(
    playback: InlinePlayerBookkeeping,
    owner: InlinePlaybackRowOwner?,
    prepared: Boolean,
    lifecycleResumed: Boolean,
    blocked: Boolean,
    seekAndResume: () -> Unit,
): Boolean {
    if (!inlinePlaybackShouldAutoStart(prepared, playback.initialAutoStartPending, lifecycleResumed, blocked)) {
        return false
    }
    if (owner?.consumeInitialAutoStart() != true) return false
    // A pending native seek is drained by the queue; it must not strand this new intent.
    playback.initialAutoStartPending = false
    seekAndResume()
    return true
}

/** Only the gesture identity and the raw sample survive between frames. */
internal class InlineFineSeekPosition {
    private var lastTarget: InlineFineSeekTarget? = null
    private var lastDuration = 0
    private var sample = 0L

    fun reset() { lastTarget = null }

    fun project(target: InlineFineSeekTarget, current: Int, duration: Int, seconds: Float, commit: Boolean): Double {
        val length = duration.coerceAtLeast(1)
        val carry = if (lastTarget == target && lastDuration == length) sample else Double.NaN.toRawBits()
        val next = InlineSeek.project(InlineSeek.FINE, target, duration, (carry ushr 32).toInt(),
            carry.toInt(), current, seconds.toRawBits())
        if (commit) {
            lastTarget = target
            lastDuration = length
            sample = next
        }
        return Double.fromBits(next)
    }

    inline fun <R> advance(target: InlineFineSeekTarget, cursor: Int, start: Int, end: Int, duration: Int,
        seconds: Float, apply: (Int, Int, Int) -> R): R {
        val current = when (target) {
            InlineFineSeekTarget.PLAYHEAD -> cursor
            InlineFineSeekTarget.TRIM_START -> start
            InlineFineSeekTarget.TRIM_END -> end
        }
        val requested = project(target, current, duration, seconds, commit = true).roundToInt()
        if (target == InlineFineSeekTarget.PLAYHEAD && cursor in 0..duration && start in 0..end && end <= duration) {
            return apply(requested, start, end)
        }
        // Retain the old normalization for malformed or just-shortened revisions.
        val delta = requested - current
        val bounds = InlineSeek.project(InlineSeek.STEP, target, duration, start, end, delta)
        val next = if (target == InlineFineSeekTarget.PLAYHEAD)
            InlineSeek.project(InlineSeek.CURSOR, target, duration, value = cursor, aux = delta).toInt()
        else cursor.coerceIn(0, duration.coerceAtLeast(1))
        return apply(next, (bounds shr 32).toInt(), bounds.toInt())
    }
}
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
