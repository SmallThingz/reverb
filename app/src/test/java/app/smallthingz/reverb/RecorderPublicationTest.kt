package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderPublicationTest {
    @Test fun startupCannotMaterializeAndCancellationNeverTouchesAnOwnedManifest() {
        for (stage in DurableSaveStage.entries) for (bits in 0..7) {
            val owned = bits and 1 != 0
            val active = bits and 2 != 0
            val failed = bits and 4 != 0
            val expected = when {
                owned -> SavePolicy.Scan.SKIP
                stage == DurableSaveStage.PINNING || stage == DurableSaveStage.CANCELLED -> SavePolicy.Scan.RETIRE
                active -> SavePolicy.Scan.RECOVER
                failed -> SavePolicy.Scan.FAIL
                else -> SavePolicy.Scan.QUEUE
            }
            assertEquals(expected, SavePolicy.scan(stage.code, owned, active, failed))
        }
    }

    @Test fun unknownStageKeepsTheReleasedOwnedOverrideAndInvalidRejection() {
        for (stage in listOf(Int.MIN_VALUE, -1, 0, 10, Int.MAX_VALUE)) {
            for (active in listOf(false, true)) for (error in listOf(false, true)) {
                assertEquals(SavePolicy.Scan.SKIP, SavePolicy.scan(stage, true, active, error))
                assertThrows(IndexOutOfBoundsException::class.java) { SavePolicy.scan(stage, false, active, error) }
            }
        }
    }

    @Test fun retirementAndFailureClaimRespectObjectAndRowAuthority() {
        for (bits in 0..3) {
            val presentOrCurrent = bits and 1 != 0
            val publishedOrClaimed = bits and 2 != 0
            val expected = when {
                !presentOrCurrent -> SavePolicy.RETIRE_ABSENT
                publishedOrClaimed -> SavePolicy.RETIRE_HANDOFF
                else -> SavePolicy.RETIRE_REMOVE
            }
            assertEquals(expected, SavePolicy.retirement(presentOrCurrent, publishedOrClaimed))
            assertEquals(presentOrCurrent && !publishedOrClaimed,
                SavePolicy.canClaimFailure(presentOrCurrent, publishedOrClaimed))
        }
    }

    @Test fun retiredHandoffLimitEvictsOldestOutputWithoutEvictingActiveOrFailedSources() {
        val state = DurableSavePresentationState()
        val failed = PendingSave("failed", "failed", Long.MIN_VALUE, 1, SavePhase.FAILED)
        val active = failed.copy(id = "active", phase = SavePhase.SAVING)
        state.publish(failed)
        state.publish(active)
        repeat(129) {
            val id = it.toString()
            state.publish(PendingSave(id, "output", -it.toLong(), 1, SavePhase.SAVING,
                publishedRecordingId = "asset$id", publishedRecordingIdentity = "rev$id"))
            state.remove(id)
        }
        val rows = state.state.value
        assertEquals(130, rows.size)
        assertEquals(128, rows.count { it.catalogHandoff })
        assertTrue(rows.contains(failed))
        assertTrue(rows.contains(active))
        assertFalse(rows.any { it.id == "0" })
        assertTrue(rows.any { it.id == "1" })
        state.acknowledgePublished(mapOf("asset1" to "old"))
        assertEquals(rows, state.state.value)
        state.acknowledgePublished(mapOf("asset1" to "rev1"))
        assertEquals(rows.filterNot { it.id == "1" }, state.state.value)
    }

    @Test fun hydrationExceptionAdoptsButDoesNotAuthorizeRetirementOrAStaleWorker() {
        for (bits in 0..63) {
            val owned = bits and 1 != 0
            val retired = bits and 2 != 0
            val same = bits and 4 != 0
            val absent = bits and 8 != 0
            val hydrated = bits and 16 != 0
            val recovering = bits and 32 != 0
            val plan = SavePolicy.receipt(owned, retired, same, absent, hydrated, recovering)
            val adopt = !owned && !retired && (same || (absent && hydrated))
            assertEquals(!owned && same, plan and SavePolicy.CAN_RETIRE != 0)
            assertEquals(adopt, plan and SavePolicy.ADOPT != 0)
            assertEquals(adopt && recovering, plan and SavePolicy.MATERIALIZE != 0)
        }
    }

    @Test fun mixedRecoveryThenProgressMaintainsStableOrderAndImmutableEarlierSnapshots() {
        val state = DurableSavePresentationState()
        val scan = state.beginRecoveryScan()
        val random = kotlin.random.Random(322)
        repeat(128) { i ->
            val millis = when (i) {
                0 -> Long.MIN_VALUE
                1 -> Long.MAX_VALUE
                else -> random.nextLong(20)
            }
            scan.rows += PendingSave(i.toString(), "item $i", millis, 100, SavePhase.RECOVERING)
        }
        assertEquals(128, state.adoptRecovery(scan, emptySet()).size)
        var expected = scan.rows.sortedByDescending { it.startedAtMillis }
        val snapshot = state.state.value
        assertEquals(expected, snapshot)
        repeat(512) {
            val changed = scan.rows.random(random).copy(phase = SavePhase.SAVING, progress = random.nextFloat())
            expected = (expected.filterNot { it.id == changed.id } + changed).sortedByDescending { it.startedAtMillis }
            state.publish(changed)
            assertEquals(expected, state.state.value)
        }
        assertEquals(scan.rows.sortedByDescending { it.startedAtMillis }, snapshot)
    }

    @Test fun deliveryRevalidatesAuthorityWhenMainActuallyRuns() {
        for (bits in 0..31) {
            val before = bits and 1 != 0
            val destroying = bits and 2 != 0
            val timeout = bits and 4 != 0
            val stale = bits and 8 != 0
            val receipt = bits and 16 != 0
            val plan = SavePolicy.delivery(before, destroying, timeout, stale, receipt)
            val expected = when {
                before -> SavePolicy.Delivery.DIRECT
                !destroying && !timeout && !stale && receipt -> SavePolicy.Delivery.CLAIM
                else -> SavePolicy.Delivery.QUEUED
            }
            assertEquals(expected, plan)
        }
    }

    @Test fun sampledProgressUsesExactWrappingAgeButForcedMilestonesBypassIt() {
        fun pcm(now: Long, previous: Long) =
            SavePolicy.progress(CapturePolicy.SaveProgress.PCM, now, previous, 0, 1.0)
        fun drain(now: Long, previous: Long) =
            SavePolicy.progress(CapturePolicy.SaveProgress.DRAIN, now, previous, Long.MIN_VALUE, Double.NaN)
        assertEquals(-1f, pcm(249, 100))
        assertEquals(.10f, pcm(250, 100))
        assertEquals(.70f, drain(249, 100))
        assertEquals(-1f, pcm(Long.MIN_VALUE + 148, Long.MAX_VALUE))
        assertEquals(.10f, pcm(Long.MIN_VALUE + 149, Long.MAX_VALUE))
        assertEquals(-1f, pcm(Long.MAX_VALUE, Long.MIN_VALUE))
        assertEquals(.10f, pcm(Long.MAX_VALUE, 0))
        assertEquals(.70f, drain(Long.MAX_VALUE, Long.MIN_VALUE))
        assertEquals(-1f, CapturePolicy.saveProgressValue(-1, 0, 1.0))
        assertEquals(-1f, CapturePolicy.saveProgressValue(Int.MAX_VALUE, 0, 1.0))
    }
}
