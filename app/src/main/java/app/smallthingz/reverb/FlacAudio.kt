package app.smallthingz.reverb

import smallthingz.ui.util.closePreservingPrimaryFailure

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.function.IntPredicate
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.security.MessageDigest

internal const val DEFAULT_FLAC_COMPRESSION = 5
internal const val DEFAULT_QUICK_SAVE_SECONDS = 120
internal fun validFlacCompression(level: Int): Boolean = level in 0..8
internal fun validQuickSaveSeconds(seconds: Int): Boolean = CapturePolicy.quickSaveStatus(seconds, -1L) == 1

internal fun flacPcmChecksumMatches(expected: ByteArray, actual: ByteArray): Boolean =
    expected.all { it == 0.toByte() } || expected.contentEquals(actual)

internal fun writeFlacOutputBuffer(
    output: WavSeekableOutput,
    bytes: ByteBuffer,
    digest: MessageDigest? = null,
): Int {
    val count = bytes.remaining()
    // Writes advance the source position; retain the exact range for hashing after success.
    val digestBytes = if (digest != null) bytes.duplicate() else null
    while (bytes.hasRemaining()) {
        checkFlacExportNotInterrupted()
        if (output.write(bytes) <= 0) throw IOException("FLAC output stalled")
    }
    if (digest != null) digest.update(requireNotNull(digestBytes))
    return count
}

internal data class FlacInfo(
    val sampleRate: Int,
    val channelCount: Int,
    val bitsPerSample: Int,
    val frameCount: Long,
    val md5: ByteArray,
    val headerBytes: Int,
    val compressionLevel: Int?,
) {
    val durationMillis: Long get() = frameCount * 1000L / sampleRate
    val pcmLayout: WavPcmLayout get() = WavPcmLayout(
        sampleRate, channelCount, PcmSampleFormat.PCM_16, 0L, frameCount * channelCount * 2L,
    )
}

internal class InvalidFlacException(message: String) : IOException(message)

/** The reader fills an exact prefix of scratch. No pinned array spans a stream read. */
internal object FlacWire {
    init { System.loadLibrary("reverb_file_move") }
    external fun scan(source: IntPredicate?, bytes: ByteArray, fields: LongArray?): Int
    external fun header(config: ByteArray, level: Int): ByteArray?
    external fun finish(header: ByteArray, rate: Int, channels: Int, frames: Long, md5: ByteArray): Boolean

    external fun slice(rate: Int, frames: Long, width: Int, stampUs: Long, bytes: Int,
                       target: Long, remaining: Long, raw: Boolean): Long

    fun compression(result: Int): Int? = when {
        result < 0 -> throw InvalidFlacException(errors[-result - 1])
        result == 0 -> null
        else -> result - 1
    }

    private val errors = arrayOf("Truncated FLAC metadata", "Not a FLAC file", "Too many FLAC metadata blocks",
        "FLAC metadata exceeds limit", "FLAC STREAMINFO missing", "Invalid FLAC STREAMINFO",
        "Unsupported or incomplete FLAC stream", "Duplicate FLAC comment block", "Truncated FLAC comment",
        "Invalid FLAC comment size", "Missing FLAC comment count", "Invalid FLAC comment count",
        "Trailing FLAC comment bytes", "Invalid FLAC metadata type")
}

private class FlacMetadataInput(private val input: InputStream) : IntPredicate {
    val scratch = ByteArray(192)
    private var bulk: ByteArray? = null

    // Negative counts drain uninterpreted bytes in bulk, preserving digest coverage.
    override fun test(count: Int): Boolean {
        val bytes = if (count >= 0) scratch else bulk ?: ByteArray(8192).also { bulk = it }
        val total = kotlin.math.abs(count)
        var position = 0
        while (position < total) {
            val offset = if (count >= 0) position else 0
            val n = input.read(bytes, offset, minOf(total - position, bytes.size))
            if (n < 0) return false
            if (n == 0) {
                val b = input.read()
                if (b < 0) return false
                bytes[offset] = b.toByte()
                position++
            } else position += n
        }
        return true
    }
}

internal fun readFlacInfo(input: InputStream): FlacInfo {
    val fields = LongArray(4)
    val source = FlacMetadataInput(input)
    val level = FlacWire.compression(FlacWire.scan(source, source.scratch, fields))
    return FlacInfo(fields[0].toInt(), fields[1].toInt(), 16, fields[2], source.scratch.copyOf(16), fields[3].toInt(), level)
}

