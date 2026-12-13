package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class PlaybackHandoffRuntimeTest {
    @Test fun explicitPositionOverridesLiveOrRetainedSelection() {
        for (matches in listOf(false,true)) for (owner in listOf(false,true)) {
            for (position in listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)) {
                assertEquals(position.toLong(), PlaybackWire.transfer(0, 20, position.toLong(), matches, owner))
            }
            assertEquals(if (matches && !owner) 20L else Long.MAX_VALUE,
                PlaybackWire.transfer(0, 20, Long.MAX_VALUE, matches, owner))
        }
    }

    @Test fun retiredOwnerAndRejectedPreRenameStartDoNotConsumeReplacement() {
        assertEquals(0L, PlaybackWire.transfer(1, 4, 3, true, true))
        assertEquals(1L, PlaybackWire.transfer(1, 4, 4, true, true))
        assertEquals(0L, PlaybackWire.transfer(2, 4, 4, false, true))
        assertEquals(1L, PlaybackWire.transfer(2, 4, 4, true, true))
        assertEquals(0L, PlaybackWire.transfer(3, 4, 4, true, false))
        assertEquals(0L, PlaybackWire.transfer(3, 4, 4, false, true))
        assertEquals(1L, PlaybackWire.transfer(3, 4, 4, true, true))
    }

    @Test fun renameReopensOnlyUnpinnedPreparingSource() {
        val p = RecordingPlaybackOwnership()
        assertEquals(PlaybackEffect.STOP, p.superseded(false))
        assertEquals(PlaybackEffect.START, p.superseded(true))
        p.replace()
        assertEquals(PlaybackEffect.START, p.superseded(false))
        assertEquals(PlaybackEffect.START, p.rename(pinned = false))
        assertEquals(PlaybackEffect.PUBLISH, p.rename(pinned = true))
        p.pause()
        assertEquals(PlaybackEffect.PAUSE, p.rename(pinned = false))
        assertEquals(PlaybackEffect.PAUSE, p.superseded(true))
        p.prepared(2000)
        assertEquals(PlaybackEffect.PUBLISH, p.rename(pinned = false))
    }

    @Test fun servicePublicationRevokesRetainedOrChangedKeysButNotMatchingPlayback() {
        val registry = RecordingScrubAuthorities()
        fun lease(retained: Boolean = false) = registry.acquire(RecordingScrubKey(8, 23, retained))
        val first = lease()
        repeat(1000) { registry.published(8, 23, true) }
        assertTrue(first.active)
        registry.published(8, 24, true)
        assertFalse(first.active)
        val second = lease()
        registry.published(9, 23, true)
        assertFalse(second.active)
        val third = lease()
        registry.published(8, 23, false)
        assertFalse(third.active)
        val retained = lease(retained = true)
        registry.published(8, 23, true)
        assertFalse(retained.active)
    }

    @Test fun scrubAdmissionExhaustsPreparedLiveAndRetainedModes() {
        for (flags in 0..63) for (duration in listOf(-1, 0, 1, Int.MAX_VALUE)) {
            fun bit(mask: Int) = flags and mask != 0
            val expected = when {
                !bit(1) || bit(4) || duration <= 0 -> 0
                bit(8) -> if (!bit(2)) 0 else if (bit(16) || bit(32)) 2 else 1
                bit(2) || bit(16) || bit(32) -> 0
                else -> 3
            }
            assertEquals(expected, PlaybackWire.scrub(duration, bit(1), bit(2), bit(4), bit(8), bit(16), bit(32)))
        }
    }
}
