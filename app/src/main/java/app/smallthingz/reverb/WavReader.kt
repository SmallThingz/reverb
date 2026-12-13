package app.smallthingz.reverb

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

internal data class WavStreamStructure(val durationMillis: Long, val byteCount: Long)

/** Android retains descriptor ownership and I/O errors; RIFF validation is shared in Rust. */
internal object WavReader {
    init { System.loadLibrary("reverb_file_move") }

    const val EXACT = 0
    const val TAIL = 1
    const val TIMED = 2
    const val DISPLAYED = 3
    const val WAV_TRIM = 4

    external fun admit(rate: Int, source: Long, mode: Int, start: Long, end: Long,
        channels: Int, output: Int, flac: Boolean, custom: Boolean, limit: Long, selected: LongArray): Int

    fun layout(channel: FileChannel): WavPcmLayout {
        val size = channel.size()
        val io = WavReadIo(channel = channel)
        val out = LongArray(7)
        val status = scan(size, io, io.header, out)
        if (status == 1) throw IOException("Unexpected end of WAV file")
        if (status != 0) throw InvalidWavStructureException(errors[status - 2])
        return WavPcmLayout(
            out[0].toInt(), out[1].toInt(), checkNotNull(PcmSampleFormat.fromStorageCode(out[2].toInt())),
            out[3], out[4],
        )
    }

    fun stream(input: InputStream): WavStreamStructure? {
        val io = WavReadIo(input = input)
        val out = LongArray(7)
        return if (scan(-1L, io, io.header, out) == 0) WavStreamStructure(out[5], out[6]) else null
    }

    private external fun scan(size: Long, io: WavReadIo, header: ByteArray, output: LongArray): Int

    private val errors = arrayOf(
        "WAV header is incomplete", "Recording is not a RIFF/WAVE file", "WAV RIFF size does not match the file",
        "Truncated WAV chunk header", "Truncated WAV chunk", "Invalid WAV fmt chunk", "Invalid WAV sample rate",
        "Unsupported WAV PCM format", "Duplicate WAV data chunk", "WAV fmt chunk missing", "Invalid WAV format",
        "Unsupported WAV block alignment", "Unsupported WAV byte rate", "WAV data chunk missing",
        "WAV data chunk is not frame aligned",
    )
}

private class WavReadIo(private val channel: FileChannel? = null, private val input: InputStream? = null) {
    val header = ByteArray(16)
    private val buffer = if (channel != null) ByteBuffer.wrap(header) else null
    private var scratch: ByteArray? = null

    // Called synchronously by the scanner; checked I/O failures escape intact.
    fun transfer(offset: Long, count: Long, operation: Int): Boolean {
        if (operation == 0) {
            if (channel == null) return input!!.readFully(header, count.toInt())
            requireReadAt(channel, offset, buffer!!, count.toInt())
            return true
        }
        val stream = input!!
        if (operation == 3) return stream.read() < 0
        var left = count
        if (left > 0) {
            val needed = minOf(FILE_COPY_BUFFER_BYTES.toLong(), left).toInt()
            val bytes = scratch?.takeIf { it.size >= needed }
                ?: ByteArray((Integer.highestOneBit(needed - 1) * 2).coerceAtLeast(1))
                    .also { scratch = it }
            while (left > 0) {
                val n = stream.read(bytes, 0, minOf(bytes.size.toLong(), left).toInt())
                if (n < 0) return false
                if (n == 0) {
                    if (stream.read() < 0) return false
                    left--
                } else {
                    left -= n
                }
            }
        }
        return operation != 2 || stream.read() >= 0
    }
}
