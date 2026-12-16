package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import org.junit.Assert.*
import org.junit.Test

class SaveSegmentSlabTest {
    private val output = LongArray(1 + SaveSegmentWire.SLAB_ROWS * SaveSegmentWire.SEGMENT_WORDS)
    private val goodFields = longArrayOf(9, 8, 4, 8_000, 1, 2, -71, 9, 128, 0, 4,
        128, 8, -71, 0.0.toBits(), 0.0005.toBits(), 1, -1)
    private val tail = ByteArray(SaveSegmentWire.BYTES).also { assertTrue(SaveSegmentWire.encodeTail(it, goodFields)) }

    @Test fun eachTruncationAndMalformedPrecedenceMatchesJavaReadOrderAndConsumedPosition() {
        val good = row("pcm-00009".toByteArray(), id = 0xffffffffL)
        val overlong = row(overlong("pcm-00009"), id = 0xffffffffL)
        val badFormat = tail.clone().also { it[32] = 4; it[0] = -1 }
        val longMalformed = ByteArray(9000) { 97 }.also { it[it.lastIndex] = 0xf0.toByte() }
        val fixtures = listOf(
            good, overlong,
            row(byteArrayOf(0xe0.toByte(), 0x80.toByte()), id = -1L),
            row(byteArrayOf(0xc0.toByte(), 0x78), id = -1L),
            row(longMalformed, id = -1L),
            row(ByteArray(8193) { 97 }, id = -1L),
            row(ByteArray(8192) { 97 }, id = -1L),
            row(byteArrayOf(0, -19, -96, -128)),
            row("bogus".toByteArray(), id = -1L),
            row("bogus".toByteArray(), fields = byteArrayOf()),
            row("pcm-1".toByteArray(), fields = badFormat),
            row("pcm-1".toByteArray(), fields = tail.clone().also { it[0] = -1 }),
        )
        for (fixture in fixtures) {
            val prefixed = byteArrayOf(4, 5, 6)
            val wire = prefixed + fixture + byteArrayOf(4, 5, 6, 7)
            val lengths = if (fixture.size < 200) (0..fixture.size).toList()
                else listOf(0, 3, 13, 2419, 2420, fixture.size - 115, fixture.size)
            for (n in lengths) {
                val start = prefixed.size
                val limit = start + n
                val legacy = legacy(wire, start, limit)
                val result = SaveSegmentWire.decodeSegments(wire, start, limit, -1, output)
                assertEquals("len=$n/legacy status=${legacy.status}", legacy.status, (result ushr 56).toInt())
                assertEquals("len=$n/legacy consumed", legacy.position, result.toInt())
                if (legacy.status == 2) {
                    val diagnostic = ((result ushr 32) and 0xffffffL).toInt()
                    assertEquals(legacy.nameOffset, diagnostic)
                    val replay = assertThrows(UTFDataFormatException::class.java) {
                        DataInputStream(ByteArrayInputStream(wire, diagnostic, limit - diagnostic)).readUTF()
                    }
                    assertEquals(legacy.cause?.message, replay.message)
                }
                if (legacy.status == 0) {
                    assertArrayEquals(goodFields, output.copyOfRange(3, 3 + goodFields.size))
                    assertEquals(0xffffffffL, output[1])
                    val digits = output[2]
                    assertEquals("00009", (0 until 5).map { i -> ((digits ushr (i * 8)) and 255).toInt().toChar() }.joinToString(""))
                }
            }
        }
    }

    @Test fun eachSlabStartsAfterItsLastCompleteRowAndCannotReadTheChecksumTrailer() {
        val rows = List(38) { n -> row(overlong("pcm-${1000 + n}"), id = n.toLong(), includeCount = false) }
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use {
            it.writeInt(rows.size)
            rows.forEach(it::write)
        }
        val raw = body.toByteArray() + ByteArray(8) { 55 }
        var position = 0
        var first = 0
        var remaining = -1
        while (remaining != 0) {
            val last = position
            val progress = SaveSegmentWire.decodeSegments(raw, position, raw.size - 8, remaining, output)
            assertEquals(0L, progress ushr 56)
            if (remaining < 0) remaining = rows.size
            assertEquals(remaining.toLong(), output[0])
            val decoded = minOf(remaining, SaveSegmentWire.SLAB_ROWS)
            repeat(decoded) { i -> assertEquals((first + i).toLong(), output[1 + i * SaveSegmentWire.SEGMENT_WORDS]) }
            position = progress.toInt()
            assertEquals(rows.subList(first, first + decoded).sumOf { it.size } + if (last == 0) 4 else 0,
                position - last)
            remaining -= decoded
            first += decoded
        }
        assertEquals(raw.size - 8, position)
        assertEquals(1L, SaveSegmentWire.decodeSegments(raw, position, raw.size - 8, -1, output) ushr 56)
    }

    private data class Legacy(val status: Int, val position: Int, val nameOffset: Int, val cause: IOException?)
    private fun legacy(wire: ByteArray, start: Int, limit: Int): Legacy {
        val input = DataInputStream(ByteArrayInputStream(wire, start, limit - start))
        var nameOffset = 0
        fun result(status: Int, error: IOException? = null) = Legacy(status, limit - input.available(), nameOffset, error)
        return try {
            if (input.readInt() !in 0..DurablePcmPins.MAX_OBJECTS) return result(4)
            val id = input.readLong()
            nameOffset = limit - input.available()
            val name = input.readUTF()
            if (name.length > 8192) return result(3)
            if (id !in 0..UInt.MAX_VALUE.toLong()) return result(5)
            if (!SaveSegmentWire.validName(name, SaveSegmentWire.PIN)) return result(6)
            val bytes = ByteArray(SaveSegmentWire.BYTES)
            input.readFully(bytes)
            result(when (SaveSegmentWire.decodeTail(bytes, LongArray(SaveSegmentWire.FIELDS))) {
                0 -> 0
                1 -> 7
                2 -> 8
                else -> 9
            })
        } catch (error: EOFException) {
            result(1, error)
        } catch (error: UTFDataFormatException) {
            result(2, error)
        }
    }

    private fun row(
        name: ByteArray, id: Long = 0L, fields: ByteArray = tail, includeCount: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use {
            if (includeCount) it.writeInt(1)
            it.writeLong(id)
            it.writeShort(name.size)
            it.write(name)
            it.write(fields)
        }
        return out.toByteArray()
    }

    private fun overlong(name: String) = name.flatMap { unit ->
        listOf(0xe0.toByte(), (0x80 or (unit.code ushr 6)).toByte(), (0x80 or (unit.code and 63)).toByte())
    }.toByteArray()
}
