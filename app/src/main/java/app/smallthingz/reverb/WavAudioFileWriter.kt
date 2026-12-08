package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.openChildOrCloseOwner
import android.content.Context
import android.os.ParcelFileDescriptor
import app.smallthingz.nativecomponents.reverb.WavPayloadWriter
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

internal interface WavSeekableOutput : WavPayloadWriter.Output {
    override fun position(position: Long)
    override fun write(buffer: ByteBuffer): Int
    override fun truncate(size: Long)
    override fun force(metadata: Boolean)
}

private class ParcelWavSeekableOutput(
    private val stream: ParcelFileDescriptor.AutoCloseOutputStream,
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
    open: () -> T,
): T {
    require(sampleRate > 0) { "Invalid WAV sample rate: $sampleRate" }
    require(channelCount in 1..2) { "Invalid WAV channel count: $channelCount" }
    val blockAlign = channelCount.toLong() * sampleFormat.bytesPerSample.toLong()
    require(blockAlign in 1..0xFFFFL) { "Invalid WAV block alignment: $blockAlign" }
    val byteRate = sampleRate.toLong() * blockAlign
    require(byteRate in 1..0xFFFF_FFFFL) { "Invalid WAV byte rate: $byteRate" }
    return open()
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
) {
    val stream = openChildOrCloseOwner(
        openWritableParcelFileDescriptor(context, target),
    ) { descriptor ->
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
    }
    ParcelWavSeekableOutput(stream)
}

internal class WavAudioFileWriter internal constructor(
    val target: RecordingOutputTarget,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
    output: WavSeekableOutput,
    maximumFrameCount: Long = Long.MAX_VALUE,
) : WavPayloadWriter(sampleRate, channelCount, sampleFormat.wavEncoding, output, maximumFrameCount),
    RecordingAudioWriter {
    constructor(
        context: Context,
        target: RecordingOutputTarget,
        sampleRate: Int,
        channelCount: Int,
        sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
    ) : this(
        target = target,
        sampleRate = sampleRate,
        channelCount = channelCount,
        sampleFormat = sampleFormat,
        output = openWavSeekableOutput(
            context = context,
            target = target,
            sampleRate = sampleRate,
            channelCount = channelCount,
            sampleFormat = sampleFormat,
        ),
    )
    override val totalSampleBytesWritten: Long
        get() = writtenBytes()
    override val totalFileBytesWritten: Long
        get() = fileBytes()
    val payloadOffsetBytes: Long
        get() = payloadOffset()
    val payloadSha256: ByteArray
        get() = payloadDigestCopy()
    val expectedHeaderBytes: ByteArray
        get() = expectedHeader()

    @Synchronized
    override fun write(bytes: ByteArray, offset: Int, count: Int) = writePcm(bytes, offset, count)

    override fun verify(context: Context, checkCancelled: () -> Unit): StableOutputFingerprint = verifyWavOutputTargetAndDigest(
        context, target, totalFileBytesWritten, expectedHeaderBytes, payloadOffsetBytes,
        totalSampleBytesWritten, payloadSha256, checkCancelled = checkCancelled,
    )

    @Synchronized
    override fun close() = finishWav()
}
