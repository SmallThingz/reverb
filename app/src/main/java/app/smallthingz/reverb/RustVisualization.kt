package app.smallthingz.reverb

import java.nio.ByteBuffer

/** Single audio owner only. Native memory lives exactly as long as its private buffers. */
internal class RustVisualization : VisualizationEngine {
    companion object { const val OUTPUT_BINS = 8 }

    init { System.loadLibrary("reverb_file_move") }

    private external fun stateBytes(): Int
    private external fun read(
        storage: ByteBuffer, scratch: ByteBuffer, bytes: ByteArray, offset: Int, count: Int,
        width: Int, channels: Int, rate: Int, init: Boolean, reset: Boolean, bins: FloatArray,
    ): Float

    private val storage = ByteBuffer.allocateDirect(stateBytes())
    private var scratch = ByteBuffer.allocateDirect(6144) // 8 ms, 96 kHz stereo float
    private var initialize = true
    private var pendingReset = false

    override fun reset() {
        pendingReset = true
    }

    override fun analyze(
        array: ByteArray,
        offset: Int,
        count: Int,
        sampleFormat: PcmSampleFormat,
        channelCount: Int,
        sampleRate: Int,
        silenceSuppressed: Boolean,
        bufferSlot: ReverbService.BufferSlot?,
        captureCommandGeneration: Long,
        captureContinuityGeneration: Long,
    ): ReverbService.VisualizationFrame {
        val width = sampleFormat.bytesPerSample
        if (count / width < channelCount.coerceAtLeast(1)) return ReverbService.VisualizationFrame.EMPTY
        require(offset >= 0 && offset <= array.size - count)
        if (count > scratch.capacity()) scratch = ByteBuffer.allocateDirect(count)
        // The UI may retain published frames, so never reuse a published bin array.
        val bins = FloatArray(OUTPUT_BINS)
        val activity = try {
            read(storage, scratch, array, offset, count, width, channelCount, sampleRate,
                initialize, pendingReset, bins)
        } catch (e: UnsatisfiedLinkError) {
            throw IllegalStateException("Missing visualization bridge", e)
        }
        check(activity >= 0f)
        initialize = false
        pendingReset = false
        return ReverbService.VisualizationFrame(activity, bins, silenceSuppressed, bufferSlot,
            captureCommandGeneration, captureContinuityGeneration)
    }
}

internal interface VisualizationEngine {
    fun reset()
    fun analyze(
        array: ByteArray,
        offset: Int,
        count: Int,
        sampleFormat: PcmSampleFormat,
        channelCount: Int,
        sampleRate: Int,
        silenceSuppressed: Boolean = false,
        bufferSlot: ReverbService.BufferSlot? = null,
        captureCommandGeneration: Long = Long.MIN_VALUE,
        captureContinuityGeneration: Long = Long.MIN_VALUE,
    ): ReverbService.VisualizationFrame
}
