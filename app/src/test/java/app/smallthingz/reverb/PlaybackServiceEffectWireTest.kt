package app.smallthingz.reverb

import app.smallthingz.reverb.PlaybackWire.ServiceEffect
import app.smallthingz.reverb.PlaybackWire.ServiceEffect.*
import app.smallthingz.reverb.PlaybackWire.ServiceEvent.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackServiceEffectWireTest {
    @Test fun stalePromotingStartDoesNotCancelTheNewerTicket() {
        val trace = mutableListOf<ServiceEffect>()
        PlaybackWire.service(DELIVERY.ordinal, false) { op ->
            when (ServiceEffect.entries[op].also(trace::add)) {
                HAS_TICKET -> 1
                SUPERSEDED -> PlaybackEffect.PAUSE.toInt()
                else -> 0
            }
        }
        assertEquals(listOf(TAKE_START, HAS_TICKET, SUPERSEDED, FOREGROUND, PAUSE_CURRENT), trace)
    }

    @Test fun failedForegroundCannotOpenProviderOrPublishANewNotice() {
        val trace = mutableListOf<ServiceEffect>()
        val failure = SecurityException("Cannot promote playback")
        assertSame(failure, assertThrows(SecurityException::class.java) {
            PlaybackWire.service(START.ordinal, true) { op ->
                if (ServiceEffect.entries[op].also(trace::add) == FOREGROUND) throw failure
                0
            }
        })
        assertEquals(FOREGROUND, trace.last())
        assertTrue(trace.indexOf(DETACH_MEDIA) < trace.indexOf(RELEASE_PLAYER))
        assertTrue(trace.indexOf(OPEN_SESSION) in 1 until trace.indexOf(FOREGROUND))
        assertFalse(trace.contains(PUBLISH))
        assertFalse(trace.contains(OPEN_SOURCE))
    }

    @Test fun retainedOwnerSurvivesReentrantReleaseFromExactCallback() {
        val trace = mutableListOf<ServiceEffect>()
        PlaybackWire.service(FINISH.ordinal, true) { op ->
            if (ServiceEffect.entries[op].also(trace::add) == PUBLISH_TERMINAL) {
                PlaybackWire.service(DELIVERY.ordinal, false) { nested ->
                    trace.add(ServiceEffect.entries[nested])
                    if (nested == ACTIVE.ordinal) 1 else 0
                }
            }
            if (op == PENDING_START.ordinal) 1 else 0
        }
        assertEquals(RETAIN, trace.first())
        assertEquals(PENDING_START, trace.last())
        assertFalse(trace.contains(STOP_SERVICE))
        assertTrue(trace.indexOf(FINISHED) < trace.indexOf(PUBLISH_TERMINAL))
        assertTrue(trace.indexOf(PUBLISH_TERMINAL) < trace.indexOf(CLOSE_SESSION))
    }
}
