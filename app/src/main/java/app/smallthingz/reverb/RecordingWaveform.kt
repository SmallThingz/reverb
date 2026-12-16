package app.smallthingz.reverb

import smallthingz.ui.util.closePreservingPrimaryFailure

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.ceil
import kotlin.math.floor


internal fun recordingWaveformRevision(recording: RecordingEntity): String =
    if (recording.fileIdentity.isEmpty()) "" else LibraryRouter.waveformRevision(
        recording.storageType.storageCode.toInt(), recording.fileIdentity, recording.sizeBytes, recording.durationMillis,
    ).orEmpty()

internal fun isValidRecordingWaveformCache(
    recording: RecordingEntity,
    waveformData: String,
    waveformRevision: String,
): Boolean = recording.missingSinceMillis == null && waveformRevision.isNotEmpty() && waveformData.isNotEmpty() &&
    LibraryRouter.waveformProof(recording.storageType.storageCode.toInt(), recording.fileIdentity, recording.sizeBytes,
        recording.durationMillis, waveformRevision, waveformData)

internal fun rebindRecordingWaveformCache(
    source: RecordingEntity,
    target: RecordingEntity,
): RecordingEntity {
    val revision = if (source.missingSinceMillis == null && source.waveformRevision.isNotEmpty() &&
        source.waveformData.isNotEmpty() && target.fileIdentity.isNotEmpty()) {
        LibraryRouter.waveformRebind(source.storageType.storageCode.toInt(), source.fileIdentity, source.sizeBytes,
            source.durationMillis, source.waveformRevision, source.waveformData, target.storageType.storageCode.toInt(),
            target.fileIdentity, target.sizeBytes, target.durationMillis)
    } else null
    return target.copy(waveformData = if (revision != null) source.waveformData else "", waveformRevision = revision.orEmpty())
}

/** Immutable facts from the exact completed observation, not a retained waveform or row. */
internal class RecordingWaveformObservation(recording: RecordingEntity) {
    val storage = recording.storageType.storageCode.toInt()
    val identity = recording.fileIdentity
    val size = recording.sizeBytes
    val duration = recording.durationMillis
}

/** Reconcile detached catalog observations, never decoded audio or provider effects. */
internal fun retainObservedRecordingWaveforms(
    visible: List<RecordingEntity>,
    observed: Map<String, RecordingWaveformObservation>,
): List<RecordingEntity> {
    var output: MutableList<RecordingEntity>? = null
    fun clear(index: Int) {
        val result = output ?: visible.toMutableList().also { output = it }
        result[index] = visible[index].copy(waveformData = "", waveformRevision = "")
    }

    val rows = 32
    val units = 8192
    var tile: LongArray? = null
    var text: StringBuilder? = null
    var positions: IntArray? = null
    var count = 0
    fun flush() {
        if (count == 0) return
        val frame = checkNotNull(tile)
        val names = checkNotNull(text)
        val keep = LibraryRouter.waveformProofs(frame, count, names.toString())
        check(keep >= 0L) { "Invalid recording waveform observation tile" }
        val indices = checkNotNull(positions)
        for (row in 0 until count) if (keep and (1L shl row) == 0L) clear(indices[row])
        count = 0
        names.setLength(0)
    }

    visible.forEachIndexed { index, recording ->
        if (recording.waveformData.isEmpty() && recording.waveformRevision.isEmpty()) return@forEachIndexed
        val proof = observed[recording.id]
        if (proof == null || recording.waveformRevision.isEmpty()) {
            clear(index)
            return@forEachIndexed
        }
        val id = proof.identity
        val revision = recording.waveformRevision
        val storage = proof.storage
        if (id.length > units - revision.length) {
            // Never clip a legacy opaque identity or grow the common scratch for it.
            if (!LibraryRouter.waveformProof(storage, id, proof.size, proof.duration, revision, null)) clear(index)
            return@forEachIndexed
        }
        val frame = tile ?: LongArray(rows * 5).also { tile = it }
        val names = text ?: StringBuilder().also { text = it }
        if (count == rows || names.length > units - id.length - revision.length) flush()
        val indices = positions ?: IntArray(rows).also { positions = it }
        indices[count] = index
        val at = 5 * count++
        frame[at] = storage.toLong()
        frame[at + 1] = proof.size
        frame[at + 2] = proof.duration
        frame[at + 3] = id.length.toLong()
        frame[at + 4] = revision.length.toLong()
        names.append(id).append(revision)
    }
    flush()
    return output ?: visible
}

