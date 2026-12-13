package app.smallthingz.reverb

import smallthingz.ui.util.closePreservingPrimaryFailure

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

internal object WavHeader {
    init { System.loadLibrary("reverb_file_move") }

    external fun capacity(rate: Int, channels: Int, format: Int): Long
    external fun prefix(rate: Int, channels: Int, format: Int, observed: Long, header: ByteArray?): Long
    external fun encode(rate: Int, channels: Int, format: Int, bytes: Long): ByteArray?
}

/** Without a header returns the required read size; with one returns the PCM prefix length.
 * Zero is a short write; negative means the bytes cannot be attributed to this writer. */
internal fun interruptedWavPrefix(
    rate: Int, channels: Int, format: PcmSampleFormat, observed: Long, header: ByteArray? = null,
): Long = WavHeader.prefix(rate, channels, format.storageCode.toInt(), observed, header).also {
    require(it != -2L) { "Required value was null." } // Same invalid header failure as buildWavHeaderBytes.
}

internal fun buildWavHeaderBytes(
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat,
    dataSize: Long,
): ByteArray = requireNotNull(WavHeader.encode(sampleRate, channelCount, sampleFormat.storageCode.toInt(), dataSize))

internal interface WavSeekableOutput : Closeable {
    fun position(position: Long)
    fun write(buffer: ByteBuffer): Int
    fun truncate(size: Long)
    fun force(metadata: Boolean)
}

private class ParcelWavSeekableOutput(
    private val stream: ParcelFileDescriptor.AutoCloseOutputStream,
    val frameLimit: Long,
) : WavSeekableOutput {
    private val channel: FileChannel = stream.channel

    override fun position(position: Long) {
        channel.position(position)
    }

    override fun write(buffer: ByteBuffer): Int = channel.write(buffer)

    override fun truncate(size: Long) {
        channel.truncate(size)
    }

    override fun force(metadata: Boolean) {
        channel.force(metadata)
    }

    override fun close() {
        stream.close()
    }
}

internal inline fun <T> openAfterWavConfigurationValidation(
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat,
    open: (Long) -> T,
): T {
    val limit = WavHeader.capacity(sampleRate, channelCount, sampleFormat.storageCode.toInt())
    when (limit) {
        -1L -> throw IllegalArgumentException("Invalid WAV sample rate: $sampleRate")
        -2L -> throw IllegalArgumentException("Invalid WAV channel count: $channelCount")
        -3L -> throw IllegalArgumentException("Invalid WAV block alignment: ${channelCount.toLong() * sampleFormat.bytesPerSample}")
        -4L -> throw IllegalArgumentException("Invalid WAV byte rate: ${sampleRate.toLong() * channelCount * sampleFormat.bytesPerSample}")
    }
    return open(limit)
}

internal fun openWavSeekableOutput(
    context: Context,
    target: RecordingOutputTarget,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat,
): WavSeekableOutput = openAfterWavConfigurationValidation(
    sampleRate = sampleRate,
    channelCount = channelCount,
    sampleFormat = sampleFormat,
) { frameLimit ->
    val stream = openChildOrCloseOwner(
        openWritableParcelFileDescriptor(context, target),
    ) { descriptor ->
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
    }
    ParcelWavSeekableOutput(stream, frameLimit)
}

