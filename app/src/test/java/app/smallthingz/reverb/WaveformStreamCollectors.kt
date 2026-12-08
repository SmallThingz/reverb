package app.smallthingz.reverb

import java.nio.channels.FileChannel

/** Collect the actual stream, including the last delivered bucket when its consumer declines. */
private inline fun collectWaveform(
    pass: RangeWaveformPass,
    crossinline onBucket: (Int, Float) -> Boolean,
    stream: ((Int, Float) -> Boolean) -> Unit,
): FloatArray {
    val envelope = FloatArray(pass.bucketCount)
    stream { index, magnitude ->
        envelope[index] = magnitude
        onBucket(index, magnitude)
    }
    return envelope
}

internal fun samplePcmWaveformEnvelopeProgressive(
    layout: WavPcmLayout,
    pass: RangeWaveformPass,
    readPcm: (first: Long, frames: Int, scratch: ByteArray) -> Unit,
    onBucket: (bucketIndex: Int, magnitude: Float) -> Boolean,
): FloatArray = collectWaveform(pass, onBucket) { emit ->
    streamPcmWaveformEnvelopeProgressive(layout, pass, readPcm, emit)
}

internal fun sampleWavWaveformEnvelopeProgressive(
    channel: FileChannel,
    layout: WavPcmLayout,
    pass: RangeWaveformPass,
    onBucket: (bucketIndex: Int, magnitude: Float) -> Boolean,
): FloatArray = collectWaveform(pass, onBucket) { emit ->
    streamWavWaveformEnvelopeProgressive(channel, layout, pass, emit)
}
