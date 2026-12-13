package app.smallthingz.reverb

import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class BootPublicationTest {
    private class Fixture {
        val pending = ArrayDeque<() -> Unit>()
        val trace = mutableListOf<String>()
        var manual = false
        var read: () -> Boolean = { true }
        val published = mutableListOf<BootAutomaticNotice>()
        var automatic = true
        var during: (String) -> Unit = {}
        lateinit var session: BootResumeEvents
        lateinit var allowed: () -> Boolean
        val reported = mutableListOf<Exception>()
        fun log(s: String) { trace += s; during(s) }
        val controller = BootResumeNoticeController(
            enqueue = pending::addLast,
            readEnabled = { read() },
            deliveryAvailable = { log("manual?"); manual },
            post = { log("manual"); true },
            cancel = { log("cancel") },
            report = { reported += it; log("report") },
            automaticDeliveryAvailable = { log("auto?"); automatic },
            postAutomatic = { published += it; log("auto"); true },
            cancelAutomatic = { log("retire") },
            resume = { ok, events ->
                allowed = ok
                session = events
                log("visible")
                Closeable { log("close") }
            },
        )
        fun boot() {
            controller.onBoot { log("finished") }
            drain()
        }
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst()() }
    }

    @Test fun deniedDeliveryDoesNotVetoVisibleRouteOrRetry() = with(Fixture()) {
        automatic = false
        boot()
        session.attempting(42L)
        assertTrue(allowed())
        assertEquals(listOf("manual?", "visible", "finished", "auto?", "manual?"), trace)
        assertFalse(controller.needsCaptureProof)
    }

    @Test fun revokedDuringManualRemovalCannotReserveOrPost() = with(Fixture()) {
        manual = true
        boot()
        trace.clear()
        during = { if (it == "cancel") controller.dismissAutomaticStatus() }
        session.attempting(42L)
        drain()
        assertEquals(listOf("auto?", "cancel", "close", "retire"), trace)
        assertFalse(controller.needsCaptureProof)
        assertFalse(allowed())
    }

    @Test fun pendingThrowableDoesNotLoseProvisionalProofOrCallMoreEffects() = with(Fixture()) {
        boot()
        val fatal = AssertionError("after notify")
        trace.clear()
        during = { if (it == "auto") throw fatal }
        assertSame(fatal, assertThrows(AssertionError::class.java) { session.attempting(42L) })
        assertEquals(listOf("auto?", "auto"), trace)
        assertTrue(controller.needsCaptureProof)
    }

    @Test fun provisionalCleanupPreservesOriginalExceptionAndNeverSuppressesItself() {
        for (same in listOf(true, false)) with(Fixture()) {
            val primary = IllegalStateException("post")
            val cleanup = if (same) primary else IllegalStateException("retire")
            boot()
            trace.clear()
            during = {
                if (it == "auto") throw primary
                if (it == "retire") throw cleanup
            }
            session.attempting(42L)
            assertSame(primary, reported.single())
            assertEquals(listOf("auto?", "auto", "retire", "report"), trace)
            if (same) assertEquals(0, primary.suppressed.size)
            else assertSame(cleanup, primary.suppressed.single())
            assertTrue(controller.needsCaptureProof)
        }
    }

    @Test fun captureClaimDuringDurableReadOutranksItsStaleDisabledResult() = with(Fixture()) {
        boot()
        trace.clear()
        session.captureBindingAccepted()
        val claimed = BootAutomaticNotice.Failed(BootResumeFailure.AUDIO_INPUT, intentCleared = true)
        read = { assertTrue(controller.captureFailed(claimed)); false }
        session.ended(BootResumeFailure.TIMEOUT)
        assertTrue(trace.isEmpty())
        assertFalse(allowed())
        drain()
        assertEquals(listOf("close", "cancel", "auto?", "auto"), trace)
        assertSame(claimed, published.single())
    }

    @Test fun pendingReadErrorLeavesCurrentOwnerAndUnexpectedBypassesBrokenRead() = with(Fixture()) {
        boot()
        trace.clear()
        val fatal = AssertionError("read")
        read = { throw fatal }
        assertSame(fatal, assertThrows(AssertionError::class.java) { session.ended(BootResumeFailure.TIMEOUT) })
        assertTrue(trace.isEmpty())
        assertTrue(allowed())
        session.ended(BootResumeFailure.UNEXPECTED)
        session.ended(BootResumeFailure.TIMEOUT)
        drain()
        assertEquals(listOf("auto?", "auto"), trace)
        assertEquals(BootAutomaticNotice.Failed(BootResumeFailure.UNEXPECTED), published.single())
        assertFalse(allowed())
    }

    @Test fun staleOwnerAfterStatusRevocationCannotFinishOrPublishAgain() = with(Fixture()) {
        boot()
        trace.clear()
        read = { controller.dismissAutomaticStatus(); true }
        session.ended(BootResumeFailure.TIMEOUT)
        session.ended(BootResumeFailure.UNEXPECTED)
        drain()
        assertEquals(listOf("close", "retire"), trace)
        assertTrue(published.isEmpty())
    }

    @Test fun durableReadFailureReportsBeforeRevokingOnlyItsOwner() = with(Fixture()) {
        boot()
        trace.clear()
        val error = IllegalStateException("read")
        read = { throw error }
        session.ended(BootResumeFailure.TIMEOUT)
        session.ended(null)
        drain()
        assertSame(error, reported.single())
        assertEquals(listOf("report", "close"), trace)
        assertFalse(allowed())
    }
}
