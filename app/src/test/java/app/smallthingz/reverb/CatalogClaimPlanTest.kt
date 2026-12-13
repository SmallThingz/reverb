package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class CatalogClaimPlanTest {
    @Test fun freshReadMustMatchEveryDigestByteAndCountRegardlessOfJournalCase() {
        for (seed in 0..255) {
            val bytes = ByteArray(32) { (seed + it).toByte() }
            val digest = CopyDigest(Long.MAX_VALUE, bytes)
            val text = bytes.toHexString().uppercase()
            val intent = PendingDeletionIntent("id", digest.byteCount, text, false)
            assertTrue(pendingDeletionMatchesDigest(intent, digest))
            assertFalse(pendingDeletionMatchesDigest(intent, digest.copy(byteCount = 0)))
            assertFalse(pendingDeletionMatchesDigest(intent.copy(sha256Hex = text.dropLast(1)), digest))
            for (index in bytes.indices) {
                val changed = bytes.copyOf()
                changed[index] = (changed[index].toInt() xor 1).toByte()
                assertFalse(pendingDeletionMatchesDigest(intent, digest.copy(sha256 = changed)))
            }
            val malformed = text.dropLast(1) + "\u0000"
            assertFalse(pendingDeletionMatchesDigest(intent.copy(sha256Hex = malformed), digest))
            assertFalse(pendingDeletionMatchesDigest(intent.copy(sha256Hex = "Ａ" + text.drop(1)), digest))
        }
    }

    @Test fun oldAndMalformedStatFieldsFollowPlatformDecimalBoundaries() {
        for (number in listOf("", "+1", "0", "-0", "٠٢", "１２", "1\u0000", "1 ", "+", "0:1", "-3",
            Long.MIN_VALUE.toString(), Long.MAX_VALUE.toString(), "9223372036854775808", "-9223372036854775809")) {
            for (field in 0..4) {
                val identity = "stat:" + List(5) { if (it == field) number else "0" }.joinToString(":")
                assertEquals(number.toLongOrNull() != null, deletionClaimIdentityHasPinnedDescriptorAuthority(identity))
            }
        }
        for (value in listOf("", "statfd:1:2:3:4", "stat:1:2:3:4:5:", "nio:1:2"))
            assertFalse(deletionClaimIdentityHasPinnedDescriptorAuthority(value))
    }

    @Test fun noStaleJournalPhaseCanConvertAnUnavailableSourceToAbsence() {
        for (flag in listOf(true, false)) {
            val intent = PendingDeletionIntent("id", 1L, "00".repeat(32), flag)
            for (state in RecordingAssetState.entries) {
                assertEquals(when (state) {
                    RecordingAssetState.PRESENT -> PendingDeletionReplayAction.ABANDON_INTENT
                    RecordingAssetState.MISSING -> PendingDeletionReplayAction.CLEAN_CATALOG
                    RecordingAssetState.UNAVAILABLE -> PendingDeletionReplayAction.WAIT
                }, pendingDeletionReplayAction(intent, state))
                assertEquals(when {
                    state == RecordingAssetState.MISSING -> MoveSourceCleanupAction.COMPLETE
                    state == RecordingAssetState.PRESENT && flag -> MoveSourceCleanupAction.DELETE_SOURCE
                    else -> MoveSourceCleanupAction.KEEP_SOURCE
                }, moveSourceCleanupAction(state, flag))
            }
            for (state in StoragePathState.entries) {
                assertEquals(when {
                    state == StoragePathState.MISSING -> ClaimedFileReplayAction.NO_CLAIM
                    state == StoragePathState.PRESENT && flag -> ClaimedFileReplayAction.REPLAY
                    else -> ClaimedFileReplayAction.WAIT
                }, claimedFileReplayAction(StoragePathObservation(state, flag)))
            }
        }
    }
}
