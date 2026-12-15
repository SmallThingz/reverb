package app.smallthingz.reverb

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class ScrubLeaseEffectTest {
    @Test fun revokeInvalidatesBeforeRetireAndRequestsQuietOutsideItsMonitor() {
        val authority = RecordingScrubAuthority(RecordingScrubKey(3, 6))
        val executor = Executors.newSingleThreadExecutor()
        val trace = mutableListOf<String>()
        try {
            val handle = object : RecordingScrubQuietHandle {
                override fun retire() {
                    assertFalse(authority.active)
                    assertTrue(authority.playbackSuspended)
                    trace.add("retire")
                }
                override fun requestQuiet() {
                    executor.submit {
                        authority.acknowledgePlaybackSuspended()
                    }.get(5, SECONDS) // Would time out if the caller held the authority monitor.
                    trace.add("quiet")
                }
            }
            assertTrue(authority.attach(handle))
            authority.acknowledgePlaybackSuspended()
            authority.revoke()
            authority.revoke()
            assertEquals(listOf("retire", "quiet"), trace)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun retireFailureStaysPrimaryAndCannotReactivateOrDispatchQuiet() {
        val authority = RecordingScrubAuthority(RecordingScrubKey(1, 1))
        val failure = IllegalStateException("retire threw")
        val handle = object : RecordingScrubQuietHandle {
            override fun retire() { throw failure }
            override fun requestQuiet() { error("Cannot quiet after a thrown retirement") }
        }
        assertTrue(authority.attach(handle))
        assertSame(failure, assertThrows(IllegalStateException::class.java) { authority.revoke() })
        authority.acknowledgePlaybackSuspended()
        assertFalse(authority.playbackSuspended)
        assertFalse(authority.active)
        authority.revoke()
    }
}