internal fun encodeRecordingWaveform(values: FloatArray): String = LibraryRouter.waveformEncode(values).orEmpty()

internal fun isValidRecordingWaveformData(data: String): Boolean = LibraryRouter.waveformValid(data)

internal fun decodeRecordingWaveform(data: String): FloatArray? = LibraryRouter.waveformDecode(data, null)

internal fun coarseWaveformFromDetail(detail: FloatArray): FloatArray = LibraryRouter.waveformCoarse(detail)

internal fun fileReadIdentityRemainsCurrent(
    expectedIdentity: String,
    descriptorIdentity: String,
    pathIdentity: String,
): Boolean =
    fileDescriptorIdentityMatches(expectedIdentity, descriptorIdentity) &&
        fileIdentityMatches(expectedIdentity, pathIdentity)

internal inline fun <T> consumeProviderReadAfterVerifiedHandoff(
    expectedIdentity: String,
    beforeOpenIdentity: String,
    afterOpenIdentity: () -> String,
    consume: () -> T,
): T {
    val after = afterOpenIdentity()
    if (!providerReadHandoffMatchesExpected(expectedIdentity, beforeOpenIdentity, after)) {
        throw IOException("Recording changed while opening provider read")
    }
    return consume()
}

internal data class WavPcmLayout(
    val sampleRate: Int,
    val channelCount: Int,
    val sampleFormat: PcmSampleFormat,
    val dataOffsetBytes: Long,
    val dataBytes: Long,
) {
    val frameBytes: Int get() = channelCount * sampleFormat.bytesPerSample
    val frameCount: Long get() = dataBytes / frameBytes.toLong()
    val durationSeconds: Double
        get() = if (sampleRate > 0) frameCount.toDouble() / sampleRate.toDouble() else 0.0
}

