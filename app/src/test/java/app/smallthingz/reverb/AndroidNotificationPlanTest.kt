package app.smallthingz.reverb

import android.service.quicksettings.Tile
import app.smallthingz.reverb.CapturePolicy.SaveNoticeEffect
import app.smallthingz.reverb.CapturePolicy.SaveNoticeEffect.*
import app.smallthingz.reverb.CapturePolicy.SaveNoticeMode.*
import org.junit.Assert.*
import org.junit.Test

class AndroidNotificationPlanTest {
    @Test fun everyLiveTileProjectionPreservesStatusStateAndDuration() {
        for (ui in RecordingTileUiState.entries) for (permission in listOf(false, true)) {
            for (suppressed in listOf(false, true)) for (duration in listOf(false, true)) {
                for (click in 0..3) {
                    val view = RecordingTileDisplay.resolve(ui.ordinal or (click shl 3) or
                        (if (duration) 32 else 0), permission, suppressed)
                    val state = if (ui == RecordingTileUiState.RECORDING && suppressed) RecordingTileUiState.ACTIVE else ui
                    val (status, tile) = when {
                        !permission -> R.string.quick_tile_permission to Tile.STATE_UNAVAILABLE
                        state == RecordingTileUiState.RECORDING -> R.string.quick_tile_recording to Tile.STATE_ACTIVE
                        state == RecordingTileUiState.FULL -> R.string.quick_tile_full to Tile.STATE_UNAVAILABLE
                        state == RecordingTileUiState.DISABLED -> R.string.quick_tile_off to Tile.STATE_UNAVAILABLE
                        else -> R.string.quick_tile_stopped to Tile.STATE_INACTIVE
                    }
                    assertEquals(status, view.statusRes)
                    assertEquals(tile, view.platformState)
                    assertEquals(permission && duration, view.duration)
                }
            }
        }
    }

    @Test fun unavailableDeliveryStillRetiresAuthoritativeOrphansBeforeLegacyCheck() {
        val trace = mutableListOf<SaveNoticeEffect>()
        CapturePolicy.saveNoticePass(REFRESH.ordinal, true) {
            val effect = SaveNoticeEffect.entries[it].also(trace::add)
            effect != ALLOWED
        }
        assertEquals(listOf(ENSURE, SELECT, CANCEL_MISSING, ORPHANS, PRUNE_RENDERED, ALLOWED, RETIRE_LEGACY), trace)
    }

    @Test fun legacyCleanupDuringPublishedSaveKeepsTheOriginalException() {
        val trace = mutableListOf<SaveNoticeEffect>()
        val failure = IllegalStateException("legacy channel query failed")
        val caught = assertThrows(IllegalStateException::class.java) {
            CapturePolicy.saveNoticePass(REFRESH.ordinal, false) {
                val phase = SaveNoticeEffect.entries[it].also(trace::add)
                if (phase == RETIRE_LEGACY) CapturePolicy.saveNoticePass(LEGACY.ordinal, false) { legacy ->
                    val effect = SaveNoticeEffect.entries[legacy].also(trace::add)
                    if (effect == LEGACY_ACTIVE) throw failure
                    true
                }
                true
            }
        }
        assertSame(failure, caught)
        assertEquals(listOf(ENSURE, SELECT, CANCEL_MISSING, ALLOWED, PUBLISH, RETIRE_LEGACY, LEGACY_PRESENT, LEGACY_ACTIVE), trace)
    }
}
