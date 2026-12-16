package app.smallthingz.reverb

import app.smallthingz.reverb.DurablePinProgram.Effect as Pin
import app.smallthingz.reverb.DurablePinProgram.Operation as Publication
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class DurablePinProgramTest {
    @Test fun anAdmissionErrorIsNotCaughtAndRunsNoReservationCleanup() {
        val failure = AssertionError("simulated process death")
        val seen = ArrayList<Pin>()
        assertSame(failure, assertThrows(AssertionError::class.java) {
            DurablePinProgram.run(Publication.ADMIT, catchErrors = false) { phase, _ ->
                seen += phase
                throw failure
            }
        })
        assertEquals(listOf(Pin.IN_SEALED_LEASE), seen)
    }

    @Test fun emptyReservationAbandonmentFailureIsSuppressedOnTheOriginal() {
        val failure = IOException("root force failed after successful reservation")
        val cleanup = IOException("reservation now contains evidence")
        val seen = ArrayList<Pin>()
        assertSame(failure, assertThrows(IOException::class.java) {
            DurablePinProgram.run(Publication.ADMIT, catchErrors = false) { phase, primary ->
                seen += phase
                when (phase) {
                    Pin.IN_SEALED_LEASE -> throw failure
                    Pin.ADMISSION_OWNERSHIP -> 1
                    Pin.ABANDON_RESERVED -> {
                        assertSame(failure, primary)
                        throw cleanup
                    }
                    else -> error("unexpected phase $phase")
                }
            }
        })
        assertEquals(listOf(Pin.IN_SEALED_LEASE, Pin.ADMISSION_OWNERSHIP, Pin.ABANDON_RESERVED), seen)
        assertArrayEquals(arrayOf(cleanup), failure.suppressed)
    }

    @Test fun aFinallyFailureStillWinsOverTheWriteFailure() {
        val writeFailure = AssertionError("simulated writer failure")
        val unregisterFailure = IOException("live registration finally failed")
        val seen = ArrayList<Pin>()
        assertSame(unregisterFailure, assertThrows(IOException::class.java) {
            DurablePinProgram.run(Publication.BATCH) { phase, primary ->
                seen += phase
                when (phase) {
                    Pin.WRITE_OWNED -> throw writeFailure
                    Pin.UNREGISTER -> {
                        assertSame(writeFailure, primary)
                        throw unregisterFailure
                    }
                    else -> 1
                }
            }
        })
        assertEquals(listOf(Pin.CHECK_OLD_OBJECTS, Pin.CLAIM, Pin.WRITE_OWNED, Pin.UNREGISTER), seen)
        assertArrayEquals(emptyArray<Throwable>(), unregisterFailure.suppressed)
    }
}
