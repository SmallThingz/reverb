package app.smallthingz.reverb

import java.io.Closeable

/** One shuttle worker owns FIR scratch and each edited PCM packet. */
internal object ShuttlePcmNative {
    // A 24 ms grain at 96 kHz and the 3x audible cap, plus independently rounded endpoints.
    internal const val MAX_SOURCE_FRAMES = 6_913
    // Runnable.run is an Android interface method, so shrinking cannot rename this JNI entry.
    private val admissionCheckpoint = Runnable { checkPcmConversionNotInterrupted() }
    init { System.loadLibrary("reverb_file_move") }

    const val FADE_IN = 1
    const val FADE_OUT = 2
    const val REVERSE = 4
    const val WINDOW = 8
    const val RELEASE = 9
    const val BLEND = 10

    // At most one 24 ms grain or 26 ms unity packet per call. Never pin the source cache.
    fun process(pcm: ByteArray, channels: Int, edgeFrames: Int, mode: Int, previous: ByteArray? = null) {
        if (pcm.isEmpty() || mode == 0 || previous === pcm) return
        check(edges(pcm, previous, channels, edgeFrames, mode)) { "Invalid shuttle PCM edges" }
    }

    /** Both arrays transfer to the worker. Only the prefix preceding the returned
     * tail may be written. A changed overlap size requires one new tail. */
    fun prepareGrain(
        pcm: ByteArray, previous: ByteArray, channels: Int, sampleRate: Int, isolated: Boolean,
    ): ByteArray {
        val body = publishGrain(pcm, previous, channels, sampleRate, isolated)
        check(body in 1..pcm.size) { "Invalid shuttle grain" }
        return if (previous.size == pcm.size - body) previous else pcm.copyOfRange(body, pcm.size)
    }

    private external fun publishGrain(
        pcm: ByteArray, previous: ByteArray, channels: Int, sampleRate: Int, isolated: Boolean,
    ): Int

    private external fun edges(
        pcm: ByteArray, previous: ByteArray?, channels: Int, edge: Int, mode: Int,
    ): Boolean

    const val WAIT = 1
    const val FRESH = 2
    const val RESET = 4
    const val FINISH = 8
    const val SHORT_WAIT = 16
    const val BOUNDARY = 32
    const val ISOLATE = 64
    const val PARK = 128

    // Anchor, start, end, completed anchor, refill start/end (NaN on hit), shift limit (0 = absent).
    // Positions are full-precision seconds; NaN represents an absent position. Waits never write.
    const val GRAIN_WORDS = 7
    external fun grainStep(
        target: Double, lower: Double, upper: Double, rate: Float, pitch: Float, continuous: Boolean,
        age: Long, sinceWrite: Long, primed: Boolean, previous: Double, handoff: Double, settled: Double,
        sampleRate: Int, nativeRate: Boolean, windowStart: Double, windowEnd: Double,
        tailAnchor: Double, interval: LongArray,
    ): Int

    external fun pressure(
        state: LongArray, sampleRate: Int, event: Int, now: Long, age: Long, queued: Long, sample: Long,
    ): Boolean

    // Synchronous cold factory. Only the accepted Pair leaves the transaction.
    // Factory request: Hz in bits 0..31, music at 32, shared session at 33.
    external fun <T> createTrack(
        preferredMin: Int, sourceRate: Int, ordinary: Boolean, session: Boolean,
        factory: java.util.function.LongFunction<Pair<T, Int>>,
    ): Pair<T, Int>
    external fun retirement(ledger: Long, phase: Int, proof: Int): Long

    external fun commandStep(
        rate: Float, bounded: Boolean, start: Double, end: Double, oldStart: Double, oldEnd: Double, direction: Int,
    ): Long

    external fun unityStep(
        sampleRate: Int, reverse: Boolean, anchored: Boolean, previous: Long,
        target: Long, lower: Long, upper: Long, extraLookaheadFrames: Int,
    ): Int

    external fun candidate(
        window: ByteArray, tail: ByteArray, channels: Int, nominal: Int, lower: Int, upper: Int,
        grain: Int, outputs: Int, overlap: Int, reverse: Boolean, sampleRate: Int, limit: Int,
    ): Int

    private val workerScratch = ThreadLocal<Scratch>()

    /** Both phase alignment and full-grain rendering run synchronously on this worker. */
    fun openRun(): Closeable {
        check(workerScratch.get() == null)
        val scratch = Scratch()
        val run = Closeable {
            check(workerScratch.get() === scratch)
            workerScratch.remove()
            scratch.close()
        }
        workerScratch.set(scratch)
        return run
    }

    private class Scratch : Closeable {
        private var handle = 0L
        var inUse = false
            private set