internal class RecordingPcm16Reader internal constructor(
    private val channel: FileChannel,
    private val validateRead: () -> Boolean,
    private val closeAction: () -> Unit,
    internal val layout: WavPcmLayout,
    private val flac: FlacPcmDecoder? = null,
) : Closeable {
    private var closed = false
    private val playbackScratch = PcmNormalizer.SegmentScratch()

    val durationSeconds: Double get() = layout.durationSeconds
    val channelCount: Int get() = layout.channelCount
    val isFlac: Boolean get() = flac != null

    internal val usesRawFlac: Boolean get() = flac?.usesRawExtractor == true
    internal fun discardRawPreviewBlock() { flac?.discardRawPreviewBlock() }

    /** Native-rate playback reads exact source frames; no neighboring resampler samples enter trim. */
    fun readFramesPcm16(firstFrame: Long, frameCount: Int): ByteArray {
        check(!closed) { "Recording PCM reader is closed" }
        require(firstFrame >= 0L && frameCount >= 0 && firstFrame <= layout.frameCount - frameCount)
        require(frameCount <= Int.MAX_VALUE / layout.frameBytes)
        if (!validateRead()) throw IOException("Recording identity changed while reading")
        val output = if (flac != null) {
            flac.range(firstFrame, frameCount)
        } else {
            val position = layout.dataOffsetBytes + firstFrame * layout.frameBytes
            val samples = Math.multiplyExact(frameCount, channelCount)
            val pcm = ByteArray(Math.multiplyExact(samples, 2))
            if (layout.sampleFormat == PcmSampleFormat.PCM_16) {
                requireReadAt(channel, position, pcm, pcm.size)
            } else if (samples > 0) synchronized(playbackScratch) {
                val width = layout.sampleFormat.bytesPerSample
                val buffer = playbackScratch.tileFor(minOf(samples, 8192) * maxOf(width, 2))
                var at = 0
                while (at < samples) {
                    val n = minOf(samples - at, 8192)
                    requireReadAt(channel, position + at.toLong() * width, buffer, n * width)
                    if (!PcmTile.playback(buffer, n, width)) throw IOException("Invalid WAV playback tile")
                    buffer.clear()
                    buffer.get(pcm, at * 2, n * 2)
                    at += n
                }
            }
            pcm
        }
        if (!validateRead()) throw IOException("Recording identity changed while reading")
        return output
    }

    fun readRange(
        startSeconds: Double,
        endSeconds: Double,
        targetSampleRate: Int,
        sourceBounds: PcmPreviewFrameRange? = null,
    ): ByteArray {
        check(!closed) { "Recording PCM reader is closed" }
        if (!validateRead()) throw IOException("Recording identity changed while reading")
        val output = if (flac != null) readFlacPcm16Range(flac, startSeconds, endSeconds, targetSampleRate, sourceBounds) else readWavPcm16Range(
            channel = channel,
            layout = layout,
            startSeconds = startSeconds,
            endSeconds = endSeconds,
            targetSampleRate = targetSampleRate,
            sourceBounds = sourceBounds,
        )
        if (!validateRead()) throw IOException("Recording identity changed while reading")
        return output
    }

    override fun close() {
        if (closed) return
        closed = true
        val error = closePreservingPrimaryFailure(null) { flac?.close() }
        val terminal = closePreservingPrimaryFailure(error, closeAction)
        if (terminal != null) throw terminal
    }

    companion object {
        fun open(
            context: Context,
            recording: RecordingEntity,
            cleanup: RecordingReadCleanup,
        ): RecordingPcm16Reader {
            return when (recording.storageType) {
                RecordingStorageType.FILE -> {
                    val input = openVerifiedFileInputStream(recording, cleanup)
                        ?: throw IOException("Recording changed on disk")
                    try {
                        val validateRead = {
                            fileReadIdentityRemainsCurrent(
                                expectedIdentity = recording.fileIdentity,
                                descriptorIdentity = resolveFileDescriptorIdentity(input.fd),
                                pathIdentity = resolveFileIdentity(File(recording.id)),
                            )
                        }
                        val layout = if (channelHasFlac(input.channel)) readFlacInfo(input.channel).pcmLayout else readWavPcmLayout(input.channel)
                        if (!validateRead()) {
                            throw IOException("Recording changed on disk while opening")
                        }
                        RecordingPcm16Reader(
                            channel = input.channel,
                            validateRead = validateRead,
                            closeAction = input::close,
                            layout = layout,
                            flac = if (channelHasFlac(input.channel)) FlacPcmDecoder(input.channel, cleanup) else null,
                        )
                    } catch (error: Throwable) {
                        throw cleanup.closeAfterFailure(error) { input.close() }
                    }
                }
                RecordingStorageType.DOCUMENT,
                RecordingStorageType.MEDIASTORE,
                -> {
                    if (!recordingReadIdentityIsStable(recording)) {
                        throw IOException("Recording identity is unavailable in provider")
                    }
                    val uri = recording.id.toUri()
                    val beforeOpenIdentity = resolveProviderRecordingIdentity(
                        context, recording.storageType, uri, recording.fileIdentity,
                    )
                    if (!providerRecordingIdentityMatches(recording.fileIdentity, beforeOpenIdentity)) {
                        throw IOException("Recording changed in provider")
                    }
                    val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
                        ?: throw IOException("Unable to open recording for reading")
                    val input = cleanup.open(descriptor) { opened ->
                        ParcelFileDescriptor.AutoCloseInputStream(opened)
                    }
                    try {
                        val validateRead = {
                            recordingContentIdentityMatches(context, recording) &&
                                providerDescriptorMatchesIdentity(recording.fileIdentity, input.fd)
                        }
                        if (!providerDescriptorMatchesIdentity(recording.fileIdentity, input.fd)) {
                            throw IOException("Recording descriptor changed in provider while opening")
                        }
                        val layout = consumeProviderReadAfterVerifiedHandoff(
                            expectedIdentity = recording.fileIdentity,
                            beforeOpenIdentity = beforeOpenIdentity,
                            afterOpenIdentity = {
                                resolveProviderRecordingIdentity(context, recording.storageType, uri, recording.fileIdentity)
                            },
                            consume = { if (channelHasFlac(input.channel)) readFlacInfo(input.channel).pcmLayout else readWavPcmLayout(input.channel) },
                        )
                        if (!validateRead()) {
                            throw IOException("Recording changed in provider while opening")
                        }
                        RecordingPcm16Reader(
                            channel = input.channel,
                            validateRead = validateRead,
                            closeAction = input::close,
                            layout = layout,
                            flac = if (channelHasFlac(input.channel)) FlacPcmDecoder(input.channel, cleanup) else null,
                        )
                    } catch (error: Throwable) {
                        throw cleanup.closeAfterFailure(error) { input.close() }
                    }
                }
            }
        }
    }
}

