package app.smallthingz.reverb

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
            work.task.run()
            work.task.get(5, TimeUnit.SECONDS)
            work.rejectQueuedPreparation(RejectedExecutionException("late duplicate"))
            work.task.run()
            assertEquals(listOf(refusal), failures)
            assertTrue(refusal is OptionalCaptureAdmissionRefusedException)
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
            work.task.run()
            work.task.get(5, TimeUnit.SECONDS)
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
            work.task.run()
            work.task.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(failure), failures)
            assertTrue(unexpectedRecordingOperationFailure(failure))
        }
    }

    private fun work(failures: MutableList<Exception>) = createBufferedExportWork<Closeable>(
        started = AtomicBoolean(), beforeAcquire = {},
        acquire = { error("Refused preparation acquired audio") },
        releaseUnclaimed = { error("Refused preparation acquired a lease") },
        onReleaseFailure = { throw it }, onEmpty = { error("Refusal reported empty audio") },
        onFailure = { failures.add(it) }, export = { _, _ -> error("Refusal exported audio") },
    )
}
