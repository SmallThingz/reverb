package app.smallthingz.reverb

internal sealed interface CaptureReadSource {
    val inputEpoch: Long
    val continuityGeneration: Long
    val commandGeneration: Long
    val destinationCode: Byte
    val sampleRate: Int
    val channels: Int
    val bytesPerSample: Int
    val encodingCode: Int
    val frameBytes: Int
}

/** One primitive-only stamp per ingress publication. No record, service or ring references. */
internal open class CaptureReadStamp(
    final override val inputEpoch: Long,
    final override val continuityGeneration: Long,
    final override val commandGeneration: Long,
    final override val destinationCode: Byte,
    final override val sampleRate: Int,
    final override val channels: Int,
    final override val bytesPerSample: Int,
    final override val encodingCode: Int,
) : CaptureReadSource {
    final override val frameBytes = Math.multiplyExact(channels, bytesPerSample)
    init { require(sampleRate > 0 && channels > 0 && bytesPerSample > 0) }
}

/** Clock and visualization identity belong to the individual read, never its publication. */
internal sealed interface CaptureReadIdentity : CaptureReadSource {
    val startedAtNanos: Long
    val visualizationEpoch: Long?
    fun belongsToVisualizationEpoch(epoch: Long): Boolean = visualizationEpoch == epoch
}

// Standalone replay and callers that deliberately share a pre-existing identity.
private class DetachedRead(
    inputEpoch: Long, continuityGeneration: Long, commandGeneration: Long, destinationCode: Byte,
    sampleRate: Int, channels: Int, bytesPerSample: Int, encodingCode: Int,
    override val startedAtNanos: Long, override val visualizationEpoch: Long?,
) : CaptureReadStamp(inputEpoch, continuityGeneration, commandGeneration, destinationCode,
    sampleRate, channels, bytesPerSample, encodingCode), CaptureReadIdentity

internal fun CaptureReadIdentity(
    inputEpoch: Long, continuityGeneration: Long, commandGeneration: Long, destinationCode: Byte,
    sampleRate: Int, channels: Int, bytesPerSample: Int, encodingCode: Int,
    startedAtNanos: Long, visualizationEpoch: Long? = null,
): CaptureReadIdentity = DetachedRead(inputEpoch, continuityGeneration, commandGeneration, destinationCode,
    sampleRate, channels, bytesPerSample, encodingCode, startedAtNanos, visualizationEpoch)
