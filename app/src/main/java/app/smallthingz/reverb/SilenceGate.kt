package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.DoubleBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val SILENCE_MIN_HZ = 20
internal const val SILENCE_MAX_HZ = 20_000
internal const val SILENCE_MIN_DB = -96
internal const val SILENCE_MAX_POINTS = 16
internal const val SILENCE_GRAPH_BINS = 96
internal const val SILENCE_DEFAULT_CLEARANCE_DB = 6f
internal const val SILENCE_MIN_CLEARANCE_DB = -6f
internal const val SILENCE_MAX_CLEARANCE_DB = 18f
private val silenceCurveFrequencies = listOf(20, 40, 80, 160, 315, 630, 1_250, 2_500, 5_000, 10_000, 20_000)

/** Display-only placeholder: zero dB must never become an uncalibrated capture threshold. */
internal val uncalibratedSilenceCurve = SilenceGateConfig(
    points = silenceCurveFrequencies.map { SilencePoint(it, 0) },
)

internal data class SilencePoint(val hz: Int, val db: Int)
internal data class SilenceGateConfig(
    val enabled: Boolean = false,
    val points: List<SilencePoint> = listOf(
        SilencePoint(20, -50), SilencePoint(200, -50),
        SilencePoint(2_000, -50), SilencePoint(20_000, -50),
    ),
    val clearanceDb: Float = SILENCE_DEFAULT_CLEARANCE_DB,
) {
    fun validate(): SilenceGateConfig {
        require(clearanceDb.isFinite() && clearanceDb in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB)
        require(points.size in 2..SILENCE_MAX_POINTS)
        require(points.first().hz == SILENCE_MIN_HZ && points.last().hz == SILENCE_MAX_HZ)
        require(points.all { it.hz in SILENCE_MIN_HZ..SILENCE_MAX_HZ && it.db in SILENCE_MIN_DB..0 })
        require(points.zipWithNext().all { (a, b) -> a.hz < b.hz })
        return this
    }

    // Diagnostic curve readout only. Live gate decisions use the configured Rust curve.
    fun threshold(hz: Double): Double {
        if (hz <= points.first().hz) return points.first().db.toDouble()
        for (i in 1 until points.size) {
            val b = points[i]
            if (hz <= b.hz) {
                val a = points[i - 1]
                if (a.db == b.db) return a.db.toDouble()
                val t = (log10(hz) - log10(a.hz.toDouble())) /
                    (log10(b.hz.toDouble()) - log10(a.hz.toDouble()))
                return a.db + t * (b.db - a.db)
            }
        }
        return points.last().db.toDouble()
    }
}

internal fun silenceFrequencyFraction(hz: Double): Double =
    (log10(hz.coerceIn(20.0, 20_000.0) / 20.0) / 3.0).coerceIn(0.0, 1.0)

internal fun silenceFrequencyAt(fraction: Double): Int =
    (20.0 * 10.0.pow(3.0 * fraction.coerceIn(0.0, 1.0))).roundToInt().coerceIn(20, 20_000)

internal fun encodeSilenceGate(config: SilenceGateConfig): String = config.validate().let {
    "2;${if (it.enabled) 1 else 0};" + it.points.joinToString(",") { p -> "${p.hz}:${p.db}" } + ";${it.clearanceDb}"
}

internal fun decodeSilenceGate(encoded: String?): SilenceGateConfig {
    if (encoded == null) return SilenceGateConfig()
    require(encoded.length <= 512) { "Silence curve is too large" }
    val fields = encoded.split(';')
    require((fields.size == 3 && fields[0] == "1" || fields.size == 4 && fields[0] == "2") &&
        fields[1] in listOf("0", "1"))
    val points = fields[2].split(',').map {
        val pair = it.split(':')
        require(pair.size == 2)
        SilencePoint(pair[0].toInt(), pair[1].toInt())
    }
    return SilenceGateConfig(fields[1] == "1", points,
        if (fields[0] == "2") fields[3].toFloat() else SILENCE_DEFAULT_CLEARANCE_DB).validate()
}

/** Full PCM frames, either channel independently. Opposite-phase stereo must not cancel the detector. */
internal class SilenceSpectrum(val sampleRate: Int, val channels: Int, val format: PcmSampleFormat) {
    val size: Int = Integer.highestOneBit(max(256, (sampleRate + 29) / 30 - 1)) shl 1
    val hop: Int = size / 2
    val frameBytes: Int = channels * format.bytesPerSample
    val binCount: Int = size / 2 + 1
    init {
        require(sampleRate in 7_000..192_000 && channels in 1..2)
    }

