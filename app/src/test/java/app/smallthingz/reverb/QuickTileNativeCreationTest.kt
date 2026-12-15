package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickTileNativeCreationTest {
    private fun sourceReview(seconds: Int, fresh: TileCapacity, confirmed: TileCapacity?): Long {
        val retained = fresh.retainedSeconds?.toInt() ?: -1
        if (seconds > fresh.maximumSeconds) return 1
        if (retained < 0) return 2
        if (seconds > retained && confirmed != fresh) return (retained.toLong() shl 32) or 3
        if (seconds !in 1..86_400) return -1
        val untilHour = 999 * 60
        val floor = when (seconds) {
            in 1..999 -> seconds
            in 1000..untilHour -> (seconds / 60 * 60).coerceAtLeast(999)
            else -> (seconds / 3600 * 3600).coerceAtLeast(untilHour)
        }
        if (floor != seconds) return -1
        val (amount, type) = when {
            seconds % 3600 == 0 -> seconds / 3600 to 6
            seconds % 60 == 0 -> seconds / 60 to 5
            else -> seconds to 4
        }
        return (amount.toLong() shl 32) or type.toLong()
    }

    @Test fun reviewKeepsExactSnapshotAndUnits() {
        val values = listOf(null, Double.NaN, Double.fromBits(-0x000f_ffff_ffff_ffffL), -0.0, 0.0,
            -0.8, 0.8, 1.0, 1.01, 119.1, 119.9, 120.0, 86_400.5, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY)
        val time = listOf(Int.MIN_VALUE, -1, 0, 1, 59, 60, 999, 1000, 1020, 3600, 59940, 59941, 61200,
            86400, Int.MAX_VALUE)
        for (seconds in time) for (cap in time) for (fresh in values) for (prior in values) {
            val snapshot = TileCapacity(cap, fresh)
            val confirmation = TileCapacity(cap, prior)
            fun review(confirmed: TileCapacity?): Long {
                val facts = (if (fresh != null) 1 else 0) or (if (confirmed != null) 2 else 0) or
                    (if (confirmed?.retainedSeconds != null) 4 else 0)
                return LibraryRouter.quickTileFresh(seconds, cap, fresh ?: 0.0, confirmed?.maximumSeconds ?: 0,
                    confirmed?.retainedSeconds ?: 0.0, facts)
            }
            assertEquals(sourceReview(seconds, snapshot, confirmation), review(confirmation))
            assertEquals(sourceReview(seconds, snapshot, null), review(null))
            val stale = confirmation.copy(maximumSeconds = cap xor 1)
            assertEquals(sourceReview(seconds, snapshot, stale), review(stale))
        }
    }

    @Test fun sourceWheelReceiptRenewsOnlyAtItsTwoAbsoluteRevisions() {
        val target = QuickSettingsTileEditorTarget()
        assertEquals(1L, target.wheelOwner(Long.MIN_VALUE))
        assertEquals(1L, target.wheelOwner(Long.MIN_VALUE))
        target.editRevision = Long.MAX_VALUE
        assertEquals(2L, target.wheelOwner(Long.MIN_VALUE))
        assertNull(target.changeSeconds(121, 120, Long.MIN_VALUE))
        val sameValueEdit = checkNotNull(target.changeSeconds(120, 120, Long.MIN_VALUE))
        assertEquals(120, sameValueEdit.seconds)
        assertEquals(Long.MIN_VALUE, target.editRevision)
        assertEquals(3L, target.wheelOwner(Long.MIN_VALUE))
        assertFalse(target.beginSave(false))
        assertTrue(target.beginSave(true))
        assertFalse(target.beginSave(true))
        assertFalse(target.selectBuffer(ReverbService.BufferSlot.ONE_SHOT))
        target.busy = false
        assertTrue(target.selectBuffer(ReverbService.BufferSlot.ONE_SHOT))
        assertEquals(4L, target.wheelOwner(Long.MIN_VALUE))
        assertEquals(5L, target.wheelOwner(Long.MIN_VALUE + 1))
    }

    @Test fun staleCapacityCannotReplaceMountedSnapshotOrGrantInput() {
        val load = TileCapacityLoad()
        val old = checkNotNull(load.begin(Long.MIN_VALUE))
        val snapshot = TileCapacities(59_941, 14.0, null)
        assertTrue(load.finish(old, Long.MIN_VALUE, snapshot))
        assertEquals(59_940, load.wheelMaximum)
        val current = checkNotNull(load.begin(Long.MIN_VALUE))
        assertNull(load.ready(Long.MIN_VALUE))
        assertFalse(load.finish(old, Long.MIN_VALUE, TileCapacities(1, 12.0, 2.0)))
        assertFalse(load.finish(current, null, TileCapacities(1, 12.0, 2.0)))
        assertTrue(load.visible === snapshot)
        assertEquals(59_940, load.wheelMaximum)
        assertTrue(load.finish(current, Long.MIN_VALUE, snapshot.copy()))
        assertTrue(load.ready(Long.MIN_VALUE) === snapshot)
    }
}