internal fun readWavPcm16Range(
    channel: FileChannel,
    layout: WavPcmLayout,
    startSeconds: Double,
    endSeconds: Double,
    targetSampleRate: Int,
    sourceBounds: PcmPreviewFrameRange? = null,
): ByteArray {
    require(targetSampleRate > 0)
    if (layout.channelCount !in 1..2) throw IOException("Unsupported PCM channel count")
    val outputFrameBytes = layout.channelCount * 2
    val lowerFrame = sourceBounds?.first?.coerceIn(0L, layout.frameCount) ?: 0L
    val upperFrame = sourceBounds?.endExclusive?.coerceIn(lowerFrame, layout.frameCount) ?: layout.frameCount
    if (upperFrame <= lowerFrame) return ByteArray(0)
    val lower = lowerFrame.toDouble() / layout.sampleRate
    val duration = upperFrame.toDouble() / layout.sampleRate
    val start = startSeconds.takeIf { it.isFinite() }?.coerceIn(lower, duration) ?: return ByteArray(0)
    val end = endSeconds.takeIf { it.isFinite() }?.coerceIn(start, duration) ?: return ByteArray(0)
    if (end <= start || layout.frameCount <= 0L) return ByteArray(0)

    val sourceStep = layout.sampleRate.toDouble() / targetSampleRate.toDouble()
    val radius = pcmResamplingRadius(sourceStep)
    val firstFrame = (floor(start * layout.sampleRate.toDouble()).toLong() - radius)
        .coerceIn(lowerFrame, upperFrame - 1L)
    val endFrameCeil = ceil(end * layout.sampleRate.toDouble()).toLong()
    val lastNeededExclusive = if (endFrameCeil >= upperFrame) {
        upperFrame
    } else {
        (endFrameCeil + 1L + radius).coerceIn(firstFrame + 1L, upperFrame)
    }
    val sourceFrameCount = lastNeededExclusive - firstFrame
    val sourceByteCount = sourceFrameCount * layout.frameBytes.toLong()
    if (sourceByteCount > Int.MAX_VALUE.toLong()) {
        throw IOException("Requested PCM source range is too large")
    }
    val requestedOutputFrames = ceil((end - start) * targetSampleRate.toDouble())
    if (!requestedOutputFrames.isFinite() || requestedOutputFrames > Int.MAX_VALUE.toDouble() / outputFrameBytes) {
        throw IOException("Requested PCM output range is too large")
    }
    val outputFrames = requestedOutputFrames.toInt().coerceAtLeast(1)
    val sourceStartPosition = start * layout.sampleRate.toDouble() - firstFrame.toDouble()
    val bytePosition = layout.dataOffsetBytes + firstFrame * layout.frameBytes.toLong()
    if (layout.sampleFormat == PcmSampleFormat.PCM_16 && layout.sampleRate == targetSampleRate &&
        sourceStartPosition == 0.0 && outputFrames <= sourceFrameCount) {
        checkPcmConversionNotInterrupted()
        val output = ByteArray(outputFrames * outputFrameBytes)
        requireReadAt(channel, bytePosition, output, output.size)
        // Keep the resampler's lookahead read so truncation of a previously opened WAV still fails.
        val lookaheadBytes = sourceByteCount.toInt() - output.size
        if (lookaheadBytes > 0) {
            requireReadAt(channel, bytePosition + output.size, ByteArray(lookaheadBytes), lookaheadBytes)
        }
        checkPcmConversionNotInterrupted()
        return output
    }
    val sourceFrames = sourceFrameCount.toInt()
    // Keep a bounded read-ahead window, not a second range-sized allocation.
    // The overlap covers the entire filter halo, even at the maximum supported ratio.
    val byteCount = sourceByteCount.toInt()
    val sourceBytes = ByteArray(minOf(byteCount, maxOf(32 * 1024, (radius * 2 + 515) * layout.frameBytes)))
    requireReadAt(channel, bytePosition, sourceBytes, sourceBytes.size)
    var startByte = 0
    var loaded = sourceBytes.size
    val output = previewPcm16(layout, sourceFrames, outputFrames, radius,
        sourceStartPosition, sourceStep, 1) { scratch, from, until ->
        if (until > loaded) {
            val retained = loaded - from
            sourceBytes.copyInto(sourceBytes, 0, from - startByte, loaded - startByte)
            val n = minOf(byteCount - loaded, sourceBytes.size - retained)
            requireReadAt(channel, bytePosition + loaded, ByteBuffer.wrap(sourceBytes, retained, n).slice(), n)
            loaded += n
            startByte = from
        }
        scratch.put(sourceBytes, from - startByte, until - from)
    }
    // Truncation in the original lookahead must still fail even if no tap needed those bytes.
    if (loaded < byteCount) requireReadAt(channel, bytePosition + loaded, sourceBytes, byteCount - loaded)
    checkPcmConversionNotInterrupted()
    return output
}

