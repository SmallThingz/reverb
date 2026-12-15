package app.smallthingz.reverb

import android.media.session.PlaybackState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingPlaybackPresentationTest {
    @Test fun preparationAndRevocationPreserveTheAudiblePhaseUntilPaused() {
        val owner = RecordingPlaybackOwnership()
        assertEquals(PlaybackState.STATE_PAUSED, owner.sessionState)
        owner.replace()
        assertEquals(PlaybackState.STATE_BUFFERING, owner.sessionState)
        owner.pauseCurrent()
        assertEquals(PlaybackState.STATE_PAUSED, owner.sessionState)
        owner.resume()
        owner.prepared(1000)
        owner.started()
        assertEquals(PlaybackState.STATE_PLAYING, owner.sessionState)
        owner.pauseCurrent()
        assertEquals(false, owner.wantsPlayback)
        assertEquals(PlaybackState.STATE_PLAYING, owner.sessionState)
        owner.paused()
        assertEquals(PlaybackState.STATE_PAUSED, owner.sessionState)
    }

    // Original presentation precedence, independent of the derived field.
    private fun checkProjection(owner: RecordingPlaybackOwnership) {
        val expected = when {
            owner.playing -> PlaybackState.STATE_PLAYING
            owner.wantsPlayback -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PAUSED
        }
        assertEquals(expected, owner.sessionState)
        assertEquals(owner.playing || owner.wantsPlayback, owner.sessionState != PlaybackState.STATE_PAUSED)
    }

    @Test fun everyOldFlagCombinationOverwritesEveryStalePhase() {
        val owner = RecordingPlaybackOwnership()
        val words = owner.seeks.transport
        for (bits in 0L..65535L) {
            words[0] = bits or Long.MIN_VALUE
            owner.discontinuity()
            checkProjection(owner)
            // The epoch event recomputes readiness and may drop inactive timers.
            assertEquals(bits and 511L, words[0] and 511L)
            assertEquals(Long.MIN_VALUE, words[0] and -65536L)
        }
    }

    @Test fun stalePhaseCannotChangeAnyEventEffectOrTransportWord() {
        val owner = RecordingPlaybackOwnership()
        val words = owner.seeks.transport
        val stale = LongArray(7)
        val flags = longArrayOf(0, 1, 3, 33, 65, 99, 4095, 8191)
        for (event in -1..40) for (seed in flags) for (option in listOf(false, true)) {
            words[0] = seed
            words[1] = 19
            words[2] = Long.MAX_VALUE
            words[3] = 42
            words[4] = Long.MAX_VALUE
            words[5] = 123
            words[6] = 1000
            words.copyInto(stale)
            stale[0] = stale[0] or (7L shl 13)
            val value = if (option) Long.MAX_VALUE else -1L
            val effect = PlaybackWire.step(words, event, value, option, 7)
            assertEquals(effect, PlaybackWire.step(stale, event, value, option, 7))
            assertArrayEquals(words, stale)
            checkProjection(owner)
        }
    }

    @Test fun invalidTransportIsNotProjectedOrMutated() {
        for (size in listOf(0, 6, 8)) {
            val words = LongArray(size) { -1L }
            val before = words.copyOf()
            assertEquals(Long.MAX_VALUE, PlaybackWire.step(words, PlaybackWire.REPLACE, 42))
            assertArrayEquals(before, words)
        }
    }
}
