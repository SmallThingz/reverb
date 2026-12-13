package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class FileCopyPolicyTest {
    @Test fun publicationAndReplayAreSeparateFromDeletionClaimRestoration() {
        for (purpose in FileCopyPurpose.entries) for (phase in FileCopyPhase.entries) {
            val record = FileCopyPublication("fixture", purpose, "/owned/a.wav", "b.wav", "/owned/b.wav", "a",
                42L, "00".repeat(32), phase, "x", "b")
            val unverified = phase < FileCopyPhase.VERIFIED
            val restore = purpose == FileCopyPurpose.CLAIM_RESTORE
            val snapshot = FileCopyPublicationSnapshot(1L, listOf(record))
            assertEquals(unverified, pendingFileCopyCandidateIds(snapshot).contains(record.targetId))
            assertEquals(!unverified && !restore, record.permits(FileCopyWire.CATALOG_TARGET))
            assertEquals(!unverified && purpose == FileCopyPurpose.RENAME, record.permits(FileCopyWire.HIDE_SOURCE))
            assertEquals(phase == FileCopyPhase.VERIFIED, record.permits(FileCopyWire.ACK))
            assertEquals(unverified || restore, record.permits(FileCopyWire.RECOVER))
            assertEquals(restore, record.permits(FileCopyWire.RESTORE_CLAIM))
        }
    }

    @Test fun onlyAnUnchangedCompleteCreatedFileMayAdvanceToDurabilityBarriers() {
        for (phase in FileCopyPhase.entries) for (same in listOf(false, true)) for (complete in listOf(false, true)) {
            val effect = FileCopyWire.recovery(phase.code, true, same, complete)
            assertEquals(phase == FileCopyPhase.CREATED && same && complete, effect == FileCopyWire.FORCE)
            assertEquals(phase >= FileCopyPhase.VERIFIED && same, effect == FileCopyWire.UNCHANGED)
            assertEquals(phase == FileCopyPhase.RESERVED, effect == FileCopyWire.INTERRUPTED)
            assertEquals(phase == FileCopyPhase.CREATED && !same, effect == FileCopyWire.CHANGED)
            assertEquals(phase == FileCopyPhase.CREATED && same && !complete, effect == FileCopyWire.INCOMPLETE)
        }
    }
}