// WAV rounds the rate ratio first. FLAC instead multiplies by the native rate and
// then divides by the output rate. Both containers share the bounded Rust PCM tile.
private inline fun previewPcm16(
    layout: WavPcmLayout, sourceFrames: Int, outputFrames: Int, radius: Int,
    start: Double, numerator: Double, denominator: Int,
    read: (ByteBuffer, Int, Int) -> Unit,
): ByteArray {
    val outputFrameBytes = layout.channelCount * 2
    val output = ByteArray(outputFrames * outputFrameBytes)
    val scratch = ByteBuffer.allocateDirect((radius * 4 + 516) * 8)
    val kernel = if (radius == 0) null else pcmKernelTable
    val tile = minOf(256 / layout.channelCount, (512 / (numerator / denominator)).toInt().coerceAtLeast(1))
    var first = 0
    while (first < outputFrames) {
        checkPcmConversionNotInterrupted()
        val count = minOf(tile, outputFrames - first)
        val startCenter = floor(start + first * numerator / denominator).toInt().coerceIn(0, sourceFrames - 1)
        val endCenter = floor(start + (first + count - 1) * numerator / denominator).toInt().coerceIn(0, sourceFrames - 1)
        val low = maxOf(0, startCenter - radius)
        val high = minOf(sourceFrames.toLong(), endCenter.toLong() + maxOf(radius, 1) + 1).toInt()
        scratch.clear()
        read(scratch, low * layout.frameBytes, high * layout.frameBytes)
        val written = PcmTile.convert(scratch, 0, high - low, kernel, output, first * outputFrameBytes,
            layout.sampleFormat.bytesPerSample, layout.channelCount, 2, layout.channelCount,
            low.toLong(), first.toLong(), sourceFrames.toLong(), outputFrames.toLong(), -denominator,
            numerator, start, radius, count)
        if (written != count * outputFrameBytes) throw IOException("Invalid PCM preview tile")
        first += count
    }
    return output
}

