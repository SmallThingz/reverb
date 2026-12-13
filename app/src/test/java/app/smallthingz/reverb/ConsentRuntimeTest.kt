package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class ConsentRuntimeTest {
    @Test fun noQueuedFactoryOrSecondTerminalCallbackWhileJournalSettles() {
        val queue = RecordingDeletionConsentState<String> { it }
        queue.offer("a")
        queue.offer("b")
        assertEquals("a", queue.claim())
        assertNotNull(queue.createRequest("a") { Unit })
        assertTrue(queue.publishPrompt("a", "first"))
        assertEquals("first", queue.claimPrompt())
        assertEquals("a", queue.finish("first"))
        assertFalse(queue.beginSettlement("b"))
        assertTrue(queue.beginSettlement("a"))
        assertFalse(queue.beginSettlement("a"))
        assertTrue(queue.anyRequest { it == "a" })
        assertNull(queue.removeQueued("a"))
        assertFalse(queue.contains("first"))
        assertNull(queue.finish("first"))
        assertFalse(queue.continueBatch("a"))
        assertNull(queue.claim())
        assertNull(queue.createRequest("b") { error("second factory") })
        assertNull(queue.complete("b"))
        assertEquals("a", queue.complete("a"))
        assertEquals("b", queue.claim())
        assertFalse(queue.beginSettlement("a"))
        assertNull(queue.finish("first"))
        assertEquals("b", queue.complete("b"))
    }

    @Test fun cancelAcrossFactoryCannotPublishLateSenderOrDisplaceReplacement() {
        val queue = RecordingDeletionConsentState<String> { it }
        queue.offer("a")
        queue.offer("b")
        assertEquals("a", queue.claim())
        assertNotNull(queue.createRequest("a") {
            assertTrue(queue.beginSettlement("a"))
            assertEquals("a", queue.complete("a"))
            assertEquals("b", queue.claim())
        })
        assertFalse(queue.publishPrompt("a", "stale"))
        assertNull(queue.claimPrompt())
        assertTrue(queue.beginSettlement("b"))
        assertFalse(queue.publishPrompt("b", "out-of-order"))
        assertEquals("b", queue.complete("b"))
    }

    @Test fun noMismatchedTokenCanAdvanceAnyPhase() {
        for (phase in -1..7) for (event in -1..9) {
            assertEquals(-1, ConsentWire.advance(phase, event, false))
            if (phase !in 0..6 || event !in 0..8) assertEquals(-1, ConsentWire.advance(phase, event, true))
        }
    }
}
