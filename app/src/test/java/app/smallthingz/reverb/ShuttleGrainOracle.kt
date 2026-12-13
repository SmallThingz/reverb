package app.smallthingz.reverb

/** Frozen split-and-copy oracle for the worker's owned native grain path. */
internal data class ShuttleCrossfadeResult(
    val output: ByteArray,
    val tail: ByteArray,
)

internal fun shuttleOverlapFrames(grainFrames: Int, canonicalOverlapFrames: Int): Int =
    minOf(canonicalOverlapFrames.coerceAtLeast(0), grainFrames.coerceAtLeast(0) / 3)

internal fun crossfadeShuttlePcm16(
    previousTail: ByteArray?,
    current: ByteArray,
    overlapFrames: Int,
    channelCount: Int = 1,
    entranceFrames: Int = overlapFrames,
): ShuttleCrossfadeResult {
    val frameBytes = channelCount * 2
    val currentFrames = current.size / frameBytes
    if (currentFrames <= 0) return ShuttleCrossfadeResult(ByteArray(0), previousTail ?: ByteArray(0))
    val requestedOverlap = overlapFrames.coerceAtLeast(0)
    val tailFrames = minOf(requestedOverlap, currentFrames)
    val bodyFrames = currentFrames - tailFrames
    val previousFrames = (previousTail?.size ?: 0) / frameBytes
    val output = current.copyOf(bodyFrames * frameBytes)
    val edge = if (previousFrames == 0) entranceFrames else requestedOverlap
    if (edge > 0) ShuttlePcmNative.process(output, channelCount, edge, ShuttlePcmNative.BLEND, previousTail)
    val tail = if (tailFrames > 0) {
        current.copyOfRange(bodyFrames * frameBytes, currentFrames * frameBytes)
    } else {
        ByteArray(0)
    }
    return ShuttleCrossfadeResult(output, tail)
}