internal fun <T> withRecordingWavChannelIdentityGuard(
    context: Context,
    recording: RecordingEntity,
    cleanup: RecordingReadCleanup,
    block: (FileChannel, sourceStillCurrent: () -> Boolean) -> T,
): T = when (recording.storageType) {
    RecordingStorageType.FILE -> {
        val input = openVerifiedFileInputStream(recording, cleanup)
            ?: throw IOException("Recording changed on disk")
        cleanup.use(input, release = { it.close() }) { source ->
            val sourceStillCurrent = {
                fileReadIdentityRemainsCurrent(
                    expectedIdentity = recording.fileIdentity,
                    descriptorIdentity = resolveFileDescriptorIdentity(input.fd),
                    pathIdentity = resolveFileIdentity(File(recording.id)),
                )
            }
            if (!sourceStillCurrent()) {
                throw IOException("Recording changed on disk while opening")
            }
            block(source.channel, sourceStillCurrent)
        }
    }
    RecordingStorageType.DOCUMENT,
    RecordingStorageType.MEDIASTORE,
    -> {
        if (!recordingReadIdentityIsStable(recording) ||
            !recordingContentIdentityMatches(context, recording)
        ) {
            throw IOException("Recording changed in provider")
        }
        val uri = recording.id.toUri()
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Unable to open recording for reading")
        val input = cleanup.open(descriptor) { opened ->
            ParcelFileDescriptor.AutoCloseInputStream(opened)
        }
        cleanup.use(input, release = { it.close() }) { source ->
            val sourceStillCurrent = {
                recordingContentIdentityMatches(context, recording) &&
                    providerDescriptorMatchesIdentity(recording.fileIdentity, source.fd)
            }
            if (!sourceStillCurrent()) {
                throw IOException("Recording changed in provider while opening")
            }
            block(source.channel, sourceStillCurrent)
        }
    }
}

internal fun <T> withRecordingWavChannel(
    context: Context,
    recording: RecordingEntity,
    cleanup: RecordingReadCleanup,
    block: (FileChannel) -> T,
): T = withRecordingWavChannelIdentityGuard(context, recording, cleanup) { channel, sourceStillCurrent ->
    val result = block(channel)
    if (!sourceStillCurrent()) throw IOException("Recording changed while reading")
    result
}

internal class InvalidWavStructureException(message: String) : IOException(message)

internal fun readWavPcmLayout(channel: FileChannel): WavPcmLayout = WavReader.layout(channel)

internal fun readRecordingWaveformEnvelopeProgressive(
    context: Context,
    recording: RecordingEntity,
    pass: RangeWaveformPass,
    cleanup: RecordingReadCleanup,
    onBucket: WaveformBucketSink,
): FloatArray = withRecordingWavChannel(context, recording, cleanup) { channel ->
    if (channelHasFlac(channel)) {
        cleanup.use(FlacPcmDecoder(channel, cleanup), release = { it.close() }) { decoder ->
            samplePcmWaveformEnvelopeProgressive(decoder.info.pcmLayout, pass, { first, frames, scratch, offsetBytes ->
                var position = offsetBytes
                decoder.readFrames(first, frames.toLong()) { bytes, offset, count ->
                    bytes.copyInto(scratch, position, offset, offset + count)
                    position += count
                }
            }, onBucket)
        }
    } else {
        val layout = readWavPcmLayout(channel)
        sampleWavWaveformEnvelopeProgressive(channel, layout, pass, onBucket)
    }
}

internal fun sampleWavWaveformEnvelopeProgressive(
    channel: FileChannel,
    layout: WavPcmLayout,
    pass: RangeWaveformPass,
    onBucket: WaveformBucketSink,
): FloatArray {
    var probeBuffer: ByteBuffer? = null
    return samplePcmWaveformEnvelopeProgressive(layout, pass, { first, frames, scratch, offsetBytes ->
        val buffer = probeBuffer ?: ByteBuffer.wrap(scratch).also { probeBuffer = it }
        requireReadAt(channel, layout.dataOffsetBytes + first * layout.frameBytes, buffer, frames * layout.frameBytes, offsetBytes)
    }, onBucket)
}

internal fun interface WaveformProbeReader {
    fun read(first: Long, frames: Int, scratch: ByteArray, offsetBytes: Int)
}

