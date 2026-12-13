package app.smallthingz.reverb

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class SampleTransportTest {
    @Test fun onlyOneOfConcurrentReleaseAndTapMayWakeOrChangeTheMode() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(256) {
                val ready = CountDownLatch(1)
                val sample = SilenceSampleRequest(held = true, startedAtNanos = 0)
                val wakes = AtomicInteger()
                sample.setControlWakeup { wakes.incrementAndGet() }
                val lift = pool.submit { ready.await(); sample.finishHold(100) }
                val tap = pool.submit { ready.await(); sample.useTimedSample() }
                ready.countDown()
                lift.get(5, TimeUnit.SECONDS)
                tap.get(5, TimeUnit.SECONDS)
                sample.useTimedSample()
                sample.finishHold(500)
                assertEquals(1, wakes.get())
                sample.processPendingControl()
                assertEquals(!sample.running(), sample.state.value.tooShort)
                assertEquals(sample.running(), !sample.state.value.held)
            }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun onlyUsableAudioExtendsTheDeadlineAndAnAdmittedRecorderCannotBeReplaced() {
        val request = SilenceSampleRequest(held = true, startedAtNanos = 0)
        fun read(start: Long?, end: Long) = request.acceptCaptured(
            ByteArray(16), 0, 16, 8_000, 1, PcmSampleFormat.PCM_16, start, end)
        read(null, 0)
        assertTrue(request.captureTimingUnavailable())
        read(-1_000_000, 0)
        read(null, 1)
        assertFalse(request.captureTimingUnavailable())
        assertEquals(3_000_000_000L, request.deadlineNanos.value)
        request.deferCompletionUntilRecorderCleanup()
        read(0, 1_000_000)
        assertEquals(60_000_000_000L, request.deadlineNanos.value)
        assertThrows(IllegalStateException::class.java) { request.deferCompletionUntilRecorderCleanup() }
        request.useTimedSample()
        assertEquals(10_000_000_000L, request.deadlineNanos.value)
        request.cancel()
        request.fail("cleanup")
        request.completeRecorderCleanup()
        assertTrue(request.state.value.cancelled)
        assertFalse(request.awaitingResult())
        assertNull(request.state.value.error)
    }
}