    companion object {
        init { System.loadLibrary("reverb_file_move") }

        @JvmStatic external fun timestampNative(start: Long, source: Long, rate: Int, hop: Int,
            overflow: Int, offset: Int): Long

        @JvmStatic external fun calibrateNative(
            peaks: FloatArray, knots: IntArray, maxHz: Int, clearanceDb: Float,
        ): IntArray
    }

    private external fun scratchBytes(size: Int, channels: Int): Int
    private external fun analyzeNative(
        scratch: ByteBuffer, bytes: ByteArray, frames: Int, size: Int,
        channels: Int, width: Int, rate: Int, observe: Int, count: Int,
    ): Int
    private external fun packetNative(
        scratch: ByteBuffer, carry: ByteArray, held: Int, bytes: ByteArray, offset: Int, count: Int,
        size: Int, channels: Int, width: Int, rate: Int, start: Boolean, plans: LongArray,
    ): Int
    private external fun configureNative(
        scratch: ByteBuffer, size: Int, channels: Int, rate: Int, enabled: Boolean, points: IntArray,
    ): Int
    private external fun probeNative(
        scratch: ByteBuffer, size: Int, channels: Int, rate: Int, frames: Int, invalid: Boolean,
        thresholds: DoubleArray?, points: IntArray?, scale: Double, start: Boolean,
    ): Int

    // One aligned arena. Views are initialized once and read only outside native calls.
    private val scratch = ByteBuffer.allocateDirect(scratchBytes(size, channels) + size * frameBytes)
        .order(ByteOrder.nativeOrder())
    private val words = scratch.asDoubleBuffer()
    private fun take(length: Int): DoubleBuffer {
        val next = words.position() + length
        val view = words.slice()
        view.limit(length)
        words.position(next)
        return view
    }
    private val detectedPowers = take(channels * binCount)
    private val detectedFrequencies = take(channels * binCount)
    private val fittedPowers = take(channels * 2)
    private val fittedFrequencies = take(channels * 2)
    init { words.position(words.position() + 7) } // Native boundary statistics
    private val window = take(size)
    private val twiddle = take(size)
    private var span = 0
    init {
        // Use the same runtime trigonometric tables as the Kotlin calibration UI.
        for (i in 0 until size / 2) {
            val angle = -2 * PI * i / size
            twiddle.put(2 * i, cos(angle))
            twiddle.put(2 * i + 1, sin(angle))
        }
    }
    private var boundaryObservationsAvailable = false
    private var analyzedFrames = 0
    var invalidSamples: Boolean = false
        private set

    private fun packed(config: SilenceGateConfig): IntArray = IntArray(config.points.size * 2) { i ->
        val p = config.points[i / 2]
        if (i % 2 == 0) p.hz else p.db
    }

    fun configure(config: SilenceGateConfig) {
        check(configureNative(scratch, size, channels, sampleRate, config.enabled, packed(config.validate())) == 0)
    }

    fun analyze(bytes: ByteArray, frames: Int, observeBoundaries: Boolean = false) {
        analyzeHop(bytes, frames, if (observeBoundaries) 3 else 0, 0)
    }

    private fun prepareWindow(width: Int) {
        if (width == span) return
        for (i in 0 until width) window.put(i, 0.5 - 0.5 * cos(2 * PI * i / (width - 1)))
        span = width
    }

    /** Only full analysis windows with no per-spectrum observer may be grouped. */
    fun packet(carry: ByteArray, held: Int, bytes: ByteArray, offset: Int, count: Int,
        start: Boolean, plans: LongArray): Int {
        prepareWindow(size)
        return packetNative(scratch, carry, held, bytes, offset, count, size, channels,
            format.bytesPerSample, sampleRate, start, plans).also { check(it > 0) }
    }

    // count 0: standalone probe. Positive: original hop. -1/-2: pending start/end.
    fun analyzeHop(bytes: ByteArray, frames: Int, edges: Int, count: Int): Int {
        require(frames in 1..size && bytes.size >= frames * frameBytes)
        val width = if (count >= 0 && frames in hop until size) frames else size
        prepareWindow(width)
        val result = analyzeNative(scratch, bytes, frames, size, channels, format.bytesPerSample,
            sampleRate, edges, count)
        check(result >= 0) { "Invalid silence analysis geometry" }
        invalidSamples = result and 1 != 0
        analyzedFrames = if (count < 0) size else frames
        boundaryObservationsAvailable = edges != 0
        return result
    }

