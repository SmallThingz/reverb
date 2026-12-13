package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class PlaybackClockRuntimeTest {
    private fun selected(position: Int = 0) = RecordingPlaybackOwnership().apply {
        select(position, Long.MAX_VALUE)
        replace()
        discontinuity()
    }

    @Test fun onlyPreparedUnblockedPlayingTimeAdvances() {
        val p = selected(-50)
        assertEquals(Int.MAX_VALUE, p.duration)
        assertEquals(0, p.position)
        assertFalse(p.ready)
        assertEquals(PlaybackEffect.PUBLISH, p.requestPlay())
        assertEquals(PlaybackEffect.RESUME, p.prepared(300))
        assertTrue(p.ready)
        assertEquals(PlaybackEffect.START, p.requestPlay())
        p.awaitQuiet()
        assertFalse(p.ready)
        assertEquals(PlaybackEffect.START, p.afterQuiet())
        p.clearQuiet()
        p.started()
        assertTrue(p.advancing)
        p.observed(500)
        assertEquals(300, p.position)
        assertEquals(PlaybackEffect.REWIND, p.requestPlay())
        p.seeks.request(0, true)
        assertFalse(p.advancing)
        assertTrue(p.ready)
        assertEquals(PlaybackEffect.PUBLISH, p.requestPlay())
        assertNull(p.seeks.completed())
        assertEquals(PlaybackEffect.RESUME, p.settled(-10))
        assertFalse(p.seeks.resume)
        assertEquals(0, p.position)
        assertTrue(p.advancing)
        assertEquals(1L, p.clockEpoch)
    }

    @Test fun preparationAndEofNeverReviveSupersededPlayback() {
        val p = selected(81)
        p.beginExternalCommand()
        assertEquals(PlaybackEffect.RESTORE, p.prepared(50))
        assertEquals(50, p.position)
        assertFalse(p.ready)
        assertEquals(PlaybackEffect.IGNORE, p.requestPlay())
        assertEquals(PlaybackEffect.IGNORE, p.afterQuiet())
        p.delivered()
        assertTrue(p.ready)
        p.started()
        p.beginExternalCommand()
        assertEquals(PlaybackEffect.PUBLISH, p.completed(scrub = true))
        assertFalse(p.playing)
        assertEquals(1L, p.clockEpoch)
        p.pause()
        assertEquals(PlaybackEffect.IGNORE, p.afterQuiet())
        assertTrue(p.ready)
        p.retire()
        p.detached()
        p.finished()
        assertFalse(p.ready)
        assertEquals(0, p.position)
        assertEquals(0, p.duration)
    }

    @Test fun naturalEofPreservesTheScrubLeaseButRevokesTransportResume() {
        val p = selected()
        p.prepared(5000)
        p.started()
        val revision = p.transportIntentRevision
        assertEquals(PlaybackEffect.HOLD, p.completed(scrub = true))
        assertEquals(5000, p.position)
        assertEquals(2L, p.clockEpoch)
        assertFalse(p.advancing)
        assertFalse(p.wantsPlayback)
        assertTrue(p.currentGesture(p.generation, revision))
        assertEquals(PlaybackEffect.HOLD, p.handoff(hasPlayer = true, resume = true))
        assertEquals(PlaybackEffect.REARM, p.idle(scrub = true))
        p.pause()
        assertFalse(p.currentGesture(p.generation, revision))
        assertEquals(PlaybackEffect.RETAIN, p.idle(scrub = false))
    }

    @Test fun pausedPendingSeekRetainsLatestTargetAndProviderTimeoutIsQuiet() {
        val p = selected(100)
        assertEquals(PlaybackEffect.FAIL, p.expired(false))
        assertEquals(PlaybackEffect.STOP, p.expired(true))
        assertEquals(PlaybackEffect.SEEK, p.prepared(1000))
        p.seekTo(Int.MAX_VALUE)
        assertEquals(1000, p.seeks.request(p.position, true))
        assertEquals(PlaybackEffect.HOLD, p.handoff(hasPlayer = true, resume = false))
        assertFalse(p.seeks.resume)
        p.paused()
        assertEquals(1000, p.position)
        assertNull(p.seeks.completed())
        assertEquals(PlaybackEffect.PUBLISH, p.settled(900))
        assertEquals(PlaybackEffect.RETAIN, p.expired(true))
        assertEquals(PlaybackEffect.RETAIN, p.expired(false))
        p.retire()
        assertEquals(PlaybackEffect.IGNORE, p.idle(false))
    }
}
