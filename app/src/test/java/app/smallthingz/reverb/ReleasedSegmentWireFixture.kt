package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

// Independent, test-only DataStream oracle for the released numeric geometry.
internal fun releasedSegmentTail(f: LongArray): ByteArray = ByteArrayOutputStream().also { sink ->
    DataOutputStream(sink).use {
        it.writeLong(f[0]); it.writeLong(f[1]); it.writeLong(f[2]); it.writeInt(f[3].toInt())
        it.writeInt(f[4].toInt()); it.writeByte(f[5].toInt()); it.writeInt(f[6].toInt())
        it.writeLong(f[7]); it.writeLong(f[8]); it.writeLong(f[9]); it.writeLong(f[10])
        it.writeLong(f[11]); it.writeLong(f[12]); it.writeInt(f[13].toInt())
        it.writeDouble(Double.fromBits(f[14])); it.writeDouble(Double.fromBits(f[15]))
        it.writeBoolean(f[16] != 0L); it.writeLong(f[17])
    }
}.toByteArray()

internal fun releasedSegmentStatus(bytes: ByteArray): Int = DataInputStream(ByteArrayInputStream(bytes)).use {
    val created = it.readLong()
    val payload = it.readLong()
    val frames = it.readLong()
    val rate = it.readInt()
    val channels = it.readInt()
    val stride = when (it.readUnsignedByte()) {
        1 -> 1
        2 -> 2
        3 -> 4
        else -> return 7
    } * channels
    it.readInt(); it.readLong()
    val payloadOffset = it.readLong()
    val start = it.readLong()
    val count = it.readLong()
    val acquisitionOffset = it.readLong()
    val acquired = it.readLong()
    it.readInt()
    val t0 = it.readDouble()
    val t1 = it.readDouble()
    if (rate !in 1..384_000 || channels !in 1..2 || created < 0 || payloadOffset < 0
        || payload <= 0 || frames <= 0 || payload / stride != frames || payload % stride != 0L
        || acquisitionOffset != payloadOffset || acquired <= 0 || acquired > payload
        || acquired % stride != 0L || start < 0 || count <= 0 || start > acquired / stride - count
        || !t0.isFinite() || !t1.isFinite() || t0 < 0.0 || t1 < t0) 8 else 0
}