/** Both containers sample the same PCM positions and reuse one bucket (384 bytes at most). */
internal fun samplePcmWaveformEnvelopeProgressive(
    layout: WavPcmLayout,
    pass: RangeWaveformPass,
    readPcm: WaveformProbeReader,
    onBucket: WaveformBucketSink,
): FloatArray {
    val buckets = pass.bucketCount
    val envelope = FloatArray(buckets)
    val totalFrames = layout.frameCount
    if (totalFrames <= 0L) return envelope
    val readFrames = minOf(pass.framesPerProbe.toLong(), totalFrames).toInt()
    val probeBytes = readFrames * layout.frameBytes
    val scratch = ByteArray(pass.probesPerBucket * probeBytes)

    for (bucket in 0 until buckets) {
        val bucketStart = totalFrames * bucket.toLong() / buckets.toLong()
        val bucketEndExclusive = totalFrames * (bucket + 1L) / buckets.toLong()
        val bucketFrames = (bucketEndExclusive - bucketStart).coerceAtLeast(1L)
        repeat(pass.probesPerBucket) { probe ->
            val centerFrame = bucketStart +
                bucketFrames * (probe * 2L + 1L) / (pass.probesPerBucket * 2L)
            val startFrame = (centerFrame - readFrames / 2L)
                .coerceIn(0L, totalFrames - readFrames.toLong())
            readPcm.read(startFrame, readFrames, scratch, probe * probeBytes)
        }
        val shaped = PcmTile.probePeak(scratch, scratch.size, layout.sampleFormat, shaped = true)
        envelope[bucket] = shaped
        if (!onBucket(bucket, shaped)) break
    }
    return envelope
}

internal fun requireReadAt(
    channel: FileChannel,
    position: Long,
    bytes: ByteArray,
    count: Int,
) {
    require(count in 0..bytes.size)
    if (count == 0) return
    requireReadAt(channel, position, ByteBuffer.wrap(bytes), count)
}

internal fun requireReadAt(
    channel: FileChannel,
    position: Long,
    buffer: ByteBuffer,
    count: Int,
    offsetBytes: Int = 0,
) {
    buffer.clear()
    buffer.limit(offsetBytes + count)
    buffer.position(offsetBytes)
    var readTotal = 0
    while (readTotal < count) {
        val read = channel.read(buffer, position + readTotal)
        if (read <= 0) throw IOException("Unexpected end of WAV file")
        readTotal += read
    }
}

internal fun readFlacPcm16Range(
    decoder: FlacPcmDecoder, startSeconds: Double, endSeconds: Double, targetRate: Int,
    sourceBounds: PcmPreviewFrameRange? = null,
): ByteArray {
    require(targetRate > 0)
    val info = decoder.info
    if (info.channelCount !in 1..2) throw IOException("Unsupported PCM channel count")
    val frameBytes = info.channelCount * 2
    val lowerFrame = sourceBounds?.first?.coerceIn(0L, info.frameCount) ?: 0L
    val upperFrame = sourceBounds?.endExclusive?.coerceIn(lowerFrame, info.frameCount) ?: info.frameCount
    if (upperFrame <= lowerFrame) return ByteArray(0)
    val lower = lowerFrame.toDouble() / info.sampleRate
    val duration = upperFrame.toDouble() / info.sampleRate
    val start = startSeconds.takeIf { it.isFinite() }?.coerceIn(lower, duration) ?: return ByteArray(0)
    val end = endSeconds.takeIf { it.isFinite() }?.coerceIn(start, duration) ?: return ByteArray(0)
    if (end <= start) return ByteArray(0)
    val sourceStep = info.sampleRate.toDouble() / targetRate
    val radius = pcmResamplingRadius(sourceStep)
    val first = (floor(start * info.sampleRate).toLong() - radius).coerceIn(lowerFrame, upperFrame - 1)
    val endFrame = minOf(upperFrame, ceil(end * info.sampleRate).toLong() + 1 + radius)
    val frameCount = endFrame - first
    require(frameCount <= 16 * 1024 * 1024 / frameBytes) { "FLAC preview is too large" }
    val count = ceil((end - start) * targetRate).toLong()
    require(count in 1..(16L * 1024 * 1024 / frameBytes)) { "FLAC preview is too large" }
    val input = decoder.range(first, frameCount.toInt())
    val offset = start * info.sampleRate - first
    if (info.sampleRate == targetRate && offset == 0.0 && count == frameCount) {
        checkPcmConversionNotInterrupted()
        return input
    }
    val output = previewPcm16(info.pcmLayout, frameCount.toInt(), count.toInt(), radius,
        offset, info.sampleRate.toDouble(), targetRate) { scratch, from, until ->
        scratch.put(input, from, until - from)
    }
    checkPcmConversionNotInterrupted()
    return output
}
