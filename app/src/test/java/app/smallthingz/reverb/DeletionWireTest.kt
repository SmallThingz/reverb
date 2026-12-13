package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class DeletionWireTest {
    private val intent = PendingDeletionIntent("/sample/a.wav", Long.MAX_VALUE, "af".repeat(32), false,
        RecordingStorageType.FILE, "12345678-1234-1234-1234-123456789abc", "identity")

    @Test fun legacyAndUnicodeNumbersUseAndroidSemantics() {
        val raw = encodePendingDeletionIntent(intent)
        assertEquals(intent, decodePendingDeletionIntent(raw))
        assertEquals(intent, decodePendingDeletionIntent(raw.replaceFirst("v3|", "v2|")
            .replace("|1|", "|FILE|")))
        assertEquals(intent.copy(byteCount = 42), decodePendingDeletionIntent(
            raw.replace(Long.MAX_VALUE.toString(), "+４２").replace("|1|", "|٠١|")))
        assertEquals(intent, decodePendingDeletionIntent(raw.replace("af".repeat(32), "AF".repeat(32))))
        for (invalid in listOf("0", "٠", "-1", "9223372036854775808", "a", "", "+", "1 ", "１２h")) {
            assertNull(decodePendingDeletionIntent(raw.replace(Long.MAX_VALUE.toString(), invalid)))
        }
    }

    @Test fun malformedAuthorityStillPreservesTheExactTornClaimHint() {
        val raw = encodePendingDeletionIntent(intent)
        for (bad in listOf(raw + "|".repeat(100_000), raw.replace("af".repeat(32), "af"),
            raw.replace("|0|", "|2|"), raw.dropLast(12))) {
            assertNull(decodePendingDeletionIntent(bad))
            assertEquals(intent.id, tornPendingDeletionFileSourceId(bad))
            assertEquals(intent.id, pendingDeletionSuppressedId(bad))
        }
        assertNull(tornPendingDeletionFileSourceId(raw))
        assertNull(tornPendingDeletionFileSourceId(raw.replace("|1|", "|٢|")))
    }

    @Test fun moveEncodingRejectsPartialTargetOrMissingFileProof() {
        val moved = intent.copy(moveTargetStorageType = RecordingStorageType.FILE,
            moveTargetId = "/target/音.wav", moveTargetIdentity = "b|file")
        assertEquals(moved, decodePendingDeletionIntent(encodePendingDeletionIntent(moved)))
        for (bad in listOf(moved.copy(moveTargetStorageType = null), moved.copy(moveTargetId = " "),
            moved.copy(moveTargetIdentity = null), moved.copy(claimToken = ""), moved.copy(fileIdentity = null))) {
            assertEquals("", encodePendingDeletionIntent(bad))
        }
    }
}