internal fun readFlacCompressionComment(data: ByteArray): Int? =
    FlacWire.compression(FlacWire.scan(null, data, null))

internal fun channelHasFlac(channel: FileChannel): Boolean {
    if (channel.size() < 4) return false
    val bytes = ByteArray(4)
    requireReadAt(channel, 0, bytes, 4)
    return bytes.contentEquals(byteArrayOf(102, 76, 97, 67))
}

internal fun readFlacInfo(channel: FileChannel): FlacInfo {
    val old = channel.position()
    return withOwnedResource(old, release = { channel.position(it) }) {
        channel.position(0)
        readFlacInfo(Channels.newInputStream(channel))
    }
}

/** MediaCodec owns the compression algorithm. PCM and encoded payloads stay bounded and streaming. */
internal class FlacAudioFileWriter(
    private val context: Context,
    private val target: RecordingOutputTarget,
    private val sampleRate: Int,
    private val channels: Int,
    private val level: Int,
) : RecordingAudioWriter {
    private val codec: MediaCodec
    private val output: WavSeekableOutput
    private val bufferInfo = MediaCodec.BufferInfo()
    private val pcmMd5 = MessageDigest.getInstance("MD5")
    private val encodedDigest = MessageDigest.getInstance("SHA-256")
    private var finalEncodedDigest: ByteArray? = null
    private var prefix: ByteArray? = null
    private var encodedBytes = 0L
    private var eos = false
    private var closed = false
    private val finalizer = FlacEncoderFinalizer()
    private var failure: Throwable? = null
    override var totalSampleBytesWritten = 0L
        private set
    override val totalFileBytesWritten: Long get() = requireNotNull(prefix).size + encodedBytes

    init {
        require(validFlacCompression(level))
        require(sampleRate in 1..655350 && channels in 1..2)
        val created = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channels)
            format.setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, level)
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            created.start()
            output = openWavSeekableOutput(context, target, sampleRate, channels, PcmSampleFormat.PCM_16)
            codec = created
        } catch (error: Throwable) {
            closePreservingPrimaryFailure(error) { created.release() }
            throw error
        }
    }

    private fun config(bytes: ByteArray) {
        if (prefix != null) return
        prefix = FlacWire.header(bytes, level) ?: throw IOException("Invalid FLAC encoder configuration")
        writeFlacOutputBuffer(output, ByteBuffer.wrap(requireNotNull(prefix)))
    }

    private fun drain(waitUs: Long): Boolean {
        val index = codec.dequeueOutputBuffer(bufferInfo, waitUs)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            codec.outputFormat.getByteBuffer("csd-0")?.let { b ->
                val copy = ByteArray(b.remaining()); b.duplicate().get(copy); config(copy)
            }
            return true
        }
        if (index < 0) return false
        withOwnedResource(index, release = { codec.releaseOutputBuffer(it, false) }) { ownedIndex ->
            val b = codec.getOutputBuffer(ownedIndex) ?: throw IOException("Missing FLAC encoder output")
            b.position(bufferInfo.offset); b.limit(bufferInfo.offset + bufferInfo.size)
            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                val bytes = ByteArray(bufferInfo.size); b.get(bytes)
                config(bytes)
            } else if (b.hasRemaining()) {
                check(prefix != null) { "FLAC encoder omitted STREAMINFO" }
                encodedBytes += writeFlacOutputBuffer(output, b, encodedDigest)
            }
            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
        }
        return true
    }

    private fun inputIndex(): Int {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (true) {
            checkFlacExportNotInterrupted()
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) return index
            drain(10_000)
            if (System.nanoTime() > deadline) throw IOException("FLAC encoder timed out")
        }
    }

    override fun write(bytes: ByteArray, offset: Int, count: Int) {
        check(!closed && failure == null)
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count && count % (channels * 2) == 0)
        try {
            var position = offset
            while (position < offset + count) {
                val index = inputIndex()
                val input = codec.getInputBuffer(index) ?: throw IOException("Missing FLAC encoder input")
                input.clear()
                val amount = minOf(input.remaining(), offset + count - position) / (channels * 2) * (channels * 2)
                if (amount <= 0) throw IOException("FLAC encoder input is too small")
                input.put(bytes, position, amount)
                codec.queueInputBuffer(index, 0, amount, totalSampleBytesWritten / (channels * 2) * 1_000_000L / sampleRate, 0)
                pcmMd5.update(bytes, position, amount)
                totalSampleBytesWritten += amount
                position += amount
                while (drain(0)) { checkFlacExportNotInterrupted() }
            }
        } catch (error: Throwable) { failure = error; throw error }
    }

    override fun abort(primaryFailure: Throwable) {
        if (closed) return
        closed = true
        failure = primaryFailure
        finalizer.abort(primaryFailure, { codec.release() }, { output.close() })
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            finalizer.close(
                previousFailure = failure,
                queueEnd = {
                    val index = inputIndex()
                    codec.queueInputBuffer(index, 0, 0, totalSampleBytesWritten / (channels * 2) * 1_000_000L / sampleRate,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                },
                endOfStream = { eos },
                drain = { drain(10_000) },
                finalizeOutput = {
                    val frames = totalSampleBytesWritten / (channels * 2)
                    val header = prefix
                    if (encodedBytes <= 0 || header == null ||
                        !FlacWire.finish(header, sampleRate, channels, frames, pcmMd5.digest())) {
                        throw IOException("FLAC output has no complete audio")
                    }
                    checkFlacExportNotInterrupted()
                    output.position(0); writeFlacOutputBuffer(output, ByteBuffer.wrap(header))
                    checkFlacExportNotInterrupted()
                    output.truncate(totalFileBytesWritten)
                    checkFlacExportNotInterrupted()
                    output.force(true)
                    checkFlacExportNotInterrupted()
                    finalEncodedDigest = encodedDigest.digest()
                },
                releaseCodec = { codec.release() },
                closeOutput = { output.close() },
            )
        } catch (error: Throwable) { failure = error; throw error }
    }

    override fun verify(context: Context, checkCancelled: () -> Unit): StableOutputFingerprint {
        check(closed && failure == null)
        val header = requireNotNull(prefix)
        val fingerprint = verifyWavOutputTargetAndDigest(context, target, totalFileBytesWritten, header,
            header.size.toLong(), encodedBytes, requireNotNull(finalEncodedDigest), checkCancelled = checkCancelled)
        val identity = fingerprint.fileKey ?: fingerprint.providerIdentity.orEmpty()
        val provisional = buildRecordingEntity(context, target, 1, "FLAC", totalFileBytesWritten,
            knownIdentity = identity)
        val info = withRecordingWavChannel(context, provisional, RecordingReadCleanup.Propagate) { channel ->
            verifyFlacPcm(channel, expectedPcmMd5 = header.copyOfRange(26, 42), checkCancelled = checkCancelled)
        }
        checkCancelled()
        VerifiedFlacMetadataCache.remember(fingerprint.digest, info)
        return fingerprint
    }
}

