package app.smallthingz.reverb

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferClearCancellationAdmissionTest {
    @Test fun admissionAndAllPublicationRowsMatchTheOriginalRules() {
        repeat(128) { bits ->
            fun bit(index: Int) = bits and (1 shl index) != 0
            val expected = !bit(0) && bit(1) && !bit(2) && bit(3) && !bit(4) && (!bit(5) || !bit(6))
            assertEquals(expected, ClearPlan.start(bit(0), bit(1), bit(2), bit(3), bit(4), bit(5), bit(6)))
        }
        for (flags in 0..15) for (event in 0..9) {
            val cancel = flags and 1 != 0
            val failure = flags and 2 != 0
            val closed = flags and 4 != 0
            val destroying = flags and 8 != 0
            val plan = ClearPlan.read(event, flags and 3, closed, destroying)
            if (event == ClearPlan.USER && (closed || destroying)) {
                assertEquals(0, plan)
                continue
            }
            val phase = when {
                event == ClearPlan.SAMPLE -> if (failure || (!cancel && destroying))
                    BufferClearPhase.FAILED else BufferClearPhase.CANCELLED
                event >= ClearPlan.USER || event <= 2 && cancel -> BufferClearPhase.CANCELLING
                else -> BufferClearPhase.entries[event]
            }
            assertEquals(phase, ClearPlan.phase(plan))
            assertEquals(event in 3..5, plan and ClearPlan.RELEASE != 0)
            assertEquals(event in 4..5, plan and ClearPlan.CANCEL_TILE != 0)
            assertEquals(event in 6..7 || event == 8 && !cancel && !failure, plan and ClearPlan.ACK != 0)
            if (event in 6..8) {
                assertEquals(true, plan and 8 != 0)
                assertEquals(failure || event == 7 || event == 8 && !cancel, plan and 16 != 0)
            }
        }
    }

    @Test fun platformEscalationCannotBeLostOrRewriteAnAlreadySampledResult() {
        val lock = Any()
        val operation = BufferClearOwner(43, lock)
        val worker = Executors.newSingleThreadExecutor()
        try {
            operation.request(ClearPlan.USER, false, false)
            val sampled = operation.cancellationTerminal {
                // The real worker has read both flags, but has not taken the publication lock.
                worker.submit { operation.request(ClearPlan.PLATFORM, true, true) }.get(5, TimeUnit.SECONDS)
                true
            }
            assertEquals(BufferClearPhase.CANCELLED, sampled)
            assertEquals(BufferClearPhase.CANCELLED, ClearPlan.phase(operation.publication(sampled)))
            assertEquals(BufferClearPhase.FAILED, operation.cancellationTerminal { false })
            assertEquals(0, operation.request(ClearPlan.TEARDOWN, true, true) and ClearPlan.ACK)
            assertTrue(operation.failureRequested)
        } finally { worker.shutdownNow() }
    }

    @Test fun competingCancellationCannotDowngradeFailureOrReportTeardownTwice() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(128) {
                val operation = BufferClearOwner(44, Any())
                val go = CountDownLatch(1)
                val user = pool.submit { go.await(); operation.request(ClearPlan.USER, false, false) }
                val system = pool.submit { go.await(); operation.request(ClearPlan.PLATFORM, false, false) }
                go.countDown()
                user.get(5, TimeUnit.SECONDS)
                system.get(5, TimeUnit.SECONDS)
                assertTrue(operation.cancelRequested)
                assertTrue(operation.failureRequested)
                assertEquals(BufferClearPhase.FAILED, operation.cancellationTerminal { false })
            }
            val owner = BufferClearOwner(45, Any())
            assertTrue(owner.request(ClearPlan.TEARDOWN, true, true) and ClearPlan.ACK != 0)
            assertEquals(0, owner.request(ClearPlan.TEARDOWN, true, true) and ClearPlan.ACK)
        } finally { pool.shutdownNow() }
    }

    @Test
    fun cancelReturnsWhileDurableStepHoldsIntentLockAndPreventsNextStep() {
        assertEquals(BufferClearPhase.CANCELLED, cancelDuringDurableStep())
    }

    @Test
    fun cancellationDoesNotRelabelAnAlreadyFinishingLastChunk() {
        assertEquals(BufferClearPhase.COMPLETED, cancelDuringDurableStep(lastChunk = true))
    }

    @Test
    fun inFlightStorageFailureRemainsFailedAfterAcceptedUserCancel() {
        assertEquals(BufferClearPhase.FAILED, cancelDuringDurableStep(failStep = true))
    }

    @Test
    fun staleOperationIdCannotCancelItsReplacement() {
        val owner = ClearOwner()
        val old = owner.start(1L)
        owner.finish(old, BufferClearPhase.COMPLETED)
        val replacement = owner.start(2L)

        assertFalse(owner.cancel(old.id))
        assertFalse(old.cancelRequested)
        assertFalse(replacement.cancelRequested)
        assertEquals(BufferClearPhase.RUNNING, owner.phase)
        assertTrue(owner.cancel(replacement.id))
        assertTrue(replacement.cancelRequested)
    }

    @Test
    fun completedAndAbsentOwnersRejectCancellationWithoutChangingTerminalState() {
        val owner = ClearOwner()
        assertFalse(owner.cancel(1L))
        val operation = owner.start(1L)
        owner.finish(operation, BufferClearPhase.COMPLETED)

        assertFalse(owner.cancel(operation.id))
        assertFalse(operation.cancelRequested)
        assertEquals(BufferClearPhase.COMPLETED, owner.phase)
    }

    @Test
    fun closedAdmissionRejectsCancelBeforeDestroyCanAcquireIntentLock() {
        val owner = ClearOwner()
        val operation = owner.start(1L)
        // Service teardown closes this short lock before waiting for its intent/storage lock.
        owner.closeAdmission()

        assertFalse(owner.cancel(operation.id))
        assertFalse(operation.cancelRequested)
        assertEquals(BufferClearPhase.RUNNING, owner.phase)
        assertTrue(bufferClearTeardownBeginsFailure(
            cancelRequested = operation.cancelRequested,
            failureAlreadyRequested = false,
        ))
    }

    @Test
    fun userCancelAcceptedBeforeTeardownKeepsItsNeutralTerminal() {
        val owner = ClearOwner()
        val operation = owner.start(1L)
        assertTrue(owner.cancel(operation.id))
        owner.closeAdmission()

        assertFalse(owner.cancel(operation.id))
        assertFalse(bufferClearTeardownBeginsFailure(
            cancelRequested = operation.cancelRequested,
            failureAlreadyRequested = false,
        ))
        assertEquals(BufferClearPhase.CANCELLED, bufferClearCancellationTerminal(
            reportFailure = false,
            cancelRequested = operation.cancelRequested,
            serviceDestroying = true,
        ))
    }

    @Test
    fun lateProgressCannotUndoCancellingButFinalCompletionStillWins() {
        val owner = ClearOwner()
        val operation = owner.start(1L)
        val earlierSample = BufferClearPhase.RUNNING

        assertTrue(owner.cancel(operation.id))
        owner.publishProgress(operation, earlierSample)
        assertEquals(BufferClearPhase.CANCELLING, owner.phase)
        owner.finish(operation, BufferClearPhase.COMPLETED)
        owner.publishProgress(operation, earlierSample)
        assertEquals(BufferClearPhase.COMPLETED, owner.phase)
        assertFalse(owner.cancel(operation.id))
    }

    /**
     * Uses the production cancellation-admission and continuation policies with a real worker-held
     * intent lock. The latch represents a current checksum/fsync step; no timeout releases it.
     * Cancellation must complete before the test releases that step, without interrupting it.
     */
    private fun cancelDuringDurableStep(
        lastChunk: Boolean = false,
        failStep: Boolean = false,
    ): BufferClearPhase {
        val owner = ClearOwner()
        val operation = owner.start(1L)
        val intentLock = Any()
        val stepEntered = CountDownLatch(1)
        val releaseStep = CountDownLatch(1)
        val finishedDurableSteps = AtomicInteger()
        val attemptedSteps = AtomicInteger()
        val interrupted = AtomicBoolean(false)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val worker = threads.submit(Callable {
                val terminal = try {
                    synchronized(intentLock) {
                        check(mayContinue(operation))
                        attemptedSteps.incrementAndGet()
                        stepEntered.countDown()
                        try {
                            releaseStep.await()
                        } catch (error: InterruptedException) {
                            interrupted.set(true)
                            throw error
                        }
                        if (failStep) throw IOException("in-flight durability step failed")
                        finishedDurableSteps.incrementAndGet()
                    }
                    // A sample captured before Cancel is deliberately published late.
                    owner.publishProgress(operation, BufferClearPhase.RUNNING)
                    if (lastChunk) {
                        BufferClearPhase.COMPLETED
                    } else {
                        synchronized(intentLock) {
                            if (mayContinue(operation)) attemptedSteps.incrementAndGet()
                        }
                        operation.cancellationTerminal { false }
                    }
                } catch (_: IOException) {
                    bufferClearTerminalAfterStepFailure()
                }
                owner.finish(operation, terminal)
                terminal
            })
            assertTrue("worker must enter the current durable step", stepEntered.await(5, TimeUnit.SECONDS))
            val cancel = threads.submit(Callable { owner.cancel(operation.id) })

            // The worker still owns intentLock. A cancellation path using it times out here.
            assertTrue(cancel.get(5, TimeUnit.SECONDS))
            assertEquals(1L, releaseStep.count)
            assertEquals(0, finishedDurableSteps.get())
            assertFalse(worker.isDone)
            assertTrue(operation.cancelRequested)
            assertEquals(BufferClearPhase.CANCELLING, owner.phase)
            assertFalse(interrupted.get())

            releaseStep.countDown()
            val terminal = worker.get(5, TimeUnit.SECONDS)
            assertEquals(if (failStep) 0 else 1, finishedDurableSteps.get())
            assertEquals("no later chunk may start after accepted Cancel", 1, attemptedSteps.get())
            assertEquals(terminal, owner.phase)
            assertFalse(owner.cancel(operation.id))
            assertFalse(interrupted.get())
            return terminal
        } finally {
            // Always let the admitted step settle, including if an assertion failed.
            releaseStep.countDown()
            threads.shutdown()
            assertTrue("owned workers must terminate", threads.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun mayContinue(operation: Operation): Boolean = bufferClearCanContinue(
        cancelRequested = operation.cancelRequested,
        serviceDestroying = false,
        requestedBuffer = ReverbService.BufferSlot.LOOPING,
        activeBuffer = ReverbService.BufferSlot.ONE_SHOT,
        listeningIntentEnabled = true,
        acceptedGeneration = 7L,
        currentGeneration = 7L,
    )

    private class Operation(id: Long, lock: Any) : BufferClearOwner(id, lock)

    /** Injects the same short ownership monitor used by the Service, separate from worker storage. */
    private class ClearOwner {
        private val admissionLock = Any()
        private var closed = false
        private var active: Operation? = null
        @Volatile var phase: BufferClearPhase? = null
            private set

        fun start(id: Long): Operation = synchronized(admissionLock) {
            check(active == null && !closed)
            Operation(id, admissionLock).also {
                active = it
                phase = BufferClearPhase.RUNNING
            }
        }

        fun cancel(id: Long): Boolean = synchronized(admissionLock) {
            val owner = active?.takeIf { it.id == id } ?: return@synchronized false
            val plan = owner.request(ClearPlan.USER, closed, false)
            if (plan == 0) return@synchronized false
            phase = ClearPlan.phase(plan)
            plan and ClearPlan.ACK != 0
        }

        fun closeAdmission() = synchronized(admissionLock) { closed = true }

        fun publishProgress(operation: Operation, sample: BufferClearPhase) = synchronized(admissionLock) {
            if (active === operation) {
                phase = ClearPlan.phase(operation.publication(sample))
            }
        }

        fun finish(operation: Operation, terminal: BufferClearPhase) = synchronized(admissionLock) {
            if (active === operation) {
                val plan = operation.publication(terminal)
                phase = ClearPlan.phase(plan)
                if (plan and ClearPlan.RELEASE != 0) active = null
            }
        }
    }
}
