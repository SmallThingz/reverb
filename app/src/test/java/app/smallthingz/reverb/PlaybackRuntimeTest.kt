package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class PlaybackRuntimeTest {
    @Test fun replacementClearsQueuedTargetsAndStaleCompletionsCannotDriveNewPlayback() {
        val owner = RecordingPlaybackOwnership()
        val old = owner.replace()
        assertEquals(5, owner.seeks.request(5, true))
        for (target in 6..300) assertNull(owner.seeks.request(target, true))
        owner.pause()
        assertEquals(300, owner.seeks.completed())
        assertTrue(owner.seeks.pending)
        assertFalse(owner.seeks.resume)
        owner.retire()
        assertFalse(owner.seeks.pending)
        assertNull(owner.seeks.completed())
        val current = owner.replace()
        assertEquals(120, owner.seeks.request(120, true))
        assertNull(owner.seeks.request(60, true))
        if (owner.current(old)) fail("Stale completion accepted")
        assertTrue(owner.current(current))
        assertEquals(60, owner.seeks.completed())
        assertNull(owner.seeks.completed())
        assertFalse(owner.seeks.pending)
        assertTrue(owner.seeks.resume)
    }

    @Test fun queuedSeekNeverConfusesAnIntTargetWithTheNoTargetSignal() {
        val seeks = InlinePlaybackSeekQueue()
        for (n in listOf(Int.MAX_VALUE, 0, -1, Int.MIN_VALUE)) {
            assertEquals(n, seeks.request(n, false))
            assertNull(seeks.request(n, true))
            assertEquals(n, seeks.completed())
            seeks.cancel()
            assertNull(seeks.completed())
            assertFalse(seeks.resume)
        }
    }

    @Test fun replacingAnIdenticalNotificationDoesNotRevokeVerifiedDelivery() {
        val route = RecordingPlaybackRoute()
        val request = RecordingPlaybackRequest("a", "song", RecordingStorageType.FILE, "revision")
        assertTrue(route.submit(request))
        val proof = route.proofGeneration
        route.verified(request.token, proof)
        assertFalse(route.submit(request.copy(recordingId = "different")))
        assertEquals(proof, route.proofGeneration)
        assertSame(request, route.takeIfReady(true))
        assertTrue(route.submit(request))
        route.verified(request.token, proof)
        assertNull(route.takeIfReady(true))
        assertEquals(proof + 2, route.proofGeneration)
    }
}
