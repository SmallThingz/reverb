package app.smallthingz.reverb

import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32

/** Exact observed bytes and hardware-backed platform CRC; Rust owns wire and projection. */
internal class ChunkIndexInput(private val input: InputStream, private val name: String) {
    private val crc = CRC32()

    fun readFully(bytes: ByteArray, start: Int, length: Int) {
        var offset = start
        val end = start + length
        while (offset < end) {
            val count = input.read(bytes, offset, end - offset)
            if (count <= 0) throw IOException("Unexpected EOF reading $name")
            offset += count
        }
    }

    fun checksum(bytes: ByteArray, length: Int): Int {
        crc.update(bytes, 0, length)
        return crc.value.toInt()
    }
}