private class ChannelMediaSource(private val channel: FileChannel) : MediaDataSource() {
    override fun getSize(): Long = channel.size()
    override fun close() = Unit // The identity-bound outer owner closes the descriptor.
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        readFlacChannelAt(channel, position, buffer, offset, size)
}

internal fun readFlacChannelAt(channel: FileChannel, position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
    if (position < 0 || offset < 0 || size < 0 || offset > buffer.size - size) throw IOException("Invalid media read")
    if (size == 0) return 0
    val fileSize = channel.size()
    if (position >= fileSize) return -1
    return channel.read(ByteBuffer.wrap(buffer, offset, minOf(size.toLong(), fileSize - position).toInt()), position)
}

internal fun consumeFlacPcmBuffer(
    source: ByteBuffer,
    scratch: ByteArray?,
    consume: (ByteArray, Int, Int) -> Unit,
): ByteArray {
    val count = source.remaining()
    val bytes = scratch?.takeIf { it.size >= count } ?: ByteArray(count)
    source.get(bytes, 0, count)
    consume(bytes, 0, count)
    return bytes
}

internal interface FlacPcmVerificationSource : Closeable {
    val info: FlacInfo
    /** The offset/count slice is read-only and borrowed until consume returns. */
    fun readFrames(start: Long, count: Long, consume: (ByteArray, Int, Int) -> Unit)
}