internal class WavAudioFileWriter internal constructor(
    val target: RecordingOutputTarget,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
    private val output: WavSeekableOutput,
    maximumFrameCount: Long = Long.MAX_VALUE,
) : RecordingAudioWriter {
    constructor(
        context: Context,
        target: RecordingOutputTarget,
        sampleRate: Int,
        channelCount: Int,
        sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
    ) : this(
        target, sampleRate, channelCount, sampleFormat,
        openWavSeekableOutput(context, target, sampleRate, channelCount, sampleFormat),
    )
    private val frameBytes = channelCount * sampleFormat.bytesPerSample
    private val headerSize: Int
    private val maxPayloadBytes: Long
    private val payloadDigest = MessageDigest.getInstance("SHA-256")
    private var finalizedPayloadDigest: ByteArray? = null
    private var payloadWriteFailure: Throwable? = null
    private var closed = false
    @Volatile
    override var totalSampleBytesWritten: Long = 0
        private set
    override val totalFileBytesWritten: Long
        get() = headerSize.toLong() + paddedDataSize(totalSampleBytesWritten)
    val payloadOffsetBytes: Long
        get() = headerSize.toLong()
    val payloadSha256: ByteArray
        get() = requireNotNull(finalizedPayloadDigest) { "WAV writer has not been durably closed" }.clone()
    val expectedHeaderBytes: ByteArray
        get() = buildWavHeaderBytes(sampleRate, channelCount, sampleFormat, totalSampleBytesWritten)

    init {
        try {
            require(maximumFrameCount >= 0L)
            val frames = (output as? ParcelWavSeekableOutput)?.frameLimit
                ?: WavHeader.capacity(sampleRate, channelCount, sampleFormat.storageCode.toInt())
            require(frames >= 0L) { "Required value was null." }
            maxPayloadBytes = minOf(maximumFrameCount, frames) * frameBytes
            headerSize = writeHeader(dataSize = 0)
        } catch (error: Throwable) {
            throw requireNotNull(
                closePreservingPrimaryFailure(error) { output.close() },
            )
        }
    }

    @Synchronized
    override fun write(
        bytes: ByteArray,
        offset: Int,
        count: Int,
    ) {
        check(!closed) { "WAV writer is closed" }
        payloadWriteFailure?.let { failure ->
            throw IOException("WAV writer cannot continue after a payload write failure", failure)
        }
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count) {
            "Invalid WAV write range offset=$offset count=$count size=${bytes.size}"
        }
        if (count == 0) return
        require(count % frameBytes == 0) {
            "WAV writes must contain complete frames: count=$count frameBytes=$frameBytes"
        }
        val nextDataSize = totalSampleBytesWritten + count.toLong()
        if (nextDataSize > maxPayloadBytes) {
            throw IOException("WAV file exceeds RIFF size limit")
        }
        val buf = ByteBuffer.wrap(bytes, offset, count)
        try {
            writeFully(buf, "Failed to write WAV data")
        } catch (error: Throwable) {
            // FileChannel-style writes may have advanced the physical staging object before
            // surfacing a later failure. That prefix has no verified digest/header authority.
            // Poison this writer so close only releases the descriptor and never truncates or
            // rewrites those unverified bytes.
            if (payloadWriteFailure == null) payloadWriteFailure = error
            throw error
        }
        payloadDigest.update(bytes, offset, count)
        totalSampleBytesWritten += count.toLong()
    }

    override fun verify(context: Context, checkCancelled: () -> Unit): StableOutputFingerprint = verifyWavOutputTargetAndDigest(
        context, target, totalFileBytesWritten, expectedHeaderBytes, payloadOffsetBytes,
        totalSampleBytesWritten, payloadSha256, checkCancelled = checkCancelled,
    )

    @Synchronized
    override fun close() {
        if (closed) return
        var failure: Throwable? = payloadWriteFailure?.let { writeFailure ->
            IOException(
                "WAV payload write failed; preserving unverified staging bytes without finalization",
                writeFailure,
            )
        }
        if (failure == null) {
            try {
                val paddedDataSize = paddedDataSize(totalSampleBytesWritten)
                if (paddedDataSize != totalSampleBytesWritten) {
                    output.position(headerSize.toLong() + totalSampleBytesWritten)
                    writeFully(ByteBuffer.wrap(byteArrayOf(0)), "Failed to pad WAV data")
                }
                writeHeader(totalSampleBytesWritten)
                output.truncate(headerSize.toLong() + paddedDataSize)
                output.force(true)
            } catch (error: Throwable) {
                failure = error
            }
        }

        failure = closePreservingPrimaryFailure(failure) { output.close() }
        closed = true
        failure?.let { throw it }
        finalizedPayloadDigest = payloadDigest.digest()
    }

    @Synchronized
    private fun writeHeader(dataSize: Long): Int {
        val bytes = buildWavHeaderBytes(sampleRate, channelCount, sampleFormat, dataSize)
        output.position(0L)
        writeFully(ByteBuffer.wrap(bytes), "Failed to write WAV header")
        return bytes.size
    }

    private fun writeFully(buffer: ByteBuffer, failure: String) {
        while (buffer.hasRemaining()) {
            if (output.write(buffer) <= 0) throw IOException(failure)
        }
    }

    private fun paddedDataSize(dataSize: Long): Long = dataSize + (dataSize and 1L)

}
