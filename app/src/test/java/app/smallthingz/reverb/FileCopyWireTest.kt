package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class FileCopyWireTest {
    private val record = FileCopyPublication("0a000000-1111-2222-3333-444444444444", FileCopyPurpose.RENAME,
        "/owned/old.wav", "🎙.wav", "/owned/音.wav", "a", Long.MAX_VALUE, "af".repeat(32))
    private fun replace(index: Int, value: String) = encodeFileCopyPublication(record).split('|').toMutableList()
        .apply { set(index, value) }.joinToString("|")

    @Test fun reservedProofRoundTripsOnlyCanonicalUuidCountHashPhaseAndBase64() {
        val valid = encodeFileCopyPublication(record)
        assertEquals(record, decodeFileCopyPublication(valid))
        assertTrue(valid.endsWith("|1||"))
        for (invalid in listOf("YQ==", "YQ=", "YR", "Y", "YQ ", "YQ+", "_w", "7aCA", "wK8", "IA", "")) {
            assertNull(invalid, decodeFileCopyPublication(replace(6, invalid)))
        }
        for (invalid in listOf("01", "0", "+1", "-1", "9223372036854775808", "２", "2 ")) {
            assertNull(invalid, decodeFileCopyPublication(replace(7, invalid)))
        }
        assertNull(decodeFileCopyPublication(replace(1, record.token.uppercase())))
        assertNull(decodeFileCopyPublication(replace(8, record.sha256Hex.uppercase())))
        assertNull(decodeFileCopyPublication(replace(10, "YQ")))
        assertNull(decodeFileCopyPublication(valid + "|".repeat(100_000)))
    }

    @Test fun pathChecksAndExactPhaseProofsSurviveDecode() {
        val created = record.copy(phase = FileCopyPhase.CREATED, createdIdentity = "stat:1:2:3:4:0")
        val final = created.copy(phase = FileCopyPhase.VERIFIED, targetIdentity = "stat:1:2:4:4:0")
        for (value in listOf(created, final, final.copy(phase = FileCopyPhase.CATALOGED))) {
            assertEquals(value, decodeFileCopyPublication(encodeFileCopyPublication(value)))
        }
        for (invalid in listOf(created.copy(targetIdentity = "early"), final.copy(targetIdentity = "stat:1:3:4:4:0"),
            final.copy(sourceId = "relative.wav"), final.copy(targetId = "/other/clip.wav"),
            final.copy(requestedName = "../outside.wav"), final.copy(targetId = final.sourceId))) {
            assertNull(decodeFileCopyPublication(encodeFileCopyPublication(invalid)))
        }
    }
}
