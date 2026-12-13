package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.DoubleBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val SILENCE_MIN_HZ = 20
internal const val SILENCE_MAX_HZ = 20_000
internal const val SILENCE_MIN_DB = -96
internal const val SILENCE_MAX_POINTS = 16
internal const val SILENCE_HOLD_MILLIS = 200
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
    private val nyquistBin: Int get() = binCount - 1
    init {
        require(sampleRate in 7_000..192_000 && channels in 1..2)
        System.loadLibrary("reverb_file_move")
    }

    private external fun scratchBytes(size: Int, channels: Int): Int
    private external fun analyzeNative(
        scratch: ByteBuffer, bytes: ByteArray, frames: Int, size: Int,
        channels: Int, width: Int, rate: Int, observe: Boolean,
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
    private val observations = take(7)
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

    fun analyze(bytes: ByteArray, frames: Int, observeBoundaries: Boolean = false) {
        require(frames in 1..size && bytes.size >= frames * frameBytes)
        val width = if (frames in hop until size) frames else size
        if (width != span) {
            for (i in 0 until width) window.put(i, 0.5 - 0.5 * cos(2 * PI * i / (width - 1)))
            span = width
        }
        val result = analyzeNative(scratch, bytes, frames, size, channels, format.bytesPerSample,
            sampleRate, observeBoundaries)
        check(result >= 0) { "Invalid silence analysis geometry" }
        invalidSamples = result != 0
        analyzedFrames = frames
        boundaryObservationsAvailable = observeBoundaries
    }

    /** Only a localized transient grants an extra boundary observation. Stationary
     * tones stay on the calibrated original window, avoiding extension sidelobes. */
    fun boundaryTransientChannels(atStart: Boolean, minimumPower: Double): Int {
        if (!boundaryObservationsAvailable || analyzedFrames < 2) return 0
        var eligible = 0
        for (channel in 0 until channels) {
            val edge = if (atStart) observations[3 + channel] else observations[5 + channel]
            val interior = if (atStart) observations[5 + channel] else observations[3 + channel]
            if (observations[1 + channel] > minimumPower && edge > interior * 16.0)
                eligible = eligible or (1 shl channel)
        }
        return eligible
    }

    fun frequency(bin: Int): Double = bin.toDouble() * sampleRate / size
    fun exceeds(config: SilenceGateConfig): Boolean {
        return exceeds(thresholdPowers(config), config)
    }

    fun thresholdPowers(config: SilenceGateConfig): DoubleArray = DoubleArray(binCount) { bin ->
        val hz = frequency(bin)
        if (hz in SILENCE_MIN_HZ.toDouble()..SILENCE_MAX_HZ.toDouble()) 10.0.pow(config.threshold(hz) / 10.0)
        else Double.POSITIVE_INFINITY
    }

    fun exceeds(thresholds: DoubleArray, config: SilenceGateConfig? = null): Boolean =
        classify(thresholds, config, 1.0) == SilenceGateDecision.BASELINE

    fun classify(thresholds: DoubleArray, config: SilenceGateConfig?, continuationScale: Double): SilenceGateDecision {
        if (invalidSamples) return SilenceGateDecision.BASELINE // Never discard malformed input as silence.
        var continuation = false
        val flat = config != null && config.points.all { it.db == config.points.first().db }
        // A sub-window cannot resolve every frequency. Only a peak below every
        // possible cutoff proves it quiet; retain unresolved higher content.
        if (config != null && analyzedFrames < hop &&
            observations[0] > 10.0.pow(config.points.minOf { it.db } / 10.0)) return SilenceGateDecision.BASELINE
        for (channel in 0 until channels) for (bin in 1 until binCount) {
            val index = channel * binCount + bin
            val hz = detectedFrequencies[index]
            if (hz !in SILENCE_MIN_HZ.toDouble()..SILENCE_MAX_HZ.toDouble()) continue
            val threshold = if (config != null && (!flat || !thresholds[bin].isFinite()) && hz != frequency(bin))
                10.0.pow(config.threshold(hz) / 10.0) else thresholds[bin]
            if (detectedPowers[index] > threshold) return SilenceGateDecision.BASELINE
            if (!continuation && continuationScale < 1.0 && detectedPowers[index] > threshold * continuationScale)
                continuation = true
        }
        for (index in 0 until fittedPowers.limit()) {
            val hz = fittedFrequencies[index]
            if (fittedPowers[index] <= 0.0 || hz !in SILENCE_MIN_HZ.toDouble()..SILENCE_MAX_HZ.toDouble()) continue
            val bin = (hz * size / sampleRate).roundToInt().coerceIn(1, nyquistBin)
            val threshold = if (config != null) 10.0.pow(config.threshold(hz) / 10.0) else thresholds[bin]
            if (fittedPowers[index] > threshold) return SilenceGateDecision.BASELINE
            if (!continuation && continuationScale < 1.0 && fittedPowers[index] > threshold * continuationScale)
                continuation = true
        }
        return if (continuation) SilenceGateDecision.CONTINUATION else SilenceGateDecision.QUIET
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

private const val SILENCE_CONTINUATION_MILLIS = 1000
private const val SILENCE_CONTINUATION_POWER = 0.251188643150958 // -6 dB, evaluated once.

/** Preserve the rounding at the original hop and at a partial hop's One-shot overflow. */
internal class KeptHopTimestamps(
    private val streamStartedAtMillis: Long,
    private val sourceFrame: Long,
    private val sampleRate: Int,
    private val hopFrames: Int,
) {
    fun atFrame(frameOffset: Int): Long {
        val withinHop = frameOffset % hopFrames
        val hopOffset = (frameOffset - withinHop).toLong()
        val hopSourceFrame = sourceFrame.coerceAtMost(Long.MAX_VALUE - hopOffset) + hopOffset
        val hopMillis = recordingTimestampWithOffset(streamStartedAtMillis, frameMillis(hopSourceFrame))
        return recordingTimestampWithOffset(hopMillis, frameMillis(withinHop.toLong()))
    }

    fun atOverflowFrame(firstOverflowFrame: Int, frameOffset: Int): Long {
        val framesUntilNextHop = hopFrames - firstOverflowFrame % hopFrames
        return if (frameOffset < framesUntilNextHop) {
            recordingTimestampWithOffset(atFrame(firstOverflowFrame), frameMillis(frameOffset.toLong()))
        } else atFrame(firstOverflowFrame + frameOffset)
    }

    private fun frameMillis(frames: Long): Long {
        val wholeSeconds = frames / sampleRate
        if (wholeSeconds > Long.MAX_VALUE / 1000) return Long.MAX_VALUE
        return recordingTimestampWithOffset(wholeSeconds * 1000, frames % sampleRate * 1000 / sampleRate)
    }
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
    private val thresholds = spectrum.thresholdPowers(config.validate())
    private val buffer = ByteArray(spectrum.size * spectrum.frameBytes)
    private val boundaryBuffer by lazy { ByteArray(buffer.size) }
    private val hopBytes = spectrum.hop * spectrum.frameBytes
    // Completing a window carried from the prior packet may emit up to one extra hop.
    private val keptRunCapacity by lazy {
        CapturePcmBudget.forFormat(sampleRate, channels, format.bytesPerSample).maxReadBytes + hopBytes
    }
    private var keptRunScratch: ByteArray? = null
    private var keptRunBytes = 0
    private var keptRunSourceFrame = 0L
    private val minimumThresholdPower = 10.0.pow(config.points.minOf { it.db } / 10.0)
    private var frames = 0
    private var sourceFrame = 0L
    private var atAnalysisStart = true
    private var holdFrames = 0L
    private val holdFrameCount = sampleRate.toLong() * SILENCE_HOLD_MILLIS / 1000
    private val continuationFrameCount = sampleRate.toLong() * SILENCE_CONTINUATION_MILLIS / 1000
    private val continuationPowerSlope = (1.0 - SILENCE_CONTINUATION_POWER) /
        (continuationFrameCount - holdFrameCount).coerceAtLeast(1)
    private var continuationFrames = 0L
    private var lastKept = true // The caller may already have an open pre-gate capture span.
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

    private fun boundaryExceeds(atStart: Boolean, eligibleChannels: Int): Boolean {
        val boundary = boundaryBuffer
        boundary.fill(if (format == PcmSampleFormat.PCM_8) 128.toByte() else 0)
        val count = minOf(frames, spectrum.hop)
        val first = if (atStart) 0 else frames - count
        val destination = if (atStart) spectrum.hop else spectrum.hop - count
        for (frame in 0 until spectrum.size) {
            val source = (first + frame - destination).coerceIn(0, frames - 1)
            for (channel in 0 until channels) if ((eligibleChannels and (1 shl channel)) != 0) {
                val offset = source * spectrum.frameBytes + channel * format.bytesPerSample
                buffer.copyInto(boundary, frame * spectrum.frameBytes + channel * format.bytesPerSample,
                    offset, offset + format.bytesPerSample)
            }
        }
        spectrum.analyze(boundary, spectrum.size)
        onSpectrum?.invoke(spectrum, 0)
        return config.enabled && spectrum.exceeds(thresholds, config)
    }

    private fun emit(count: Int, runLimit: Int = 0, atAnalysisEnd: Boolean = false) {
        spectrum.analyze(buffer, frames,
            observeBoundaries = (config.enabled || onSpectrum != null) && (atAnalysisStart || atAnalysisEnd))
        onSpectrum?.invoke(spectrum, count)
        // Only a true baseline crossing arms this clock. Softer continuation cannot reset it,
        // and a closed gate cannot reopen below baseline. The power ramp is precomputed once.
        val continuationScale = if (lastKept && holdFrames == 0L && continuationFrames > 0L)
            (1.0 - continuationFrames * continuationPowerSlope).coerceIn(SILENCE_CONTINUATION_POWER, 1.0) else 1.0
        val decision = if (config.enabled) spectrum.classify(thresholds, config, continuationScale)
            else SilenceGateDecision.QUIET
        var triggered = decision == SilenceGateDecision.BASELINE
        // A localized onset/tail has no overlapping neighbour outside the analysis segment.
        // A snapshot ends that segment without resetting the gate's hold/continuation clock.
        // Move only eligible transient channels to the window centre; stationary
        // channels must not gain artificial extension sidelobes. Require an actual
        // observed amplitude above the minimum cutoff as well as a strong energy
        // concentration before this extra observation can retain audio.
        // Snapshot both masks before the extra analysis replaces spectrum state.
        if (config.enabled || onSpectrum != null) {
            val startChannels = if (atAnalysisStart)
                spectrum.boundaryTransientChannels(atStart = true, minimumThresholdPower) else 0
            val endChannels = if (atAnalysisEnd)
                spectrum.boundaryTransientChannels(atStart = false, minimumThresholdPower) else 0
            if (startChannels != 0) triggered = boundaryExceeds(atStart = true, startChannels) || triggered
            if (endChannels != 0) triggered = boundaryExceeds(atStart = false, endChannels) || triggered
        }
        val keptCount = when {
            !config.enabled || triggered || holdFrames > 0L -> count
            decision == SilenceGateDecision.CONTINUATION -> minOf(count.toLong(), continuationFrames).toInt()
            else -> 0
        }
        if (triggered) {
            holdFrames = holdFrameCount
            continuationFrames = continuationFrameCount
        } else {
            holdFrames = (holdFrames - count).coerceAtLeast(0)
            continuationFrames = (continuationFrames - count).coerceAtLeast(0)
        }
        if (keptCount > 0) {
            val byteCount = keptCount * spectrum.frameBytes
            if (runLimit == 0) {
                output.audio(buffer, 0, byteCount, sourceFrame)
                retainedFrames += keptCount
            } else stageKeptHop(byteCount, runLimit)
        }
        if (keptCount < count) {
            flushKeptRun()
            if (lastKept || keptCount > 0) output.gap()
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
        val currentScratch = keptRunScratch
        val scratch = if (currentScratch != null && currentScratch.size >= required) currentScratch else {
            val capacity = maxOf(required, minOf((currentScratch?.size ?: 0) * 2, runLimit))
            (currentScratch?.copyOf(capacity) ?: ByteArray(capacity)).also { keptRunScratch = it }
        }
        if (keptRunBytes == 0) keptRunSourceFrame = sourceFrame
        buffer.copyInto(scratch, keptRunBytes, 0, byteCount)
        keptRunBytes = required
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
    val frequencies = silenceCurveFrequencies
    return frequencies.mapIndexed { index, hz ->
        // Adjacent points both cover the interval: interpolation cannot undercut measured room peaks.
        val low = frequencies[(index - 1).coerceAtLeast(0)]
        val high = frequencies[(index + 1).coerceAtMost(frequencies.lastIndex)]
        val first = floor(silenceFrequencyFraction(low.toDouble()) * (peaks.size - 1)).toInt()
        val last = ceil(silenceFrequencyFraction(minOf(high, maxHz).toDouble()) * (peaks.size - 1)).toInt()
        // The first knot beyond Nyquist still bounds interpolation inside the measured band.
        // Only knots whose entire adjacent interval is above it use the unmeasured default.
        val measured = if (low > maxHz || first > last) -56f else (first..last).maxOf { peaks[it] }
        SilencePoint(hz, (measured + clearanceDb).roundToInt().coerceIn(SILENCE_MIN_DB, -6))
    }
}
