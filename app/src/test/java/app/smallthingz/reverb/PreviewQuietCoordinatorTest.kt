package app.smallthingz.reverb

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PreviewQuietCoordinatorTest {
    @Test fun aForeignIssuerCannotSettleOrRevokeAnotherTrack() = runBlocking {
        val owner = PreviewQuietCoordinator()
        val other = PreviewQuietCoordinator()
        val first = owner.register()
        val foreign = other.register()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { owner.awaitQuiet() }
        owner.failed(foreign)
        owner.quiet(foreign)
        assertEquals(1, owner.retiringCount())
        assertFalse(waiting.isCompleted)
        owner.quiet(first)
        assertTrue(waiting.await())
        val second = owner.register()
        owner.failed(first)
        owner.quiet(first)
        assertEquals(1, owner.retiringCount())
        owner.quiet(second)
        assertTrue(owner.awaitQuiet())
        other.failed(foreign)
        assertFalse(other.awaitQuiet())
        other.quiet(foreign)
        assertTrue(other.awaitQuiet())
    }

    @Test fun eachUnsafeTrackNeedsItsOwnProofEvenWhileOthersRemainPending() = runBlocking {
        val owner = PreviewQuietCoordinator()
        val first = owner.register()
        val second = owner.register()
        owner.failed(first)
        owner.failed(first)
        owner.failed(second)
        val third = owner.register()
        assertFalse(owner.awaitQuiet())
        owner.quiet(first)
        owner.quiet(first)
        assertFalse(owner.awaitQuiet())
        owner.quiet(second)
        val waiting = async(Dispatchers.Unconfined) { owner.awaitQuiet() }
        assertFalse(waiting.isCompleted)
        owner.quiet(third)
        assertTrue(waiting.await())
        assertEquals(0, owner.retiringCount())
    }

    @Test fun detachedWaitersKeepTheirVerdictAcrossInlineRecoveryAndNewRetirement() = runBlocking {
        val owner = PreviewQuietCoordinator()
        val ticket = owner.register()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val events = mutableListOf<String>()
            val first = async(Dispatchers.Unconfined) {
                events += "first: ${owner.awaitQuiet()}"
                worker.submit { owner.quiet(ticket) }.get(5, TimeUnit.SECONDS)
                assertTrue(owner.awaitQuiet())
                owner.register()
            }
            val second = async(Dispatchers.Unconfined) { events += "second: ${owner.awaitQuiet()}" }
            owner.failed(ticket)
            val replacement = first.await()
            second.await()
            assertEquals(listOf("first: false", "second: false"), events)
            assertEquals(1, owner.retiringCount())
            owner.quiet(replacement)
            assertTrue(owner.awaitQuiet())
        } finally {
            worker.shutdownNow()
        }
    }
}