    fun boundaryTransientChannels(atStart: Boolean, minimumPower: Double): Int {
        if (!boundaryObservationsAvailable) return 0
        return probeNative(scratch, size, channels, sampleRate, analyzedFrames, invalidSamples,
            null, null, minimumPower, atStart).also { check(it >= 0) }
    }

    fun frequency(bin: Int): Double = bin.toDouble() * sampleRate / size
    fun exceeds(config: SilenceGateConfig): Boolean {
        return exceeds(thresholdPowers(config), config)
    }

    // For diagnostic probes, including a caller-supplied custom threshold array.
    fun thresholdPowers(config: SilenceGateConfig): DoubleArray = DoubleArray(binCount) { bin ->
        val hz = frequency(bin)
        if (hz in SILENCE_MIN_HZ.toDouble()..SILENCE_MAX_HZ.toDouble()) 10.0.pow(config.threshold(hz) / 10.0)
        else Double.POSITIVE_INFINITY
    }

    fun exceeds(thresholds: DoubleArray, config: SilenceGateConfig? = null): Boolean =
        classify(thresholds, config, 1.0) == SilenceGateDecision.BASELINE

    fun classify(thresholds: DoubleArray, config: SilenceGateConfig?, continuationScale: Double): SilenceGateDecision {
        val result = probeNative(scratch, size, channels, sampleRate, analyzedFrames, invalidSamples,
            thresholds, config?.let(::packed), continuationScale, false)
        return SilenceGateDecision.entries[result]
    }

    fun graph(): List<Float> {
        val output = FloatArray(SILENCE_GRAPH_BINS) { -120f }
        accumulateGraphPeaks(output)
        return output.toList()
    }

    fun accumulateGraphPeaks(output: FloatArray) {
        require(output.size == SILENCE_GRAPH_BINS)
        // Empty buckets still contribute the graph floor when merging into existing peaks.
        for (index in output.indices) output[index] = max(output[index], -120f)
        for (channel in 0 until channels) for (bin in 1 until binCount) {
            val index = channel * binCount + bin
            val hz = detectedFrequencies[index]
            if (hz > SILENCE_MAX_HZ) continue
            if (hz < SILENCE_MIN_HZ) continue
            val bucket = (silenceFrequencyFraction(hz) * (output.size - 1)).roundToInt()
            output[bucket] = max(output[bucket], (10 * log10(detectedPowers[index].coerceAtLeast(1e-12))).toFloat())
        }
        for (index in 0 until fittedPowers.limit()) {
            val hz = fittedFrequencies[index]
            if (fittedPowers[index] <= 0.0 || hz !in SILENCE_MIN_HZ.toDouble()..SILENCE_MAX_HZ.toDouble()) continue
            val bucket = (silenceFrequencyFraction(hz) * (output.size - 1)).roundToInt()
            output[bucket] = max(output[bucket], (10 * log10(fittedPowers[index].coerceAtLeast(1e-12))).toFloat())
        }
    }
}

internal interface SilenceGateOutput {
    fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long)
    /** A contiguous run whose original hop starts still own capture timestamps. */
    fun audioRun(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long, hopFrames: Int) =
        audio(bytes, offset, count, sourceFrame)
    fun gap()
}

internal enum class SilenceGateDecision { QUIET, CONTINUATION, BASELINE }

/** Preserve the rounding at the original hop and at a partial hop's One-shot overflow. */
internal class KeptHopTimestamps(
    private val streamStartedAtMillis: Long,
    private var sourceFrame: Long,
    private val sampleRate: Int,
    private var hopFrames: Int,
) : (Int) -> Long {
    // One audio owner. appendCapturedAt uses this mapper synchronously and never stores it.
    fun beginRun(sourceFrame: Long, hopFrames: Int) {
        this.sourceFrame = sourceFrame
        this.hopFrames = hopFrames
    }

    override fun invoke(frameOffset: Int): Long = atFrame(frameOffset)

    fun atFrame(frameOffset: Int): Long = atOverflowFrame(0, frameOffset)

    fun atOverflowFrame(firstOverflowFrame: Int, frameOffset: Int): Long =
        SilenceSpectrum.timestampNative(streamStartedAtMillis, sourceFrame, sampleRate, hopFrames,
            firstOverflowFrame, frameOffset).also { require(it >= 0L) }
}

