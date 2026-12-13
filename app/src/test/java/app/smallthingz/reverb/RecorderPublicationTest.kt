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
                owned -> CapturePolicy.ScanSave.SKIP
                stage == DurableSaveStage.PINNING || stage == DurableSaveStage.CANCELLED -> CapturePolicy.ScanSave.RETIRE
                active -> CapturePolicy.ScanSave.RECOVER
                failed -> CapturePolicy.ScanSave.FAIL
                else -> CapturePolicy.ScanSave.QUEUE
            }
            assertEquals(expected, CapturePolicy.ScanSave.entries[CapturePolicy.scanSave(stage.code, owned, active, failed)])
        }
    }

    @Test fun hydrationExceptionAdoptsButDoesNotAuthorizeRetirementOrAStaleWorker() {
        for (bits in 0..63) {
            val owned = bits and 1 != 0
            val retired = bits and 2 != 0
            val same = bits and 4 != 0
            val absent = bits and 8 != 0
            val hydrated = bits and 16 != 0
            val recovering = bits and 32 != 0
            val plan = CapturePolicy.saveReceipt(owned, retired, same, absent, hydrated, recovering)
            val adopt = !owned && !retired && (same || (absent && hydrated))
            assertEquals(!owned && same, plan and CapturePolicy.CAN_RETIRE != 0)
            assertEquals(adopt, plan and CapturePolicy.ADOPT != 0)
            assertEquals(adopt && recovering, plan and CapturePolicy.MATERIALIZE != 0)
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
            val plan = CapturePolicy.saveDelivery(before, destroying, timeout, 7, if (stale) 8 else 7, receipt)
            val expected = when {
                before -> CapturePolicy.SaveDelivery.DIRECT
                !destroying && !timeout && !stale && receipt -> CapturePolicy.SaveDelivery.CLAIM
                else -> CapturePolicy.SaveDelivery.QUEUED
            }
            assertEquals(expected, CapturePolicy.SaveDelivery.entries[plan])
        }
        assertFalse(CapturePolicy.saveProgressDue(false, 249, 100))
        assertTrue(CapturePolicy.saveProgressDue(true, 249, 100))
        assertTrue(CapturePolicy.saveProgressDue(false, 250, 100))
    }
}
