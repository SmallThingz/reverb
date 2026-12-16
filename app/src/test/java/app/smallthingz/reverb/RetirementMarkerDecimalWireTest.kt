package app.smallthingz.reverb

import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetirementMarkerDecimalWireTest {
    private fun write(fields: LongArray, identity: String) = CapturePolicy.retirementMarkerBytes(
        fields[0], fields[1], fields[2].toInt(), fields[3].toInt(), fields[4].toInt(),
        fields[5], fields[6], fields[7].toInt(), fields[8], identity,
    )

    private fun reference(fields: LongArray, identity: String): ByteArray {
        val body = fields.joinToString("|", prefix = "v3|", postfix = "|$identity")
        val checksum = CRC32().apply { update(body.toByteArray(Charsets.UTF_8)) }.value
        return "$body|$checksum".toByteArray(Charsets.UTF_8)
    }

    @Test
    fun byteExactSignedFieldsUnsignedCrcAndEveryAsciiIdentityUnit() {
        // The writer is a wire encoder, not a validity check for later recovery.
        val fields = longArrayOf(Long.MIN_VALUE, Long.MAX_VALUE, Int.MIN_VALUE.toLong(),
            -1, Int.MAX_VALUE.toLong(), -10, 0, Int.MIN_VALUE.toLong(), Long.MIN_VALUE)
        val narrow = longArrayOf(4_294_967_295L, Long.MIN_VALUE, 48_000, 2, 3, 64, 8, Int.MIN_VALUE.toLong(), Long.MAX_VALUE)
        for (numbers in arrayOf(fields, narrow, LongArray(9))) {
            for (identity in listOf("", "a_-/==", "|not-normalized", "\u0000\r\n", (0..127).map(Int::toChar).joinToString(""))) {
                assertArrayEquals(reference(numbers, identity), write(numbers, identity))
            }
        }
        for (unit in charArrayOf('\u0080', '\u0100', '\uD800', '\uDC00', '\uFFFF')) {
            assertNull(write(narrow, "prefix${unit}suffix"))
        }
        val marker = String(requireNotNull(write(narrow, "opaque")), Charsets.US_ASCII)
        val parsed = requireNotNull(CapturePolicy.readRetirementMarker(marker))
        assertArrayEquals(narrow, parsed.copyOf(9))
        assertEquals("opaque", marker.substring((parsed[9] ushr 32).toInt(), parsed[9].toInt()))
    }

    @Test
    fun sharedDecimalPreservesRawWaveformRevisionAndExtrema() {
        val identity = "|raw\u0000\uD800 \uDFFF τέλος"
        val expected = "2|${Int.MIN_VALUE}|$identity|${Long.MIN_VALUE}|${Long.MAX_VALUE}"
        assertEquals(expected, LibraryRouter.waveformRevision(Int.MIN_VALUE, identity, Long.MIN_VALUE, Long.MAX_VALUE))
        assertEquals("2|0|raw|0|-1", LibraryRouter.waveformRevision(0, "raw", 0, -1))
    }

    @Test
    fun exactBoundIncludesChecksumAndNeverPublishesPartialBytes() {
        val fields = longArrayOf(0, Long.MIN_VALUE, 48_000, 2, 3, 64, 8, -7, Long.MAX_VALUE)
        val witnessed = mutableSetOf<Int>()
        for (length in 0..257) {
            val identity = "y".repeat(length)
            val expected = reference(fields, identity)
            witnessed += expected.size
            val actual = write(fields, identity)
            if (expected.size <= 256) assertArrayEquals(expected, actual) else assertNull(actual)
        }
        assertEquals(setOf(255, 256, 257), witnessed.intersect(setOf(255, 256, 257)))
    }
}