        inline fun <T> render(action: (Long) -> T): T {
            check(!inUse) { "Nested shuttle scratch use" }
            inUse = true
            try {
                if (handle == 0L) {
                    handle = createScratchNative(pcmKernelTable, admissionCheckpoint)
                }
                return action(handle)
            } finally {
                inUse = false
            }
        }

        override fun close() {
            val owned = handle
            handle = 0L
            if (owned != 0L) releaseScratchNative(owned)
        }
    }

    // The numerical oracle reads the unrounded FIR prefix; production phase checks stay native.
    fun filter(
        input: ByteArray, firstSourceFrame: Int, sourceFrames: Int, channelCount: Int,
        reverse: Boolean, outputFrames: Int, sampleFrames: Int, sourceStep: Double,
    ): FloatArray = checkNotNull(runFilter(input, firstSourceFrame, sourceFrames, channelCount,
        outputFrames, sampleFrames, sourceStep) { handle ->
        filterWithScratchNative(handle, input, firstSourceFrame, sourceFrames, channelCount, reverse,
            outputFrames, sampleFrames, sourceStep, admissionCheckpoint, null)
    })

    fun coherent(
        input: ByteArray, firstSourceFrame: Int, sourceFrames: Int, channelCount: Int,
        reverse: Boolean, outputFrames: Int, overlap: Int, sourceStep: Double, tail: ByteArray,
    ): Boolean = runFilter(input, firstSourceFrame, sourceFrames, channelCount,
        outputFrames, overlap, sourceStep) { handle ->
        coherentWithScratchNative(handle, input, firstSourceFrame, sourceFrames, channelCount, reverse,
            outputFrames, overlap, sourceStep, admissionCheckpoint, tail)
    }

    fun packet(input: ByteArray, returned: ByteArray?, size: Int): ByteArray =
        if (returned !== input && returned?.size == size) returned else ByteArray(size)

    fun render(
        input: ByteArray, firstSourceFrame: Int, sourceFrames: Int, channelCount: Int, reverse: Boolean,
        outputFrames: Int, sourceStep: Double, returned: ByteArray? = null,
    ): ByteArray {
        val output = packet(input, returned, outputFrames * channelCount * 2)
        runFilter(input, firstSourceFrame, sourceFrames, channelCount, outputFrames, outputFrames, sourceStep) { handle ->
            filterWithScratchNative(handle, input, firstSourceFrame, sourceFrames, channelCount, reverse,
                outputFrames, outputFrames, sourceStep, admissionCheckpoint, output)
        }
        // Packing is fused into each tile. Preserve the separate publication checks after
        // releasing scratch, including reentrant admission and the terminal cancellation gate.
        var frame = 0
        while (frame < outputFrames) {
            checkPcmConversionNotInterrupted()
            frame += 128
        }
        checkPcmConversionNotInterrupted()
        return output
    }

    private inline fun <T> runFilter(
        input: ByteArray, firstSourceFrame: Int, sourceFrames: Int, channelCount: Int,
        outputFrames: Int, sampleFrames: Int, sourceStep: Double, operation: (Long) -> T,
    ): T {
        require(channelCount in 1..2)
        require(firstSourceFrame >= 0 && sourceFrames > 0)
        require((firstSourceFrame.toLong() + sourceFrames) * channelCount * 2 <= input.size)
        require(outputFrames in 1..sourceFrames && sampleFrames in 1..outputFrames)
        require(sourceStep.isFinite() && sourceStep >= 1.0)
        require(outputFrames == 1 || sourceStep == (sourceFrames - 1).toDouble() / (outputFrames - 1))
        checkPcmConversionNotInterrupted()
        // Short rounding geometries reach a step of six even though audible speed is capped at three.
        require(sourceFrames <= MAX_SOURCE_FRAMES && sourceStep <= 6.0)
        // Nested admission must not overwrite active scratch.
        val run = workerScratch.get()?.takeUnless { it.inUse }
        val scratch = run ?: Scratch()
        val result = try {
            scratch.render(operation)
        } finally {
            if (run == null) scratch.close()
        }
        checkPcmConversionNotInterrupted()
        return result
    }

    private external fun createScratchNative(kernelTable: FloatArray, checkpoint: Runnable): Long

    private external fun releaseScratchNative(handle: Long)

    private external fun coherentWithScratchNative(
        handle: Long, input: ByteArray, firstSourceFrame: Int, sourceFrames: Int, channelCount: Int,
        reverse: Boolean, outputFrames: Int, overlap: Int, sourceStep: Double, checkpoint: Runnable, tail: ByteArray,
    ): Boolean

    private external fun filterWithScratchNative(
        handle: Long,
        input: ByteArray,
        firstSourceFrame: Int,
        sourceFrames: Int,
        channelCount: Int,
        reverse: Boolean,
        outputFrames: Int,
        sampleFrames: Int,
        sourceStep: Double,
        checkpoint: Runnable,
        output: ByteArray?,
    ): FloatArray?
}
