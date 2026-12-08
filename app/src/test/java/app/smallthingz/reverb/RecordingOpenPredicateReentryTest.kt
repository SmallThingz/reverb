package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.RecordingOpenResultDelivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RecordingOpenPredicateReentryTest {
    @Test fun retireInsideAdmissionWinsEvenWhenPredicateReturnsTrue() {
        for (success in listOf(false, true)) for (report in listOf(false, true)) {
            val events = mutableListOf<String>()
            val cause = IllegalStateException("verification")
            lateinit var owner: RecordingOpenResultDelivery<Any>
            owner = RecordingOpenResultDelivery(
                navigationAllowed = { owner.retire(report); true },
                deliver = { error("retired result reached navigation") },
                deliverFailure = { error("retired failure reached visible owner") },
                reportUndeliveredFailure = { error("lost cause-aware route") },
                reportUndeliveredFailureWithCause = { assertSame(cause, it); events += "report" },
                finish = { events += "finish" },
            )
            owner.complete(if (success) Any() else null, if (success) null else cause)
            owner.foregroundChanged()
            owner.retire(!report)
            owner.complete(null)
            assertEquals(if (!success && report) listOf("report", "finish") else listOf("finish"), events)
        }
    }

    @Test fun nestedForegroundSignalDoesNotConsumeOrNavigateTwice() {
        val payload = Any()
        val events = mutableListOf<String>()
        var nested = false
        lateinit var owner: RecordingOpenResultDelivery<Any>
        owner = RecordingOpenResultDelivery(
            navigationAllowed = {
                if (!nested) {
                    nested = true
                    owner.foregroundChanged()
                }
                true
            },
            deliver = { assertSame(payload, it); events += "navigate" },
            reportUndeliveredFailure = { error("invented failure") },
            finish = { events += "finish" },
        )
        owner.complete(payload)
        owner.foregroundChanged()
        assertEquals(listOf("navigate", "finish"), events)
    }

    @Test fun throwingPredicateReleasesAdmissionGuardWithoutLosingOriginalFailure() {
        val events = mutableListOf<String>()
        val predicateFailure = IllegalArgumentException("admission")
        val verificationFailure = IllegalStateException("verification")
        var throwOnce = true
        var foreground = false
        val owner = RecordingOpenResultDelivery<Any>(
            navigationAllowed = {
                if (throwOnce) {
                    throwOnce = false
                    throw predicateFailure
                }
                foreground
            },
            deliver = { error("unexpected navigation") },
            deliverFailure = { assertSame(verificationFailure, it); events += "visible failure" },
            reportUndeliveredFailure = { error("unexpected fallback") },
            finish = { events += "finish" },
        )
        assertSame(predicateFailure, assertThrows(IllegalArgumentException::class.java) {
            owner.complete(null, verificationFailure)
        })
        owner.complete(Any()) // Cannot replace the first accepted result.
        owner.foregroundChanged()
        assertEquals(emptyList<String>(), events)
        foreground = true
        owner.foregroundChanged()
        owner.foregroundChanged()
        assertEquals(listOf("visible failure", "finish"), events)
    }
}
