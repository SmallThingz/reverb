package app.smallthingz.reverb

import app.smallthingz.reverb.StorageReceipts.Effect.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class StorageReceiptDecisionTest {
    private fun trace(op: Int, first: Boolean, second: Boolean, third: Boolean,
        vararg expected: Pair<StorageReceipts.Effect, Int>): Int {
        var index = 0
        val outcome = StorageReceipts.effects(op, first, second, third) {
            val (step, response) = expected[index++]
            assertEquals(step, StorageReceipts.Effect.entries[it])
            response
        }
        assertEquals(expected.size, index)
        return outcome
    }

    @Test fun destructiveEffectRequiresCurrentTargetAndFinalRecheck() {
        val proof = listOf(PINNED, FINGERPRINT, SAME_OBJECT, MATCH_DIGEST, TARGET_CURRENT, RECHECK, DELETE)
        for (failed in proof.indices) {
            for (restore in listOf(true, false)) {
                val steps = proof.take(failed).map { it to 1 }.toMutableList()
                steps += proof[failed] to 0
                val recover = restore && proof[failed] !in setOf(FINGERPRINT, DELETE)
                if (recover) steps += RESTORE to 1
                assertEquals(if (recover) 2 else 0,
                    trace(StorageReceipts.VERIFY_CLAIM, restore, true, false, *steps.toTypedArray()))
            }
        }
        assertEquals(1, trace(StorageReceipts.VERIFY_CLAIM, true, true, false,
            *proof.map { it to 1 }.toTypedArray()))
    }

    @Test fun exceptionAbortsWithoutCallingAnyFurtherEffect() {
        val failure = IOException("changed after observation")
        val events = mutableListOf<StorageReceipts.Effect>()
        val result = runCatching {
            StorageReceipts.effects(StorageReceipts.VERIFY_CLAIM, true, true, false) {
                val step = StorageReceipts.Effect.entries[it]
                events += step
                if (step == TARGET_CURRENT) throw failure
                1
            }
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(listOf(PINNED, FINGERPRINT, SAME_OBJECT, MATCH_DIGEST, TARGET_CURRENT), events)
    }

    @Test fun replayCannotStartDeletionAndRequiresDirectoryBarrier() {
        val op = StorageReceipts.REPLAY
        assertEquals(0, trace(op, true, true, true, CLAIM_STATE to 2))
        assertEquals(0, trace(op, true, true, true, CLAIM_STATE to 0, REPLAY to 0, PARENT to 0))
        assertEquals(2, trace(op, true, true, true, CLAIM_STATE to 0, REPLAY to 0, PARENT to 1))
        assertEquals(1, trace(op, true, true, true, CLAIM_STATE to 0, REPLAY to 1, PARENT to 1))
        assertEquals(1, trace(op, true, true, true, CLAIM_STATE to 1, FILE_STATE to 0))
        assertEquals(2, trace(op, true, true, true, CLAIM_STATE to 1, FILE_STATE to 1, CONFIRM_MISSING to 1))
        assertEquals(1, trace(op, false, false, false))
        assertEquals(0, trace(op, false, false, true, PROVIDER_STATE to 2))
    }

    @Test fun collisionAlonePermitsAnotherNameAndFailedFsyncIsTerminal() {
        val visited = mutableListOf<Int>()
        assertEquals(0, StorageReceipts.effects(StorageReceipts.RECOVER_NAME, true, false, false) { index ->
            visited += index
            if (index < 1) 2 else 0
        })
        assertEquals(listOf(-1, 0, 1), visited)
        var current = 0
        assertEquals(0, StorageReceipts.effects(StorageReceipts.RECOVER_NAME, false, false, false) { index ->
            assertEquals(current++, index)
            2
        })
        assertEquals(10_000, current)
    }

    @Test fun suppressionAndRevisionUpgradeCannotBypassFreshProofAndCatalog() {
        val op = StorageReceipts.COMPLETION
        assertEquals(0, trace(op, true, true, true, ELIGIBLE to 0))
        assertEquals(0, trace(op, true, true, true, ELIGIBLE to 1, FRESH_PROOF to 0))
        assertEquals(1, trace(op, true, false, false, FRESH_PROOF to 1, RECEIPT to 1))
        assertEquals(0, trace(op, true, false, false, FRESH_PROOF to 1, RECEIPT to 0,
            AVAILABLE to 1, SAME_TARGET to 1, CATALOG to 0))
        assertEquals(1, trace(op, false, true, true, ELIGIBLE to 1, FRESH_PROOF to 1,
            AVAILABLE to 1, SAME_TREE to 1, CATALOG to 1))
    }

    @Test fun legacyRequiresCanonicalBytesAndAnyJobStillOwnsItsTransaction() {
        val type = RecordingStorageType.MEDIASTORE
        val id = "content://media/external/audio/media/7"
        val historical = "provider:3:QQ:4:1000"
        val current = "$historical:generation"
        val digest = CopyDigest(4, ByteArray(32) { 7 })
        val proof = StableOutputFingerprint(digest, null, current)
        val record = VerifiedExportStagingRecord(type, id, 4, "07".repeat(32), null, historical, "a.wav")
        val legacy = encodeVerifiedExportStagingRecord(record)
        val modern = encodeVerifiedExportStagingRecord(record.copy(providerIdentity = current, finalDisplayName = "b.wav"))
        val job = encodeVerifiedExportStagingRecord(record.copy(jobId = "abcd5678-0000-4000-8000-000000000000"))
        fun recover(vararg rows: String) = verifiedExportStagingRecoveryForFingerprint(rows.toSet(), type, id, proof)
        assertEquals(setOf(legacy), recover(legacy)?.legacyMarkers)
        assertNull(recover(legacy.replace("||", "|!|")))
        assertNull(recover(legacy, modern))
        assertNull(recover(legacy, job))
        assertNull(recover(modern, job))
        val retained = StorageReceipts.select(StorageReceipts.Query.RETIRE,
            linkedSetOf(legacy, "bad", modern, job), id, type, proof, legacy = setOf(legacy, job))
        assertEquals(listOf("bad", job), retained?.retained?.toList())
    }

    @Test fun longScanKeepsOnlyExactPreimagesInEncounterOrder() {
        val type = RecordingStorageType.FILE
        val id = "/dir/clip.wav"
        val record = VerifiedExportStagingRecord(type, id, 4, "07".repeat(32), "inode", null, "a.wav")
        val proof = StableOutputFingerprint(CopyDigest(4, ByteArray(32) { 7 }), "inode", null)
        val rows = (1..2048).mapTo(linkedSetOf()) { encodeVerifiedExportStagingRecord(record.copy(id = "/dir/$it.wav")) }
        val original = rows.toList()
        rows += encodeVerifiedExportStagingRecord(record)
        assertEquals(original, verifiedExportStagingEntriesAfterFingerprintRemoval(rows, type, id, proof).toList())
        assertEquals("a.wav", verifiedExportStagingRecoveryForFingerprint(rows, type, id, proof)?.finalDisplayName)
    }
}
