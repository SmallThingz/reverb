package app.smallthingz.reverb

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class RecordingOperationFailureTest {
    @Test fun modeledCaptureRefusalsStayExpectedButAttachedFailuresRemainIncidents() {
        for (admission in listOf(CaptureControlMailbox.Admission.BUSY, CaptureControlMailbox.Admission.FULL,
                CaptureControlMailbox.Admission.CLOSED)) {
            val refusal = OptionalCaptureAdmissionRefusedException(admission)
            assertFalse(unexpectedRecordingOperationFailure(refusal))
            assertFalse(unexpectedRecordingOperationFailure(IOException("Save refused", refusal)))
            refusal.addSuppressed(IOException("actual cleanup failure"))
            assertTrue(unexpectedRecordingOperationFailure(refusal))
            val caused = OptionalCaptureAdmissionRefusedException(admission)
            caused.initCause(RejectedExecutionException("actual dispatcher failure"))
            assertTrue(unexpectedRecordingOperationFailure(caused))
        }
        assertTrue(unexpectedRecordingOperationFailure(
            capturePreparationAdmissionFailure(CaptureControlMailbox.Admission.DISPATCH_FAILED)))
    }

    @Test fun programmingFailuresSurviveUncertainOutputWrappers() {
        for (failure in listOf(NullPointerException("filename"), IllegalStateException("save invariant"),
                IllegalArgumentException("invalid internal output name"), ArithmeticException("duration"))) {
            assertTrue(unexpectedRecordingOperationFailure(failure))
            assertTrue(unexpectedRecordingOperationFailure(IOException("Publication uncertain", failure)))
        }
    }

    @Test fun failedSaveAndNameExceptionsAreIncidentsIncludingOrdinaryIo() {
        for (failure in listOf(IOException("Storage unavailable"), SecurityException("Permission denied"),
                RejectedExecutionException("Admission full"), InvalidDurableSaveManifest("Checksum mismatch"),
                IOException("Unable to verify MediaStore publication postcondition: content://media/external/audio/media/1"))) {
            assertTrue(unexpectedRecordingOperationFailure(failure))
            assertTrue(unexpectedRecordingOperationFailure(IOException("Operation failed", failure)))
        }
    }

    @Test fun cancellationAndKnownLifecycleRetirementStayResults() {
        for (failure in listOf(CancellationException("Cancelled"),
                DurableSaveLifetimeRejectedException(DurableSaveLifetimeRejection.SERVICE_STOPPING))) {
            assertFalse(unexpectedRecordingOperationFailure(failure))
            assertFalse(unexpectedRecordingOperationFailure(IOException("Operation failed", failure)))
        }
    }

    @Test fun cyclicAndExcessiveCauseChainsAreBounded() {
        val first = IOException("first")
        val second = IOException("second", first)
        first.initCause(second)
        assertTrue(unexpectedRecordingOperationFailure(first))
        var deep: Throwable = IOException("storage")
        repeat(100) { deep = IOException("wrapper", deep) }
        assertTrue(unexpectedRecordingOperationFailure(deep))
    }

    @Test fun explicitRenameConsentRejectionsStayInlineWithoutUnexpectedIncidents() {
        val proof = SecurityException("Original write consent required")
        for (reason in RecordingRenameConsentRejection.values()) {
            val failure = recordingRenameConsentFailure(proof, reason)
            assertSame(reason, failure.expectedConsentRejection)
            assertSame(proof, failure.cause!!.cause)
            assertFalse(unexpectedRecordingOperationFailure(failure))
            assertFalse(unexpectedRecordingOperationFailure(IOException("Rename not completed", failure)))
            var inline = 0
            routeRecordingRenameFailure(failure, onDefinite = { assertSame(failure, it); inline++ },
                onReconcile = { fail("Expected consent termination must retain its editor outcome") })
            assertEquals(1, inline)
        }
    }

    @Test fun genuineRenameSecurityAndConsentLaunchFailuresRemainIncidents() {
        val proof = SecurityException("Original write consent required")
        for (reason in RecordingRenameConsentRejection.values()) {
            val noDetail = recordingRenameConsentFailure(proof, reason, launchFailed = true)
            assertNull(noDetail.expectedConsentRejection)
            assertTrue(unexpectedRecordingOperationFailure(noDetail))
            for (error in listOf(SecurityException("Launcher denied"), IllegalStateException("Launcher invariant"))) {
                for (launchFailed in listOf(false, true)) {
                    val failure = recordingRenameConsentFailure(proof, reason, launchFailed, error)
                    assertSame(error, failure.cause)
                    assertNull(failure.expectedConsentRejection)
                    assertTrue(unexpectedRecordingOperationFailure(failure))
                }
                val senderFailure = try {
                    prepareRecordingRenameConsentSender<Any> { throw error }
                    throw AssertionError("Sender failure was swallowed")
                } catch (failure: RecordingRenameDefiniteFailure) { failure }
                assertSame(error, senderFailure.cause)
                assertTrue(unexpectedRecordingOperationFailure(senderFailure))
            }
        }
        assertTrue(unexpectedRecordingOperationFailure(SecurityException("Genuine write failure")))
    }
}
