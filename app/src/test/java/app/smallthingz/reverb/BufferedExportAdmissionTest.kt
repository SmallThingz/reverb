package app.smallthingz.reverb

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class BufferedExportAdmissionTest {
    @Test fun modeledRefusalThrowsThroughPostingAndDeliversOneTerminalWithoutAcquiring() {
        for (admission in listOf(CaptureControlMailbox.Admission.BUSY, CaptureControlMailbox.Admission.FULL,
                CaptureControlMailbox.Admission.CLOSED)) {
            val failures = mutableListOf<Exception>()
            val work = work(failures)
            val refusal = capturePreparationAdmissionFailure(admission)
            work.queuePreparation { throw refusal }
            runWorker(work)
            work.rejectQueuedPreparation(RejectedExecutionException("late duplicate"))
            runWorker(work)
            assertEquals(listOf(refusal), failures)
            assertTrue(refusal is OptionalCaptureAdmissionRefusedException)
            assertEquals(admission, (refusal as OptionalCaptureAdmissionRefusedException).admission)
            assertTrue(refusal.message.orEmpty().contains("try saving again", ignoreCase = true))
            assertFalse(unexpectedRecordingOperationFailure(refusal))
        }
    }

    @Test fun firstFailureSurvivesSynchronousFallbackAndLateRejection() {
        for (first in listOf(capturePreparationAdmissionFailure(CaptureControlMailbox.Admission.BUSY),
                RejectedExecutionException("real dispatcher failure"))) {
            val failures = mutableListOf<Exception>()
            val work = work(failures)
            work.queuePreparation {
                work.rejectQueuedPreparation(first)
                false // A second generic fallback must not replace the original classification.
            }
            work.rejectQueuedPreparation(IOException("duplicate before worker consumes failure"))
            runWorker(work)
            assertEquals(1, failures.size)
            assertSame(first, failures.single())
            assertEquals(first !is OptionalCaptureAdmissionRefusedException,
                unexpectedRecordingOperationFailure(failures.single()))
        }
    }

    @Test fun acceptedAsyncDispatchRejectionAndSynchronousDispatchFailureRemainUnexpected() {
        for (accepted in listOf(false, true)) {
            val failures = mutableListOf<Exception>()
            val work = work(failures)
            val failure = capturePreparationAdmissionFailure(CaptureControlMailbox.Admission.DISPATCH_FAILED)
            work.queuePreparation { if (accepted) true else throw failure }
            if (accepted) work.rejectQueuedPreparation(failure)
            runWorker(work)
            assertEquals(listOf(failure), failures)
            assertTrue(unexpectedRecordingOperationFailure(failure))
        }
    }

    // Defensive helper contracts: the real capture mailbox never dispatch-rejects a
    // RUNNING/FINISHED preparation. These injected calls are not Service schedules.
    @Test fun syntheticRejectionDuringAcquireRetiresLateLeaseWithoutSecondTerminal() {
        val acquiring = CountDownLatch(1)
        val finishAcquire = CountDownLatch(1)
        val closes = AtomicInteger()
        val failures = mutableListOf<Exception>()
        val cleanupFailures = mutableListOf<Exception>()
        val dispatchFailure = RejectedExecutionException("dispatcher lost accepted preparation")
        val closeFailure = IOException("late lease close failed")
        val lease = Closeable { closes.incrementAndGet(); throw closeFailure }
        val work = createBufferedExportWork(
            started = AtomicBoolean(), beforeAcquire = {},
            acquire = {
                acquiring.countDown()
                check(finishAcquire.await(5, TimeUnit.SECONDS))
                lease
            },
            releaseUnclaimed = { error("Late lease was published to an already-retired worker") },
            onReleaseFailure = { cleanupFailures.add(it) }, onEmpty = { error("Rejection became empty") },
            onFailure = { failures.add(it) }, export = { _, _ -> error("Rejected lease exported") },
        )
        var preparation: Runnable? = null
        withWorkers(work, threads = 2, unblock = { finishAcquire.countDown() }) { workers ->
            work.queuePreparation { preparation = it; true }
            val preparing = workers.submit(requireNotNull(preparation))
            assertTrue(acquiring.await(5, TimeUnit.SECONDS))
            work.rejectQueuedPreparation(dispatchFailure)
            workers.await(workers.submit(work.task))
            workers.await(work.task)
            assertEquals(listOf(dispatchFailure), failures)
            assertEquals(0, closes.get())
            // Worker retirement wins before acquisition returns. The preparation owner
            // must close its late lease itself, including a reported close failure.
            finishAcquire.countDown()
            workers.await(preparing)
            work.rejectQueuedPreparation(IOException("duplicate rejection"))
            workers.await(workers.submit(work.task))
            assertEquals(listOf(dispatchFailure), failures)
            assertEquals(listOf(closeFailure), cleanupFailures)
            assertEquals(1, closes.get())
        }
    }

    @Test fun syntheticPreparedRejectionClosesOnceEvenWhenTerminalCallbackThrows() {
        val failures = mutableListOf<Exception>()
        val cleanupFailures = mutableListOf<Exception>()
        val closes = AtomicInteger()
        val unclaimed = AtomicInteger()
        val dispatchFailure = RejectedExecutionException("prepared export rejected")
        val callbackFailure = IOException("terminal receiver threw")
        val closeFailure = IOException("unclaimed lease close failed")
        val lease = Closeable { closes.incrementAndGet(); throw closeFailure }
        val work = createBufferedExportWork(
            started = AtomicBoolean(), beforeAcquire = {}, acquire = { lease },
            releaseUnclaimed = { assertSame(lease, it); unclaimed.incrementAndGet(); it.close() },
            onReleaseFailure = { cleanupFailures.add(it) }, onEmpty = { error("Rejection became empty") },
            onFailure = { failures.add(it); throw callbackFailure },
            export = { _, _ -> error("Rejected prepared lease exported") },
        )
        withWorkers(work) { workers ->
            work.queuePreparation { it.run(); true }
            work.rejectQueuedPreparation(dispatchFailure)
            workers.await(workers.submit(work.task))
            val failure = assertThrows(ExecutionException::class.java) { workers.await(work.task) }
            assertSame(callbackFailure, failure.cause)
            work.rejectQueuedPreparation(IOException("duplicate after terminal"))
            workers.await(workers.submit(work.task))
            assertEquals(listOf(dispatchFailure), failures)
            assertEquals(listOf(closeFailure), cleanupFailures)
            assertEquals(1, closes.get())
            assertEquals(1, unclaimed.get())
        }
    }

    @Test fun syntheticLateRejectionCannotRevokeLeaseAlreadyClaimedByExport() {
        val exporting = CountDownLatch(1)
        val finishExport = CountDownLatch(1)
        val closes = AtomicInteger()
        val successes = AtomicInteger()
        val lease = Closeable { closes.incrementAndGet(); Unit }
        val work = createBufferedExportWork(
            started = AtomicBoolean(), beforeAcquire = {}, acquire = { lease },
            releaseUnclaimed = { error("Claimed lease returned to preparation owner") },
            onReleaseFailure = { throw it }, onEmpty = { error("Claimed lease became empty") },
            onFailure = { throw AssertionError("Late rejection replaced running export", it) },
            export = { owned, close ->
                assertSame(lease, owned)
                exporting.countDown()
                check(finishExport.await(5, TimeUnit.SECONDS))
                close(); close()
                successes.incrementAndGet()
            },
        )
        withWorkers(work, unblock = { finishExport.countDown() }) { workers ->
            work.queuePreparation { it.run(); true }
            val running = workers.submit(work.task)
            assertTrue(exporting.await(5, TimeUnit.SECONDS))
            work.rejectQueuedPreparation(RejectedExecutionException("too late to revoke"))
            assertEquals(0, closes.get())
            finishExport.countDown()
            workers.await(running)
            workers.await(work.task)
            assertEquals(1, successes.get())
            assertEquals(1, closes.get())
        }
    }

    @Test fun everyBufferedStateAndEventPreservesFirstErrorAndSingleOwner() {
        for (phase in 0..5) for (event in 0..5) {
            val word = SavePolicy.buffered(phase, event)
            val claimed = phase == 5
            val retired = phase == 4 || claimed
            val prepared = phase == 1 || phase == 3
            val failed = phase == 2 || phase == 3
            val next = when {
                claimed && event == 5 -> 4
                retired -> phase
                event == 4 -> 4
                event == 3 && !failed -> 5
                event == 1 && !prepared -> phase + 1
                event == 2 && !failed -> phase + 2
                else -> phase
            }
            val effect = when (event) {
                0, 1 -> if (retired) 0 else 1
                2 -> if (retired || failed) 0 else 1
                3 -> if (retired) 4 else if (failed) 3 else 2
                4 -> if (prepared) 2 else 0
                else -> if (claimed) 2 else 0
            }
            assertEquals(next, word and 7)
            assertEquals(effect, word ushr 3)
        }
    }

    @Test fun cancellationAndDuplicateWorkerCloseDoNotWaitBehindLeaseCleanup() {
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val unclaimed = AtomicInteger()
        val errors = mutableListOf<Exception>()
        val cleanup = IOException("cleanup")
        lateinit var closeAgain: () -> Unit
        val lease = Closeable {
            closes.incrementAndGet()
            closing.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw cleanup
        }
        val work = createBufferedExportWork(
            AtomicBoolean(), {}, { lease }, { unclaimed.incrementAndGet() }, { errors.add(it) },
            { error("Unexpected empty") }, { throw it },
        ) { _, close ->
            closeAgain = close
            close()
        }
        withWorkers(work, threads = 2, unblock = { release.countDown() }) { workers ->
            work.queuePreparation { it.run(); true }
            val worker = workers.submit(work.task)
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            workers.await(workers.submit(Runnable {
                assertTrue(work.task.cancel(false))
                closeAgain()
            }))
            assertEquals(1, closes.get())
            release.countDown()
            workers.await(worker)
            closeAgain()
            assertEquals(0, unclaimed.get())
            assertEquals(1, closes.get())
            assertEquals(listOf(cleanup), errors)
        }
    }

    @Test fun postClaimValidationFailureStillClosesTheClaimedLeaseOnWorker() {
        val failure = IOException("claim superseded")
        val checks = AtomicInteger()
        val closes = AtomicInteger()
        val caller = Thread.currentThread()
        val failures = mutableListOf<Exception>()
        val work = createBufferedExportWork(
            AtomicBoolean(), { if (checks.incrementAndGet() == 3) throw failure },
            { Closeable { check(Thread.currentThread() !== caller); closes.incrementAndGet() } },
            { error("Claimed lease transferred to cancellation") }, { throw it },
            { error("Unexpected empty") }, { failures.add(it) }, { _, _ -> error("Unexpected export") },
        )
        work.queuePreparation { it.run(); true }
        runWorker(work)
        assertEquals(1, closes.get())
        assertSame(failure, failures.single())
    }

    @Test fun cancelledPreparedLeaseOnlyTransfersToOffMainCleanup() {
        val caller = Thread.currentThread()
        val releases = mutableListOf<Closeable>()
        val closes = AtomicInteger()
        val lease = Closeable { check(Thread.currentThread() !== caller); closes.incrementAndGet() }
        val work = createBufferedExportWork(
            AtomicBoolean(), {}, { lease }, { releases.add(it) }, { throw it },
            { error("Unexpected empty") }, { throw it }, { _, _ -> error("Unexpected export") },
        )
        withWorkers(work) { workers ->
            work.queuePreparation { it.run(); true }
            assertTrue(work.task.cancel(false))
            assertFalse(work.task.cancel(false))
            assertSame(lease, releases.single())
            assertEquals(0, closes.get())
            workers.await(workers.submit(Runnable { releases.single().close() }))
            assertEquals(1, closes.get())
        }
    }

    @Test fun cancelledWaiterWakesAndLateLeaseClosesOnPreparingThread() {
        val waiting = CountDownLatch(1)
        val acquiring = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val errors = mutableListOf<Exception>()
        val closes = AtomicInteger()
        val work = createBufferedExportWork(
            AtomicBoolean(), { waiting.countDown() }, {
                val preparing = Thread.currentThread()
                acquiring.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                Closeable { check(preparing === Thread.currentThread()); closes.incrementAndGet() }
            }, { error("Late lease was offered") }, { throw it },
            { error("Unexpected empty") }, { errors.add(it) }, { _, _ -> error("Unexpected export") },
        )
        withWorkers(work, threads = 2, unblock = { resume.countDown() }) { workers ->
            val waiter = workers.submit(work.task)
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            lateinit var preparation: Runnable
            work.queuePreparation { preparation = it; true }
            val producer = workers.submit(preparation)
            assertTrue(acquiring.await(5, TimeUnit.SECONDS))
            assertTrue(work.task.cancel(false))
            workers.await(waiter)
            assertTrue(errors.single() is java.io.InterruptedIOException)
            resume.countDown()
            workers.await(producer)
            assertEquals(1, closes.get())
        }
    }

    @Test fun cancellationAfterWorkerClaimCannotStealOrDoubleCloseTheLease() {
        val exporting = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closes = AtomicInteger()
        val unclaimed = AtomicInteger()
        val work = createBufferedExportWork(
            AtomicBoolean(), {}, { Closeable { closes.incrementAndGet() } },
            { unclaimed.incrementAndGet() }, { throw it }, { error("Unexpected empty") }, { throw it },
        ) { _, close ->
            exporting.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            close()
        }
        withWorkers(work, unblock = { resume.countDown() }) { workers ->
            work.queuePreparation { it.run(); true }
            val waiter = workers.submit(work.task)
            assertTrue(exporting.await(5, TimeUnit.SECONDS))
            assertTrue(work.task.cancel(false))
            assertEquals(0, closes.get())
            resume.countDown()
            workers.await(waiter)
            assertEquals(1, closes.get())
            assertEquals(0, unclaimed.get())
        }
    }

    private fun runWorker(work: BufferedExportWork) = withWorkers(work) { workers ->
        workers.await(workers.submit(work.task))
        workers.await(work.task)
    }

    private class Workers(threads: Int) {
        val executor = Executors.newFixedThreadPool(threads) { task ->
            Thread(task, "buffered-export-admission").apply { isDaemon = true }
        }
        val unobserved = linkedSetOf<Future<*>>()
        fun submit(task: Runnable): Future<*> = executor.submit(task).also(unobserved::add)
        fun <T> await(task: Future<T>): T {
            unobserved += task
            return try {
                task.get(5, TimeUnit.SECONDS).also { unobserved.remove(task) }
            } catch (error: ExecutionException) {
                unobserved.remove(task) // Includes failures intentionally inspected by assertThrows.
                throw error
            } catch (error: CancellationException) {
                unobserved.remove(task)
                throw error
            }
        }
    }

    private fun withWorkers(work: BufferedExportWork, threads: Int = 1,
        unblock: () -> Unit = {}, body: (Workers) -> Unit) {
        val workers = Workers(threads)
        workers.unobserved += work.task
        var failure: Throwable? = null
        var interrupted = false
        fun record(error: Throwable) {
            if (error is InterruptedException) interrupted = true
            val primary = failure
            if (primary == null) failure = error
            else if (primary !== error) primary.addSuppressed(error)
        }
        fun cleanup(action: () -> Unit) {
            try { action() } catch (error: Throwable) { record(error) }
        }
        try { body(workers) }
        catch (error: Throwable) { record(error) }
        finally {
            interrupted = Thread.interrupted() || interrupted
            cleanup(unblock)
            cleanup { workers.executor.shutdown() }
            cleanup { workers.executor.awaitTermination(5, TimeUnit.SECONDS) }
            if (!workers.executor.isTerminated) {
                cleanup { throw AssertionError("Export fixture exceeded its graceful drain") }
                cleanup { work.task.cancel(true) }
                cleanup { workers.executor.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) } }
                cleanup { workers.executor.awaitTermination(5, TimeUnit.SECONDS) }
            }
            cleanup { check(workers.executor.isTerminated) { "Export fixture survived interrupt/drain" } }
            // Do not cancel a running task before graceful drain: cancellation would
            // replace a late FutureTask failure with CancellationException.
            if (workers.executor.isTerminated && !work.task.isDone) cleanup { work.task.cancel(false) }
            if (workers.executor.isTerminated) workers.unobserved.toList().forEach { task ->
                cleanup {
                    check(task.isDone) { "Terminated executor left an unsettled task" }
                    try { task.get(0, TimeUnit.SECONDS) }
                    catch (_: CancellationException) { /* Fixture cancellation is expected. */ }
                    finally { workers.unobserved.remove(task) }
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure?.let { throw it }
    }

    private fun work(failures: MutableList<Exception>) = createBufferedExportWork<Closeable>(
        started = AtomicBoolean(), beforeAcquire = {},
        acquire = { error("Refused preparation acquired audio") },
        releaseUnclaimed = { error("Refused preparation acquired a lease") },
        onReleaseFailure = { throw it }, onEmpty = { error("Refusal reported empty audio") },
        onFailure = { failures.add(it) }, export = { _, _ -> error("Refusal exported audio") },
    )
}