internal class FlacPcmDecoder(
    private val channel: FileChannel,
    setupCleanup: RecordingReadCleanup,
) : FlacPcmVerificationSource {
    override val info = readFlacInfo(channel)
    private val extractor = MediaExtractor()
    private val codec: MediaCodec?
    // Keep the decoded block available for nearby waveform probes.
    private var rawBuffer: ByteBuffer? = null
    private var codecScratch: ByteArray? = null
    private var rawBlockStart = -1L
    private var rawBlockFrames = 0
    internal var rawBlockDecodeCount = 0L
        private set
    private var used = false
    private var closed = false
    init {
        var created: MediaCodec? = null
        try {
            extractor.setDataSource(ChannelMediaSource(channel))
            if (extractor.trackCount != 1) throw IOException("Unexpected FLAC tracks")
            val format = extractor.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME)
            extractor.selectTrack(0)
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                // Android's native FLAC extractor can expose already-decoded PCM.
                validatePcmFormat(format)
                codec = null
            } else {
                if (mime != MediaFormat.MIMETYPE_AUDIO_FLAC) throw IOException("Unexpected FLAC extractor format: $mime")
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
                created.configure(format, null, null, 0); created.start(); codec = created
            }
        } catch (error: Throwable) {
            setupCleanup.closeAfterFailure(error) { created?.release() }
            setupCleanup.closeAfterFailure(error) { extractor.release() }
            throw error
        }
    }

    private fun decodedSlice(stamp: Long, bytes: Int, target: Long, remaining: Long, raw: Boolean): Long =
        when (val plan = FlacWire.slice(info.sampleRate, info.frameCount, info.channelCount * 2,
                stamp, bytes, target, remaining, raw)) {
            -1L -> throw IOException(if (raw) "Invalid decoded FLAC block" else "Unaligned FLAC decoder output")
            -2L -> throw IOException("FLAC exceeds its declared sample count")
            -3L -> throw IOException(if (raw) "FLAC extractor skipped audio" else "FLAC decoder skipped audio")
            else -> plan
        }

    override fun readFrames(start: Long, count: Long, consume: (ByteArray, Int, Int) -> Unit) {
        check(!closed)
        require(start >= 0 && count >= 0 && start <= info.frameCount - count)
        // Shuttle retirement revokes its generation without interrupting the shared worker.
        // Observe that admission as well as thread interruption before native work/delivery.
        checkPcmConversionNotInterrupted()
        if (count == 0L) return
        val codec = codec ?: return try {
            readRawFrames(start, count, consume)
        } catch (error: Throwable) {
            rawBlockStart = -1L
            rawBlockFrames = 0
            throw error
        }
        if (used) codec.flush()
        used = true
        extractor.seekTo(start * 1_000_000L / info.sampleRate, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnd = false
        var outputEnd = false
        var copied = 0L
        var deadline = System.nanoTime() + 30_000_000_000L
        val wholeFile = start == 0L && count == info.frameCount
        while (!outputEnd && (copied < count || wholeFile)) {
            checkPcmConversionNotInterrupted()
            var progress = false
            if (!inputEnd) {
                val index = codec.dequeueInputBuffer(0)
                if (index >= 0) {
                    val input = codec.getInputBuffer(index) ?: throw IOException("Missing FLAC decoder input")
                    input.clear()
                    val size = extractor.readSampleData(input, 0)
                    inputEnd = size < 0
                    codec.queueInputBuffer(index, 0, maxOf(0, size), if (inputEnd) 0 else extractor.sampleTime,
                        if (inputEnd) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (!inputEnd) extractor.advance()
                    progress = true
                }
            }
            val index = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val output = codec.outputFormat
                validatePcmFormat(output)
                progress = true
            } else if (index >= 0) {
                withOwnedResource(index, release = { codec.releaseOutputBuffer(it, false) }) { ownedIndex ->
                    val output = codec.getOutputBuffer(ownedIndex) ?: throw IOException("Missing FLAC decoder output")
                    val frameBytes = info.channelCount * 2
                    val plan = decodedSlice(bufferInfo.presentationTimeUs, bufferInfo.size, start + copied,
                        count - copied, raw = false)
                    val skip = (plan ushr 32).toInt()
                    val take = plan.toInt()
                    if (take > 0) {
                        checkPcmConversionNotInterrupted()
                        output.position(bufferInfo.offset + skip * frameBytes)
                        output.limit(bufferInfo.offset + (skip + take) * frameBytes)
                        codecScratch = consumeFlacPcmBuffer(output, codecScratch, consume)
                        copied += take
                    }
                    outputEnd = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                }
                progress = true
            }
            if (progress) deadline = System.nanoTime() + 30_000_000_000L
            else if (System.nanoTime() > deadline) throw IOException("FLAC decoder timed out")
        }
        if (copied != count) throw IOException("Truncated FLAC audio: $copied of $count frames")
    }

    private fun validatePcmFormat(format: MediaFormat) {
        if (format.getInteger(MediaFormat.KEY_SAMPLE_RATE) != info.sampleRate ||
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != info.channelCount ||
            (format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT)) {
            throw IOException("FLAC decoder changed PCM precision or geometry: $format")
        }
    }

    internal val usesRawExtractor: Boolean get() = codec == null

    // Called on the serial preview owner between reads. Never mutate a borrowed slice.
    internal fun discardRawPreviewBlock() {
        rawBlockStart = -1L
        rawBlockFrames = 0
        rawBuffer = null
    }

    internal fun hasRetainedRawFrames(start: Long, count: Long): Boolean =
        !(start == 0L && count == info.frameCount) && rawBlockStart >= 0L &&
            start >= rawBlockStart && count >= 0L &&
            count <= rawBlockFrames.toLong() - (start - rawBlockStart)

    private fun readRawFrames(start: Long, count: Long, consume: (ByteArray, Int, Int) -> Unit) {
        val frameBytes = info.channelCount * 2
        // The maximum FLAC block has 65535 samples. Do not allocate from a supplied size.
        val buffer = rawBuffer ?: ByteBuffer.allocate(65536 * frameBytes).also { rawBuffer = it }
        val block = buffer.array()
        // A partial read leaves its complete decoded block here. Nearby waveform probes can
        // reuse it, but a whole-file verification must still inspect the extractor's terminal.
        if (hasRetainedRawFrames(start, count)) {
            checkPcmConversionNotInterrupted()
            val offset = (start - rawBlockStart).toInt() * frameBytes
            consume(block, offset, count.toInt() * frameBytes)
            return
        }
        rawBlockStart = -1L
        rawBlockFrames = 0
        extractor.seekTo(start * 1_000_000L / info.sampleRate, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var copied = 0L
        var more = true
        while (copied < count && more) {
            checkPcmConversionNotInterrupted()
            buffer.clear()
            val stamp = extractor.sampleTime
            val bytes = extractor.readSampleData(buffer, 0)
            checkPcmConversionNotInterrupted()
            if (bytes < 0 || stamp < 0) break
            rawBlockDecodeCount++
            val target = start + copied
            val plan = decodedSlice(stamp, bytes, target, count - copied, raw = true)
            rawBlockStart = plan ushr 17
            rawBlockFrames = bytes / frameBytes
            val take = plan.toInt() and 0x1ffff
            if (take > 0) {
                val skip = (target - rawBlockStart).toInt()
                consume(block, skip * frameBytes, take * frameBytes)
                copied += take
            }
            more = extractor.advance()
        }
        if (copied != count) throw IOException("Truncated FLAC audio: $copied of $count frames")
        if (start == 0L && count == info.frameCount && more) throw IOException("FLAC has undeclared trailing samples")
    }

    fun range(start: Long, count: Int): ByteArray {
        require(count in 0..(16 * 1024 * 1024 / (info.channelCount * 2))) { "FLAC preview range is too large" }
        val output = ByteArray(count * info.channelCount * 2)
        var position = 0
        readFrames(start, count.toLong()) { bytes, offset, length -> bytes.copyInto(output, position, offset, offset + length); position += length }
        return output
    }

    override fun close() {
        if (closed) return
        closed = true
        codecScratch = null
        var error = closePreservingPrimaryFailure(null) { codec?.release() }
        error = closePreservingPrimaryFailure(error) { extractor.release() }
        if (error != null) throw error
    }
}

internal fun verifyFlacPcm(
    channel: FileChannel,
    expectedPcmMd5: ByteArray? = null,
    checkCancelled: () -> Unit = {},
): FlacInfo = verifyFlacPcmSource(
    FlacPcmDecoder(channel, RecordingReadCleanup.Propagate), expectedPcmMd5, checkCancelled,
)

internal fun verifyFlacPcmSource(
    source: FlacPcmVerificationSource,
    expectedPcmMd5: ByteArray? = null,
    checkCancelled: () -> Unit = {},
): FlacInfo {
    val (info, actual) = source.use { decoder ->
        val md5 = MessageDigest.getInstance("MD5")
        checkCancelled()
        decoder.readFrames(0, decoder.info.frameCount) { bytes, offset, count ->
            checkCancelled()
            md5.update(bytes, offset, count)
        }
        checkCancelled()
        decoder.info to md5.digest()
    }
    checkCancelled()
    // Discovery may skip invalid content only after every read and native release succeeds.
    // An explicit export checksum remains a failed output verification, not invalid discovery.
    if (expectedPcmMd5 != null) {
        if (!expectedPcmMd5.contentEquals(actual)) throw IOException("FLAC decoded audio checksum mismatch")
    } else if (!flacPcmChecksumMatches(info.md5, actual)) {
        throw InvalidFlacException("FLAC decoded audio checksum mismatch")
    }
    return info
}