/** One overlapping analysis window of latency, bounded memory, and byte-exact retained PCM. */
internal class SilenceGateStream(
    val sampleRate: Int,
    val channels: Int,
    val format: PcmSampleFormat,
    val config: SilenceGateConfig,
    private val output: SilenceGateOutput,
    private val onSpectrum: ((SilenceSpectrum, Int) -> Unit)? = null,
) {
    private val spectrum = SilenceSpectrum(sampleRate, channels, format)
    init { spectrum.configure(config) }
    private val buffer = ByteArray(spectrum.size * spectrum.frameBytes)
    private val hopBytes = spectrum.hop * spectrum.frameBytes
    // Completing a window carried from the prior packet may emit up to one extra hop.
    private val keptRunCapacity by lazy {
        CapturePcmBudget.forFormat(sampleRate, channels, format.bytesPerSample).maxReadBytes + hopBytes
    }
    private var packetSpans: LongArray? = null
    private var keptRunScratch: ByteArray? = null
    private var keptRunBytes = 0
    private var keptRunSourceFrame = 0L
    private var frames = 0
    private var sourceFrame = 0L
    private var atAnalysisStart = true
    private var lastKept = true
    private var finished = false
    private var failed = false
    var retainedFrames = 0L
        private set
    var skippedFrames = 0L
        private set

    /** Last completed gate decision, including its hold tail; pending input is not silence proof. */
    val suppressingSilence: Boolean
        get() = config.enabled && !finished && !failed && !lastKept

    fun accept(bytes: ByteArray, offset: Int, count: Int, coalesceKeptHops: Boolean = false) {
        check(!finished && !failed)
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count && count % spectrum.frameBytes == 0)
        // Two emissions need a full window plus another hop, including carried frames.
        val runLimit = if (coalesceKeptHops && count >= (spectrum.size + spectrum.hop - frames) * spectrum.frameBytes) {
            minOf(count.toLong() + hopBytes, keptRunCapacity.toLong()).toInt()
        } else 0
        var cursor = offset
        val end = offset + count
        try {
            if (runLimit != 0 && onSpectrum == null && count <= keptRunCapacity - hopBytes) {
                deliverPacket(bytes, offset, count)
                return
            }
            while (cursor < end) {
                val copied = minOf(end - cursor, (spectrum.size - frames) * spectrum.frameBytes)
                bytes.copyInto(buffer, frames * spectrum.frameBytes, cursor, cursor + copied)
                frames += copied / spectrum.frameBytes
                cursor += copied
                if (frames == spectrum.size) emit(spectrum.hop, runLimit)
            }
            flushKeptRun()
        } catch (error: Throwable) {
            keptRunBytes = 0
            failed = true
            throw error
        }
    }

    // Source positions refer to the virtual concatenation of the held window
    // and this packet. Only a retained run straddling both arrays needs scratch.
    private fun deliverPacket(bytes: ByteArray, offset: Int, count: Int) {
        val plans = packetSpans ?: LongArray(64).also { packetSpans = it }
        val spans = spectrum.packet(buffer, frames, bytes, offset, count, config.enabled && atAnalysisStart, plans)
        val stride = spectrum.frameBytes
        val carried = frames * stride
        var cursor = 0
        for (i in 0 until spans) {
            val plan = plans[i]
            val consumed = (plan ushr 32).toInt()
            val kept = plan.toInt() and Int.MAX_VALUE
            if (kept > 0) {
                val size = kept * stride
                val from = (carried - cursor).coerceIn(0, size)
                val source: ByteArray
                val first: Int
                when (from) {
                    0 -> { source = bytes; first = offset + (cursor - carried) }
                    size -> { source = buffer; first = cursor }
                    else -> {
                        source = scratchFor(size, keptRunCapacity)
                        first = 0
                        buffer.copyInto(source, 0, cursor, cursor + from)
                        bytes.copyInto(source, from, offset, offset + (size - from))
                    }
                }
                if (kept <= spectrum.hop) output.audio(source, first, size, sourceFrame)
                else output.audioRun(source, first, size, sourceFrame, spectrum.hop)
                retainedFrames += kept
            }
            if (plan.toInt() < 0) output.gap()
            skippedFrames += consumed - kept
            lastKept = consumed == kept
            sourceFrame += consumed
            cursor += consumed * stride
        }
        // Two or more hops consume the entire carry. The microphone's packet
        // can be reused as soon as accept returns, unlike the held suffix.
        val pending = count - (cursor - carried)
        bytes.copyInto(buffer, 0, offset + count - pending, offset + count)
        frames = pending / stride
        atAnalysisStart = false
    }

    private fun emit(count: Int, runLimit: Int = 0, atAnalysisEnd: Boolean = false) {
        val edges = if (config.enabled || onSpectrum != null)
            (if (atAnalysisStart) 1 else 0) or (if (atAnalysisEnd) 2 else 0) else 0
        var result = spectrum.analyzeHop(buffer, frames, edges, count)
        onSpectrum?.invoke(spectrum, count)
        // Result layout: invalid (bit 0), start/end channel masks (1..4), gap (5), kept count (6+).
        // Only eligible edges request an additional observation. Rust advances
        // its clock exactly once, after the last requested boundary.
        if (result and 6 != 0) {
            result = spectrum.analyzeHop(buffer, frames, 0, -1)
            onSpectrum?.invoke(spectrum, 0)
        }
        if (result and 24 != 0) {
            result = spectrum.analyzeHop(buffer, frames, 0, -2)
            onSpectrum?.invoke(spectrum, 0)
        }
        val keptCount = result ushr 6
        check(keptCount <= count && result and 30 == 0)
        if (keptCount > 0) {
            val byteCount = keptCount * spectrum.frameBytes
            if (runLimit == 0) {
                output.audio(buffer, 0, byteCount, sourceFrame)
                retainedFrames += keptCount
            } else stageKeptHop(byteCount, runLimit)
        }
        if (keptCount < count) {
            flushKeptRun()
            if (result and 32 != 0) output.gap()
            skippedFrames += count - keptCount
        }
        lastKept = keptCount == count
        sourceFrame += count
        atAnalysisStart = false
        val bytes = count * spectrum.frameBytes
        buffer.copyInto(buffer, 0, bytes, frames * spectrum.frameBytes)
        frames -= count
    }

    private fun stageKeptHop(byteCount: Int, runLimit: Int) {
        if (keptRunBytes + byteCount > runLimit) flushKeptRun()
        val required = keptRunBytes + byteCount
        val scratch = scratchFor(required, runLimit)
        if (keptRunBytes == 0) keptRunSourceFrame = sourceFrame
        buffer.copyInto(scratch, keptRunBytes, 0, byteCount)
        keptRunBytes = required
    }

    private fun scratchFor(required: Int, limit: Int): ByteArray {
        val old = keptRunScratch
        if (old != null && old.size >= required) return old
        val capacity = maxOf(required, minOf((old?.size ?: 0) * 2, limit))
        return (if (old == null || keptRunBytes == 0) ByteArray(capacity) else old.copyOf(capacity))
            .also { keptRunScratch = it }
    }

    private fun flushKeptRun() {
        val byteCount = keptRunBytes
        if (byteCount == 0) return
        val scratch = checkNotNull(keptRunScratch)
        keptRunBytes = 0 // The sink may commit a prefix before it throws.
        if (byteCount <= hopBytes) output.audio(scratch, 0, byteCount, keptRunSourceFrame)
        else output.audioRun(scratch, 0, byteCount, keptRunSourceFrame, spectrum.hop)
        retainedFrames += byteCount / spectrum.frameBytes
    }

    /** Publish accepted PCM for a snapshot without retiring the gate's source clock or release history. */
    fun flush() {
        if (finished || failed) return
        flushPending()
    }

    private fun flushPending() {
        // The held window is a single emission, even when it contains more than one full hop.
        if (frames > 0) try {
            emit(frames, atAnalysisEnd = true)
            atAnalysisStart = true
        } catch (error: Throwable) { failed = true; throw error }
    }

    /** Flush already accepted PCM once at Stop/config/destination boundaries. */
    fun finish() {
        if (finished) return
        finished = true
        if (failed) return // An uncertain append cannot be replayed.
        flushPending()
    }
}

internal fun sampledSilenceCurve(peaks: List<Float>, maxHz: Int,
    clearanceDb: Float = SILENCE_DEFAULT_CLEARANCE_DB): List<SilencePoint> {
    require(clearanceDb.isFinite() && clearanceDb in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB)
    require(peaks.size == SILENCE_GRAPH_BINS && peaks.all { it.isFinite() })
    require(maxHz in SILENCE_MIN_HZ..SILENCE_MAX_HZ)
    return fitSilenceCurve(peaks.toFloatArray(), maxHz, clearanceDb)
}

/** Only the admitted measurement and the validated public fit path call this primitive. */
internal fun fitSilenceCurve(peaks: FloatArray, maxHz: Int, clearanceDb: Float): List<SilencePoint> {
    require(clearanceDb.isFinite() && clearanceDb in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB)
    val db = SilenceSpectrum.calibrateNative(peaks, silenceCurveFrequencies.toIntArray(), maxHz, clearanceDb)
    return silenceCurveFrequencies.mapIndexed { index, hz -> SilencePoint(hz, db[index]) }
}
